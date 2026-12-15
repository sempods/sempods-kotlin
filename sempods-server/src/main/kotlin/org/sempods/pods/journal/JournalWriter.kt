package org.sempods.pods.journal

import com.google.inject.Inject
import io.github.oshai.kotlinlogging.KotlinLogging
import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Model
import org.eclipse.rdf4j.model.impl.LinkedHashModel
import org.sempods.pods.PodId
import org.sempods.pods.store.spi.CommitReceipt
import org.sempods.pods.store.spi.GraphChange
import java.time.Instant
import java.util.UUID

/**
 * A store whose commits the journal decides ([JournalWriter]). The in-memory store is one: it loses
 * its data on restart and comes back from the restart base and the journal.
 */
internal interface JournaledStore {

  val podId: PodId

  /** The sequence of the last record this store applied (R3). */
  val applied: Long

  /** Why this store refuses writes although it stands at the head, or `null` where it takes them. */
  val writeRefusal: String? get() = null

  /**
   * What [change] changes in this store now, as a record would carry it: the net data change, or a
   * context's removal with the quads it holds. `null` for a data change that changes nothing.
   */
  fun net(change: GraphChange): ChangeRecord.Change?

  /** [resource]'s statements in [context], as this store holds them now. */
  fun statementsOf(resource: IRI, context: IRI): Model

  /** Applies [record] on top of [applied]; a record at or below it changes nothing (R3). */
  fun apply(record: ChangeRecord)

  /** Drops this store, so the pod's next request loads it again from the restart base and the journal. */
  fun discard()
}

/**
 * The pod's writer: it decides each commit of a [JournaledStore] in the pod's journal, then has the
 * store apply it and the restart base follow (`write-through.md` §"The commit").
 *
 * 1. The net change against the store, which holds the state at the head. A change that would
 *    leave a restart base row bigger than one document holds fails here. A context's drop whose
 *    removal the journal already decided changes nothing ([GraphChange.DropContext.removal]).
 * 2. Stage the record under `head + 1`, and move the head to it ([PodJournal.decide]). Once the head
 *    moved, the write happened.
 *    Where the decision ends without an answer, the store is dropped and loads again.
 * 3. The store applies the record. Where that fails, the store is dropped and the pod's next request
 *    loads it with the record.
 * 4. The restart base applies the records up to it. Where that fails, the base catches up with the
 *    next commit or the next load.
 *
 * It runs in the pod's write block and under the store's own commit lock.
 */
internal class JournalWriter @Inject constructor(
  private val journal: PodJournal,
  private val restartBase: RestartBase,
  private val faults: JournalFaults,
) {

  /** This server's name as a pod's writer. With several replicas the role is #534's. */
  val writer: String = SERVER

  /** Decides [change] in [store]'s journal and applies it, and answers what it changed. */
  fun commit(store: JournaledStore, change: GraphChange): CommitReceipt {
    val pod = store.podId
    val head = checkNotNull(journal.head(pod)) { "the journal of $pod has not started; its store was loaded without it" }
    check(head.writer == writer) { "$writer no longer writes $pod: the head names ${head.writer} (R1)" }
    store.writeRefusal?.let { error("the store of $pod refuses writes until its finding is resolved: $it") }
    check(store.applied == head.sequence) {
      "the store of $pod is at ${store.applied} while its head is at ${head.sequence}; it refuses writes until it is loaded again"
    }
    // A removal that resumes commits its drop again; the journal decided it once (R7).
    val removal = (change as? GraphChange.DropContext)?.removal?.let(::removalWriteId)
    if (removal != null && journal.decidedRemoval(pod, removal, head)) return CommitReceipt.unchanged()
    val net = store.net(change) ?: return CommitReceipt.unchanged()
    restartBase.requireRowsFit(pod, net, store::statementsOf)
    val added = (net as? ChangeRecord.Change.Data)?.added ?: EMPTY
    val removed = when (net) {
      is ChangeRecord.Change.Data -> net.removed
      is ChangeRecord.Change.ContextRemoved -> net.removed
      else -> EMPTY
    }
    val record = ChangeRecord(
      pod = pod,
      sequence = head.sequence + 1,
      writeId = removal ?: newWriteId(),
      time = Instant.now(),
      state = head.state.plus(added).minus(removed),
      change = net,
    )
    val decision = try {
      journal.decide(record, head)
    } catch (e: Exception) {
      // Whether the head moved is unknown, so this store may stand below it. The next request
      // loads the store again, with the record if it was decided.
      store.discard()
      throw e
    }
    if (decision is PodJournal.Decision.Refused) {
      throw IllegalStateException("the write to $pod was not decided: ${decision.reason}")
    }
    try {
      faults.beforeApply(record)
      store.apply(record)
    } catch (e: Exception) {
      logger.error(e) { "Record ${record.sequence} of $pod is decided but its store did not apply it; the store loads again" }
      store.discard()
    }
    try {
      restartBase.catchUp(pod, record.sequence)
    } catch (e: Exception) {
      logger.warn(e) { "The restart base of $pod is behind record ${record.sequence}; it catches up later" }
    }
    return CommitReceipt(added = added, removed = removed)
  }

  /**
   * Hands [pod]'s writer role to [to]: the head moves to a record naming it, and this writer's next
   * decision fails (R1). The controlled handover across replicas is #534's.
   */
  internal fun handOver(pod: PodId, to: String) {
    val head = checkNotNull(journal.head(pod)) { "the journal of $pod has not started" }
    val record = ChangeRecord(pod, head.sequence + 1, newWriteId(), Instant.now(), head.state, ChangeRecord.Change.Handover(to))
    val decision = journal.decide(record, head)
    check(decision is PodJournal.Decision.Decided) { "the handover of $pod to $to was not decided: $decision" }
  }

  /** A new write id. */
  fun newWriteId(): String = UUID.randomUUID().toString()

  /** The write id of a context removal's drop: one per removal, so a resumed drop finds its record. */
  private fun removalWriteId(removal: String): String = "removal-$removal"

  companion object {
    /** The writer's name of a server that is a pod's one writer. */
    const val SERVER = "server"

    private val EMPTY: Model = LinkedHashModel().unmodifiable()
    private val logger = KotlinLogging.logger {}
  }
}
