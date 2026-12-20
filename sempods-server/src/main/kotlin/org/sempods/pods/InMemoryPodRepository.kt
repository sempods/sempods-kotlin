package org.sempods.pods

import org.sempods.pods.journal.ChangeRecord
import org.sempods.pods.journal.JournalWriter
import org.sempods.pods.journal.JournaledStore
import org.sempods.pods.journal.RecoveryFinding
import org.sempods.pods.journal.StateHash
import org.sempods.pods.store.impls.rdf4j.ConnectionGraphStore
import org.sempods.pods.store.impls.rdf4j.ConnectionGraphStore.WholeConnection
import org.sempods.pods.store.spi.CommitReceipt
import org.sempods.pods.store.spi.GraphChange
import org.eclipse.rdf4j.common.transaction.IsolationLevels
import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Model
import org.eclipse.rdf4j.model.Statement
import org.eclipse.rdf4j.model.impl.LinkedHashModel
import org.eclipse.rdf4j.repository.Repository
import org.eclipse.rdf4j.repository.RepositoryConnection
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The in-memory backend's store of one pod — the behaviour `write-through.md` (next to this file)
 * describes.
 *
 * The pod's journal decides each [write] ([JournalWriter]): the record is staged and the head moved
 * before this store applies it, and a reader sees the change only from then on. The store keeps the
 * sequence it applied last ([sequence]) and applies record *n* only on top of *n* − 1 (R3). It is
 * volatile: [PodRepositoryCache] loads it from the restart base and replays the journal up to the
 * head. [apply] applies a record the pod layer decided without the restart base, which then does
 * not hold it after a restart.
 *
 * Reads come from the **store**, through [ConnectionGraphStore] over a read connection: the store
 * holds this pod alone. Reads take no [writeLock] — the MemoryStore serves concurrent reads while a
 * commit holds the lock (SNAPSHOT isolation), and a read sees a consistent snapshot.
 */
