package org.sempods.pods.journal

import com.google.inject.Inject
import com.mongodb.WriteConcern
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Sorts
import com.mongodb.client.model.Updates
import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Statement
import org.eclipse.rdf4j.model.impl.LinkedHashModel
import org.eclipse.rdf4j.model.util.Values
import org.eclipse.rdf4j.model.vocabulary.RDF
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.sempods.SempodsCollections
import org.sempods.SempodsFacade
import org.sempods.SempodsIntegrationTest
import org.sempods.pods.InMemoryPodRepository
import org.sempods.pods.PodId
import org.sempods.pods.PodRepositoryCache
import org.sempods.pods.mongo.persist.PodDao
import org.sempods.pods.mongo.persist.PodDbo
import org.sempods.pods.mongo.persist.RdfResourceBackupDao
import org.sempods.pods.mongo.persist.toPodId
import org.sempods.pods.store.spi.GraphChange
import org.sempods.rdf.RdfWriterUtil
import java.net.URI
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

/**
 * The journal under faults: each test makes a commit fail where a crash or a lost answer would, then
 * loads the pod again as a restart does, with a new [PodRepositoryCache]. The counterexamples are
 * the graph store proposal's invariant table and #143's acceptance list.
 */
class PodJournalFaultTest : SempodsIntegrationTest() {

  @Inject
  private lateinit var db: MongoDatabase

  @Inject
  private lateinit var sempodsFacade: SempodsFacade

  @Inject
  private lateinit var rows: RdfResourceBackupDao

  @Inject
  private lateinit var podDao: PodDao

  /** A crash: nothing in the write path catches it. */
  private class Crash : Error("simulated crash")

  private class Faults : JournalFaults {
    var afterStagePart: (ChangeRecord, Int) -> Unit = { _, _ -> }
    var afterStage: (ChangeRecord) -> Unit = {}
    var afterHeadMove: (ChangeRecord) -> Unit = {}
    var beforeApply: (ChangeRecord) -> Unit = {}
    var beforeCheckpoint: (ChangeRecord) -> Unit = {}

    override fun afterStagePart(record: ChangeRecord, part: Int) = afterStagePart.invoke(record, part)
    override fun afterStage(record: ChangeRecord) = afterStage.invoke(record)
    override fun afterHeadMove(record: ChangeRecord) = afterHeadMove.invoke(record)
    override fun beforeApply(record: ChangeRecord) = beforeApply.invoke(record)
    override fun beforeCheckpoint(record: ChangeRecord) = beforeCheckpoint.invoke(record)
  }

  private val faults = Faults()
  private val journal by lazy { PodJournal(db, faults) }
  private val base by lazy { RestartBase(rows, journal, faults) }
  private val writer by lazy { JournalWriter(journal, base, faults) }

  /** A journal whose records split at a few KiB, so a test commit spans several parts (R6). */
  private val splitJournal by lazy {
    PodJournal(
      db, SempodsCollections.JOURNAL, SempodsCollections.JOURNAL_HEADS, SempodsCollections.JOURNAL_CHECKPOINTS,
      faults, maxPartBytes = 2048,
    )
  }
  private val splitBase by lazy { RestartBase(rows, splitJournal, faults) }
  private val splitWriter by lazy { JournalWriter(splitJournal, splitBase, faults) }

  private val name = Values.iri("https://schema.org/name")
  private val event = Values.iri("https://schema.org/Event")

  @AfterEach
  fun noFaults() {
    faults.afterStagePart = { _, _ -> }
    faults.afterStage = {}
    faults.afterHeadMove = {}
    faults.beforeApply = {}
    faults.beforeCheckpoint = {}
  }

  /** What a server start builds: a cache that loads each pod from the restart base and the journal. */
  private fun start() = PodRepositoryCache(sempodsFacade, rows, podDao, journal, writer, base)

  /** The same, over [splitJournal]. */
  private fun startSplit() =
    PodRepositoryCache(sempodsFacade, rows, podDao, splitJournal, splitWriter, splitBase)

  private fun PodRepositoryCache.store(pod: PodDbo) = assertNotNull(get(pod.name)) as InMemoryPodRepository

  private val PodDbo.pid: PodId get() = id!!.toPodId()

  private fun context(pod: PodDbo): IRI = Values.iri("https://pods.test/${pod.name}/contexts/main")

  private fun named(pod: PodDbo, resource: String, value: String): List<Statement> {
    val subject = Values.iri("https://pods.test/${pod.name}/$resource")
    return listOf(
      Values.getValueFactory().createStatement(subject, RDF.TYPE, event, context(pod)),
      Values.getValueFactory().createStatement(subject, name, Values.literal(value), context(pod)),
    )
  }

  private fun add(store: InMemoryPodRepository, statements: List<Statement>) =
    store.write(GraphChange.Delta(statements.first().context as IRI, added = statements, removed = emptyList()))

  private fun recordsOf(pod: PodDbo): List<ChangeRecord> = journal.records(pod.pid, after = 0, upTo = Long.MAX_VALUE).complete

  private fun deleteRecord(pod: PodDbo, sequence: Long) {
    db.getCollection(SempodsCollections.JOURNAL)
      .deleteOne(Filters.and(Filters.eq("podId", pod.id), Filters.eq("sequence", sequence)))
  }

