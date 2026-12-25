package org.sempods.pods.journal

import com.google.inject.Inject
import com.mongodb.client.MongoDatabase
import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Resource
import org.eclipse.rdf4j.model.Statement
import org.eclipse.rdf4j.model.util.Values
import org.eclipse.rdf4j.model.vocabulary.RDF
import org.eclipse.rdf4j.model.vocabulary.RDFS
import org.eclipse.rdf4j.repository.Repository
import org.eclipse.rdf4j.repository.sail.SailRepository
import org.eclipse.rdf4j.sail.inferencer.fc.SchemaCachingRDFSInferencer
import org.eclipse.rdf4j.sail.memory.MemoryStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.sempods.SempodsFacade
import org.sempods.SempodsIntegrationTest
import org.sempods.SempodsUriBuilder
import org.sempods.pods.JournaledStores
import org.sempods.pods.PodId
import org.sempods.pods.PodWriteBlocks
import org.sempods.pods.mongo.persist.PodDbo
import org.sempods.pods.mongo.persist.RdfResourceBackupDao
import org.sempods.pods.mongo.persist.toPodId
import org.sempods.pods.store.PodGraphStoresTestImpl
import org.sempods.pods.store.spi.GraphChange
import org.sempods.pods.store.spi.GraphScope
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.pods.store.spi.PodGraphStores
import org.sempods.pods.store.spi.SparqlRead
import org.sempods.spec.PodRef
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The journal over a store that keeps its statements and its sequence ([KeptStore]): each test
 * writes through [JournaledStores], makes a write fail where a crash or a lost answer would, then
 * starts again as a restart does, with a new [JournaledStores] over the same store and journal.
 * The counterexamples are #535's acceptance list.
 */
class KeptStoreJournalTest : SempodsIntegrationTest() {

  @Inject
  private lateinit var db: MongoDatabase

  @Inject
  private lateinit var sempodsFacade: SempodsFacade

  @Inject
  private lateinit var rows: RdfResourceBackupDao

  /** A crash: nothing in the write path catches it. */
  private class Crash : Error("simulated crash")

  private class Faults : JournalFaults {
    var afterStage: (ChangeRecord) -> Unit = {}
    var afterHeadMove: (ChangeRecord) -> Unit = {}
    var beforeApply: (ChangeRecord) -> Unit = {}

    override fun afterStage(record: ChangeRecord) = afterStage.invoke(record)
    override fun afterHeadMove(record: ChangeRecord) = afterHeadMove.invoke(record)
    override fun beforeApply(record: ChangeRecord) = beforeApply.invoke(record)
  }

  private val faults = Faults()
  private val journal by lazy { PodJournal(db, faults) }
  private val writer by lazy { JournalWriter(journal, RestartBase(rows, journal, faults), faults) }

  /** The deployment's store: one repository that keeps every pod, as long as the test runs. */
  private val repository: Repository = SailRepository(MemoryStore()).apply { init() }

  /** A store that infers statements from those written to it. */
  private val inferring: Repository = SailRepository(SchemaCachingRDFSInferencer(MemoryStore())).apply { init() }

  private val backend = backendOver(repository)

  private fun backendOver(repository: Repository) = object : PodGraphStores {
    override fun forPod(pod: PodRef): PodGraphStore = PodGraphStoresTestImpl.storeOver(pod, repository)
    override fun create(pod: PodRef) = Unit
    override fun drop(pod: PodRef) = PodGraphStoresTestImpl.storeOver(pod, repository).clearPod()
  }

  private val name = Values.iri("https://schema.org/name")
  private val event = Values.iri("https://schema.org/Event")

  @AfterEach
  fun close() {
    faults.afterStage = {}
    faults.afterHeadMove = {}
    faults.beforeApply = {}
    repository.shutDown()
    inferring.shutDown()
  }

  /** What a server start builds: the pod layer's stores, which know nothing of any pod yet. */
  private fun start(stores: PodGraphStores = backend) = JournaledStores(stores, sempodsFacade, journal, writer, PodWriteBlocks())

  private fun newPod(): Pair<PodDbo, PodRef> = sempodsTestFactory.newPod(createPublicContext = false).let { it to sempodsTestFactory.ref(it) }

  private val PodDbo.pid: PodId get() = id!!.toPodId()

  private fun context(pod: PodRef): IRI = Values.iri("${pod.uri}/${SempodsUriBuilder.CONTEXT_PATH_PREFIX}main")

  private fun named(pod: PodRef, resource: String, value: String): List<Statement> {
    val subject = Values.iri("${pod.uri}/$resource")
    return listOf(
      Values.getValueFactory().createStatement(subject, RDF.TYPE, event, context(pod)),
      Values.getValueFactory().createStatement(subject, name, Values.literal(value), context(pod)),
    )
  }

  private fun JournaledStores.add(pod: PodRef, statements: List<Statement>) =
    assertNotNull(commit(pod, GraphChange.Delta(context(pod), added = statements, removed = emptyList())))

