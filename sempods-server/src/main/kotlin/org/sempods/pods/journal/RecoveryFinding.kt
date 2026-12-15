package org.sempods.pods.journal

import org.sempods.pods.PodId

/**
 * What a pod's load found wrong with its restart base or its journal. Each names the pod and the
 * sequence it concerns, and is logged at ERROR.
 */
internal data class RecoveryFinding(val kind: Kind, val pod: PodId, val sequence: Long, val detail: String) {

  /**
   * The kinds, and whether the store refuses writes after one. A write on a state the journal does
   * not vouch for would move the head's hash by a delta against the wrong state, and the hash would
   * never match again, even once the data is repaired.
   */
  enum class Kind(val refusesWrites: Boolean) {
    /** Rows the count on the pod's registry row recorded were gone when record 0 started the chain. */
    ROWS_MISSING_AGAINST_COUNT(refusesWrites = false),

    /** A checkpoint or a later record survives a missing head, or the checkpoint is ahead of it. */
    INCONSISTENT_HEAD(refusesWrites = true),

    /** A record below the head is missing. */
    GAP(refusesWrites = true),

    /** A record the head has passed is missing a part (R6). */
    INCOMPLETE_RECORD(refusesWrites = true),

    /** The head names a sequence above the last record. */
    LOST_TAIL(refusesWrites = true),

    /** The state the load reached does not match the hash of the record it reached. */
    STATE_MISMATCH(refusesWrites = true),
  }

  override fun toString(): String = "$kind of pod $pod at $sequence: $detail"
}
