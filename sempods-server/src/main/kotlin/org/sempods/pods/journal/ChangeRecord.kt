package org.sempods.pods.journal

import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Model
import org.eclipse.rdf4j.model.impl.LinkedHashModel
import org.sempods.pods.PodId
import java.time.Instant

/**
 * One entry of a pod's journal: a commit that changed something, a context's removal, a handover,
 * or the start of the chain. Its [sequence] is the pod's next number, without gaps; the write
 * happened once the pod's head ([PodHead]) moved to it.
 *
 * Every journal keeps these invariants, whatever stores it (the graph store proposal,
 * §"Invariants"):
 *
 * - **R1** A replaced writer decides nothing more. A handover moves the head to a record naming the
 *   new writer, and a decision is conditional on the head naming the writer that makes it.
 * - **R2** The store holds what the journal says. The record is the net change against the state
 *   at the head: it adds no quad that was present and removes none that was absent.
 * - **R3** A late apply changes nothing. A store applies record *n* only on top of *n* − 1.
 * - **R4** Readers see only complete states. A store applies a record atomically.
 * - **R5** A write is decided at most once. A writer that lost the answer to its decision reads the
 *   head, which names the [writeId] of the record at it.
 * - **R6** A large commit is applied whole or not at all. Every part is staged before the head
 *   moves, and replay applies a record only when all its parts are there.
 * - **R7** A context's removal takes effect with one record that carries the quads it removes:
 *   [Change.ContextRemoved]. The registry row goes after it, and notes the decided drop, so a
 *   removal that resumes skips it (`PodFacade.removeContext`). A stop between the drop and that note
 *   adds a second record, which removes nothing.
 */
internal class ChangeRecord(
  val pod: PodId,
  val sequence: Long,
  /** An internal id of the write (R5). */
  val writeId: String,
  val time: Instant,
  /** The hash of all the pod's quads after this record. */
  val state: StateHash,
  val change: Change,
) {

  init {
    require(sequence >= 0) { "a sequence starts at 0" }
    require((sequence == 0L) == (change is Change.Start)) { "record 0, and only record 0, starts the chain" }
  }

  /** The sequence before this one, so a reader can check the chain; `null` for record 0. */
  val previous: Long? get() = if (sequence == 0L) null else sequence - 1

  /** The quads this record adds. */
  val added: Model get() = (change as? Change.Data)?.added ?: EMPTY

  /** The quads this record removes. */
  val removed: Model
    get() = when (change) {
      is Change.Data -> change.removed
      is Change.ContextRemoved -> change.removed
      else -> EMPTY
    }

  override fun toString(): String = "ChangeRecord($pod, $sequence, $change)"

  /** What a record says. */
  sealed interface Change {

    /**
     * Record 0: the chain starts at the state its hash names. It changes nothing.
     *
     * [missingRows] is how many rows of an existing pod were gone against the count its registry row
     * kept when the chain started. The chain accepts the state without them, and every load reports
     * them again.
     */
    data class Start(val missingRows: Long = 0) : Change {
      init {
        require(missingRows >= 0) { "a count of missing rows is not negative" }
      }
    }

    /** The net data change of one commit, in one context. */
    class Data(val context: IRI, added: Model, removed: Model) : Change {
      val added: Model = LinkedHashModel(added).unmodifiable()
      val removed: Model = LinkedHashModel(removed).unmodifiable()

      override fun toString(): String = "Data($context, +${added.size}, -${removed.size})"
    }

    /**
     * [context] is removed, with the quads it held, possibly none. It keeps [removed] as a read-only
     * view rather than a copy, because a context can hold more quads than a heap holds twice: the
     * caller hands the model over and changes it no more.
     */
    class ContextRemoved(val context: IRI, removed: Model) : Change {
      val removed: Model = removed.unmodifiable()

      override fun toString(): String = "ContextRemoved($context, -${removed.size})"
    }

    /** From here on [writer] decides the pod's writes. */
    data class Handover(val writer: String) : Change
  }

  private companion object {
    val EMPTY: Model = LinkedHashModel().unmodifiable()
  }
}

/**
 * Where a pod's journal stands: the [sequence] decided last, the [writeId] of its record, the pod's
 * [writer], and the [state] hash after it. One document per pod, apart from the records; one atomic
 * update of it decides a write.
 */
internal data class PodHead(
  val sequence: Long,
  val writeId: String,
  val writer: String,
  val state: StateHash,
)
