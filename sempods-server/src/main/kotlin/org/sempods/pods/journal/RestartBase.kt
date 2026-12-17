package org.sempods.pods.journal

import com.google.inject.Inject
import io.github.oshai.kotlinlogging.KotlinLogging
import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Model
import org.eclipse.rdf4j.model.Statement
import org.eclipse.rdf4j.model.impl.LinkedHashModel
import org.sempods.pods.PodId
import org.sempods.pods.mongo.persist.RdfResourceBackupDao
import org.sempods.pods.mongo.persist.objectId
import org.sempods.rdf.RdfWriterUtil
import java.net.URI

/**
 * The restart base: the consumer of a pod's journal that keeps its quads as `resources` rows, one per
 * resource and context, with the sequence it has applied as its checkpoint. A store that loses its
 * data on restart, the in-memory one, starts from it and replays the records after the checkpoint.
 *
 * It applies a record by rewriting the rows of the resources and contexts the record touches, then
 * moves its checkpoint. Each row ends as the delta says, whatever it held before, so applying a
 * record again leaves the same rows: a crash between the rows and the checkpoint costs nothing but
 * the repetition. A retry never writes a resource's full state from an earlier read over a newer
 * write, because each row is computed from the row and the record alone.
 */
internal class RestartBase @Inject constructor(
  private val rows: RdfResourceBackupDao,
  private val journal: PodJournal,
  private val faults: JournalFaults,
) {

  /** The sequence the base has applied for [pod], or `null` where it has applied none. */
  fun checkpoint(pod: PodId): Long? = journal.checkpoint(pod, CONSUMER)

  /**
   * Applies [record] to the rows, then moves the checkpoint to it and deletes the records below it.
   * The base is the journal's one consumer, so no one reads a record it has passed, except the one at
   * its checkpoint.
   */
  fun apply(record: ChangeRecord) {
    when (val change = record.change) {
      is ChangeRecord.Change.Start, is ChangeRecord.Change.Handover -> Unit
      is ChangeRecord.Change.Data -> rewrite(record.pod, change.added, change.removed)
      is ChangeRecord.Change.ContextRemoved -> rows.deleteByPodAndContext(record.pod.objectId(), URI(change.context.stringValue()))
    }
    faults.beforeCheckpoint(record)
    journal.moveCheckpoint(record.pod, CONSUMER, record.sequence)
    journal.deleteBelow(record.pod, record.sequence)
  }

  /**
   * Applies the records of [decided]'s pod after the checkpoint up to [decided], in order. [decided]
   * is the record the writer just decided, and the base applies it as the writer holds it: read back
   * from the journal, a context's removal would hold every quad of the context a second time. The
   * records below it, where the base lags, it reads from the journal.
   *
   * It stops before a missing record or a record with a missing part: a checkpoint past it would
   * hide the record's change from every later load.
   */
  fun catchUp(decided: ChangeRecord) {
    val pod = decided.pod
    var last = checkpoint(pod) ?: 0
    if (last >= decided.sequence) return
    if (last < decided.sequence - 1) {
      val read = journal.records(pod, after = last, upTo = decided.sequence - 1)
      for (record in read.complete) {
        if (record.sequence != last + 1) break
        apply(record)
        last = record.sequence
      }
      read.incomplete?.takeIf { it.sequence == last + 1 }?.let {
        logger.error { "The restart base of pod $pod stops at $last: record ${it.sequence} is incomplete, ${it.detail}" }
        return
      }
    }
    if (last != decided.sequence - 1) {
      logger.error { "The restart base of pod $pod stops at $last: record ${last + 1} is missing below the head" }
      return
    }
    apply(decided)
  }

  /**
   * Fails where [change] would leave a row bigger than one MongoDB document holds. A row the base
   * cannot write would stop it at that record for good, so the writer asks before it decides.
   * [current] answers a resource's statements in a context as the store holds them at the head.
   */
  fun requireRowsFit(pod: PodId, change: ChangeRecord.Change, current: (IRI, IRI) -> Model) {
    if (change !is ChangeRecord.Change.Data) return
    change.added.groupBy { RowKey(it.subject as IRI, it.context as IRI) }.keys.forEach { key ->
      val row = LinkedHashModel(current(key.resource, key.context))
      row.removeAll(change.removed.filter { key.holds(it) }.toSet())
      row.addAll(change.added.filter { key.holds(it) })
      val bytes = RdfWriterUtil.writeNQuads(row).toByteArray(Charsets.UTF_8).size
      check(bytes <= MAX_ROW_BYTES) {
        "the row of ${key.resource} in ${key.context} of $pod would be $bytes bytes, more than one row holds ($MAX_ROW_BYTES)"
      }
    }
  }

  /** Each touched row ends as `row − removed + added`; a row left empty goes. */
  private fun rewrite(pod: PodId, added: Model, removed: Model) {
    val podId = pod.objectId()
    val touched = (added + removed).groupBy { RowKey(it.subject as IRI, it.context as IRI) }.keys
    touched.forEach { key ->
      val resource = URI(key.resource.stringValue())
      val context = URI(key.context.stringValue())
      val row = rows.fetch(podId, resource, context)
        ?.let { readStoredNQuads(it.nquads) }
        ?: LinkedHashModel()
      row.removeAll(removed.filter { key.holds(it) }.toSet())
      row.addAll(added.filter { key.holds(it) })
      if (row.isEmpty()) {
        rows.delete(podId, resource, context)
      } else {
        rows.upsert(podId, resource, context, RdfWriterUtil.writeNQuads(row))
      }
    }
  }

  private data class RowKey(val resource: IRI, val context: IRI) {
    fun holds(st: Statement): Boolean = st.subject == resource && st.context == context
  }

  companion object {
    /** The base's name among a pod's consumers. */
    const val CONSUMER = "restart-base"

    /** Below MongoDB's 16 MiB document limit, with room for the row's other fields. */
    const val MAX_ROW_BYTES = 15 * 1024 * 1024

    private val logger = KotlinLogging.logger {}
  }
}