  private fun newPod() = sempodsTestFactory.newPod(createPublicContext = false)

  @Test
  fun `a crash after the head moved and before the apply is applied once by the restart`() {
    val pod = newPod()
    val store = start().store(pod)
    add(store, named(pod, "a", "A"))
    faults.beforeApply = { throw Crash() }

    assertFailsWith<Crash> { add(store, named(pod, "b", "B")) }
    noFaults()

    val restarted = start().store(pod)
    assertEquals(2, restarted.sequence)
    assertTrue(restarted.statementsNow().containsAll(named(pod, "b", "B")), "the decided write is there after the restart")
    assertEquals(2L, journal.head(pod.pid)?.sequence, "one record per write")
    assertEquals(listOf(2L), recordsOf(pod).map { it.sequence }, "record 1 is below the checkpoint and gone")
    assertEquals(emptyList(), restarted.recoveryFindings)
    assertEquals(2L, base.checkpoint(pod.pid), "the load brought the restart base up to the head")
  }

  @Test
  fun `a crash after the record was staged and before the head moved leaves no write, and the next write replaces the record`() {
    val pod = newPod()
    val store = start().store(pod)
    faults.afterStage = { throw Crash() }

    assertFailsWith<Crash> { add(store, named(pod, "b", "B")) }
    noFaults()
    assertEquals(0L, journal.head(pod.pid)?.sequence, "the head did not move")
    assertEquals(listOf(1L), recordsOf(pod).map { it.sequence }, "the record is staged above the head")

    val restarted = start().store(pod)
    assertFalse(restarted.statementsNow().containsAll(named(pod, "b", "B")), "a record above the head is not decided")
    assertEquals(emptyList(), restarted.recoveryFindings)

    add(restarted, named(pod, "c", "C"))
    val records = recordsOf(pod)
    assertEquals(listOf(1L), records.map { it.sequence })
    assertTrue(records.single().added.containsAll(named(pod, "c", "C")), "the staged record gave way to the decided one")
  }

  @Test
  fun `a second apply of a record leaves the store and the restart base as they were`() {
    val pod = newPod()
    val store = start().store(pod)
    add(store, named(pod, "a", "A"))
    val record = recordsOf(pod).last()
    val before = store.statementsNow()
    val rowsBefore = rows.fetchAllByPod(pod.id!!).map { it.nquads }

    store.applyRecord(record, live = true)
    base.apply(record)

    assertEquals(before, store.statementsNow())
    assertEquals(1, store.sequence)
    assertEquals(rowsBefore, rows.fetchAllByPod(pod.id!!).map { it.nquads })
  }

  @Test
  fun `the old writer's first decision after a handover fails and changes nothing`() {
    val pod = newPod()
    val store = start().store(pod)
    add(store, named(pod, "a", "A"))
    val before = store.statementsNow()

    writer.handOver(pod.pid, to = "replica-2")

    assertFailsWith<IllegalStateException> { add(store, named(pod, "b", "B")) }
    assertEquals(before, store.statementsNow())
    assertEquals("replica-2", journal.head(pod.pid)?.writer)
  }

  @Test
  fun `a record staged on the head from before a handover is not decided, and the handover stays`() {
    val pod = newPod()
    start().store(pod)
    val oldHead = assertNotNull(journal.head(pod.pid))
    writer.handOver(pod.pid, to = "replica-2")

    val change = ChangeRecord.Change.Data(context(pod), named(pod, "b", "B").toModel(), LinkedHashModel())
    val late = ChangeRecord(pod.pid, oldHead.sequence + 1, "late", Instant.now(), oldHead.state, change)

    assertTrue(journal.decide(late, oldHead) is PodJournal.Decision.Refused)
    val records = recordsOf(pod)
    assertEquals(listOf(ChangeRecord.Change.Handover("replica-2")), records.map { it.change }, "the handover record is still there")
  }

  @Test
  fun `a lost answer to the head's move is settled at the head, and the write is decided once`() {
    val pod = newPod()
    val store = start().store(pod)
    var lost = true
    faults.afterHeadMove = { if (lost) { lost = false; throw IllegalStateException("the answer is lost") } }

    assertTrue(add(store, named(pod, "b", "B")).changed)
    add(store, named(pod, "c", "C"))

    assertEquals(2L, journal.head(pod.pid)?.sequence, "one record per write")
    assertEquals(recordsOf(pod).single().writeId, journal.head(pod.pid)?.writeId)
    assertTrue(store.statementsNow().containsAll(named(pod, "b", "B") + named(pod, "c", "C")))
  }

  @Test
  fun `a context's removal holds across a restart before its registry step`() {
    val pod = newPod()
    val store = start().store(pod)
    add(store, named(pod, "a", "A"))

    assertTrue(store.write(GraphChange.DropContext(context(pod))).changed)
    // The crash: `ContextRemoval` would delete the registry row next (#541).

    val restarted = start().store(pod)
    assertTrue(restarted.statementsNow().isEmpty())
    assertTrue(recordsOf(pod).last().change is ChangeRecord.Change.ContextRemoved)
    assertEquals(emptyList(), restarted.recoveryFindings)
  }

