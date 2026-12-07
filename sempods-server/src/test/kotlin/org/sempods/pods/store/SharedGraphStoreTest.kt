package org.sempods.pods.store

import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Literal
import org.eclipse.rdf4j.model.Statement
import org.eclipse.rdf4j.model.Value
import org.eclipse.rdf4j.model.impl.SimpleValueFactory
import org.eclipse.rdf4j.model.util.Values.literal
import org.eclipse.rdf4j.model.vocabulary.RDF
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.sempods.pods.store.spi.GraphScope
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.pods.store.spi.SparqlRead
import org.sempods.query.SparqlQueryService
import org.sempods.spec.PodRef
import java.net.URI
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The read seam over one store holding two pods: every read stays inside its pod, and a query sees
 * context IRIs only, however the store lays its graphs out.
 */
class SharedGraphStoreTest {

  private val store = TwoPodStore(
    alicePod = PodRef(uri = URI("https://pods.test/alice"), name = "alice", owner = "alice"),
    bobPod = PodRef(uri = URI("https://pods.test/bob"), name = "bob", owner = "bob"),
  )
  private val alice: PodGraphStore = checkNotNull(store.stores.forPod(store.alicePod))
  private val bob: PodGraphStore = checkNotNull(store.stores.forPod(store.bobPod))
  private val all = GraphScope.AllContexts

  @AfterEach
  fun close() {
    store.close()
  }

  private fun statement(subject: IRI, predicate: IRI, value: Value, context: IRI): Statement =
    SimpleValueFactory.getInstance().createStatement(subject, predicate, value, context)

  private fun PodGraphStore.column(query: String, variable: String, scope: GraphScope = all): Set<Value> =
    select(SparqlRead(text = query, timeout = Duration.ofSeconds(10)), scope) { rows ->
      rows.mapNotNullTo(mutableSetOf()) { it.getValue(variable) }
    }

  private fun PodGraphStore.ask(query: String, scope: GraphScope = all): Boolean =
    ask(SparqlRead(text = query, timeout = Duration.ofSeconds(10)), scope)

  @Test
  fun `a resource read returns the pod's own statements of a subject both pods hold, in its contexts`() = with(store) {
    assertEquals(
      setOf(
        statement(shared, name, literal("Alice's"), aliceNotes),
        statement(shared, RDF.TYPE, event, aliceNotes),
        statement(shared, name, literal("Alice's, private"), alicePrivate),
      ),
      alice.resource(shared, all).toSet(),
    )
    assertEquals(setOf(statement(shared, name, literal("Bob's"), bobNotes)), bob.resource(shared, all).toSet())
  }

  @Test
  fun `a resource read in a context gathers all of its internal graphs and nothing of another pod's context`() = with(store) {
    assertEquals(
      setOf(statement(shared, name, literal("Alice's"), aliceNotes), statement(shared, RDF.TYPE, event, aliceNotes)),
      alice.resource(shared, GraphScope.Contexts(listOf(aliceNotes))).toSet(),
    )
    assertTrue(alice.resource(shared, GraphScope.Contexts(listOf(bobNotes))).isEmpty())
  }

  @Test
  fun `exists matches a type within the scope and within the pod`() = with(store) {
    assertTrue(alice.exists(shared, types = setOf(event), scope = all))
    assertFalse(alice.exists(shared, types = setOf(event), scope = GraphScope.Contexts(listOf(alicePrivate))))
    assertFalse(alice.exists(shared, types = null, scope = GraphScope.Contexts(listOf(bobNotes))))
    assertTrue(bob.exists(shared, types = null, scope = all))
    assertFalse(bob.exists(shared, types = setOf(event), scope = all))
  }

  @Test
  fun `referencing finds the pod's own referrers in the context`() = with(store) {
    assertEquals(setOf(aliceRef), alice.referencing(shared, aliceNotes))
    assertTrue(alice.referencing(shared, bobNotes).isEmpty())
    assertEquals(setOf(bobRef), bob.referencing(shared, bobNotes))
  }

  @Test
  fun `GRAPH with a variable binds the pod's context IRIs only`() = with(store) {
    assertEquals(setOf<Value>(aliceNotes, alicePrivate), alice.column("SELECT DISTINCT ?g WHERE { GRAPH ?g { ?s ?p ?o } }", "g"))
    assertEquals(setOf<Value>(bobNotes), bob.column("SELECT DISTINCT ?g WHERE { GRAPH ?g { ?s ?p ?o } }", "g"))
  }

  @Test
  fun `GRAPH with a context IRI sees all of the context's internal graphs`() = with(store) {
    assertEquals(
      setOf<Value>(literal("Alice's"), event),
      alice.column("SELECT ?o WHERE { GRAPH <$aliceNotes> { <$shared> ?p ?o } }", "o"),
    )
  }

  @Test
  fun `a query naming another pod's context reads nothing of it`() = with(store) {
    val named = "SELECT ?o FROM NAMED <$bobNotes> WHERE { GRAPH ?g { <$shared> ?p ?o } }"
    assertTrue(alice.column(named, "o").isEmpty())
    assertTrue(alice.column("SELECT ?o FROM <$bobNotes> WHERE { <$shared> ?p ?o }", "o").isEmpty())
    assertFalse(alice.ask("ASK { GRAPH <$bobNotes> { ?s ?p ?o } }"))

    // A scope wins over the query's own dataset.
    assertEquals(setOf<Value>(literal("Alice's"), event), alice.column(named, "o", GraphScope.Contexts(listOf(aliceNotes))))
  }

  @Test
  fun `a triple that two internal graphs of one context hold counts once`() = with(store) {
    val count = alice.column("SELECT (COUNT(*) AS ?n) WHERE { GRAPH <$aliceNotes> { ?s ?p ?o } }", "n").single()

    assertEquals(3, (count as Literal).intValue())
  }

  @Test
  fun `neither the metadata graph nor an internal graph name is in any pod`() = with(store) {
    for (pod in listOf(alice, bob)) {
      assertFalse(pod.ask("ASK { GRAPH <$metadata> { ?s ?p ?o } }"))
      assertFalse(pod.ask("ASK { GRAPH <$aliceNotesFirst> { ?s ?p ?o } }"))
      assertTrue(pod.column("SELECT ?s WHERE { ?s <$owner> ?o }", "s").isEmpty())
      assertTrue(pod.column("SELECT ?s FROM NAMED <$metadata> WHERE { GRAPH ?g { ?s ?p ?o } }", "s").isEmpty())
    }
  }

  @Test
  fun `the SPARQL service reads a pod of a shared store through the seam`() = with(store) {
    val service = SparqlQueryService(stores)

    val quads = service.executeSelectToQuadModel(pod = alicePod, query = "SELECT ?s ?p ?o ?g WHERE { GRAPH ?g { ?s ?p ?o } }", scope = all)
    assertEquals(setOf(aliceNotes, alicePrivate), quads.contexts().toSet())
    assertEquals(4, quads.size)

    val graph = service.executeGraphToModel(pod = bobPod, query = "CONSTRUCT WHERE { <$shared> ?p ?o }", scope = all)
    assertEquals(setOf<Value>(literal("Bob's")), graph.objects().toSet())

    assertFalse(service.executeBoolean(pod = bobPod, query = "ASK { <$shared> a <$event> }", scope = all))
    assertTrue(service.executeBoolean(pod = alicePod, query = "ASK { <$shared> a <$event> }", scope = all))
  }
}