  /** Every statement of [pod]'s contexts, as a read through [stores] sees it. */
  private fun JournaledStores.held(pod: PodRef): Set<Statement> =
    assertNotNull(forPod(pod)).select(SparqlRead("SELECT * WHERE { GRAPH ?g { ?s ?p ?o } }", Duration.ofSeconds(10)), GraphScope.AllContexts) { rows ->
      rows.mapTo(HashSet()) {
        Values.getValueFactory().createStatement(it.getValue("s") as Resource, it.getValue("p") as IRI, it.getValue("o"), it.getValue("g") as IRI)
      }
    }

  private fun sequences(pod: PodDbo): List<Long> =
    journal.records(pod.pid, after = -1, upTo = Long.MAX_VALUE).complete.map { it.sequence }

  private fun applied(pod: PodRef): Long? = backend.forPod(pod).applied()

  @Test
  fun `the first write starts the chain at the store's state, and the journal keeps the records from the store's on`() {
    val (row, pod) = newPod()
    val stores = start()

    stores.add(pod, named(pod, "a", "A"))
    stores.add(pod, named(pod, "b", "B"))
    stores.add(pod, named(pod, "c", "C"))

    assertEquals(3L, applied(pod))
    assertEquals(3L, journal.head(row.pid)?.sequence)
    assertEquals(listOf(0L, 3L), sequences(row), "record 0 and the one the store applied stay")
    assertTrue(rows.fetchAllByPod(row.id!!).isEmpty(), "no restart base follows a store that keeps its statements")
  }

  @Test
  fun `a context's removal takes a record even where the context holds nothing`() {
    val (row, pod) = newPod()
    val stores = start()
    stores.add(pod, named(pod, "a", "A"))

    val receipt = assertNotNull(stores.commit(pod, GraphChange.DropContext(Values.iri("${pod.uri}/${SempodsUriBuilder.CONTEXT_PATH_PREFIX}empty"))))

    assertFalse(receipt.changed)
    assertEquals(2L, applied(pod))
    assertEquals(2L, journal.head(row.pid)?.sequence)
  }

  @Test
  fun `a store whose statements no journal wrote starts the chain with them, and a restart finds its state`() {
    val (row, pod) = newPod()
    repository.connection.use { conn -> conn.add(named(pod, "before", "Before")) }

    start().add(pod, named(pod, "a", "A"))
    val restarted = start()

    assertEquals(named(pod, "before", "Before").toSet() + named(pod, "a", "A"), restarted.held(pod))
    restarted.add(pod, named(pod, "b", "B"))
    assertEquals(2L, journal.head(row.pid)?.sequence, "the restart found nothing wrong")
  }

  @Test
  fun `a crash after the head moved and before the store applied is applied once by the restart`() {
    val (row, pod) = newPod()
    val stores = start()
    stores.add(pod, named(pod, "a", "A"))
    stores.add(pod, named(pod, "b", "B"))
    faults.afterHeadMove = { throw Crash() }

    assertFailsWith<Crash> { stores.add(pod, named(pod, "c", "C")) }
    faults.afterHeadMove = {}
    assertEquals(2L, applied(pod), "the store stands at 2")
    assertEquals(3L, journal.head(row.pid)?.sequence, "the head at 3")
    assertEquals(listOf(0L, 2L, 3L), sequences(row), "record 3 stays: the store has not applied it")

    val restarted = start()

    assertEquals((named(pod, "a", "A") + named(pod, "b", "B") + named(pod, "c", "C")).toSet(), restarted.held(pod))
    assertEquals(3L, applied(pod))
    assertEquals(listOf(0L, 3L), sequences(row))
    val again = start()
    assertEquals(6, again.held(pod).size, "a second restart applies nothing twice")
    again.add(pod, named(pod, "d", "D"))
    assertEquals(4L, applied(pod))
  }

  @Test
  fun `a store that failed to apply a decided record comes to the head on the pod's next read`() {
    val (_, pod) = newPod()
    val stores = start()
    stores.add(pod, named(pod, "a", "A"))
    faults.beforeApply = { throw IllegalStateException("the store is away") }

    val receipt = stores.add(pod, named(pod, "b", "B"))
    faults.beforeApply = {}

    assertTrue(receipt.changed, "the record is decided, so the write happened")
    assertEquals((named(pod, "a", "A") + named(pod, "b", "B")).toSet(), stores.held(pod), "the read after the write sees it")
    assertEquals(2L, applied(pod))
  }

  @Test
  fun `a store that failed to apply record 0 comes to the head on the pod's next write`() {
    val (row, pod) = newPod()
    val stores = start()
    faults.beforeApply = { if (it.sequence == 0L) throw IllegalStateException("the store is away") }

    val failed = assertFailsWith<PodStoreUnavailableException> { stores.add(pod, named(pod, "a", "A")) }
    faults.beforeApply = {}
    assertEquals("the store of pod ${row.pid} cannot apply record 0: the store is away", failed.message)
    assertEquals(0L, journal.head(row.pid)?.sequence, "the chain started")
    assertEquals(null, applied(pod), "the store applied no record")

    stores.add(pod, named(pod, "a", "A"))

    assertEquals(named(pod, "a", "A").toSet(), stores.held(pod))
    assertEquals(1L, applied(pod))
  }

