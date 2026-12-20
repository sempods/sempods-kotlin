package org.sempods.pods.store.impls.rdf4j

import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Literal
import org.eclipse.rdf4j.model.Value
import org.eclipse.rdf4j.model.util.Values.iri
import org.eclipse.rdf4j.model.util.Values.literal
import org.eclipse.rdf4j.model.vocabulary.RDF
import org.eclipse.rdf4j.model.vocabulary.XSD
import org.eclipse.rdf4j.repository.RepositoryConnection
import org.eclipse.rdf4j.repository.sail.SailRepository
import org.eclipse.rdf4j.sail.memory.MemoryStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.sempods.pods.applyNext
import org.sempods.pods.store.spi.GraphChange
import org.sempods.pods.store.spi.GraphScope
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.pods.store.spi.PodGraphStores
import org.sempods.pods.store.spi.SparqlRead
import org.sempods.query.SparqlQueryService
import org.sempods.spec.PodRef
import java.lang.reflect.Modifier
import java.lang.reflect.Proxy
import java.net.URI
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [ConnectionGraphStore] over one repository that holds two pods, a graph of no pod and
 * statements in the default graph: every read stays within the pod's contexts, whatever the scope
 * or the query names.
 */
class ConnectionGraphStoreIsolationTest {

  private val alicePod = PodRef(uri = URI("https://pods.test/alice"), name = "alice", owner = "alice")
  private val bobPod = PodRef(uri = URI("https://pods.test/bob"), name = "bob", owner = "bob")
  private val carolPod = PodRef(uri = URI("https://pods.test/carol"), name = "carol", owner = "carol")

  private val aliceNotes = context(alicePod, "notes")
  private val alicePrivate = context(alicePod, "private")
  private val bobNotes = context(bobPod, "notes")
  private val metadata = iri("urn:store:metadata")

  private val shared = iri("https://example.org/shared")
  private val aliceRef = iri("https://example.org/alice-ref")
  private val event = iri("https://schema.org/Event")
  private val name = iri("https://schema.org/name")
  private val about = iri("https://schema.org/about")
  private val owner = iri("urn:store:owner")

  private val repository = SailRepository(MemoryStore()).apply {
    init()
    connection.use { conn ->
      conn.add(shared, name, literal("Alice's"), aliceNotes)
      conn.add(shared, RDF.TYPE, event, aliceNotes)
      conn.add(aliceRef, about, shared, aliceNotes)
      conn.add(shared, name, literal("Alice's, private"), alicePrivate)
      conn.add(shared, name, literal("Bob's"), bobNotes)
      conn.add(shared, owner, literal("alice"), metadata)
      conn.add(shared, owner, literal("nobody"))
    }
  }

  private val stores = object : PodGraphStores {
    override fun forPod(pod: PodRef): PodGraphStore = storeOf(pod)
    override fun create(pod: PodRef) = Unit
    override fun drop(pod: PodRef) = Unit
  }

  private val alice = storeOf(alicePod)
  private val bob = storeOf(bobPod)
  private val all = GraphScope.AllContexts

  @AfterEach
  fun shutDown() {
    repository.shutDown()
  }

  @Test
  fun `a read of all contexts reads the pod's contexts and nothing beside them`() {
    assertEquals(setOf<Value>(literal("Alice's"), event, literal("Alice's, private")), alice.resource(shared, all).objects())
    assertEquals(setOf(aliceNotes, alicePrivate), alice.resource(shared, all).contexts())
    assertEquals(setOf<Value>(literal("Bob's")), bob.resource(shared, all).objects())
    assertEquals(setOf<Value>(aliceNotes, alicePrivate), alice.column("SELECT DISTINCT ?g WHERE { GRAPH ?g { ?s ?p ?o } }", "g"))
    assertEquals(4, alice.count("SELECT (COUNT(*) AS ?n) WHERE { ?s ?p ?o }"), "the default graph is the pod's contexts")
    assertFalse(bob.exists(shared, types = setOf(event), scope = all))
    assertTrue(alice.column("SELECT ?o WHERE { ?s <$owner> ?o }", "o").isEmpty(), "neither the default graph nor a graph of no pod")
  }

  @Test
  fun `a scope naming another pod's context reads nothing of it`() {
    val bobs = GraphScope.Contexts(listOf(bobNotes))

    assertTrue(alice.resource(shared, bobs).isEmpty())
    assertFalse(alice.exists(shared, types = null, scope = bobs))
    assertTrue(alice.referencing(shared, bobNotes).isEmpty())
    assertEquals(0, alice.count("SELECT (COUNT(*) AS ?n) WHERE { ?s ?p ?o }", bobs))
    assertEquals(
      setOf<Value>(literal("Alice's"), event),
      alice.column("SELECT ?o WHERE { <$shared> ?p ?o }", "o", GraphScope.Contexts(listOf(aliceNotes, bobNotes, metadata))),
    )
  }

