package org.sempods.api.pod.resources

import com.google.inject.Inject
import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Model
import org.eclipse.rdf4j.model.Value
import org.eclipse.rdf4j.model.impl.LinkedHashModel
import org.eclipse.rdf4j.model.util.Values
import org.eclipse.rdf4j.repository.RepositoryConnection
import org.eclipse.rdf4j.repository.sail.SailRepository
import org.eclipse.rdf4j.sail.memory.MemoryStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.sempods.SempodsIntegrationTest
import org.sempods.SempodsModule
import org.sempods.SempodsTestSetup
import org.sempods.client.SempodsContextSelection
import org.sempods.client.SempodsReadOptions
import org.sempods.client.SempodsWriteOptions
import org.sempods.pods.PodRepositoryCache
import org.sempods.pods.contexts.persist.PodContextsDao
import org.sempods.pods.mongo.persist.PodDbo
import org.sempods.pods.store.impls.rdf4j.ConnectionGraphStore
import org.sempods.pods.store.spi.GraphScope
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.pods.store.spi.PodGraphStores
import org.sempods.spec.PodRef
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A deployment's own [org.sempods.pods.store.spi.PodGraphStores], an RDF4J repository of its own:
 * resource reads and writes reach it as SPARQL does, so a resource GET and a SPARQL read of the same
 * subject see the same statements, and a GET after a PUT reads the PUT.
 */
class OwnGraphStoreHttpTest : SempodsIntegrationTest() {

  @Inject
  private lateinit var podContextsDao: PodContextsDao

  @Inject
  private lateinit var podRepositoryCache: PodRepositoryCache

  private val own = SailRepository(MemoryStore()).apply { init() }

  @AfterEach
  fun close() {
    own.shutDown()
  }

  private val name = Values.iri("https://schema.org/name")
  private val description = Values.iri("https://schema.org/description")

  @Test
  fun `a GET and a SPARQL read see the same statements, and a GET after a PUT reads the PUT`() = withSetup {
    graphStores.answerWith(own)
    val pod = sempodsTestFactory.newPod()
    val (context, token) = writableContext(pod)
    val subject = "${SempodsModule.config.apiBaseUrl}${pod.name}/notes/n1"
    val resources = rdfAs(pod.name, bearer = token).resources()

    val first = resources.put(subject, statements(subject, "First", "kept"), SempodsWriteOptions.inContext(context.toString()))
    assertTrue(first.status in 200..299, "status ${first.status}")
    assertEquals(pairs("First", "kept"), read(pod, token, subject))
    assertEquals(pairs("First", "kept"), sparql(pod, token, subject))

    val second = resources.put(subject, statements(subject, "Second", "kept"), SempodsWriteOptions.inContext(context.toString()))
    assertTrue(second.status in 200..299, "status ${second.status}")
    assertEquals(pairs("Second", "kept"), read(pod, token, subject), "the GET reads the PUT")
    assertEquals(pairs("Second", "kept"), sparql(pod, token, subject))

    own.connection.use { assertTrue(it.hasStatement(Values.iri(subject), name, Values.literal("Second"), false)) }
    assertTrue(
      podRepositoryCache.get(pod.name)!!.resource(Values.iri(subject), GraphScope.AllContexts).isEmpty(),
      "the deployment's own store took the writes",
    )
  }

  @Test
  fun `a read asks the store for the contexts it may see, and a read that may see none does not ask`() = withSetup {
    val scopes = CopyOnWriteArrayList<GraphScope>()
    graphStores.answerWith(object : PodGraphStores {
      override fun forPod(pod: PodRef): PodGraphStore = object : PodGraphStore by ownStore {
        override fun resource(subject: IRI, scope: GraphScope): Model = ownStore.resource(subject, scope).also { scopes += scope }
      }
      override fun create(pod: PodRef) = Unit
      override fun drop(pod: PodRef) = Unit
    })
    val pod = sempodsTestFactory.newPod()
    val (context, token) = writableContext(pod)
    val subject = "${SempodsModule.config.apiBaseUrl}${pod.name}/notes/n1"
    val resources = rdfAs(pod.name, bearer = token).resources()
    resources.put(subject, statements(subject, "First", "kept"), SempodsWriteOptions.inContext(context.toString()))

    scopes.clear()
    assertEquals(200, resources.getModel(subject).status)
    assertEquals(listOf<GraphScope>(GraphScope.Contexts(listOf(Values.iri(context.toString())))), scopes.toList())

    scopes.clear()
    val elsewhere = "${SempodsModule.config.apiBaseUrl}${pod.name}/not-a-real-context"
    val none = resources.getModel(subject, SempodsReadOptions.of(SempodsContextSelection.of(elsewhere)))
    assertEquals(404, none.status)
    assertTrue(scopes.isEmpty(), "the store was asked for ${scopes.toList()}")
  }

  /** A store over [own], which holds one pod at a time here. */
  private val ownStore: PodGraphStore = object : ConnectionGraphStore() {
    override fun <T> withConnection(block: (RepositoryConnection) -> T): T = own.connection.use(block)
  }

  private fun writableContext(pod: PodDbo): Pair<URI, String> {
    val context = URI("${SempodsModule.config.apiBaseUrl}${pod.name}/notes")
    podContextsDao.create(
      podId = checkNotNull(pod.id),
      contextUri = context.toString(),
      label = null,
      description = null,
      createdBy = "test",
    )
    return context to mintScopedToken(podName = pod.name, scopes = listOf("$context#read", "$context#write"))
  }

  private fun statements(subject: String, title: String, note: String): Model = LinkedHashModel().apply {
    add(Values.iri(subject), name, Values.literal(title))
    add(Values.iri(subject), description, Values.literal(note))
  }

  private fun pairs(title: String, note: String): Set<Pair<IRI, Value>> =
    setOf(name to Values.literal(title), description to Values.literal(note))

  private fun SempodsTestSetup.read(pod: PodDbo, token: String, subject: String): Set<Pair<IRI, Value>> {
    val response = rdfAs(pod.name, bearer = token).resources().getModel(subject)
    assertEquals(200, response.status)
    return assertNotNull(response.body).mapTo(HashSet()) { it.predicate to it.`object` }
  }

  private fun SempodsTestSetup.sparql(pod: PodDbo, token: String, subject: String): Set<Pair<IRI, Value>> {
    val response = rdfAs(pod.name, bearer = token).sparql().select("SELECT ?p ?o WHERE { GRAPH ?g { <$subject> ?p ?o } }")
    assertEquals(200, response.status)
    return assertNotNull(response.body).bindingSets.mapTo(HashSet()) { it.getValue("p") as IRI to it.getValue("o") }
  }
}
