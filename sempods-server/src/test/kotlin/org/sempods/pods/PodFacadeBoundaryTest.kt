package org.sempods.pods

import com.google.inject.Inject
import org.eclipse.rdf4j.model.impl.LinkedHashModel
import org.eclipse.rdf4j.model.impl.SimpleValueFactory
import org.eclipse.rdf4j.model.util.Values
import org.eclipse.rdf4j.model.vocabulary.RDF
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.sempods.SempodsIntegrationTest
import org.sempods.ontologies.Ontologies
import org.sempods.pods.mongo.persist.RdfResourceBackupDao
import org.sempods.pods.store.spi.GraphScope
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The resource boundary on the in-process write path: [PodFacade] holds what a write adds to
 * [ResourceBoundary], and only that. The HTTP layer rejects the same with 400; these writes never
 * pass it. A blank node added and a statement of another context are the delta's own refusal
 * (`GraphChangeTest`).
 */
class PodFacadeBoundaryTest : SempodsIntegrationTest() {

  @Inject
  private lateinit var podRepositoryCache: PodRepositoryCache

  @Inject
  private lateinit var rdfResourceBackupDao: RdfResourceBackupDao

  private val vf = SimpleValueFactory.getInstance()
  private val name = Ontologies.SCHEMA_ORG.Properties.name
  private val location = Ontologies.SCHEMA_ORG.Properties.location

  /** An IRI [IriSyntax] refuses: it would close a SPARQL IRI and open a pattern. */
  private val forbidden = vf.createIRI("https://evil/a> } UNION { ?s ?p ?o")

  @Test
  fun `a write that adds an IRI a pod may not store is refused`() {
    val pod = sempodsTestFactory.newPod()
    val (resource, context) = resourceIn(pod.name)

    assertThrows<IllegalArgumentException> {
      podFacade.patchResource(
        pod = sempodsTestFactory.ref(pod),
        resourceUri = resource,
        contextUri = context,
        replacementModel = LinkedHashModel().apply { add(Values.iri(resource.toString()), location, forbidden) },
      )
    }
    assertNull(podFacade.getResource(sempodsTestFactory.ref(pod), resource))
  }

  @Test
  fun `a statement stored before a rule can be removed, and does not block a write beside it`() {
    val pod = sempodsTestFactory.newPod()
    val ref = sempodsTestFactory.ref(pod)
    val (resource, context) = resourceIn(pod.name)
    val other = URI("${context}-other")
    val subject = Values.iri(resource.toString())
    // Seeded below the facade, the way a store holds it from before the rule.
    podRepositoryCache.get(pod.name)!!.writeResource(resource, LinkedHashModel().apply {
      add(subject, location, forbidden, Values.iri(context.toString()))
    })

    assertTrue(
      podFacade.patchResource(
        pod = ref,
        resourceUri = resource,
        contextUri = other,
        replacementModel = LinkedHashModel().apply { add(subject, name, Values.literal("Beside")) },
      ),
      "a write in another context judges only what it adds there",
    )
    assertTrue(podFacade.deleteFromContext(ref, resource, context), "the old statement goes")
    assertEquals(
      setOf(Values.iri(other.toString())),
      podFacade.getResource(ref, resource)!!.contexts(),
    )
  }

  @Test
  fun `a blank-node value stored before the rule can be removed`() {
    val pod = sempodsTestFactory.newPod()
    val ref = sempodsTestFactory.ref(pod)
    val (resource, context) = resourceIn(pod.name)
    val podId = checkNotNull(pod.id)
    // A backup row from before blank nodes were refused, loaded the way a restart loads it.
    rdfResourceBackupDao.upsert(podId, resource, context, "<$resource> <${location.stringValue()}> _:place <$context> .\n")
    podRepositoryCache.invalidate(pod.name)
    assertNotNull(podFacade.getResource(ref, resource, listOf(context)), "the store loaded the old statement")

    assertTrue(podFacade.deleteFromContext(ref, resource, context), "the old statement goes")
    assertNull(podFacade.getResource(ref, resource))
    assertNull(rdfResourceBackupDao.fetch(podId, resource, context), "and its backup row with it")
  }

  @Test
  fun `a statement about another subject never reaches the store`() {
    val pod = sempodsTestFactory.newPod()
    val ref = sempodsTestFactory.ref(pod)
    val (resource, context) = resourceIn(pod.name)
    val foreign = Values.iri("https://tickets.example.org/offer-1")

    podFacade.patchResource(
      pod = ref,
      resourceUri = resource,
      contextUri = context,
      replacementModel = LinkedHashModel().apply {
        add(Values.iri(resource.toString()), RDF.TYPE, Ontologies.SCHEMA_ORG.Types.Event)
        add(foreign, name, Values.literal("x"))
      },
    )

    assertEquals(1, podFacade.getResource(ref, resource)!!.size)
    assertTrue(podRepositoryCache.get(pod.name)!!.resource(foreign, GraphScope.AllContexts).isEmpty())
  }

  @Test
  fun `a resource keeps its statements in each context it is written to`() {
    val pod = sempodsTestFactory.newPod()
    val ref = sempodsTestFactory.ref(pod)
    val (resource, context) = resourceIn(pod.name)
    val other = URI("${context}-other")
    val subject = Values.iri(resource.toString())
    val model = LinkedHashModel().apply {
      add(subject, RDF.TYPE, Ontologies.SCHEMA_ORG.Types.Event, Values.iri(context.toString()))
      add(subject, location, Values.iri("https://pods.test/${pod.name}/places/stadtpark"), Values.iri(context.toString()))
      add(subject, name, Values.literal("Other"), Values.iri(other.toString()))
    }

    assertTrue(podFacade.seedResource(ref, resource, model))
    assertFalse(podFacade.seedResource(ref, resource, model), "the same statements again change nothing")

    val stored = podFacade.getResource(ref, resource)!!
    assertEquals(3, stored.size)
    assertEquals(1, stored.filter(subject, name, null, Values.iri(other.toString())).size)
  }

  /** A resource and a context to write it in, registered together with the context `-other` beside it. */
  private fun resourceIn(podName: String): Pair<URI, URI> {
    val context = URI("https://pods.test/$podName/contexts/main-${System.nanoTime()}")
    registerTestContexts(podName, context, URI("$context-other"))
    return URI("https://pods.test/$podName/events/boundary-${System.nanoTime()}") to context
  }
}
