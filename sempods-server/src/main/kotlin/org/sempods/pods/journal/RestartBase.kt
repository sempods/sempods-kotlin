package org.sempods.pods.journal

import com.google.inject.Inject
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

  /** Applies [record] to the rows, then moves the checkpoint to it. */
  fun apply(record: ChangeRecord) {
    when (val change = record.change) {
      is ChangeRecord.Change.Start, is ChangeRecord.Change.Handover -> Unit
      is ChangeRecord.Change.Data -> rewrite(record.pod, change.added, change.removed)
      is ChangeRecord.Change.ContextRemoved -> rows.deleteByPodAndContext(record.pod.objectId(), URI(change.context.stringValue()))
    }
    faults.beforeCheckpoint(record)
    journal.moveCheckpoint(record.pod, CONSUMER, record.sequence)
  }

  /** Applies the records of [pod] after the checkpoint up to [upTo]. */
  fun catchUp(pod: PodId, upTo: Long) {
    val from = checkpoint(pod) ?: 0
    if (from < upTo) journal.records(pod, after = from, upTo = upTo).forEach(::apply)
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
  }
}
