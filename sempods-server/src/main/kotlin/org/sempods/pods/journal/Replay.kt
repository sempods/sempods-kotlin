package org.sempods.pods.journal

import org.sempods.pods.PodId

/** What [replay] reached: the records it applied, in order, and what it found wrong. */
internal class Replay(val replayed: List<ChangeRecord>, val findings: List<RecoveryFinding>) {

  /** Whether a finding refuses writes. */
  val refusesWrites: Boolean get() = findings.any { it.kind.refusesWrites }
}

/**
 * Brings a store that applied [pod]'s records up to [from] to [head]: applies each record after
 * [from] up to the head with [apply], each only with all its parts (R6), then checks the state the
 * store reached, [state], against the head's hash (`write-through.md` §"Recovery").
 *
 * It stops at a gap below the head, or at a record with a part missing. Where the store reaches the
 * head without replaying, the record at the head must still be there: a reader behind it needs it.
 */
internal fun PodJournal.replay(
  pod: PodId,
  head: PodHead,
  from: Long,
  apply: (ChangeRecord) -> Unit,
  state: () -> StateHash,
): Replay {
  val findings = mutableListOf<RecoveryFinding>()
  val replayed = mutableListOf<ChangeRecord>()
  var at = from
  val read = records(pod, after = from, upTo = head.sequence)
  for (record in read.complete) {
    if (record.sequence != at + 1) {
      findings += RecoveryFinding(
        RecoveryFinding.Kind.GAP, pod, at + 1,
        "records ${at + 1} to ${record.sequence - 1} are missing below the head at ${head.sequence}",
      )
      break
    }
    apply(record)
    at = record.sequence
    replayed += record
  }
  // A record with a part missing ends the replay where the records before it are all there.
  read.incomplete?.takeIf { it.sequence == at + 1 }?.let {
    findings += RecoveryFinding(
      RecoveryFinding.Kind.INCOMPLETE_RECORD, pod, it.sequence,
      "record ${it.sequence} below the head at ${head.sequence} is not replayed: ${it.detail}",
    )
  }
  if (at < head.sequence && findings.none { it.kind == RecoveryFinding.Kind.GAP || it.kind == RecoveryFinding.Kind.INCOMPLETE_RECORD }) {
    findings += RecoveryFinding(
      RecoveryFinding.Kind.LOST_TAIL, pod, head.sequence,
      "the journal ends at $at below the head at ${head.sequence}",
    )
  }
  if (at == head.sequence && replayed.isEmpty()) {
    val atHead = records(pod, after = head.sequence - 1, upTo = head.sequence)
    atHead.incomplete?.let {
      findings += RecoveryFinding(
        RecoveryFinding.Kind.INCOMPLETE_RECORD, pod, head.sequence,
        "the record at the head, ${head.sequence}, is incomplete: ${it.detail}",
      )
    } ?: run {
      if (atHead.complete.isEmpty()) {
        findings += RecoveryFinding(
          RecoveryFinding.Kind.LOST_TAIL, pod, head.sequence,
          "the record at the head, ${head.sequence}, is missing",
        )
      }
    }
  }
  if (at == head.sequence) {
    val reached = state()
    if (reached != head.state) {
      findings += RecoveryFinding(
        RecoveryFinding.Kind.STATE_MISMATCH, pod, head.sequence,
        "the state reached hashes to $reached where the head says ${head.state}: statements are lost or changed",
      )
    }
  }
  return Replay(replayed, findings)
}