  @Test
  fun `removing an empty context leaves a record`() {
    val pod = newPod()
    val store = start().store(pod)

    assertFalse(store.write(GraphChange.DropContext(context(pod))).changed)

    val record = recordsOf(pod).single()
    assertTrue(record.change is ChangeRecord.Change.ContextRemoved)
    assertEquals(1L, journal.head(pod.pid)?.sequence)
  }

  @Test
  fun `a deleted record below the head is reported as a gap with pod and sequence`() {
    val pod = newPod()
    val store = start().store(pod)
    add(store, named(pod, "a", "A"))
    faults.beforeCheckpoint = { throw IllegalStateException("the base is down") }
    add(store, named(pod, "b", "B"))
    add(store, named(pod, "c", "C"))
    noFaults()
    deleteRecord(pod, 2)

    val restarted = start().store(pod)

    val finding = restarted.recoveryFindings.single()
    assertEquals(RecoveryFinding.Kind.GAP, finding.kind)
    assertEquals(pod.pid, finding.pod)
    assertEquals(2L, finding.sequence)
    assertFailsWith<PodStoreUnavailableException>("a store below its head takes no write") { add(restarted, named(pod, "d", "D")) }
  }

  @Test
  fun `a lost last record is reported against the head`() {
    val pod = newPod()
    val store = start().store(pod)
    add(store, named(pod, "a", "A"))
    faults.beforeCheckpoint = { throw IllegalStateException("the base is down") }
    add(store, named(pod, "b", "B"))
    add(store, named(pod, "c", "C"))
    noFaults()
    deleteRecord(pod, 3)

    val finding = start().store(pod).recoveryFindings.single()

    assertEquals(RecoveryFinding.Kind.LOST_TAIL, finding.kind)
    assertEquals(3L, finding.sequence)
  }

  @Test
  fun `a crash between the restart base's rows and its checkpoint reaches the head's state`() {
    val pod = newPod()
    val store = start().store(pod)
    add(store, named(pod, "a", "A"))
    faults.beforeCheckpoint = { throw Crash() }

    assertFailsWith<Crash> { add(store, named(pod, "b", "B")) }
    noFaults()
    assertEquals(1L, base.checkpoint(pod.pid), "the rows hold record 2, the checkpoint does not")

    val restarted = start().store(pod)
    assertEquals(emptyList(), restarted.recoveryFindings)
    assertEquals(2, restarted.sequence)
    assertTrue(restarted.statementsNow().containsAll(named(pod, "a", "A") + named(pod, "b", "B")))
  }

  @Test
  fun `a load whose restart base fails a record moves its checkpoint no further`() {
    val pod = newPod()
    val store = start().store(pod)
    add(store, named(pod, "a", "A"))
    faults.beforeCheckpoint = { throw IllegalStateException("the base is down") }
    add(store, named(pod, "b", "B"))
    add(store, named(pod, "c", "C"))
    faults.beforeCheckpoint = { if (it.sequence == 2L) throw IllegalStateException("the base fails record 2") }

    val restarted = start().store(pod)

    assertEquals(3, restarted.sequence, "the store replays every record")
    assertEquals(1L, base.checkpoint(pod.pid), "the checkpoint stays below the record the base missed")
    noFaults()
    add(restarted, named(pod, "d", "D"))
    assertEquals(4L, base.checkpoint(pod.pid), "the next commit catches the base up")
    assertEquals(emptyList(), start().store(pod).recoveryFindings)
  }

  @Test
  fun `a decision that ends without an answer drops the store, and the next request loads it again`() {
    val pod = newPod()
    val cache = start()
    val store = cache.store(pod)
    faults.afterStage = { throw IllegalStateException("the database is unreachable") }

    assertFailsWith<IllegalStateException> { add(store, named(pod, "b", "B")) }
    noFaults()

    val reloaded = cache.store(pod)
    assertNotSame(store, reloaded)
    add(reloaded, named(pod, "c", "C"))
    assertEquals(1L, journal.head(pod.pid)?.sequence)
  }

  @Test
  fun `every write of the journal waits for a majority's on-disk journal, whatever the client asks for`() {
    val loose = PodJournal(db.withWriteConcern(WriteConcern.W1), faults)

    assertEquals(List(3) { WriteConcern.MAJORITY.withJournal(true) }, loose.writeConcerns)
  }

  @Test
  fun `a store dropped after a failure serves a caller that still holds it from the store loaded after it`() {
    val pod = newPod()
    val cache = start()
    val held = cache.store(pod)
    add(held, named(pod, "a", "A"))
    faults.afterStage = { throw IllegalStateException("the database is unreachable") }
    val removeA = GraphChange.Delta(context(pod), added = emptyList(), removed = named(pod, "a", "A"))

    assertFailsWith<IllegalStateException> { held.write(removeA) }
    noFaults()

    assertEquals(2, held.write(removeA).removed.size, "the retry on the held store removes A")
    assertEquals(emptyList(), cache.store(pod).statementsNow().toList())

    faults.beforeApply = { throw IllegalStateException("the apply fails") }
    add(held, named(pod, "b", "B"))
    noFaults()
    assertEquals(named(pod, "b", "B").toModel(), held.statementsNow(), "a read on the held store sees the decided write")
  }