  @Test
  fun `a store that infers statements meets the head's hash after a restart`() {
    val (row, pod) = newPod()
    val stores = backendOver(inferring)
    val place = Values.iri("https://schema.org/Place")
    val subject = Values.iri("${pod.uri}/venue")
    // The store infers `venue a schema:Thing` beside the two statements written to it.
    start(stores).add(
      pod,
      listOf(
        Values.getValueFactory().createStatement(place, RDFS.SUBCLASSOF, Values.iri("https://schema.org/Thing"), context(pod)),
        Values.getValueFactory().createStatement(subject, RDF.TYPE, place, context(pod)),
      ),
    )

    start(stores).add(pod, named(pod, "b", "B"))

    assertEquals(2L, journal.head(row.pid)?.sequence, "the restart found nothing wrong")
  }

  @Test
  fun `a record staged and never decided is never applied, and the next write takes its place`() {
    val (row, pod) = newPod()
    val stores = start()
    stores.add(pod, named(pod, "a", "A"))
    faults.afterStage = { throw Crash() }

    assertFailsWith<Crash> { stores.add(pod, named(pod, "b", "B")) }
    faults.afterStage = {}
    assertEquals(1L, journal.head(row.pid)?.sequence, "the head did not move")
    assertEquals(listOf(0L, 1L, 2L), sequences(row), "record 2 is staged above the head")

    val restarted = start()
    assertEquals(named(pod, "a", "A").toSet(), restarted.held(pod), "a record above the head is not applied")

    restarted.add(pod, named(pod, "c", "C"))
    assertEquals((named(pod, "a", "A") + named(pod, "c", "C")).toSet(), restarted.held(pod))
    assertEquals(2L, applied(pod))
  }

  @Test
  fun `a store ahead of the head is inconsistent, and refuses reads and writes`() {
    val (_, pod) = newPod()
    val stores = start()
    stores.add(pod, named(pod, "a", "A"))
    stores.forPod(pod)!!.apply(2, null)

    start().assertRefuses(pod, RecoveryFinding.Kind.INCONSISTENT_HEAD)
  }

  @Test
  fun `a store that lost the records it applied finds a gap, and refuses reads and writes`() {
    val (_, pod) = newPod()
    val stores = start()
    stores.add(pod, named(pod, "a", "A"))
    stores.add(pod, named(pod, "b", "B"))
    // A store restored from before the journal deleted record 1, with nothing in it.
    backend.drop(pod)

    start().assertRefuses(pod, RecoveryFinding.Kind.GAP)
  }

  @Test
  fun `a store whose statements changed behind the journal fails the hash, and refuses reads and writes`() {
    val (_, pod) = newPod()
    start().add(pod, named(pod, "a", "A"))
    repository.connection.use { conn -> conn.add(named(pod, "behind", "Behind")) }

    start().assertRefuses(pod, RecoveryFinding.Kind.STATE_MISMATCH)
  }

  @Test
  fun `a replayed removal of statements the store does not hold fails the hash, and is no failed apply`() {
    val (_, pod) = newPod()
    val stores = start()
    stores.add(pod, named(pod, "a", "A"))
    faults.beforeApply = { throw IllegalStateException("the store is away") }
    val removal = GraphChange.Delta(context(pod), added = emptyList(), removed = named(pod, "a", "A"))
    assertTrue(assertNotNull(stores.commit(pod, removal)).changed)
    faults.beforeApply = {}
    // Another pod's statements at the same sequence, as after a name given to another owner.
    repository.connection.use { conn ->
      conn.remove(named(pod, "a", "A"))
      conn.add(named(pod, "other", "Other"))
    }

    start().assertRefuses(pod, RecoveryFinding.Kind.STATE_MISMATCH)
  }

  /** Every read and write of [pod] fails with a finding of [kind], from the first one on. */
  private fun JournaledStores.assertRefuses(pod: PodRef, kind: RecoveryFinding.Kind) {
    repeat(2) {
      val read = assertFailsWith<PodStoreUnavailableException> { held(pod) }
      val write = assertFailsWith<PodStoreUnavailableException> { add(pod, named(pod, "z", "Z")) }
      listOf(read, write).forEach { assertTrue(it.message!!.contains(kind.name), it.message) }
    }
  }

  @Test
  fun `two pods write side by side, each through its own journal`() {
    val pods = (1..2).map { newPod() }
    val stores = start()
    val threads = pods.map { (_, pod) ->
      Thread.ofVirtual().start {
        repeat(WRITES) { stores.add(pod, named(pod, "r$it", "$it")) }
      }
    }
    threads.forEach { it.join() }

    pods.forEach { (row, pod) ->
      assertEquals(WRITES.toLong(), applied(pod), "${pod.name} applied every record of its own")
      assertEquals(WRITES.toLong(), journal.head(row.pid)?.sequence)
      assertEquals(WRITES * 2, stores.held(pod).size)
    }
  }

  private companion object {
    const val WRITES = 20
  }
}
