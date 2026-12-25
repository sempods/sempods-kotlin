package org.sempods.pods.store

import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Literal
import org.eclipse.rdf4j.model.Model
import org.eclipse.rdf4j.model.Resource
import org.eclipse.rdf4j.model.Statement
import org.eclipse.rdf4j.model.impl.SimpleValueFactory
import org.eclipse.rdf4j.model.vocabulary.XSD
import org.eclipse.rdf4j.query.QueryInterruptedException
import org.junit.jupiter.api.Test
import org.sempods.SempodsUriBuilder
import org.sempods.pods.store.spi.CommitReceipt
import org.sempods.pods.store.spi.GraphChange
import org.sempods.pods.store.spi.GraphScope
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.pods.store.spi.PodGraphStores
import org.sempods.pods.store.spi.SparqlRead
import org.sempods.spec.PodRef
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * **The [PodGraphStores] contract, as assertions** — run by every backend.
 *
 * A subclass names the stores under test and how its deployment registers a pod. Each test sets a
 * pod up the way the pod server does: [PodGraphStores.create], then [registerPod]. Everything here
 * is scoped to pods this instance minted, so the stores may hold other data. A context is the pod's
 * own, under `{pod}/_system/contexts/`
 * ([`SPS-CTX-004`](https://github.com/sempods/sempods-spec/blob/main/spec/core/contexts.md#SPS-CTX-004));
 * a subject may be any IRI.
 *
 * The suite checks what a store promises (`write-through.md` §"The commit"):
 *
 * - an apply changes its own context alone and answers with what it changed, net against the store,
 *   as [PodGraphStore.net] says beforehand;
 * - a store applies record *n* only on top of *n* − 1, and keeps the sequence it applied (R3);
 * - a read names each statement's context;
 * - a reader sees the state before an apply or after it, never one in between (invariant R4);
 * - one pod's statements are not another's, and two pods apply side by side;
 * - [PodGraphStores.drop] leaves nothing of the pod, its sequence included.
 *
 * It does not check the write block: a store sees one apply at a time per pod, and the pod layer
 * is what makes that so. Nor does it check what outlives the process ([PodGraphStore.applied]). A
 * backend that keeps its statements checks with its own stop and start that the statements and the
 * sequence are there again, and that an apply which returned survives a crash while another
 * connection reads. `LmdbGraphStoresCrashTest` in `sempods-graph-store-sail-lmdb` is such a check.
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

  /** Applies [change] as the record after the one [this] applied last, and answers what it changed. */
  protected fun PodGraphStore.applyNext(change: GraphChange?): CommitReceipt =
    assertNotNull(apply(next(), change), "a record after the last one applied is applied")

  /** The sequence of the record after the one [this] applied last. */
  protected fun PodGraphStore.next(): Long = (applied() ?: -1) + 1

  /** A pod set up as the pod server sets one up, and its store. */
  protected fun newPod(): Pair<PodRef, PodGraphStore> {
    val pod = mintPod()
    stores.create(pod)
    registerPod(pod)
    return pod to assertNotNull(stores.forPod(pod), "a created and registered pod has a store")
  }

  @Test
  fun `a delta changes its own context alone, and the receipt says what it changed`() {
    val (pod, store) = newPod()
    val subject = iri("event")
    val main = context(pod, "main")
    val other = context(pod, "other")
    val kept = statement(subject, name, "kept")
    val old = statement(subject, description, "old")
    store.applyNext(GraphChange.Delta(main, added = listOf(kept, old), removed = emptyList()))
    store.applyNext(GraphChange.Delta(other, added = listOf(kept), removed = emptyList()))

    val new = statement(subject, description, "new")
    val receipt = store.applyNext(
      GraphChange.Delta(main, added = listOf(kept, new), removed = listOf(old, statement(subject, name, "never held"))),
    )

    assertEquals(setOf(new), receipt.added.plain(), "kept was held already")
    assertEquals(setOf(old), receipt.removed.plain(), "a statement that was not held is not removed")
    assertEquals(setOf(main), (receipt.added.contexts() + receipt.removed.contexts()))
    assertEquals(setOf(kept, new), store.resource(subject, GraphScope.Contexts(listOf(main))).plain())
    assertEquals(setOf(kept), store.resource(subject, GraphScope.Contexts(listOf(other))).plain())
  }

  @Test
  fun `a read names each statement's context, and reads a statement held in two contexts twice`() {
    val (pod, store) = newPod()
    val subject = iri("event")
    val main = context(pod, "main")
    val other = context(pod, "other")
    val both = statement(subject, name, "in both")
    val otherOnly = statement(subject, description, "in other only")
    store.applyNext(GraphChange.Delta(main, added = listOf(both), removed = emptyList()))
    store.applyNext(GraphChange.Delta(other, added = listOf(both, otherOnly), removed = emptyList()))

    val held = setOf(both.inContext(main), both.inContext(other), otherOnly.inContext(other))
    assertEquals(held, store.resource(subject, GraphScope.Contexts(listOf(main, other))).toSet())
    assertEquals(held, store.resource(subject, GraphScope.AllContexts).toSet())
    assertEquals(setOf(both.inContext(main)), store.resource(subject, GraphScope.Contexts(listOf(main))).toSet())
  }

  @Test
  fun `a delta that changes nothing says so`() {
    val (pod, store) = newPod()
    val subject = iri("event")
    val main = context(pod, "main")
    val held = statement(subject, name, "held")
    store.applyNext(GraphChange.Delta(main, added = listOf(held), removed = emptyList()))

    val receipt = store.applyNext(GraphChange.Delta(main, added = listOf(held), removed = emptyList()))

    assertFalse(receipt.changed)
    assertEquals(setOf(held), store.resource(subject, GraphScope.AllContexts).plain())
  }

  @Test
  fun `dropping a context removes its statements and no others`() {
    val (pod, store) = newPod()
    val first = iri("first")
    val second = iri("second")
    val main = context(pod, "main")
    val other = context(pod, "other")
    store.applyNext(GraphChange.Delta(main, added = listOf(statement(first, name, "1"), statement(second, name, "2")), removed = emptyList()))
    store.applyNext(GraphChange.Delta(other, added = listOf(statement(first, description, "stays")), removed = emptyList()))

    val receipt = store.applyNext(GraphChange.DropContext(main))

    assertEquals(setOf(statement(first, name, "1"), statement(second, name, "2")), receipt.removed.plain())
    assertEquals(setOf(main), receipt.removed.contexts())
    assertTrue(receipt.added.isEmpty())
    assertTrue(store.resource(second, GraphScope.AllContexts).isEmpty())
    assertEquals(setOf(statement(first, description, "stays")), store.resource(first, GraphScope.AllContexts).plain())
    assertFalse(store.applyNext(GraphChange.DropContext(main)).changed, "a context that holds nothing changes nothing")
  }

  @Test
  fun `one pod's statements are not another's`() {
    val (podA, a) = newPod()
    val (podB, b) = newPod()
    val subject = iri("shared-subject")
    a.applyNext(GraphChange.Delta(context(podA, "main"), added = listOf(statement(subject, name, "in a")), removed = emptyList()))

    assertTrue(b.resource(subject, GraphScope.AllContexts).isEmpty())
    assertEquals(0, countAll(b), "a SPARQL read of the other pod sees none of it")

    b.applyNext(GraphChange.DropContext(context(podB, "main")))

    assertEquals(setOf(statement(subject, name, "in a")), a.resource(subject, GraphScope.AllContexts).plain())
  }

  @Test
  fun `a created store is empty, and creating it again keeps what it holds`() {
    val (pod, store) = newPod()
    assertEquals(0, countAll(store))
    val subject = iri("event")
    store.applyNext(GraphChange.Delta(context(pod, "main"), added = listOf(statement(subject, name, "held")), removed = emptyList()))

    stores.create(pod)

    assertEquals(1, stores.forPod(pod)!!.resource(subject, GraphScope.AllContexts).size)
  }

  @Test
  fun `a dropped store holds nothing of the pod`() {
    val (pod, store) = newPod()
    val subject = iri("event")
    store.applyNext(GraphChange.Delta(context(pod, "main"), added = listOf(statement(subject, name, "gone")), removed = emptyList()))
    store.applyNext(null)

    stores.drop(pod)

    val after = stores.forPod(pod)
    assertTrue(after == null || countAll(after) == 0, "a dropped pod's store is gone or empty")
    stores.create(pod)
    // The in-memory store starts its pod's chain at record 0 as it loads.
    assertEquals(0L, stores.forPod(pod)?.applied() ?: 0L, "a store created again applied no record of the dropped one")
    stores.drop(pod)
  }

  @Test
  fun `a record applies only on top of the one before it, and the store keeps its sequence`() {
    val (pod, store) = newPod()
    val subject = iri("event")
    val main = context(pod, "main")
    val first = statement(subject, name, "first")
    val next = store.next()

    assertFails("record ${next + 1} cannot follow ${next - 1}") {
      store.apply(next + 1, GraphChange.Delta(main, added = listOf(statement(subject, name, "skipped")), removed = emptyList()))
    }
    assertEquals(next - 1, store.applied() ?: -1, "a refused apply moves no sequence")
    assertTrue(store.resource(subject, GraphScope.AllContexts).isEmpty(), "a refused apply changes nothing")

    assertTrue(assertNotNull(store.apply(next, GraphChange.Delta(main, added = listOf(first), removed = emptyList()))).changed)
    assertEquals(next, store.applied())
    assertEquals(next, stores.forPod(pod)?.applied(), "the pod's store keeps the sequence")

    val late = store.apply(next, GraphChange.Delta(main, added = listOf(statement(subject, name, "late")), removed = emptyList()))

    assertEquals(null, late, "a record at the sequence applied is a late apply")
    assertEquals(setOf(first), store.resource(subject, GraphScope.AllContexts).plain(), "a late apply changes nothing")
    assertEquals(next, store.applied())
  }

  @Test
  fun `a record that changes no statement moves the sequence alone`() {
    val (pod, store) = newPod()
    val subject = iri("event")
    store.applyNext(GraphChange.Delta(context(pod, "main"), added = listOf(statement(subject, name, "held")), removed = emptyList()))
    val next = store.next()

    assertFalse(assertNotNull(store.apply(next, null)).changed)

    assertEquals(next, store.applied())
    assertEquals(1, countAll(store), "the sequence is no statement of the pod")
  }

  @Test
  fun `net says what an apply changes, and changes nothing itself`() {
    val (pod, store) = newPod()
    val subject = iri("event")
    val main = context(pod, "main")
    val held = statement(subject, name, "held")
    store.applyNext(GraphChange.Delta(main, added = listOf(held), removed = emptyList()))
    val before = store.applied()
    val new = statement(subject, description, "new")
    val delta = GraphChange.Delta(main, added = listOf(held, new), removed = listOf(statement(subject, name, "never held")))

    val net = store.net(delta)

    assertEquals(setOf(new), net.added.plain())
    assertTrue(net.removed.isEmpty())
    assertEquals(before, store.applied(), "net moves no sequence")
    assertEquals(setOf(held), store.resource(subject, GraphScope.AllContexts).plain(), "net changes nothing")
    assertEquals(net.added.plain(), store.applyNext(delta).added.plain(), "the apply changes what net said")
    assertEquals(setOf(held, new), store.net(GraphChange.DropContext(main)).removed.plain(), "a removal's net is every statement of the context")
  }

  @Test
  fun `a receipt names each statement as a read returns it, and a read changes by the receipt alone`() {
    val (pod, store) = newPod()
    val subject = iri("event")
    val main = context(pod, "main")
    val scope = GraphScope.Contexts(listOf(main))
    fun count(lexical: String) = values.createStatement(subject, name, values.createLiteral(lexical, XSD.INTEGER))
    // A store that holds a number by its value holds `"01"` as `"1"`, and there a change that only
    // spells a held value another way changes nothing.
    val changes = listOf(
      GraphChange.Delta(main, added = listOf(count("01"), count("2")), removed = emptyList()),
      GraphChange.Delta(main, added = listOf(count("1")), removed = listOf(count("01"))),
      GraphChange.Delta(main, added = listOf(count("3"), count("03")), removed = listOf(count("002"))),
    )

    for (change in changes) {
      val before = store.resource(subject, scope).plain()
      val net = store.net(change)
      val receipt = store.applyNext(change)
      val after = store.resource(subject, scope).plain()

      assertEquals(net.added.plain() to net.removed.plain(), receipt.added.plain() to receipt.removed.plain(), "$change")
      assertTrue(receipt.added.plain().none { it in before }, "$change added nothing the store held")
      assertTrue(before.containsAll(receipt.removed.plain()), "$change removed only what the store held")
      assertEquals(before - receipt.removed.plain() + receipt.added.plain(), after, "$change")
    }
  }

  @Test
  fun `net and the receipt name a language tag as a read returns it`() {
    val (pod, store) = newPod()
    val subject = iri("event")
    val main = context(pod, "main")
    val delta = GraphChange.Delta(main, added = listOf(values.createStatement(subject, name, values.createLiteral("Colour", "en-GB"))), removed = emptyList())

    // As text: two literals that differ in the case of their tag are equal.
    fun Model.tags() = map { (it.`object` as Literal).language.get() }
    val net = store.net(delta).added.tags()
    val receipt = store.applyNext(delta).added.tags()

    val read = store.resource(subject, GraphScope.AllContexts).tags()
    assertEquals(listOf("en-gb"), read.map(String::lowercase))
    assertEquals(read, net)
    assertEquals(read, receipt)
  }

  @Test
  fun `two pods apply side by side, each on its own sequence`() {
    val pods = (1..2).map { newPod() }
    val failures = ConcurrentLinkedQueue<Throwable>()
    val start = CountDownLatch(1)
    val threads = pods.map { (pod, store) ->
      thread(name = "kit-parallel-${pod.name}") {
        try {
          start.await()
          repeat(PARALLEL_RECORDS) {
            store.applyNext(GraphChange.Delta(context(pod, "main"), added = listOf(statement(iri("${pod.name}-$it"), name, "$it")), removed = emptyList()))
          }
        } catch (e: Throwable) {
          failures.add(e)
        }
      }
    }
    val before = pods.map { (_, store) -> store.next() }

    start.countDown()
    threads.forEach { it.join(TimeUnit.SECONDS.toMillis(READERS_WAIT_SECONDS)) }

    failures.firstOrNull()?.let { throw it }
    pods.forEachIndexed { i, (pod, store) ->
      assertEquals(before[i] + PARALLEL_RECORDS - 1, store.applied(), "${pod.name} applied every record of its own")
      assertEquals(PARALLEL_RECORDS, countAll(store), "${pod.name} holds its own statements alone")
    }
  }

  @Test
  fun `a SPARQL read that runs past its timeout fails as interrupted`() {
    val (pod, store) = newPod()
    val main = context(pod, "main")
    store.applyNext(GraphChange.Delta(main, added = (1..200).map { statement(iri("r$it"), name, "n$it") }, removed = emptyList()))
    // 200⁴ rows to count: no store gets through them within the second it has.
    val slow = SparqlRead(
      text = "SELECT (COUNT(*) AS ?n) WHERE { GRAPH ?g { ?a ?p ?b . ?c ?q ?d . ?e ?r ?f . ?h ?s ?i } }",
      timeout = Duration.ofSeconds(1),
    )

    val started = System.nanoTime()
    assertFailsWith<QueryInterruptedException> { store.select(slow, GraphScope.AllContexts) { it.toList() } }
    val took = Duration.ofNanos(System.nanoTime() - started)
    assertTrue(took < Duration.ofSeconds(10), "the read stopped only after $took")
  }

  /**
   * R4: a writer moves one resource between two states of many statements in one context while
   * readers read it, by resource and by SPARQL. Every read sees one whole state, and each way of
   * reading reads while the writer applies.
   */
  @Test
  fun `a reader sees the state before an apply or after it, never one in between`() {
    val (pod, store) = newPod()
    val subject = iri("event")
    val main = context(pod, "main")
    val stateA = (1..STATEMENTS).map { statement(subject, values.createIRI("https://schema.org/p$it"), "a$it") }
    val stateB = (1..STATEMENTS).map { statement(subject, values.createIRI("https://schema.org/p$it"), "b$it") }
    val states = setOf(stateA.toSet(), stateB.toSet())
    store.applyNext(GraphChange.Delta(main, added = stateA, removed = emptyList()))

    val query = SparqlRead(
      text = "SELECT ?p ?o WHERE { GRAPH ?g { ?s ?p ?o } }",
      timeout = Duration.ofSeconds(10),
      bindings = mapOf("s" to subject),
    )
    val readers = listOf(
      Reader("a resource read of its context") { store.resource(subject, GraphScope.Contexts(listOf(main))).plain() },
      Reader("a resource read of every context") { store.resource(subject, GraphScope.AllContexts).plain() },
      Reader("a SPARQL read of its context") {
        store.select(query, GraphScope.Contexts(listOf(main))) { rows ->
          rows.mapTo(HashSet()) { values.createStatement(subject, it.getValue("p") as IRI, it.getValue("o")) }
        }
      },
    )
    val stop = AtomicBoolean(false)
    val reading = CountDownLatch(readers.size)
    val torn = ConcurrentLinkedQueue<String>()
    val failures = ConcurrentLinkedQueue<Throwable>()
    val threads = readers.map { reader ->
      thread(name = "r4-reader") {
        try {
          while (!stop.get()) {
            val seen = reader.read()
            if (seen !in states) torn.add("${reader.path}: ${seen.count { it in stateA }} of A and ${seen.count { it in stateB }} of B")
            if (reader.reads.incrementAndGet() == 1) reading.countDown()
          }
        } catch (e: Throwable) {
          failures.add(AssertionError("${reader.path} failed", e))
          reading.countDown()
        }
      }
    }

    try {
      assertTrue(reading.await(READERS_START_SECONDS, TimeUnit.SECONDS), "every reader read once")
      val before = readers.map { it.reads.get() }
      var commits = 0
      var deadline: Long? = null
      // At least COMMITS, however long the backend takes for them: the test is about what a reader
      // sees, not about throughput. Then on until each way of reading has read while the writer
      // commits, and only that wait has a time limit.
      while (failures.isEmpty() && (commits < COMMITS || readers.indices.any { readers[it].reads.get() == before[it] })) {
        if (commits >= COMMITS) {
          val until = deadline ?: (System.nanoTime() + TimeUnit.SECONDS.toNanos(READERS_WAIT_SECONDS)).also { deadline = it }
          assertTrue(System.nanoTime() < until, "not every reader read while the writer committed")
        }
        val (from, to) = if (commits % 2 == 0) stateA to stateB else stateB to stateA
        assertTrue(store.applyNext(GraphChange.Delta(main, added = to, removed = from)).changed)
        commits++
      }
    } finally {
      stop.set(true)
      threads.forEach { it.join(TimeUnit.SECONDS.toMillis(READERS_WAIT_SECONDS)) }
    }

    failures.firstOrNull()?.let { throw it }
    assertTrue(threads.none(Thread::isAlive), "a reader did not finish its last read")
    assertTrue(torn.isEmpty(), "reads saw a state in between: ${torn.take(5)}")
  }

  /** One way of reading a resource, and how often it read. */
  private class Reader(val path: String, val read: () -> Set<Statement>) {
    val reads = AtomicInteger()
  }

  private fun iri(local: String): IRI = values.createIRI("https://contract.example/$run/$local")

  /** [pod]'s context [local], where the pod server puts it. */
  private fun context(pod: PodRef, local: String): IRI =
    values.createIRI("${pod.uri}/${SempodsUriBuilder.CONTEXT_PATH_PREFIX}$local")

  private fun statement(subject: Resource, predicate: IRI, literal: String): Statement =
    values.createStatement(subject, predicate, values.createLiteral(literal))

  private fun Statement.inContext(context: IRI): Statement = values.createStatement(subject, predicate, `object`, context)

  /** The statements without their context, to compare with the ones a change was built from. */
  private fun Model.plain(): Set<Statement> = mapTo(HashSet()) { values.createStatement(it.subject, it.predicate, it.`object`) }

  private fun countAll(store: PodGraphStore): Int = store.select(
    SparqlRead(text = "SELECT * WHERE { GRAPH ?g { ?s ?p ?o } }", timeout = Duration.ofSeconds(10)),
    GraphScope.AllContexts,
  ) { rows -> rows.count() }

  private companion object {
    const val STATEMENTS = 100
    const val PARALLEL_RECORDS = 50
    const val COMMITS = 60
    const val READERS_START_SECONDS = 30L
    const val READERS_WAIT_SECONDS = 30L
  }
}
