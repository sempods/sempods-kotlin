package org.sempods.pods.store.impls.rdf4j

import org.eclipse.rdf4j.model.Value
import org.eclipse.rdf4j.model.impl.SimpleValueFactory
import org.eclipse.rdf4j.model.vocabulary.RDF
import org.eclipse.rdf4j.model.vocabulary.RDFS
import org.eclipse.rdf4j.query.QueryLanguage
import org.eclipse.rdf4j.query.TupleQuery
import org.eclipse.rdf4j.repository.Repository
import org.eclipse.rdf4j.repository.RepositoryConnection
import org.eclipse.rdf4j.repository.base.RepositoryConnectionWrapper
import org.eclipse.rdf4j.repository.sail.SailRepository
import org.eclipse.rdf4j.sail.Sail
import org.eclipse.rdf4j.sail.inferencer.fc.SchemaCachingRDFSInferencer
import org.eclipse.rdf4j.sail.memory.MemoryStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.sempods.SempodsUriBuilder
import org.sempods.pods.applyNext
import org.sempods.pods.store.spi.GraphChange
import org.sempods.pods.store.spi.GraphScope
import org.sempods.pods.store.spi.SparqlRead
import org.sempods.spec.PodRef
import java.net.URI
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * [ConnectionGraphStore] over a Sail behind RDF4J's [RepositoryConnectionWrapper]. The wrapper says
 * it sends its queries on as text, as RDF4J's `HTTPRepository` does, yet its statement API keeps each
 * statement's graph and blank node. So the store reads it with RDF4J's statement API, as it reads
 * the Sail: the wrapper here fails a test that asks it for a query. A Sail keeps a blank node's
 * identity, holds an IRI that SPARQL cannot write, and may infer statements.
 */
class ConnectionGraphStoreWrappedSailTest {

  private val values = SimpleValueFactory.getInstance()
  private val pod = PodRef(uri = URI("https://pods.test/wrapped"), name = "wrapped", owner = "https://id.test/owner")
  private val context = values.createIRI("${pod.uri}/${SempodsUriBuilder.CONTEXT_PATH_PREFIX}main")
  private val scope = GraphScope.Contexts(listOf(context))
  private val subject = values.createIRI("${pod.uri}/event")

  private val repositories = mutableListOf<Repository>()

  @AfterEach
  fun shutDown() {
    repositories.forEach(Repository::shutDown)
  }

  @Test
  fun `a delta removes a blank node stored before the resource boundary`() {
    val repository = repository(MemoryStore())
    val store = storeOver(repository)
    val node = values.createBNode()
    repository.connection.use { it.add(subject, values.createIRI("https://schema.org/location"), node, context) }

    val held = store.resource(subject, scope)
    assertEquals(listOf<Value>(node), held.map { it.`object` })
    val receipt = store.applyNext(GraphChange.Delta(context, added = emptyList(), removed = held))

    assertEquals(1, receipt.removed.size)
    assertTrue(store.resource(subject, scope).isEmpty())
  }

  @Test
  fun `a store reads and checks the statements written to it, none it infers`() {
    val store = storeOver(repository(SchemaCachingRDFSInferencer(MemoryStore())))
    val place = values.createIRI("https://schema.org/Place")
    val thing = values.createIRI("https://schema.org/Thing")
    val subClass = values.createStatement(place, RDFS.SUBCLASSOF, thing, context)
    val aPlace = values.createStatement(subject, RDF.TYPE, place, context)
    // The inferencer adds `subject a schema:Thing` to the context.
    store.applyNext(GraphChange.Delta(context, added = listOf(subClass, aPlace), removed = emptyList()))

    assertEquals(setOf(aPlace), store.resource(subject, scope).toSet())
    val aThing = values.createStatement(subject, RDF.TYPE, thing, context)
    assertEquals(setOf(aThing), store.applyNext(GraphChange.Delta(context, added = listOf(aThing), removed = emptyList())).added.toSet())
    assertEquals(setOf(subClass, aPlace, aThing), store.applyNext(GraphChange.DropContext(context)).removed.toSet())
  }

  @Test
  fun `a SPARQL read answers the statements the store infers, unless it asks for the written ones alone`() {
    val repository = repository(SchemaCachingRDFSInferencer(MemoryStore()))
    val place = values.createIRI("https://schema.org/Place")
    val thing = values.createIRI("https://schema.org/Thing")
    storeOver(repository).applyNext(
      GraphChange.Delta(
        context,
        added = listOf(values.createStatement(place, RDFS.SUBCLASSOF, thing, context), values.createStatement(subject, RDF.TYPE, place, context)),
        removed = emptyList(),
      ),
    )
    // SPARQL text goes to the Sail itself: the wrapper refuses it.
    val reader = object : ConnectionGraphStore(pod) {
      override fun <T> withConnection(block: (RepositoryConnection) -> T): T = repository.connection.use(block)
    }

    fun types(includeInferred: Boolean): Set<Value> = reader.select(
      SparqlRead("SELECT ?t WHERE { GRAPH ?g { ?s a ?t } }", Duration.ofSeconds(10), mapOf("s" to subject), includeInferred),
      scope,
    ) { rows -> rows.mapTo(HashSet()) { it.getValue("t") } }

    assertTrue(thing in types(includeInferred = true), "the inferred type is read by default")
    assertEquals(setOf<Value>(place), types(includeInferred = false))
  }

  @Test
  fun `a delta removes a statement whose IRI SPARQL cannot write`() {
    val repository = repository(MemoryStore())
    val store = storeOver(repository)
    // An IRI with a space in it, stored before the server checked the IRIs it writes.
    val legacy = values.createStatement(subject, values.createIRI("https://schema.org/sameAs"), values.createIRI("${pod.uri}/old event"), context)
    repository.connection.use { it.add(legacy) }

    assertEquals(setOf(legacy), store.resource(subject, scope).toSet())
    assertEquals(setOf(legacy), store.applyNext(GraphChange.Delta(context, added = emptyList(), removed = listOf(legacy))).removed.toSet())
    assertTrue(store.resource(subject, scope).isEmpty())
  }

  private fun repository(sail: Sail): Repository = SailRepository(sail).apply { init() }.also(repositories::add)

  private fun storeOver(repository: Repository) = object : ConnectionGraphStore(pod) {
    override fun <T> withConnection(block: (RepositoryConnection) -> T): T =
      object : RepositoryConnectionWrapper(repository, repository.connection) {
        override fun isQueryTextTransport(): Boolean = true

        override fun prepareTupleQuery(ql: QueryLanguage, query: String, baseURI: String?): TupleQuery =
          fail("the store sent a query to a wrapped Sail: $query")
      }.use(block)
  }
}
