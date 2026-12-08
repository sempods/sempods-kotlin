package org.sempods.pods

import org.sempods.pods.store.spi.GraphScope
import com.google.inject.Inject
import org.sempods.SempodsIntegrationTest
import org.sempods.ontologies.Ontologies
import org.sempods.rdf.toIri
import org.eclipse.rdf4j.model.impl.LinkedHashModel
import org.eclipse.rdf4j.model.util.Models
import org.eclipse.rdf4j.model.util.Values
import org.eclipse.rdf4j.model.vocabulary.RDF
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Resource reads (`resource`, `exists`, `referencing`) are served from the in-memory store, not
 * MongoDB.
 */
class StoreReadIntegrationTest : SempodsIntegrationTest() {

  @Inject
  private lateinit var podRepositoryCache: PodRepositoryCache

  private val context = Values.iri("https://pods.test/storeread/contexts/main")
  private val other = Values.iri("https://pods.test/storeread/contexts/other")
  private val knows = Values.iri("https://schema.org/knows")

  @Test
  fun `a resource read is served from the store`() {
    val pod = sempodsTestFactory.newPod()
    val resourceUri = URI("https://example.org/sr-${System.nanoTime()}")
    val resourceIri = resourceUri.toIri()
    val repo = podRepositoryCache.get(pod.name)!!

    val model = LinkedHashModel().apply {
      add(resourceIri, RDF.TYPE, Ontologies.SCHEMA_ORG.Types.Event, context)
      add(resourceIri, Ontologies.SCHEMA_ORG.Properties.name, Values.literal("Read me"), context)
    }
    assertTrue(repo.writeResource(resourceUri, model))

    val read = repo.resource(resourceIri, GraphScope.AllContexts)
    assertTrue(Models.isomorphic(model, read), "the resource read must come from the store")
  }

  @Test
  fun `a resource read in a context, exists and referencing query the store`() {
    val pod = sempodsTestFactory.newPod()
    val repo = podRepositoryCache.get(pod.name)!!
    val a = URI("https://example.org/a-${System.nanoTime()}")
    val b = URI("https://example.org/b-${System.nanoTime()}")
    val aIri = a.toIri()
    val bIri = b.toIri()

    // A has a name in `context` and a non-type edge to B; plus a statement in `other`.
    val aModel = LinkedHashModel().apply {
      add(aIri, RDF.TYPE, Ontologies.SCHEMA_ORG.Types.Event, context)
      add(aIri, Ontologies.SCHEMA_ORG.Properties.name, Values.literal("A"), context)
      add(aIri, knows, bIri, context)
      add(aIri, Ontologies.SCHEMA_ORG.Properties.name, Values.literal("A-other"), other)
    }
    assertTrue(repo.writeResource(a, aModel))

    // A read scoped to a context returns only that context's statements.
    val inContext = repo.resource(aIri, GraphScope.Contexts(listOf(context)))
    assertTrue(inContext.all { it.context == context }, "must be scoped to the requested context")
    assertTrue(inContext.contains(aIri, knows, bIri, context))
    val inOther = repo.resource(aIri, GraphScope.Contexts(listOf(other)))
    assertEquals(1, inOther.size)

    // exists: base, type filter, context filter, and a type matched within the scope only.
    val all = GraphScope.AllContexts
    assertTrue(repo.exists(aIri, types = null, scope = all))
    assertTrue(repo.exists(aIri, types = setOf(Ontologies.SCHEMA_ORG.Types.Event), scope = all))
    assertFalse(repo.exists(aIri, types = setOf(Values.iri("https://schema.org/Person")), scope = all))
    assertTrue(repo.exists(aIri, types = null, scope = GraphScope.Contexts(listOf(context))))
    assertFalse(repo.exists(aIri, types = null, scope = GraphScope.Contexts(listOf(Values.iri("https://pods.test/storeread/contexts/absent")))))
    assertFalse(repo.exists(aIri, types = setOf(Ontologies.SCHEMA_ORG.Types.Event), scope = GraphScope.Contexts(listOf(other))))
    assertFalse(repo.exists(Values.iri("https://example.org/missing-${System.nanoTime()}"), types = null, scope = all))

    // referencing: A references B via a non-type edge in `context`.
    assertEquals(setOf(aIri), repo.referencing(bIri, context))
    // No references in `other`.
    assertTrue(repo.referencing(bIri, other).isEmpty())

    // rdf:type edges are excluded: E typed as B does not count as referencing B.
    val e = URI("https://example.org/e-${System.nanoTime()}")
    val eModel = LinkedHashModel().apply { add(e.toIri(), RDF.TYPE, bIri, context) }
    assertTrue(repo.writeResource(e, eModel))
    assertEquals(setOf(aIri), repo.referencing(bIri, context), "rdf:type edges must be excluded")

    assertTrue(repo.resource(Values.iri("https://example.org/never-${System.nanoTime()}"), GraphScope.AllContexts).isEmpty())
  }
}
