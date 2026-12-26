package org.sempods.pods.journal

import org.sempods.pods.PodId

/**
 * What a pod's load found wrong with its restart base or its journal. Each names the pod and the
 * sequence it concerns, and is logged at ERROR.
 */
internal data class RecoveryFinding(val kind: Kind, val pod: PodId, val sequence: Long, val detail: String) {

  /**
   * The kinds, and whether the pod refuses every request that needs its store after one
   * ([PodStoreUnavailableException.damaged]); `write-through.md` §"When the store is not at the head"
   * says why reads are refused too.
   */
  enum class Kind(val refusesRequests: Boolean) {
    /** Rows the count on the pod's registry row recorded were gone when record 0 started the chain. */
    ROWS_MISSING_AGAINST_COUNT(refusesRequests = false),

    /** A checkpoint or a later record survives a missing head, or the checkpoint is ahead of it. */
    INCONSISTENT_HEAD(refusesRequests = true),

    /** A record below the head is missing. */
    GAP(refusesRequests = true),

    /** A record the head has passed is missing a part (R6). */
    INCOMPLETE_RECORD(refusesRequests = true),

    /** The head names a sequence above the last record. */
    LOST_TAIL(refusesRequests = true),

    /** The state the load reached does not match the hash of the record it reached. */
    STATE_MISMATCH(refusesRequests = true),
  }

  override fun toString(): String = "$kind of pod $pod at $sequence: $detail"
}
