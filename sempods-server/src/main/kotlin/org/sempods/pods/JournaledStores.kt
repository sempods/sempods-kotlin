package org.sempods.pods

import com.google.inject.Inject
import io.github.oshai.kotlinlogging.KotlinLogging
import org.sempods.SempodsFacade
import org.sempods.pods.journal.JournalWriter
import org.sempods.pods.journal.KeptStore
import org.sempods.pods.journal.PodJournal
import org.sempods.pods.journal.PodStoreUnavailableException
import org.sempods.pods.journal.RecoveryFinding
import org.sempods.pods.journal.replay
import org.sempods.pods.mongo.persist.toPodId
import org.sempods.pods.store.spi.CommitReceipt
import org.sempods.pods.store.spi.GraphChange
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.pods.store.spi.PodGraphStores
import org.sempods.spec.PodRef
import java.util.concurrent.ConcurrentHashMap

/**
 * The pod layer's way to a pod's store ([PodGraphStores.forPod]): brought to the head of the pod's
 * journal before it is read or written, and written through the journal ([JournalWriter]).
 *
 * The in-memory store comes to the head as it loads ([PodRepositoryCache]). A store that keeps its
 * statements ([KeptStore]) comes to the head once per process, on the pod's first request, in the
 * pod's write block: it applies the records after the sequence it applied, up to the head
 * (`write-through.md` §"A kept store").
 *
 * No request reaches a store that does not hold the state at the head: [forPod] and [commit] fail
 * with [PodStoreUnavailableException]. A store that cannot apply a record is tried again by the pod's
 * next request. What bringing a store to the head finds wrong is logged at ERROR, and a finding of a
 * kind that refuses requests holds until a later process finds none.
 */
internal class JournaledStores @Inject constructor(
  private val stores: PodGraphStores,
  private val sempodsFacade: SempodsFacade,
  private val journal: PodJournal,
  private val writer: JournalWriter,
  private val writeBlocks: PodWriteBlocks,
) {

  /** What this process knows of each pod's kept store. */
  private val kept = ConcurrentHashMap<PodId, KeptStore.State>()

  /**
   * [pod]'s store at the head of its journal, or `null` where this deployment holds none. A pod in no
   * registry of this server has no journal, and its store is answered as it is.
   */
  fun forPod(pod: PodRef): PodGraphStore? {
    val store = stores.forPod(pod) ?: return null
    val journaled = store as? InMemoryPodRepository ?: kept(pod, store)
    journaled?.requireServing()
    return store
  }

  /**
   * Decides [change] in [pod]'s journal and has the pod's store apply it ([JournalWriter.commit]),
   * in the pod's write block. Answers what it changed, or `null` where this deployment holds no
   * store for the pod or no pod has its name.
   */
  fun commit(pod: PodRef, change: GraphChange): CommitReceipt? = writeBlocks.run(pod.name) {
    when (val store = stores.forPod(pod)) {
      null -> null
      is InMemoryPodRepository -> store.write(change)
      else -> kept(pod, store)?.let { writer.commit(it, change) }
    }
  }

  /**
   * Drops [pod]'s store ([PodGraphStores.drop]) and what this process knows of it. Part of deleting
   * the pod stored under [podId].
   */
  fun drop(pod: PodRef, podId: PodId) {
    try {
      stores.drop(pod)
    } finally {
      kept.remove(podId)
    }
  }

  /**
   * Drops the store an earlier pod left under [pod]'s name, which no pod has: one that applied
   * records.
   */
  fun dropLeftBehind(pod: PodRef) {
    if (stores.forPod(pod)?.applied() == null) return
    logger.warn { "Dropping the store left under '${pod.name}': no pod has the name" }
    stores.drop(pod)
  }

  /**
   * [store] as the journal writes it, brought to the head; `null` for the in-memory store and a pod
   * that is gone.
   */
  private fun kept(pod: PodRef, store: PodGraphStore): KeptStore? {
    if (store is InMemoryPodRepository) return null
    val podId = sempodsFacade.getPodId(pod.name)?.toPodId() ?: return null
    val state = kept.computeIfAbsent(podId) { KeptStore.State() }
    val journaled = KeptStore(podId, store, state)
    if (!state.atHead) {
      writeBlocks.run(pod.name) {
        if (!state.atHead) bringToHead(pod, journaled, state)
      }
    }
    return journaled
  }

  /**
   * Applies the records after the sequence [store] applied up to the head, and checks the state it
   * reached against the head's hash. A head that is missing while the store applied records or the
   * journal holds some, or a store ahead of the head, is [RecoveryFinding.Kind.INCONSISTENT_HEAD].
   */
  private fun bringToHead(pod: PodRef, store: KeptStore, state: KeptStore.State) {
    val podId = store.podId
    val head = journal.head(podId)
    val from = store.sequence
    val inconsistent = when {
      head == null && from >= 0 -> "the store applied record $from, and the journal has no head"
      head == null && journal.hasRecordsAfterStart(podId) -> "the head is missing from an existing journal"
      head != null && from > head.sequence -> "the store applied record $from, ahead of the head at ${head.sequence}"
      else -> null
    }
    val findings = when {
      inconsistent != null -> listOf(RecoveryFinding(RecoveryFinding.Kind.INCONSISTENT_HEAD, podId, from, inconsistent))
      head == null -> emptyList()
      else -> {
        val replay = journal.replay(store, head)
        if (!replay.refusesRequests) deleteBelow(podId, store.sequence)
        replay.findings
      }
    }
    findings.forEach { logger.error { "Pod ${pod.name}: $it" } }
    state.findings = findings
    state.atHead = true
  }

  /** Deletes the records below [sequence], which the store holds; a failure leaves them to a later write. */
  private fun deleteBelow(podId: PodId, sequence: Long) {
    if (sequence <= 0) return
    try {
      journal.deleteBelow(podId, sequence)
    } catch (e: Exception) {
      logger.warn(e) { "The records of $podId below $sequence stay until a later write deletes them" }
    }
  }

  private companion object {
    val logger = KotlinLogging.logger {}
  }
}