  @Test
  fun `the restart base stops its catch-up before a missing record, and the load reports the gap`() {
    val pod = newPod()
    val store = start().store(pod)
    faults.beforeCheckpoint = { throw IllegalStateException("the checkpoint cannot move") }
    add(store, named(pod, "a", "A"))
    add(store, named(pod, "b", "B"))
    deleteRecord(pod, 2)
    noFaults()

    add(store, named(pod, "c", "C"))

    assertEquals(1L, base.checkpoint(pod.pid), "the checkpoint stays below the missing record")
    val finding = start().store(pod).recoveryFindings.single()
    assertEquals(RecoveryFinding.Kind.GAP, finding.kind)
    assertEquals(2L, finding.sequence)
  }

  @Test
  fun `a missing record at the head is reported when there is nothing to replay`() {
    val pod = newPod()
    add(start().store(pod), named(pod, "a", "A"))
    deleteRecord(pod, 1)

    val reloaded = start().store(pod)

    val finding = reloaded.recoveryFindings.single()
    assertEquals(RecoveryFinding.Kind.LOST_TAIL, finding.kind)
    assertEquals(1L, finding.sequence)
    assertEquals(named(pod, "a", "A").toModel(), reloaded.statementsNow())
  }

  @Test
  fun `a write that would leave a row bigger than one document holds is refused before it is decided`() {
    val pod = newPod()
    val store = start().store(pod)
    val subject = Values.iri("https://pods.test/${pod.name}/big")
    fun slot(predicate: String) = listOf(
      Values.getValueFactory().createStatement(
        subject, Values.iri("https://schema.org/$predicate"), Values.literal("x".repeat(8 * 1024 * 1024)), context(pod),
      ),
    )
    add(store, slot("description"))

    val refused = assertFailsWith<IllegalStateException> { add(store, slot("text")) }

    assertTrue("more than one row holds" in refused.message.orEmpty(), refused.message)
    assertEquals(1L, journal.head(pod.pid)?.sequence, "the refused write took no number")
    assertEquals(1L, base.checkpoint(pod.pid))
    add(store, named(pod, "a", "A"))
    assertEquals(emptyList(), start().store(pod).recoveryFindings)
  }

  @Test
  fun `a row deleted from the restart base is reported against the hash, and the store takes no write`() {
    val pod = newPod()
    val store = start().store(pod)
    add(store, named(pod, "a", "A"))
    add(store, named(pod, "b", "B"))
    rows.delete(pod.id!!, URI("https://pods.test/${pod.name}/a"), URI(context(pod).stringValue()))

    val damaged = start().store(pod)
    val finding = damaged.recoveryFindings.single()

    assertEquals(RecoveryFinding.Kind.STATE_MISMATCH, finding.kind)
    assertEquals(pod.pid, finding.pod)
    assertEquals(2L, finding.sequence)
    assertEquals(named(pod, "b", "B").toModel(), damaged.statementsNow(), "the load took the row that is left")
    // Writing the lost resource again would count its quads into the head's hash a second time.
    assertFailsWith<PodStoreUnavailableException> { add(damaged, named(pod, "a", "A")) }
    assertEquals(2L, journal.head(pod.pid)?.sequence, "the refused write took no number")
    assertEquals(RecoveryFinding.Kind.STATE_MISMATCH, start().store(pod).recoveryFindings.single().kind)
  }

  @Test
  fun `an existing pod with rows missing against its count keeps them in record 0, and every load reports them`() {
    val pod = newPod()
    val statements = named(pod, "a", "A")
    rows.upsert(pod.id!!, URI("https://pods.test/${pod.name}/a"), URI(context(pod).stringValue()), RdfWriterUtil.writeNQuads(statements.toModel()))
    setRowCount(pod, 3)

    val store = start().store(pod)

    val finding = store.recoveryFindings.single()
    assertEquals(RecoveryFinding.Kind.ROWS_MISSING_AGAINST_COUNT, finding.kind)
    assertEquals(0L, finding.sequence)
    assertEquals(StateHash.of(statements), journal.head(pod.pid)?.state, "record 0 carries the hash of what was there")
    assertEquals(ChangeRecord.Change.Start(missingRows = 2), journal.startOf(pod.pid))

    add(store, named(pod, "b", "B"))
    val reloaded = start().store(pod).recoveryFindings
    assertEquals(listOf(RecoveryFinding.Kind.ROWS_MISSING_AGAINST_COUNT), reloaded.map { it.kind }, "a later load reports them again")
    assertEquals(0L, reloaded.single().sequence)
  }

  @Test
  fun `an existing pod loads from its rows as the restart base at sequence 0`() {
    val pod = newPod()
    val statements = named(pod, "a", "A")
    rows.upsert(pod.id!!, URI("https://pods.test/${pod.name}/a"), URI(context(pod).stringValue()), RdfWriterUtil.writeNQuads(statements.toModel()))
    setRowCount(pod, 1)

    val store = start().store(pod)

    assertEquals(emptyList(), store.recoveryFindings)
    assertEquals(statements.toModel(), store.statementsNow())
    assertEquals(ChangeRecord.Change.Start(missingRows = 0), journal.startOf(pod.pid))
    assertEquals(0L, base.checkpoint(pod.pid))

    add(store, named(pod, "b", "B"))
    val restarted = start().store(pod)
    assertEquals(emptyList(), restarted.recoveryFindings)
    assertEquals(store.statementsNow(), restarted.statementsNow())
  }

