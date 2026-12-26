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
 * A pod's store as the journal writes it ([JournalWriter]) and recovery brings it to the head: the
 * server's in-memory store ([volatile]), or a deployment's store that keeps its statements
 * ([KeptStore]).
 */
internal interface JournaledStore {

  val podId: PodId

  /** The sequence of the last record this store applied (R3), `-1` where it applied none. */
  val sequence: Long

  /** What bringing this store to the head found wrong. */
  val recoveryFindings: List<RecoveryFinding>

  /**
   * Whether the store loses its statements on restart. The restart base then follows it, and the
   * journal keeps the records the base has not applied. A store that keeps its statements keeps its
   * [sequence] with them, and the journal keeps the records from it on.
   */
  val volatile: Boolean

  /**
   * What [change] changes in this store now, as a record would carry it: the net data change, or a
   * context's removal with the quads it holds. `null` for a data change that changes nothing.
   */
  fun changeOf(change: GraphChange): ChangeRecord.Change?

  /** [resource]'s statements in [context], as this store holds them now. */
  fun statementsOf(resource: IRI, context: IRI): Model

  /**
   * Applies [record] on top of [sequence]; a record at or below it changes nothing (R3). [live] is a
   * commit's own apply, which fails unless the store changes exactly as the record says (R2). A
   * replay is not live: the head's hash checks the state it reaches.
   */
  fun applyRecord(record: ChangeRecord, live: Boolean)

  /** The hash of every statement the store holds now. */
  fun state(): StateHash

  /**
   * Makes the pod's next request bring this store to the head again: the in-memory store is dropped
   * and loads again, a kept store replays the records after its [sequence].
   */
  fun discard()

  /** Fails with [PodStoreUnavailableException.damaged] where a finding refuses the pod's requests. */
  fun requireServing() {
    recoveryFindings.firstOrNull { it.kind.refusesRequests }?.let { throw PodStoreUnavailableException.damaged(it) }
  }
}

/**
 * The pod's writer: it decides each commit of a [JournaledStore] in the pod's journal, then has the
 * store apply it (`write-through.md` §"The commit"). The record, the store's apply and the receipt
 * share one model of the quads it changes.
 *
 * 1. The net change against the store, which holds the state at the head. On a volatile store, a
 *    change that would leave a restart base row bigger than one document holds fails here. A kept
 *    store's first change starts the pod's chain at the state it holds; where that fails, the store
 *    is discarded and brought to the head again.
 * 2. Stage the record under `head + 1`, and move the head to it ([PodJournal.decide]). Once the head
 *    moved, the write happened.
 *    Where the decision ends without an answer, the store is discarded and brought to the head again.
 * 3. The store applies the record. Where that fails, the store is discarded, and the pod's next
 *    request brings it to the head with the record.
 * 4. On a volatile store the restart base applies the records up to it, this one as the writer holds
 *    it; where that fails, the base catches up with the next commit or the next load. A kept store
 *    holds the record now, and the journal deletes the records below it.
 *
 * It runs in the pod's write block, and on the in-memory store under its own commit lock.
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
    store.requireServing()
    val current = journal.head(pod)
    if (current == null) {
      check(!store.volatile) { "the journal of $pod has not started; its store was loaded without it" }
      check(store.sequence == -1L) { "the store of $pod applied ${store.sequence}, and its journal has no head" }
    } else {
      check(current.writer == writer) { "$writer no longer writes $pod: the head names ${current.writer} (R1)" }
      check(store.sequence == current.sequence) {
        "the store of $pod is at ${store.sequence} while its head is at ${current.sequence}; it takes no write until it is brought to the head"
      }
    }
    val net = store.changeOf(change) ?: return CommitReceipt.unchanged()
    if (store.volatile) restartBase.requireRowsFit(pod, net, store::statementsOf)
    val head = current ?: try {
      start(store)
    } catch (e: Exception) {
      // The chain may have started without the store applying record 0. The next request brings
      // the store to the head, with record 0 where the head is there.
      store.discard()
      throw e
    }
    val added = (net as? ChangeRecord.Change.Data)?.added ?: EMPTY
    val removed = when (net) {
      is ChangeRecord.Change.Data -> net.removed
      is ChangeRecord.Change.ContextRemoved -> net.removed
      else -> EMPTY
    }
    val record = ChangeRecord(
      pod = pod,
      sequence = head.sequence + 1,
      writeId = newWriteId(),
      time = Instant.now(),
      state = head.state.plus(added).minus(removed),
      change = net,
    )
    val decision = try {
      journal.decide(record, head)
    } catch (e: Exception) {
      // Whether the head moved is unknown, so this store may stand below it. The next request
      // brings it to the head, with the record if it was decided.
      store.discard()
      throw e
    }
    if (decision is PodJournal.Decision.Refused) {
      throw IllegalStateException("the write to $pod was not decided: ${decision.reason}")
    }
    val applied = try {
      faults.beforeApply(record)
      store.applyRecord(record, live = true)
      true
    } catch (e: Exception) {
      logger.error(e) { "Record ${record.sequence} of $pod is decided but its store did not apply it; it is brought to the head again" }
      store.discard()
      false
    }
    if (store.volatile) {
      try {
        restartBase.catchUp(record)
      } catch (e: Exception) {
        logger.warn(e) { "The restart base of $pod is behind record ${record.sequence}; it catches up later" }
      }
    } else if (applied) {
      // The store keeps the record with its sequence: the records below it are needed no more.
      try {
        journal.deleteBelow(pod, record.sequence)
      } catch (e: Exception) {
        logger.warn(e) { "The records of $pod below ${record.sequence} stay until a later write deletes them" }
      }
    }
    // The record's own models: a context's removal holds every quad of the context once.
    return CommitReceipt.taking(added = added, removed = removed)
  }

  /**
   * Starts the chain of a kept store's pod at the state the store holds, and has the store apply
   * record 0. A store whose statements no journal wrote takes them as the state the chain starts at.
   * Where the store cannot apply record 0, it is behind the head, and the write is not decided.
   */
  private fun start(store: JournaledStore): PodHead {
    val pod = store.podId
    val head = journal.start(pod, store.state(), writer, newWriteId())
    val start = journal.records(pod, after = -1, upTo = 0).complete.single()
    try {
      faults.beforeApply(start)
      store.applyRecord(start, live = true)
    } catch (e: Exception) {
      throw PodStoreUnavailableException.behind(pod, start.sequence, e)
    }
    return head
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

  companion object {
    /** The writer's name of a server that is a pod's one writer. */
    const val SERVER = "server"

    private val EMPTY: Model = LinkedHashModel().unmodifiable()
    private val logger = KotlinLogging.logger {}
  }
}