  @Test
  fun `a query's FROM, FROM NAMED and GRAPH reach the pod's own contexts alone`() {
    assertTrue(alice.column("SELECT ?o FROM <$bobNotes> WHERE { <$shared> ?p ?o }", "o").isEmpty())
    assertTrue(alice.column("SELECT ?o FROM <$metadata> WHERE { <$shared> ?p ?o }", "o").isEmpty())
    assertTrue(alice.column("SELECT ?o FROM NAMED <$bobNotes> WHERE { GRAPH ?g { <$shared> ?p ?o } }", "o").isEmpty())
    assertEquals(
      setOf<Value>(literal("Alice's")),
      alice.column("SELECT ?o FROM <$aliceNotes> FROM <$bobNotes> WHERE { <$shared> <$name> ?o }", "o"),
    )
    assertEquals(
      setOf<Value>(literal("Alice's, private")),
      alice.column("SELECT ?o FROM <$bobNotes> FROM NAMED <$alicePrivate> WHERE { GRAPH ?g { <$shared> ?p ?o } }", "o"),
    )
    // A side the pod's filter leaves empty stays empty: RDF4J does not fill it from the query.
    assertTrue(alice.column("SELECT ?o FROM <$bobNotes> FROM NAMED <$alicePrivate> WHERE { <$shared> ?p ?o }", "o").isEmpty())
    assertTrue(alice.column("SELECT ?o FROM <$aliceNotes> FROM NAMED <$bobNotes> WHERE { GRAPH ?g { <$shared> ?p ?o } }", "o").isEmpty())
    assertFalse(alice.ask("ASK { GRAPH <$bobNotes> { ?s ?p ?o } }"))
    assertFalse(alice.ask("ASK { GRAPH <$metadata> { ?s ?p ?o } }"))
    assertEquals(0, alice.construct("CONSTRUCT { ?s ?p ?o } FROM <$bobNotes> WHERE { ?s ?p ?o }"))

    // A scope wins over the query's own dataset.
    assertEquals(
      setOf<Value>(literal("Alice's"), event),
      alice.column("SELECT ?o FROM NAMED <$bobNotes> WHERE { GRAPH ?g { <$shared> ?p ?o } }", "o", GraphScope.Contexts(listOf(aliceNotes))),
    )
  }

  @Test
  fun `a read that reaches no context of the pod answers as an empty store, without asking the store`() {
    val untouched = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(RepositoryConnection::class.java)) { _, method, _ ->
      if (method.name == "close") null else throw AssertionError("the store was asked: ${method.name}")
    } as RepositoryConnection
    val taken = AtomicInteger()
    val carol = object : ConnectionGraphStore(carolPod) {
      override fun <T> withConnection(block: (RepositoryConnection) -> T): T {
        taken.incrementAndGet()
        return untouched.use(block)
      }
      override fun podContexts(conn: RepositoryConnection): Set<IRI> = emptySet()
    }
    fun readsNothing(scope: GraphScope) {
      assertTrue(carol.resource(shared, scope).isEmpty())
      assertFalse(carol.exists(shared, types = null, scope = scope))
      assertEquals(0, carol.count("SELECT (COUNT(*) AS ?n) WHERE { ?s ?p ?o }", scope))
      assertEquals(setOf<Value>(literal("1", XSD.INTEGER)), carol.column("SELECT ?x WHERE { BIND(1 AS ?x) }", "x", scope), "a row that needs no graph")
      assertFalse(carol.ask("ASK { ?s ?p ?o }", scope))
    }

    readsNothing(GraphScope.Contexts(listOf(bobNotes)))
    assertTrue(carol.referencing(shared, bobNotes).isEmpty())
    assertEquals(0, taken.get(), "a scope that names no context of the pod takes no connection")