  @Test
  fun `a missing head with a checkpoint at 2 must not start another chain at 0`() {
    val pod = newPod()
    val store = start().store(pod)
    add(store, named(pod, "a", "A"))
    add(store, named(pod, "b", "B"))
    assertEquals(2L, base.checkpoint(pod.pid))
    db.getCollection(SempodsCollections.JOURNAL_HEADS).deleteOne(Filters.eq("_id", pod.id))

    val loaded = start().store(pod)

    val finding = loaded.recoveryFindings.single()
    assertEquals(RecoveryFinding.Kind.INCONSISTENT_HEAD, finding.kind)
    assertEquals(2L, finding.sequence)
    assertEquals(pod.pid, finding.pod)
    assertTrue(journal.head(pod.pid) == null, "the load must leave the missing head for recovery")
    assertEquals(2L, base.checkpoint(pod.pid))
    assertFailsWith<PodStoreUnavailableException> { add(loaded, named(pod, "c", "C")) }
  }

  @Test
  fun `the next write cannot replace decided records after a restore without head and checkpoints`() {
    val pod = newPod()
    val store = start().store(pod)
    add(store, named(pod, "a", "A"))
    add(store, named(pod, "b", "B"))
    val ids = recordsOf(pod).map { it.writeId }
    assertEquals(1, ids.size, "record 1 is below the checkpoint and gone; record 2 is at it")
    db.getCollection(SempodsCollections.JOURNAL_HEADS).deleteOne(Filters.eq("_id", pod.id))
    db.getCollection(SempodsCollections.JOURNAL_CHECKPOINTS).deleteMany(Filters.eq("podId", pod.id))

    val loaded = start().store(pod)
    assertFailsWith<PodStoreUnavailableException> { add(loaded, named(pod, "c", "C")) }

    assertEquals(ids, recordsOf(pod).map { it.writeId }, "the decided record must survive")
    assertEquals(RecoveryFinding.Kind.INCONSISTENT_HEAD, loaded.recoveryFindings.single().kind)
    assertTrue(journal.head(pod.pid) == null)
    assertTrue(base.checkpoint(pod.pid) == null)
    assertEquals(RecoveryFinding.Kind.INCONSISTENT_HEAD, start().store(pod).recoveryFindings.single().kind)
  }

  @Test
  fun `a restored head older than the checkpoint must be reported`() {
    val pod = newPod()
    val store = start().store(pod)
    val heads = db.getCollection(SempodsCollections.JOURNAL_HEADS)
    val key = Filters.eq("_id", pod.id)
    add(store, named(pod, "a", "A"))
    val old = assertNotNull(heads.find(key).first())
    add(store, named(pod, "b", "B"))
    heads.replaceOne(key, old)

    val loaded = start().store(pod)

    assertEquals(2L, base.checkpoint(pod.pid))
    assertEquals(1L, journal.head(pod.pid)?.sequence)
    assertEquals(RecoveryFinding.Kind.INCONSISTENT_HEAD, loaded.recoveryFindings.single().kind)
    assertFailsWith<PodStoreUnavailableException> { add(loaded, named(pod, "c", "C")) }
  }

  @Test
  fun `a checkpoint at 0 still proves a head existed`() {
    val pod = newPod()
    start().store(pod)
    assertEquals(0L, base.checkpoint(pod.pid))
    db.getCollection(SempodsCollections.JOURNAL_HEADS).deleteOne(Filters.eq("_id", pod.id))

    val loaded = start().store(pod)

    assertEquals(RecoveryFinding.Kind.INCONSISTENT_HEAD, loaded.recoveryFindings.single().kind)
    assertTrue(journal.head(pod.pid) == null)
  }

  @Test
  fun `record 0 alone allows an interrupted first load to finish`() {
    val pod = newPod()
    start().store(pod)
    db.getCollection(SempodsCollections.JOURNAL_HEADS).deleteOne(Filters.eq("_id", pod.id))
    db.getCollection(SempodsCollections.JOURNAL_CHECKPOINTS).deleteMany(Filters.eq("podId", pod.id))

    val loaded = start().store(pod)

    assertTrue(loaded.recoveryFindings.isEmpty())
    assertEquals(0L, journal.head(pod.pid)?.sequence)
    assertEquals(0L, base.checkpoint(pod.pid))
    add(loaded, named(pod, "a", "A"))
    assertEquals(1L, journal.head(pod.pid)?.sequence)
    assertEquals(named(pod, "a", "A").toModel(), start().store(pod).statementsNow())
  }

  @Test
  fun `a held store refuses reads and writes after the load that replaced it lost its tail`() {
    val pod = newPod()
    add(start().store(pod), named(pod, "a", "A"))
    val cache = start()
    val held = cache.store(pod)
    assertTrue(held.recoveryFindings.isEmpty())
    cache.invalidate(pod.name)
    deleteRecord(pod, 1)
    assertEquals(RecoveryFinding.Kind.LOST_TAIL, cache.store(pod).recoveryFindings.single().kind)
    assertFailsWith<PodStoreUnavailableException> { held.statementsNow() }
    assertFailsWith<PodStoreUnavailableException> { add(held, named(pod, "b", "B")) }
    assertEquals(1L, journal.head(pod.pid)?.sequence)
  }