internal class InMemoryPodRepository(
  override val podId: PodId,
  private val podName: String,
  private val rdfRepository: Repository,
  private val journalWriter: JournalWriter,
  private val onDiscard: (InMemoryPodRepository) -> Unit,
  /** The store the cache holds for this pod now, where it holds one for the same pod. */
  private val successor: () -> InMemoryPodRepository? = { null },
) : ConnectionGraphStore(WholeConnection), JournaledStore {

  /** One commit, one apply or one replay at a time, whoever calls. */
  private val writeLock = ReentrantLock()

  @Volatile
  override var sequence: Long = -1
    private set

  override val volatile: Boolean = true

  /** What the load of this store found wrong; a finding of a kind that refuses writes stops them. */
  @Volatile
  internal var recoveryFindings: List<RecoveryFinding> = emptyList()

  override val writeRefusal: String?
    get() = recoveryFindings.firstOrNull { it.kind.refusesWrites }?.toString()

  /** Set once the cache dropped this store; a caller still holding it goes on in its [successor]. */
  @Volatile
  private var closed = false

  /**
   * The store to serve from instead of this one, once it is closed: the one loaded after it. A
   * closed Sail would open again empty, and answer a read or a commit from no data.
   */
  private fun replacement(): InMemoryPodRepository? {
    if (!closed) return null
    return checkNotNull(successor()) { "the store of pod $podName was closed, and no store of the same pod replaced it" }
  }

  override fun <T> withConnection(block: (RepositoryConnection) -> T): T {
    val next = replacement()
    return if (next != null) next.withConnection(block) else rdfRepository.connection.use(block)
  }

  /** Decided in the pod's journal, then applied, and followed by the restart base ([JournalWriter.commit]). */
  internal fun write(change: GraphChange): CommitReceipt {
    replacement()?.let { return it.write(change) }
    return writeLock.withLock {
      // Closed while this write waited for the lock: the next store holds the state at the head.
      replacement()?.write(change) ?: journalWriter.commit(this, change)
    }
  }

  override fun applied(): Long? = (replacement() ?: this).sequence.takeIf { it >= 0 }

  override fun apply(sequence: Long, change: GraphChange?): CommitReceipt? {
    replacement()?.let { return it.apply(sequence, change) }
    return writeLock.withLock {
      replacement()?.let { return@withLock it.apply(sequence, change) }
      if (sequence <= this.sequence) return@withLock null
      check(sequence == this.sequence + 1) { "pod $podName applied ${this.sequence} and cannot apply $sequence" }
      val receipt = change?.let { applyUnsequenced(it) } ?: CommitReceipt.unchanged()
      this.sequence = sequence
      receipt
    }
  }

  override fun changeOf(change: GraphChange): ChangeRecord.Change? = withConnection { conn ->
    when (change) {
      is GraphChange.Delta -> {
        val added = change.added.filterNotTo(LinkedHashModel()) { conn.holds(it) }
        val removed = change.removed.filterTo(LinkedHashModel()) { conn.holds(it) }
        if (added.isEmpty() && removed.isEmpty()) null else ChangeRecord.Change.Data(change.context, added, removed)
      }
      is GraphChange.DropContext -> {
        val removed = LinkedHashModel()
        conn.getStatements(null, null, null, false, change.context).use { it.forEach(removed::add) }
        ChangeRecord.Change.ContextRemoved(change.context, removed)
      }
    }
  }

  override fun applyRecord(record: ChangeRecord) = applyRecord(record, live = true)

  /**
   * Applies [record] as [applyRecord] does. [live] is a commit's own apply: the store must change
   * exactly as the record says. A replay at load is not live: the rows it started from may already
   * hold part of the record.
   */
  internal fun applyRecord(record: ChangeRecord, live: Boolean): Unit = writeLock.withLock {
    if (record.sequence <= sequence) return
    check(record.sequence == sequence + 1) { "pod $podName applied $sequence and cannot apply ${record.sequence}" }
    when (val c = record.change) {
      is ChangeRecord.Change.Data -> {
        val receipt = applyUnsequenced(GraphChange.Delta(c.context, c.added, c.removed))
        // R2: the record is the net change against this store, so the store changes exactly so.
        check(!live || (receipt.added == record.added && receipt.removed == record.removed)) {
          "pod $podName applied record ${record.sequence} as $receipt, not as the record says"
        }
      }
      is ChangeRecord.Change.ContextRemoved -> drop(record.sequence, c, live)
      is ChangeRecord.Change.Start, is ChangeRecord.Change.Handover -> Unit
    }
    sequence = record.sequence
  }

  /**
   * Removes [change]'s context in one transaction. A [live] apply first checks, statement by
   * statement, that the context holds exactly the quads the record removes (R2), and changes nothing
   * where it does not. It counts what it reads rather than building a receipt: the record already
   * holds every quad of the context, and a second model of them would double the memory a large
   * removal takes.
   */
  private fun drop(sequence: Long, change: ChangeRecord.Change.ContextRemoved, live: Boolean) = withConnection { conn ->
    conn.begin(IsolationLevels.SNAPSHOT)
    try {
      if (live) {
        var held = 0
        conn.getStatements(null, null, null, false, change.context).use { statements ->
          statements.forEach { st ->
            check(st in change.removed) { "pod $podName holds $st, which record $sequence does not remove" }
            held++
          }
        }
        check(held == change.removed.size) {
          "pod $podName holds $held quads in ${change.context}, and record $sequence removes ${change.removed.size}"
        }
      }
      conn.clear(change.context)
      conn.commit()
    } catch (e: Exception) {
      if (conn.isActive) conn.rollback()
      throw e
    }
  }

  /** Marks the state loaded from the restart base as the one at [sequence]. */
  internal fun loadedAt(sequence: Long) = writeLock.withLock { this.sequence = sequence }

  override fun discard() = onDiscard(this)

  override fun statementsOf(resource: IRI, context: IRI): Model = withConnection { conn ->
    LinkedHashModel().also { model -> conn.getStatements(resource, null, null, false, context).use { it.forEach(model::add) } }
  }

  /** Every statement of the pod, as loaded and applied. */
  internal fun statementsNow(): Model = withConnection { conn ->
    LinkedHashModel().also { model -> conn.getStatements(null, null, null, false).use { it.forEach(model::add) } }
  }

  override fun state(): StateHash = StateHash.of(statementsNow())

  private fun RepositoryConnection.holds(st: Statement): Boolean =
    hasStatement(st.subject, st.predicate, st.`object`, false, st.context)

  internal fun shutDown() {
    closed = true
    try {
      rdfRepository.shutDown()
    } catch (_: Exception) {
    }
  }
}
