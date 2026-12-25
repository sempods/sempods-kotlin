package org.sempods.pods.journal

import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Model
import org.eclipse.rdf4j.model.Resource
import org.eclipse.rdf4j.model.impl.SimpleValueFactory
import org.eclipse.rdf4j.query.BindingSet
import org.sempods.pods.PodId
import org.sempods.pods.store.spi.GraphChange
import org.sempods.pods.store.spi.GraphScope
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.pods.store.spi.SparqlRead
import java.time.Duration

/**
 * A deployment's own [PodGraphStore] as the journal writes it: a store that keeps its statements and
 * the sequence it applied ([PodGraphStore.applied]) across a restart, so no restart base follows it.
 * [state] says whether it was brought to the head in this process, and what that found.
 */
internal class KeptStore(
  override val podId: PodId,
  private val store: PodGraphStore,
  private val state: State,
) : JournaledStore {

  /** What bringing a pod's kept store to the head found, in this process. */
  class State {

    /** Whether the store was brought to the head since this process started, or since it was discarded. */
    @Volatile
    var atHead: Boolean = false

    /** What that found wrong; a finding of a kind that refuses requests takes the pod offline. */
    @Volatile
    var findings: List<RecoveryFinding> = emptyList()
  }

  override val sequence: Long get() = store.applied() ?: -1

  override val recoveryFindings: List<RecoveryFinding> get() = state.findings

  override val volatile: Boolean = false

  override fun changeOf(change: GraphChange): ChangeRecord.Change? {
    val net = store.net(change)
    return when (change) {
      is GraphChange.Delta -> if (net.changed) ChangeRecord.Change.Data(change.context, net.added, net.removed) else null
      is GraphChange.DropContext -> ChangeRecord.Change.ContextRemoved(change.context, net.removed)
    }
  }

  override fun statementsOf(resource: IRI, context: IRI): Model = store.resource(resource, GraphScope.Contexts(listOf(context)))

  override fun applyRecord(record: ChangeRecord, live: Boolean) {
    val change = when (val c = record.change) {
      is ChangeRecord.Change.Data -> GraphChange.Delta(c.context, c.added, c.removed)
      is ChangeRecord.Change.ContextRemoved -> GraphChange.DropContext(c.context)
      is ChangeRecord.Change.Start, is ChangeRecord.Change.Handover -> null
    }
    val receipt = store.apply(record.sequence, change) ?: return
    // R2: the store applied every record before this one with its sequence, so it holds the state
    // the record was computed against, and changes exactly as the record says.
    check(!live || (receipt.added == record.added && receipt.removed == record.removed)) {
      "pod $podId applied record ${record.sequence} as $receipt, not as the record says"
    }
  }

  /** Read as it is streamed: a store holds each quad once, so no set of them is built. */
  override fun state(): StateHash = store.select(ALL_QUADS, GraphScope.AllContexts) { rows ->
    StateHash.EMPTY.plus(
      (rows as Iterable<BindingSet>).asSequence().map { row ->
        values.createStatement(
          row.getValue("s") as Resource,
          row.getValue("p") as IRI,
          row.getValue("o"),
          row.getValue("g") as Resource,
        )
      }.asIterable(),
    )
  }

  override fun discard() {
    state.atHead = false
  }

  private companion object {
    val values: SimpleValueFactory = SimpleValueFactory.getInstance()

    /**
     * Every quad written to the pod, each in its context, none the store infers: the journal's hash
     * counts written quads alone. Generous, since a pod may be large.
     */
    val ALL_QUADS = SparqlRead(
      "SELECT ?s ?p ?o ?g WHERE { GRAPH ?g { ?s ?p ?o } }",
      Duration.ofMinutes(10),
      includeInferred = false,
    )
  }
}
