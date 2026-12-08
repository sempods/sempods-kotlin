package org.sempods.pods.store

import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Model
import org.eclipse.rdf4j.model.Resource
import org.eclipse.rdf4j.model.Statement
import org.eclipse.rdf4j.model.impl.SimpleValueFactory
import org.junit.jupiter.api.Test
import org.sempods.pods.store.spi.GraphChange
import org.sempods.pods.store.spi.GraphScope
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.pods.store.spi.PodGraphStores
import org.sempods.pods.store.spi.SparqlRead
import org.sempods.spec.PodRef
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * **The [PodGraphStores] contract, as assertions** — run by every backend.
 *
 * A subclass names the stores under test and how its deployment registers a pod. Each test sets a
 * pod up the way the pod server does: [PodGraphStores.create], then [registerPod]. Everything here
 * is scoped to pods this instance minted, so the stores may hold other data.
 *
 * The suite checks what a store promises (`write-through.md` §"The write block"):
 *
 * - a commit changes its own context alone and answers with what it changed, net against the store;
 * - a reader sees the state before a commit or after it, never one in between (invariant R4);
 * - one pod's statements are not another's;
 * - [PodGraphStores.drop] leaves nothing of the pod.
 *
 * It does not check the write block: a store sees one commit at a time per pod, and the pod layer
 * is what makes that so.
 */
abstract class PodGraphStoresContractTest {

  /** The stores under test. */
  protected abstract val stores: PodGraphStores

  /** A pod nobody has registered yet, as this deployment would address it. */
  protected abstract fun mintPod(): PodRef

  /** Writes [pod]'s registry row, as a deployment does after [PodGraphStores.create]. */
  protected abstract fun registerPod(pod: PodRef)

  private val values = SimpleValueFactory.getInstance()
  private val run = UUID.randomUUID().toString()

  private val name = values.createIRI("https://schema.org/name")
  private val description = values.createIRI("https://schema.org/description")

  /** A pod set up as the pod server sets one up, and its store. */
  protected fun newPod(): Pair<PodRef, PodGraphStore> {
    val pod = mintPod()
    stores.create(pod)
    registerPod(pod)
    return pod to assertNotNull(stores.forPod(pod), "a created and registered pod has a store")
  }

  @Test
  fun `a delta changes its own context alone, and the receipt says what it changed`() {
    val (_, store) = newPod()
    val subject = iri("event")
    val main = iri("main")
    val other = iri("other")
    val kept = statement(subject, name, "kept")
    val old = statement(subject, description, "old")
    store.commit(GraphChange.Delta(main, added = listOf(kept, old), removed = emptyList()))
    store.commit(GraphChange.Delta(other, added = listOf(kept), removed = emptyList()))

    val new = statement(subject, description, "new")
    val receipt = store.commit(
      GraphChange.Delta(main, added = listOf(kept, new), removed = listOf(old, statement(subject, name, "never held"))),
    )

    assertEquals(setOf(new), receipt.added.plain(), "kept was held already")
    assertEquals(setOf(old), receipt.removed.plain(), "a statement that was not held is not removed")
    assertEquals(setOf(main), (receipt.added.contexts() + receipt.removed.contexts()))
    assertEquals(setOf(kept, new), store.resource(subject, GraphScope.Contexts(listOf(main))).plain())
    assertEquals(setOf(kept), store.resource(subject, GraphScope.Contexts(listOf(other))).plain())
  }

  @Test
  fun `a delta that changes nothing says so`() {
    val (_, store) = newPod()
    val subject = iri("event")
    val main = iri("main")
    val held = statement(subject, name, "held")
    store.commit(GraphChange.Delta(main, added = listOf(held), removed = emptyList()))

    val receipt = store.commit(GraphChange.Delta(main, added = listOf(held), removed = emptyList()))

    assertFalse(receipt.changed)
    assertEquals(setOf(held), store.resource(subject, GraphScope.AllContexts).plain())
  }

  @Test
  fun `dropping a context removes its statements and no others`() {
    val (_, store) = newPod()
    val first = iri("first")
    val second = iri("second")
    val main = iri("main")
    val other = iri("other")
    store.commit(GraphChange.Delta(main, added = listOf(statement(first, name, "1"), statement(second, name, "2")), removed = emptyList()))
    store.commit(GraphChange.Delta(other, added = listOf(statement(first, description, "stays")), removed = emptyList()))

    val receipt = store.commit(GraphChange.DropContext(main))

    assertEquals(setOf(statement(first, name, "1"), statement(second, name, "2")), receipt.removed.plain())
    assertTrue(receipt.added.isEmpty())
    assertTrue(store.resource(second, GraphScope.AllContexts).isEmpty())
    assertEquals(setOf(statement(first, description, "stays")), store.resource(first, GraphScope.AllContexts).plain())
    assertFalse(store.commit(GraphChange.DropContext(main)).changed, "a context that holds nothing changes nothing")
  }

