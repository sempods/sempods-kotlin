package org.sempods.pods

import org.sempods.pods.changes.ChangeOperation
import org.sempods.pods.journal.ChangeRecord
import org.sempods.pods.journal.JournalWriter
import org.sempods.pods.journal.JournaledStore
import org.sempods.pods.journal.RecoveryFinding
import org.sempods.pods.changes.PodChangeDispatcher
import org.sempods.pods.changes.PodChangeSet
import org.sempods.pods.changes.ResourceChange
import org.sempods.pods.store.impls.rdf4j.ConnectionGraphStore
import org.sempods.pods.store.impls.rdf4j.ConnectionGraphStore.WholeConnection
import org.sempods.pods.store.spi.CommitReceipt
import org.sempods.pods.store.spi.GraphChange
import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Model
import org.eclipse.rdf4j.model.Resource
import org.eclipse.rdf4j.model.Statement
import org.eclipse.rdf4j.model.impl.LinkedHashModel
import org.eclipse.rdf4j.repository.Repository
import org.eclipse.rdf4j.repository.RepositoryConnection
import io.github.oshai.kotlinlogging.KotlinLogging
import java.net.URI
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The in-memory backend's store of one pod — the behaviour `write-through.md` (next to this file)
 * describes.
 *
 * The pod's journal decides each [commit] ([JournalWriter]): the record is staged and the head moved
 * before this store applies it, and a reader sees the change only from then on. The store keeps the
 * sequence it applied last ([applied]) and applies record *n* only on top of *n* − 1 (R3). It is
 * volatile: [PodRepositoryCache] loads it from the restart base and replays the journal up to the
 * head.
 *
 * After it applied a record, the store hands the change, grouped per affected resource, to the
 * [PodChangeDispatcher]. A listener's failure is logged; the write is decided and stays.
 *
 * Reads come from the **store**, through [ConnectionGraphStore] over a read connection: the store
 * holds this pod alone. Reads take no [writeLock] — the MemoryStore serves concurrent reads while a
 * commit holds the lock (SNAPSHOT isolation), and a read sees a consistent snapshot.
 */
