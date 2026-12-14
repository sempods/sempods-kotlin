package org.sempods.pods.journal

import org.sempods.pods.PodId

/**
 * What a pod's load found wrong with its restart base or its journal. Each names the pod and the
 * sequence it concerns, and is logged at ERROR.
 */
internal data class RecoveryFinding(val kind: Kind, val pod: PodId, val sequence: Long, val detail: String) {

  enum class Kind {
    /** Rows the count on the pod's registry row recorded are gone, found before record 0. */
    ROWS_MISSING_AGAINST_COUNT,

    /** A record below the head is missing. */
    GAP,

    /** The head names a sequence above the last record. */
    LOST_TAIL,

    /** The state the load reached does not match the hash of the record it reached. */
    STATE_MISMATCH,
  }

  override fun toString(): String = "$kind of pod $pod at $sequence: $detail"
}