  @Test
  fun `one pod's statements are not another's`() {
    val (_, a) = newPod()
    val (_, b) = newPod()
    val subject = iri("shared-subject")
    val main = iri("main")
    a.commit(GraphChange.Delta(main, added = listOf(statement(subject, name, "in a")), removed = emptyList()))

    assertTrue(b.resource(subject, GraphScope.AllContexts).isEmpty())
    assertEquals(0, countAll(b), "a SPARQL read of the other pod sees none of it")

    b.commit(GraphChange.DropContext(main))

    assertEquals(setOf(statement(subject, name, "in a")), a.resource(subject, GraphScope.AllContexts).plain())
  }

  @Test
  fun `a created store is empty, and creating it again keeps what it holds`() {
    val (pod, store) = newPod()
    assertEquals(0, countAll(store))
    val subject = iri("event")
    store.commit(GraphChange.Delta(iri("main"), added = listOf(statement(subject, name, "held")), removed = emptyList()))

    stores.create(pod)

    assertEquals(1, stores.forPod(pod)!!.resource(subject, GraphScope.AllContexts).size)
  }

  @Test
  fun `a dropped store holds nothing of the pod`() {
    val (pod, store) = newPod()
    val subject = iri("event")
    store.commit(GraphChange.Delta(iri("main"), added = listOf(statement(subject, name, "gone")), removed = emptyList()))

    stores.drop(pod)

    val after = stores.forPod(pod)
    assertTrue(after == null || countAll(after) == 0, "a dropped pod's store is gone or empty")
    stores.drop(pod)
  }

  /**
   * R4: a writer moves one resource between two states of many statements in one context while
   * readers read it, by resource and by SPARQL. Every read sees one whole state.
   */
  @Test
  fun `a reader sees the state before a commit or after it, never one in between`() {
    val (_, store) = newPod()
    val subject = iri("event")
    val main = iri("main")
    val stateA = (1..STATEMENTS).map { statement(subject, values.createIRI("https://schema.org/p$it"), "a$it") }
    val stateB = (1..STATEMENTS).map { statement(subject, values.createIRI("https://schema.org/p$it"), "b$it") }
    val states = setOf(stateA.toSet(), stateB.toSet())
    store.commit(GraphChange.Delta(main, added = stateA, removed = emptyList()))

    val stop = AtomicBoolean(false)
    val reads = AtomicInteger()
    val torn = ConcurrentLinkedQueue<String>()
    val query = SparqlRead(
      text = "SELECT ?p ?o WHERE { GRAPH ?g { ?s ?p ?o } }",
      timeout = Duration.ofSeconds(10),
      bindings = mapOf("s" to subject),
    )
    fun reader(read: () -> Set<Statement>) = thread(name = "r4-reader") {
      try {
        while (!stop.get()) {
          val seen = read()
          if (seen !in states) torn.add("${seen.count { it in stateA }} of A and ${seen.count { it in stateB }} of B")
          reads.incrementAndGet()
        }
      } catch (e: Exception) {
        torn.add("read failed: $e")
      }
    }
    val readers = listOf(
      reader { store.resource(subject, GraphScope.Contexts(listOf(main))).plain() },
      reader { store.resource(subject, GraphScope.AllContexts).plain() },
      reader {
        store.select(query, GraphScope.Contexts(listOf(main))) { rows ->
          rows.mapTo(HashSet()) { values.createStatement(subject, it.getValue("p") as IRI, it.getValue("o")) }
        }
      },
    )

    try {
      repeat(COMMITS) { i ->
        val (from, to) = if (i % 2 == 0) stateA to stateB else stateB to stateA
        assertTrue(store.commit(GraphChange.Delta(main, added = to, removed = from)).changed)
      }
    } finally {
      stop.set(true)
      readers.forEach { it.join() }
    }

    assertTrue(torn.isEmpty(), "reads saw a state in between: ${torn.take(5)}")
    assertTrue(reads.get() > 0, "the readers read")
  }

  private fun iri(local: String): IRI = values.createIRI("https://contract.example/$run/$local")

  private fun statement(subject: Resource, predicate: IRI, literal: String): Statement =
    values.createStatement(subject, predicate, values.createLiteral(literal))

  /** The statements without their context, to compare with the ones a change was built from. */
  private fun Model.plain(): Set<Statement> = mapTo(HashSet()) { values.createStatement(it.subject, it.predicate, it.`object`) }

  private fun countAll(store: PodGraphStore): Int = store.select(
    SparqlRead(text = "SELECT * WHERE { GRAPH ?g { ?s ?p ?o } }", timeout = Duration.ofSeconds(10)),
    GraphScope.AllContexts,
  ) { rows -> rows.count() }

  private companion object {
    const val STATEMENTS = 100
    const val COMMITS = 60
  }
}