  @Test
  fun `a held store cannot follow a new pod with the same name`() {
    val pod = newPod()
    val cache = start()
    val held = cache.store(pod)
    cache.invalidate(pod.name)
    sempodsFacade.deletePod(pod.name)
    val next = sempodsTestFactory.newPod(name = pod.name, createPublicContext = false)
    assertTrue(pod.id != next.id)
    val current = cache.store(next)
    add(current, named(next, "c", "C"))
    assertFailsWith<IllegalStateException> { held.statementsNow() }
    assertFailsWith<IllegalStateException> { add(held, named(pod, "b", "B")) }
    assertEquals(1L, journal.head(next.pid)?.sequence)
  }

  @Test
  fun `a large context removal is staged in parts, and a restart replays it whole`() {
    val pod = newPod()
    val store = startSplit().store(pod)
    faults.beforeCheckpoint = { throw IllegalStateException("the base is down") }
    add(store, many(pod, 40))
    noFaults()
    val before = store.statementsNow()
    assertTrue(partsOf(pod, 1) > 1, "the data record has several parts")
    assertEquals(before, splitJournal.records(pod.pid, after = 0, upTo = 1).complete.single().added, "the parts make up the record")

    assertTrue(store.write(GraphChange.DropContext(context(pod))).changed)

    assertTrue(partsOf(pod, 2) > 1, "the removal has several parts")
    assertEquals(0L, partsOf(pod, 1), "every part of record 1, below the checkpoint, is gone")
    assertEquals(before, splitJournal.records(pod.pid, after = 1, upTo = 2).complete.single().removed)
    val restarted = startSplit().store(pod)
    assertTrue(restarted.statementsNow().isEmpty())
    assertEquals(emptyList(), restarted.recoveryFindings)
    assertEquals(2L, splitBase.checkpoint(pod.pid))
  }

  @Test
  fun `every part of a split removal names the same count, and the parts read back as the record`() {
    val pod = newPod()
    val store = startSplit().store(pod)
    faults.beforeCheckpoint = { throw IllegalStateException("the base is down") }
    val statements = (1..40).flatMap { named(pod, "m$it", "meeting $it\r\nin 東京 at ${it % 12} pm") }
    add(store, statements)
    val before = store.statementsNow()

    assertTrue(store.write(GraphChange.DropContext(context(pod))).changed)

    val parts = db.getCollection(SempodsCollections.JOURNAL)
      .find(Filters.and(Filters.eq("podId", pod.id), Filters.eq("sequence", 2L)))
      .sort(Sorts.ascending("part")).toList()
    assertTrue(parts.size > 1, "the removal has several parts")
    assertEquals((0 until parts.size).toList(), parts.map { it.getInteger("part") })
    assertEquals(List(parts.size) { parts.size }, parts.map { it.getInteger("parts") }, "each part names how many there are")
    val record = splitJournal.records(pod.pid, after = 1, upTo = 2).complete.single()
    assertEquals(before, record.removed)
    noFaults()
    val restarted = startSplit().store(pod)
    assertEquals(emptyList(), restarted.recoveryFindings, "the replayed removal meets the head's hash")
    assertTrue(restarted.statementsNow().isEmpty())
  }

  @Test
  fun `a record the head has passed whose middle part is missing is not replayed, and the load reports it`() {
    val pod = newPod()
    val store = startSplit().store(pod)
    faults.beforeCheckpoint = { throw IllegalStateException("the base is down") }
    add(store, many(pod, 40))
    noFaults()
    assertTrue(partsOf(pod, 1) > 2)
    db.getCollection(SempodsCollections.JOURNAL).deleteOne(
      Filters.and(Filters.eq("podId", pod.id), Filters.eq("sequence", 1L), Filters.eq("part", 1)),
    )

    val restarted = startSplit().store(pod)

    val finding = restarted.recoveryFindings.single()
    assertEquals(RecoveryFinding.Kind.INCOMPLETE_RECORD, finding.kind)
    assertEquals(1L, finding.sequence)
    assertEquals(0L, restarted.sequence, "the replay does not apply the record")
    assertEquals(0L, splitBase.checkpoint(pod.pid), "the restart base does not pass it either")
    assertFailsWith<PodStoreUnavailableException> { add(restarted, named(pod, "a", "A")) }
  }

  @Test
  fun `a record at the head with a part missing is reported when there is nothing to replay`() {
    val pod = newPod()
    add(startSplit().store(pod), many(pod, 40))
    assertEquals(1L, splitBase.checkpoint(pod.pid))
    db.getCollection(SempodsCollections.JOURNAL).deleteOne(
      Filters.and(Filters.eq("podId", pod.id), Filters.eq("sequence", 1L), Filters.eq("part", 0)),
    )

    val finding = startSplit().store(pod).recoveryFindings.single()

    assertEquals(RecoveryFinding.Kind.INCOMPLETE_RECORD, finding.kind)
    assertEquals(1L, finding.sequence)
  }

  @Test
  fun `a crash between two parts leaves no write, and the next write replaces them`() {
    val pod = newPod()
    val store = startSplit().store(pod)
    faults.afterStagePart = { _, part -> if (part == 1) throw Crash() }

    assertFailsWith<Crash> { add(store, many(pod, 40)) }
    noFaults()
    assertEquals(0L, splitJournal.head(pod.pid)?.sequence, "the head did not move")
    assertEquals(2L, partsOf(pod, 1), "two parts are staged above the head")

    val restarted = startSplit().store(pod)
    assertEquals(emptyList(), restarted.recoveryFindings)
    assertTrue(restarted.statementsNow().isEmpty())
    add(restarted, named(pod, "a", "A"))

    assertEquals(1L, partsOf(pod, 1), "the staged parts gave way to the decided record")
    assertEquals(named(pod, "a", "A").toModel(), startSplit().store(pod).statementsNow())
  }