    readsNothing(all)
    assertTrue(carol.column("SELECT ?o FROM <$bobNotes> WHERE { ?s ?p ?o }", "o").isEmpty())
  }

  @Test
  fun `a subclass names its pod, from Java too`() {
    // `internal` is public in bytecode, so a constructor that took nothing would be the one a Java
    // subclass calling no `super(…)` gets: the whole connection, every pod's graphs included.
    val constructors = ConnectionGraphStore::class.java.declaredConstructors.filterNot { Modifier.isPrivate(it.modifiers) || it.isSynthetic }

    assertEquals(
      setOf(listOf(PodRef::class.java), listOf(ConnectionGraphStore.WholeConnection::class.java)),
      constructors.mapTo(HashSet()) { it.parameterTypes.toList() },
    )
  }

  @Test
  fun `a commit to a context that is not the pod's is refused and changes nothing`() {
    val statement = repository.valueFactory.createStatement(shared, name, literal("Alice's, in Bob's"))

    assertFailsWith<IllegalArgumentException> { alice.applyNext(GraphChange.Delta(bobNotes, added = listOf(statement), removed = emptyList())) }
    assertFailsWith<IllegalArgumentException> { alice.applyNext(GraphChange.DropContext(bobNotes)) }
    assertFailsWith<IllegalArgumentException> { alice.applyNext(GraphChange.DropContext(metadata)) }

    assertEquals(setOf<Value>(literal("Bob's")), bob.resource(shared, all).objects())
    assertTrue(alice.applyNext(GraphChange.DropContext(alicePrivate)).changed)
    assertEquals(setOf<Value>(literal("Bob's")), bob.resource(shared, all).objects())
  }

  @Test
  fun `only a graph under the pod's context namespace, spelled canonically, is a context of the pod`() {
    val beside = iri("${alicePod.uri}/notes")
    val respelled = iri("HTTPS://pods.test/alice/_system/contexts/notes")
    val escaping = iri("${alicePod.uri}/_system/contexts/../../bob/_system/contexts/notes")
    val strays = listOf(beside, respelled, escaping)
    repository.connection.use { conn -> strays.forEach { conn.add(shared, name, literal("in $it"), it) } }

    assertEquals(setOf(aliceNotes, alicePrivate), alice.resource(shared, all).contexts())
    assertTrue(alice.resource(shared, GraphScope.Contexts(strays)).isEmpty())
    assertTrue(alice.column("SELECT ?o FROM <$beside> FROM <$escaping> WHERE { <$shared> ?p ?o }", "o").isEmpty())
    for (graph in strays) {
      assertFailsWith<IllegalArgumentException> { alice.applyNext(GraphChange.DropContext(graph)) }
    }
  }

  @Test
  fun `a listing of contexts that names other graphs is read as the pod's contexts alone`() {
    val listing = object : ConnectionGraphStore(alicePod) {
      override fun <T> withConnection(block: (RepositoryConnection) -> T): T = repository.connection.use(block)
      override fun podContexts(conn: RepositoryConnection): Set<IRI> = setOf(aliceNotes, bobNotes, metadata)
    }

    assertEquals(setOf(aliceNotes), listing.resource(shared, all).contexts())
    assertEquals(setOf<Value>(aliceNotes), listing.column("SELECT DISTINCT ?g WHERE { GRAPH ?g { ?s ?p ?o } }", "g"))
    // A query's own dataset narrows within the listing: the unlisted `alicePrivate` stays out of reach.
    assertTrue(listing.column("SELECT ?o FROM <$alicePrivate> WHERE { <$shared> ?p ?o }", "o").isEmpty())
    assertTrue(listing.column("SELECT ?o FROM NAMED <$alicePrivate> WHERE { GRAPH ?g { <$shared> ?p ?o } }", "o").isEmpty())
    assertEquals(
      setOf<Value>(literal("Alice's")),
      listing.column("SELECT ?o FROM <$aliceNotes> FROM <$alicePrivate> WHERE { <$shared> <$name> ?o }", "o"),
    )
  }

  @Test
  fun `the SPARQL service reads a pod of a shared repository through the store`() {
    val service = SparqlQueryService(stores)

    val quads = service.executeSelectToQuadModel(pod = alicePod, query = "SELECT ?s ?p ?o ?g WHERE { GRAPH ?g { ?s ?p ?o } }", scope = all)
    assertEquals(setOf(aliceNotes, alicePrivate), quads.contexts().toSet())
    assertEquals(4, quads.size)
    assertFalse(service.executeBoolean(pod = bobPod, query = "ASK { <$shared> a <$event> }", scope = all))
  }

  private fun storeOf(pod: PodRef): PodGraphStore = object : ConnectionGraphStore(pod) {
    override fun <T> withConnection(block: (RepositoryConnection) -> T): T = repository.connection.use(block)
  }

  private fun context(pod: PodRef, name: String): IRI = iri("${pod.uri}/_system/contexts/$name")

  private fun read(query: String) = SparqlRead(text = query, timeout = Duration.ofSeconds(10))

  private fun PodGraphStore.column(query: String, variable: String, scope: GraphScope = all): Set<Value> =
    select(read(query), scope) { rows -> rows.mapNotNullTo(mutableSetOf()) { it.getValue(variable) } }

  private fun PodGraphStore.count(query: String, scope: GraphScope = all): Int =
    (column(query, "n", scope).single() as Literal).intValue()

  private fun PodGraphStore.ask(query: String, scope: GraphScope = all): Boolean = ask(read(query), scope)

  private fun PodGraphStore.construct(query: String): Int = construct(read(query), all) { triples -> triples.count() }
}
