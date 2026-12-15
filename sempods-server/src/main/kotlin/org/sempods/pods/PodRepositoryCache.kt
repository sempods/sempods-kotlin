package org.sempods.pods

import com.google.inject.Inject
import org.sempods.SempodsFacade
import org.sempods.pods.changes.PodChangeDispatcher
import org.sempods.pods.mongo.persist.PodDao
import org.sempods.pods.mongo.persist.RdfResourceBackupDao
import org.sempods.pods.mongo.persist.toPodId
import org.sempods.pods.journal.ChangeRecord
import org.sempods.pods.journal.JournalWriter
import org.sempods.pods.journal.PodJournal
import org.sempods.pods.journal.RecoveryFinding
import org.sempods.pods.journal.RestartBase
import org.sempods.pods.journal.StateHash
import org.sempods.pods.journal.readStoredNQuads
import org.sempods.pods.store.spi.PodGraphStore
import org.bson.types.ObjectId
import org.eclipse.rdf4j.repository.sail.SailRepository
import org.eclipse.rdf4j.sail.memory.MemoryStore
import io.github.oshai.kotlinlogging.KotlinLogging
import java.util.concurrent.ConcurrentHashMap

/**
 * The in-memory backend's stores, one per pod, loaded on first use: from the restart base, then the
 * journal's records up to the head (`write-through.md` §"Recovery").
 */