  @Test
  fun `staged parts without their part 0 above the head give way to the next write`() {
    val pod = newPod()
    val store = startSplit().store(pod)
    faults.afterStagePart = { _, part -> if (part == 1) throw Crash() }
    assertFailsWith<Crash> { add(store, many(pod, 40)) }
    noFaults()
    // A partial restore: the leftover lost its part 0, which an interrupted delete never leaves.
    db.getCollection(SempodsCollections.JOURNAL).deleteOne(
      Filters.and(Filters.eq("podId", pod.id), Filters.eq("sequence", 1L), Filters.eq("part", 0)),
    )

    val restarted = startSplit().store(pod)
    add(restarted, named(pod, "a", "A"))

    assertEquals(1L, partsOf(pod, 1), "the leftover part gave way to the decided record")
    val reloaded = startSplit().store(pod)
    assertEquals(emptyList(), reloaded.recoveryFindings)
    assertEquals(named(pod, "a", "A").toModel(), reloaded.statementsNow())
  }

  @Test
  fun `staged parts of another writer without their part 0 refuse the write and stay`() {
    val pod = newPod()
    startSplit().store(pod)
    val head = assertNotNull(splitJournal.head(pod.pid))
    val leftover = ChangeRecord(
      pod.pid, head.sequence + 1, "other", Instant.now(), head.state,
      ChangeRecord.Change.Data(context(pod), many(pod, 40).toModel(), LinkedHashModel()),
    )
    faults.afterStagePart = { _, part -> if (part == 1) throw Crash() }
    assertFailsWith<Crash> { splitJournal.decide(leftover, head.copy(writer = "replica-2")) }
    noFaults()
    db.getCollection(SempodsCollections.JOURNAL).deleteOne(
      Filters.and(Filters.eq("podId", pod.id), Filters.eq("sequence", 1L), Filters.eq("part", 0)),
    )
    val change = ChangeRecord.Change.Data(context(pod), named(pod, "a", "A").toModel(), LinkedHashModel())
    val mine = ChangeRecord(pod.pid, head.sequence + 1, "mine", Instant.now(), head.state, change)

    assertTrue(splitJournal.decide(mine, head) is PodJournal.Decision.Refused)
    assertEquals(0L, splitJournal.head(pod.pid)?.sequence, "the head did not move")
    assertEquals(1L, partsOf(pod, 1), "the other writer's part is left alone")
  }

  @Test
  fun `a quad whose literal holds a line break and other characters survives a split record`() {
    val pod = newPod()
    val store = startSplit().store(pod)
    val odd = named(pod, "odd", "a line\nand another\r\nand a third, \"quoted\", é and \u00E9")
    faults.beforeCheckpoint = { throw IllegalStateException("the base is down") }
    add(store, many(pod, 40) + odd)
    noFaults()
    assertTrue(partsOf(pod, 1) > 1)

    val restarted = startSplit().store(pod)

    assertEquals(emptyList(), restarted.recoveryFindings)
    assertTrue(restarted.statementsNow().containsAll(odd))
  }

  @Test
  fun `the records the restart base passed are deleted, and record 0 and the one at its checkpoint stay`() {
    val pod = newPod()
    val store = start().store(pod)
    add(store, named(pod, "a", "A"))
    add(store, named(pod, "b", "B"))
    add(store, named(pod, "c", "C"))

    assertEquals(3L, base.checkpoint(pod.pid))
    assertEquals(listOf(0L, 3L), journal.records(pod.pid, after = -1, upTo = Long.MAX_VALUE).complete.map { it.sequence })
    val restarted = start().store(pod)
    assertEquals(emptyList(), restarted.recoveryFindings)
    assertEquals((named(pod, "a", "A") + named(pod, "b", "B") + named(pod, "c", "C")).toModel(), restarted.statementsNow())
  }

  @Test
  fun `a restart base behind its head keeps the records from its checkpoint on until it catches up`() {
    val pod = newPod()
    val store = start().store(pod)
    add(store, named(pod, "a", "A"))
    faults.beforeCheckpoint = { throw IllegalStateException("the checkpoint cannot move") }
    add(store, named(pod, "b", "B"))
    add(store, named(pod, "c", "C"))
    noFaults()

    assertEquals(1L, base.checkpoint(pod.pid))
    assertEquals(listOf(1L, 2L, 3L), recordsOf(pod).map { it.sequence }, "the base still needs them")
    assertEquals(emptyList(), start().store(pod).recoveryFindings)

    assertEquals(3L, base.checkpoint(pod.pid), "the load brought the base up to the head")
    assertEquals(listOf(3L), recordsOf(pod).map { it.sequence })
  }