internal class InMemoryPodRepository(
  override val podId: PodId,
  private val podName: String,
  private val rdfRepository: Repository,
  private val podChangeDispatcher: PodChangeDispatcher,
  private val journalWriter: JournalWriter,
  private val onDiscard: (InMemoryPodRepository) -> Unit,
  /** The store the cache holds for this pod now, where it holds one for the same pod. */
  private val successor: () -> InMemoryPodRepository? = { null },
) : ConnectionGraphStore(WholeConnection), JournaledStore {

  /** One commit, one apply or one replay at a time, whoever calls. */
  private val writeLock = ReentrantLock()

  @Volatile
  override var applied: Long = -1
    private set

  /** Whether the record being applied goes to the listeners; a replay at load does not. */
  private var notify = false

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

  /** Decided in the pod's journal, then applied ([JournalWriter.commit]). */
  override fun commit(change: GraphChange): CommitReceipt {
    replacement()?.let { return it.commit(change) }
    return writeLock.withLock {
      // Closed while this commit waited for the lock: the next store holds the state at the head.
      replacement()?.commit(change) ?: journalWriter.commit(this, change)
    }
  }

  override fun net(change: GraphChange): ChangeRecord.Change? = withConnection { conn ->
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

  override fun apply(record: ChangeRecord) = apply(record, live = true)

  /**
   * Applies [record] as [apply] does. [live] is a commit's own apply: the listeners hear of it, and
   * the store must change exactly as the record says. A replay at load is not live: the rows it
   * started from may already hold part of the record, and the listeners heard of it before.
   */
  internal fun apply(record: ChangeRecord, live: Boolean): Unit = writeLock.withLock {
    if (record.sequence <= applied) return
    check(record.sequence == applied + 1) { "pod $podName applied $applied and cannot apply ${record.sequence}" }
    val change = when (val c = record.change) {
      is ChangeRecord.Change.Data -> GraphChange.Delta(c.context, c.added, c.removed)
      is ChangeRecord.Change.ContextRemoved -> GraphChange.DropContext(c.context)
      is ChangeRecord.Change.Start, is ChangeRecord.Change.Handover -> null
    }
    if (change != null) {
      this.notify = live
      val receipt = try {
        super.commit(change)
      } finally {
        this.notify = false
      }
      // R2: the record is the net change against this store, so the store changes exactly so.
      check(!live || (receipt.added == record.added && receipt.removed == record.removed)) {
        "pod $podName applied record ${record.sequence} as $receipt, not as the record says"
      }
    }
    applied = record.sequence
  }

  /** Marks the state loaded from the restart base as the one at [sequence]. */
  internal fun loadedAt(sequence: Long) = writeLock.withLock { applied = sequence }

  override fun discard() = onDiscard(this)

  /**
   * Builds the [PodChangeSet] from the receipt in the open transaction, and dispatches it once the
   * transaction committed. With no listener registered it builds nothing: the build runs under the
   * write lock, and for a context's removal it reads every resource the context held.
   */
  override fun beforeCommit(conn: RepositoryConnection, receipt: CommitReceipt): () -> Unit {
    if (!notify || !podChangeDispatcher.hasListeners) return {}
    // The write is decided, so a change set that cannot be built costs the listeners, not the write.
    val changeSet = try {
      buildChangeSet(conn, receipt.added, receipt.removed)
    } catch (e: Exception) {
      logger.warn(e) { "Pod $podName: no change set for its listeners; the write stands" }
      return {}
    }
    return { podChangeDispatcher.dispatch(changeSet) }
  }

  override fun statementsOf(resource: IRI, context: IRI): Model = withConnection { conn ->
    LinkedHashModel().also { model -> conn.getStatements(resource, null, null, false, context).use { it.forEach(model::add) } }
  }

  /** Every statement of the pod, as loaded and applied. */
  internal fun statementsNow(): Model = withConnection { conn ->
    LinkedHashModel().also { model -> conn.getStatements(null, null, null, false).use { it.forEach(model::add) } }
  }

  private fun RepositoryConnection.holds(st: Statement): Boolean =
    hasStatement(st.subject, st.predicate, st.`object`, false, st.context)

  internal fun shutDown() {
    closed = true
    try {
      rdfRepository.shutDown()
    } catch (_: Exception) {
    }
  }

  /**
   * Assemble the [PodChangeSet] from the net delta, inside the transaction that applied it.
   * Blank nodes are forbidden, so every statement's subject IS the owning resource IRI — grouping
   * is a direct partition by subject, no anchor climbing. Per resource: the post-image is read in
   * the transaction, the delta is split by subject, and the operation is derived from post-image and
   * delta (pre-image = `after − added + removed`).
   */
  private fun buildChangeSet(conn: RepositoryConnection, added: Model, removed: Model): PodChangeSet {
    val affected = (added.subjects() + removed.subjects()).filterIsInstance<IRI>().toSet()
    // One pass over each side: a context removal carries every quad of the context, and this runs
    // under the pod's write lock.
    val addedBySubject = added.groupBy { it.subject }
    val removedBySubject = removed.groupBy { it.subject }
    val resources = affected.map { resourceIri ->
      val after = readResource(conn, resourceIri)
      val addedR = LinkedHashModel(addedBySubject[resourceIri].orEmpty())
      val removedR = LinkedHashModel(removedBySubject[resourceIri].orEmpty())
      ResourceChange(
        uri = URI(resourceIri.stringValue()),
        operation = classify(after, addedR, removedR),
        // The named graphs actually touched (changed), for context-scoped consumers. A change
        // names its context as an IRI, so this filter just narrows Resource → IRI.
        contexts = (addedR.contexts() + removedR.contexts()).filterIsInstance<IRI>().toSet(),
        after = after,
        added = addedR,
        removed = removedR,
      )
    }
    return PodChangeSet(podId = podId, podName = podName, resources = resources)
  }

  /** Classify a resource change from its post-image and delta (pre-image = `after − added + removed`). */
  private fun classify(after: Model, added: Model, removed: Model): ChangeOperation = when {
    after.isEmpty() -> ChangeOperation.DELETED
    removed.isEmpty() && LinkedHashModel(after).apply { removeAll(added) }.isEmpty() -> ChangeOperation.CREATED
    else -> ChangeOperation.UPDATED
  }

  /**
   * Read a resource's model from the store: all statements with [subject] as subject. No blank-node
   * closure — blank nodes are forbidden, so a resource is exactly its own-subject statements.
   * Statements keep their context.
   */
  private fun readResource(conn: RepositoryConnection, subject: Resource): Model {
    val model = LinkedHashModel()
    conn.getStatements(subject, null, null, false).use { result -> result.forEach(model::add) }
    return model
  }

  private companion object {
    val logger = KotlinLogging.logger {}
  }
}