class PodRepositoryCache @Inject internal constructor(
  private val sempodsFacade: SempodsFacade,
  private val rdfResourceBackupDao: RdfResourceBackupDao,
  private val podDao: PodDao,
  private val podChangeDispatcher: PodChangeDispatcher,
  private val podJournal: PodJournal,
  private val journalWriter: JournalWriter,
  private val restartBase: RestartBase,
) {

  private val cache = ConcurrentHashMap<String, InMemoryPodRepository>()

  /**
   * Returns the in-memory store of the given pod, or `null` where no pod has the name.
   * The underlying in-memory store is loaded once on first access.
   */
  fun get(pod: String): PodGraphStore? {
    return cache.compute(pod) { _, existing ->
      existing ?: initialize(pod)
    }
  }

  /**
   * Drops the cached repository for a pod. Next access will reload from DB.
   */
  fun invalidate(pod: String) {
    val repo = cache.remove(pod)
    if (repo != null) {
      repo.shutDown()
      logger.debug { "Cache invalidated for pod: $pod" }
    }
  }

  /**
   * Removes [pod]'s store: the restart base's rows, the journal, and the copy cached in memory. Both
   * go by the id the name resolves to, so this runs while the pod's registry row is there.
   */
  internal fun drop(pod: String) {
    val podId = sempodsFacade.getPodId(pod)
    invalidate(pod)
    podId?.let {
      rdfResourceBackupDao.deleteByPod(it)
      podJournal.deleteByPod(it.toPodId())
    }
  }

  /**
   * Drops the cached repository for [pod] only while it is the one loaded for [podId]. A repository
   * loaded for a pod created again under the name has another id and stays, still open.
   *
   * Checked inside the key's compute, so it waits for a [get] still initializing [pod], as
   * [invalidate] does: a repository published after a plain read would escape the eviction.
   */
  internal fun invalidate(pod: String, podId: ObjectId) {
    var evicted: InMemoryPodRepository? = null
    cache.computeIfPresent(pod) { _, repo ->
      if (repo.podId == podId.toPodId()) {
        evicted = repo
        null
      } else {
        repo
      }
    }
    evicted?.let {
      it.shutDown()
      logger.debug { "Cache invalidated for pod: $pod" }
    }
  }

  /**
   * Invalidate all cached repositories (useful in tests).
   */
  fun invalidateAll() {
    cache.keys.toList().forEach { invalidate(it) }
  }

  private fun initialize(pod: String): InMemoryPodRepository? {
    logger.debug { "Initializing in-memory repository for pod: $pod" }

    val podId = sempodsFacade.getPodId(pod) ?: return null

    val repo = SailRepository(MemoryStore())
    repo.init()
    val store = InMemoryPodRepository(
      podId = podId.toPodId(),
      podName = pod,
      rdfRepository = repo,
      podChangeDispatcher = podChangeDispatcher,
      journalWriter = journalWriter,
      onDiscard = { invalidate(pod, podId) },
      successor = { (get(pod) as? InMemoryPodRepository)?.takeIf { it.podId == podId.toPodId() } },
    )
    try {
      recover(store, repo, pod, podId)
    } catch (e: Exception) {
      try {
        repo.shutDown()
      } catch (_: Exception) {
      }
      throw e
    }

    logger.debug { "Initialized repository for pod: $pod" }
    return store
  }

  /**
   * Loads [store] from the restart base's rows, then replays the journal's records after the base's
   * checkpoint up to the head, and checks the state it reached against the head's hash. The rows may
   * already hold part of the record after the checkpoint; replaying it leaves the same state.
   *
   * A first load checks the rows against `PodDbo.resourceRowCount`. Record 0 carries their hash and
   * the number of missing rows, which every load reports again.
   *
   * The store reports inconsistent journal metadata, gaps, lost tails and hash failures at ERROR.
   * It then serves the state it reached and refuses writes.
   */
  private fun recover(store: InMemoryPodRepository, repo: SailRepository, pod: String, podId: ObjectId) {
    val pid = podId.toPodId()
    val rows = rdfResourceBackupDao.fetchAllByPod(podId)
    logger.debug { "Loading ${rows.size} restart base row(s) for podId=$podId into MemoryStore" }
    repo.connection.use { conn ->
      rows.forEach { row ->
        try {
          conn.add(readStoredNQuads(row.nquads))
        } catch (e: Exception) {
          logger.warn { "Error loading restart base row ${row.resourceUri}/${row.context} for podId=$podId: ${e.message}" }
        }
      }
    }

    val existing = podJournal.head(pid)
    val checkpoint = restartBase.checkpoint(pid)
    // Starting at 0 would let the next commit delete the old records as if they were staged.
    val inconsistent = when {
      existing == null && (checkpoint != null || podJournal.hasRecordsAfterStart(pid)) ->
        "the head is missing from an existing journal"
      existing != null && checkpoint != null && checkpoint > existing.sequence ->
        "the checkpoint at $checkpoint is ahead of the head at ${existing.sequence}"
      else -> null
    }
    if (inconsistent != null) {
      val finding = RecoveryFinding(RecoveryFinding.Kind.INCONSISTENT_HEAD, pid, checkpoint ?: 0, inconsistent)
      logger.error { "Pod $pod: $finding" }
      store.recoveryFindings = listOf(finding)
      return
    }
    val findings = mutableListOf<RecoveryFinding>()
    val head = existing?.also {
      podJournal.startOf(pid)?.missingRows?.takeIf { it > 0 }?.let { missing ->
        findings += RecoveryFinding(
          RecoveryFinding.Kind.ROWS_MISSING_AGAINST_COUNT, pid, 0,
          "$missing resource row(s) were missing against the recorded count when record 0 started the chain",
        )
      }
    } ?: run {
      val missing = rowsMissingAgainstCount(podId, rows.size.toLong())
      if (missing > 0) {
        findings += RecoveryFinding(
          RecoveryFinding.Kind.ROWS_MISSING_AGAINST_COUNT, pid, 0,
          "$missing resource row(s) are missing against the recorded count; what is missing did not go through a delete",
        )
      }
      val started = podJournal.start(
        pid, StateHash.of(store.statementsNow()), journalWriter.writer, journalWriter.newWriteId(), missing,
      )
      podJournal.moveCheckpoint(pid, RestartBase.CONSUMER, 0)
      started
    }

    store.loadedAt(checkpoint ?: 0)
    val read = podJournal.records(pid, after = store.applied, upTo = head.sequence)
    val replayed = mutableListOf<ChangeRecord>()
    for (record in read.complete) {
      if (record.sequence != store.applied + 1) {
        findings += RecoveryFinding(
          RecoveryFinding.Kind.GAP, pid, store.applied + 1,
          "records ${store.applied + 1} to ${record.sequence - 1} are missing below the head at ${head.sequence}",
        )
        break
      }
      store.apply(record, live = false)
      replayed += record
    }
    // A record with a part missing ends the replay where the records before it are all there.
    read.incomplete?.takeIf { it.sequence == store.applied + 1 }?.let {
      findings += RecoveryFinding(
        RecoveryFinding.Kind.INCOMPLETE_RECORD, pid, it.sequence,
        "record ${it.sequence} below the head at ${head.sequence} is not replayed: ${it.detail}",
      )
    }
    if (store.applied < head.sequence && findings.none { it.kind == RecoveryFinding.Kind.GAP || it.kind == RecoveryFinding.Kind.INCOMPLETE_RECORD }) {
      findings += RecoveryFinding(
        RecoveryFinding.Kind.LOST_TAIL, pid, head.sequence,
        "the journal ends at ${store.applied} below the head at ${head.sequence}",
      )
    }
    // With the checkpoint at the head there is nothing to replay, and the record the head names
    // must still be there: a consumer behind it needs it.
    if (store.applied == head.sequence) {
      val atHead = podJournal.records(pid, after = head.sequence - 1, upTo = head.sequence)
      atHead.incomplete?.let {
        findings += RecoveryFinding(
          RecoveryFinding.Kind.INCOMPLETE_RECORD, pid, head.sequence,
          "the record at the head, ${head.sequence}, is incomplete: ${it.detail}",
        )
      } ?: run {
        if (atHead.complete.isEmpty()) {
          findings += RecoveryFinding(
            RecoveryFinding.Kind.LOST_TAIL, pid, head.sequence,
            "the record at the head, ${head.sequence}, is missing",
          )
        }
      }
    }
    if (store.applied == head.sequence) {
      val reached = StateHash.of(store.statementsNow())
      if (reached != head.state) {
        findings += RecoveryFinding(
          RecoveryFinding.Kind.STATE_MISMATCH, pid, head.sequence,
          "the state reached hashes to $reached where the head says ${head.state}: rows are lost or changed",
        )
      }
    }
    findings.forEach { logger.error { "Pod $pod: $it" } }
    store.recoveryFindings = findings
    // The base deletes the records it passes, so it follows only a load the head's checks accept:
    // after a finding the records are the only copy of what the rows lack.
    if (findings.none { it.kind.refusesWrites }) {
      for (record in replayed) {
        try {
          restartBase.apply(record)
        } catch (e: Exception) {
          // A checkpoint past a record the base missed would hide it from every later load.
          logger.warn(e) { "The restart base of pod $pod could not apply record ${record.sequence}; it catches up later" }
          break
        }
      }
    }
  }

  /**
   * How many rows of a pod without a journal fall short of `PodDbo.resourceRowCount`, the number of
   * rows the write path recorded before the journal existed. Counted once, before record 0, which
   * keeps it; the hash replaces the count from then on.
   */
  private fun rowsMissingAgainstCount(podId: ObjectId, loaded: Long): Long {
    val recorded = podDao.fetchById(podId)?.resourceRowCount ?: return 0
    return (recorded - loaded).coerceAtLeast(0)
  }

  companion object {
    private val logger = KotlinLogging.logger {}
  }
}