  @Test
  fun `the next write brings a restart base behind its head up to it`() {
    val pod = newPod()
    val store = start().store(pod)
    add(store, named(pod, "a", "A"))
    faults.beforeCheckpoint = { throw IllegalStateException("the checkpoint cannot move") }
    add(store, named(pod, "b", "B"))
    noFaults()
    assertEquals(1L, base.checkpoint(pod.pid))

    assertTrue(store.write(GraphChange.DropContext(context(pod))).changed)

    assertEquals(3L, base.checkpoint(pod.pid), "the base applied the lagging record and the one the writer holds")
    assertEquals(emptyList(), rows.fetchAllByPod(pod.id!!), "the removal reached the rows")
    assertEquals(listOf(3L), recordsOf(pod).map { it.sequence })
    val restarted = start().store(pod)
    assertEquals(emptyList(), restarted.recoveryFindings)
    assertTrue(restarted.statementsNow().isEmpty())
  }

  @Test
  fun `the restart base applies a context's removal as the writer holds it, without reading its quads back`() {
    val pod = newPod()
    val store = start().store(pod)
    add(store, named(pod, "a", "A"))
    // Once decided, the stored copy of the record names another context. A base that read it back
    // would delete that context's rows and leave these.
    var applied: ChangeRecord? = null
    faults.afterHeadMove = { record ->
      db.getCollection(SempodsCollections.JOURNAL).updateMany(
        Filters.and(Filters.eq("podId", pod.id), Filters.eq("sequence", record.sequence)),
        Updates.set("context", "https://pods.test/elsewhere"),
      )
    }
    faults.beforeCheckpoint = { applied = it }

    assertTrue(store.write(GraphChange.DropContext(context(pod))).changed)

    val record = assertNotNull(applied)
    assertEquals(context(pod), (record.change as ChangeRecord.Change.ContextRemoved).context)
    assertEquals(emptyList(), rows.fetchAllByPod(pod.id!!), "the rows of the removed context are gone")
  }

  @Test
  fun `a load that fails the head's hash keeps the records its restart base has not passed`() {
    val pod = newPod()
    val store = start().store(pod)
    add(store, named(pod, "a", "A"))
    faults.beforeCheckpoint = { throw IllegalStateException("the checkpoint cannot move") }
    add(store, named(pod, "b", "B"))
    noFaults()
    val a = URI("https://pods.test/${pod.name}/a")
    rows.delete(pod.id!!, a, URI(context(pod).stringValue()))

    assertEquals(RecoveryFinding.Kind.STATE_MISMATCH, start().store(pod).recoveryFindings.single().kind)

    assertEquals(1L, base.checkpoint(pod.pid), "the base does not follow a load that failed")
    assertEquals(listOf(1L, 2L), recordsOf(pod).map { it.sequence }, "record 1 is the only copy of A")
    rows.upsert(pod.id!!, a, URI(context(pod).stringValue()), RdfWriterUtil.writeNQuads(named(pod, "a", "A").toModel()))
    val repaired = start().store(pod)
    assertEquals(emptyList(), repaired.recoveryFindings)
    assertEquals((named(pod, "a", "A") + named(pod, "b", "B")).toModel(), repaired.statementsNow())
    assertEquals(listOf(2L), recordsOf(pod).map { it.sequence }, "a load the checks accept lets the base follow")
  }

  @Test
  fun `the old writer's staged record arriving after the records around a handover were deleted is not decided`() {
    val pod = newPod()
    start().store(pod)
    val oldHead = assertNotNull(journal.head(pod.pid))
    writer.handOver(pod.pid, to = "replica-2")
    val handedOver = assertNotNull(journal.head(pod.pid))
    val change = ChangeRecord.Change.Data(context(pod), named(pod, "b", "B").toModel(), LinkedHashModel())
    val next = ChangeRecord(pod.pid, handedOver.sequence + 1, "replica-2-write", Instant.now(), handedOver.state.plus(change.added), change)
    assertTrue(journal.decide(next, handedOver) is PodJournal.Decision.Decided)
    base.catchUp(next)
    assertEquals(listOf(next.sequence), recordsOf(pod).map { it.sequence }, "the handover record is deleted")

    val late = ChangeRecord(
      pod.pid, oldHead.sequence + 1, "late", Instant.now(), oldHead.state,
      ChangeRecord.Change.Data(context(pod), named(pod, "a", "A").toModel(), LinkedHashModel()),
    )

    assertTrue(journal.decide(late, oldHead) is PodJournal.Decision.Refused)
    val head = assertNotNull(journal.head(pod.pid))
    assertEquals(next.sequence, head.sequence)
    assertEquals("replica-2", head.writer)
    assertEquals(0L, partsOf(pod, late.sequence), "the late record is not left behind")
  }

  /** [count] resources of about 100 bytes of N-Quads each. */
  private fun many(pod: PodDbo, count: Int): List<Statement> =
    (1..count).flatMap { named(pod, "r$it", "resource number $it") }

  private fun partsOf(pod: PodDbo, sequence: Long): Long =
    db.getCollection(SempodsCollections.JOURNAL)
      .countDocuments(Filters.and(Filters.eq("podId", pod.id), Filters.eq("sequence", sequence)))

  private fun setRowCount(pod: PodDbo, count: Long) {
    db.getCollection(SempodsCollections.PODS).updateOne(Filters.eq("_id", pod.id), Updates.set("resourceRowCount", count))
  }

  private fun List<Statement>.toModel() = LinkedHashModel(this)
}
