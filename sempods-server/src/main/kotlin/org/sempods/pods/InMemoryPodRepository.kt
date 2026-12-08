package org.sempods.pods

import org.sempods.pods.changes.ChangeOperation
import org.sempods.pods.changes.PodChangeDispatcher
import org.sempods.pods.changes.PodChangeSet
import org.sempods.pods.changes.ResourceChange
import org.sempods.pods.store.impls.rdf4j.ConnectionGraphStore
import org.sempods.pods.store.spi.CommitReceipt
import org.sempods.pods.store.spi.GraphChange
import org.eclipse.rdf4j.common.transaction.IsolationLevels
import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Model
import org.eclipse.rdf4j.model.Resource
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
 * A [commit] applies its change to the in-memory RDF store first — the store is the source of truth
 * on write. The receipt's net delta is grouped per affected resource into a [PodChangeSet] and
 * handed to the [PodChangeDispatcher], which fans it out to every registered
 * [org.sempods.pods.changes.PodChangeListener] — among them the backup sink, which mirrors the
 * change into the `resources` collection the store is rebuilt from on restart. Dispatch runs
 * synchronously in the request, after the store commit; a failure of the *critical* listener rolls
 * the store change back and fails the request.
 *
 * Reads come from the **store**, through [ConnectionGraphStore] over a read connection: the store
 * holds this pod alone. Reads take no [writeLock] — the MemoryStore serves concurrent reads while a
 * commit holds the lock (SNAPSHOT isolation), and a read sees a consistent snapshot.
 */
internal class InMemoryPodRepository(
  val podId: PodId,
  private val podName: String,
  private val rdfRepository: Repository,
  private val podChangeDispatcher: PodChangeDispatcher,
) : ConnectionGraphStore() {

  /**
   * Serializes a commit with its dispatch and its compensation. The pod layer's write block already
   * runs one write per pod at a time; this keeps the compensation sound for a commit that reaches
   * the store any other way.
   */
  private val writeLock = ReentrantLock()

  override fun <T> withConnection(block: (RepositoryConnection) -> T): T =
    rdfRepository.connection.use(block)

  /**
   * Applies [change] in a SNAPSHOT transaction and — if anything actually changed — builds a
   * [PodChangeSet] from the receipt in it, commits, and dispatches the change set. Whatever fails
   * before the commit rolls the transaction back. A failure of the critical listener undoes the
   * store change with the receipt as an undo log and fails the commit.
   */
  override fun commit(change: GraphChange): CommitReceipt = writeLock.withLock {
    rdfRepository.connection.use { conn ->
      conn.begin(IsolationLevels.SNAPSHOT)
      val (receipt, changeSet) = try {
        val receipt = apply(conn, change)
        if (!receipt.changed) {
          conn.rollback()
          return@withLock receipt
        }
        receipt to buildChangeSet(conn, receipt.added, receipt.removed)
      } catch (e: Exception) {
        if (conn.isActive) conn.rollback()
        throw e
      }
      conn.commit()

      // Listeners run synchronously post-commit. The compensating rollback below only undoes
      // the store, so it is sound exactly because the dispatcher enforces at most one CRITICAL
      // listener (whose failure propagates here) and swallows BEST_EFFORT failures. A second
      // critical sink would reintroduce a multi-sink saga — see PodChangeDispatcher.
      try {
        podChangeDispatcher.dispatch(changeSet)
      } catch (e: Exception) {
        compensate(conn, receipt.added, receipt.removed)
        throw IllegalStateException(
          "Pod change listener failed for pod '$podName'; store change rolled back", e,
        )
      }
      receipt
    }
  }

  internal fun shutDown() {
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
    val resources = affected.map { resourceIri ->
      val after = readResource(conn, resourceIri)
      val addedR = LinkedHashModel(added.filter { it.subject == resourceIri })
      val removedR = LinkedHashModel(removed.filter { it.subject == resourceIri })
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
   * Compensating rollback via the receipt as an undo log: remove what was [added], re-add what was
   * [removed]. Exact and cheaper than restoring whole-resource snapshots.
   */
  private fun compensate(conn: RepositoryConnection, added: Model, removed: Model) {
    try {
      conn.begin(IsolationLevels.SNAPSHOT)
      conn.remove(added)
      conn.add(removed)
      conn.commit()
    } catch (e: Exception) {
      if (conn.isActive) conn.rollback()
      logger.error(e) { "Failed to roll back store change for pod $podName after listener failure" }
    }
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

  companion object {
    private val logger = KotlinLogging.logger {}
  }
}
