package org.sempods.pods.store

import org.eclipse.rdf4j.common.iteration.CloseableIteration
import org.eclipse.rdf4j.common.iteration.CloseableIteratorIteration
import org.eclipse.rdf4j.common.order.StatementOrder
import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Resource
import org.eclipse.rdf4j.model.Statement
import org.eclipse.rdf4j.model.Value
import org.eclipse.rdf4j.model.ValueFactory
import org.eclipse.rdf4j.query.BindingSet
import org.eclipse.rdf4j.query.Dataset
import org.eclipse.rdf4j.query.algebra.QueryRoot
import org.eclipse.rdf4j.query.algebra.TupleExpr
import org.eclipse.rdf4j.query.algebra.evaluation.TripleSource
import org.eclipse.rdf4j.query.algebra.evaluation.impl.DefaultEvaluationStrategy
import org.eclipse.rdf4j.repository.RepositoryConnection
import org.eclipse.rdf4j.repository.sail.SailRepository
import org.eclipse.rdf4j.sail.Sail
import org.eclipse.rdf4j.sail.SailConnection
import org.eclipse.rdf4j.sail.helpers.SailConnectionWrapper
import org.eclipse.rdf4j.sail.helpers.SailWrapper
import org.sempods.pods.store.impls.rdf4j.ConnectionGraphStore
import org.sempods.pods.store.impls.rdf4j.ConnectionGraphStore.WholeConnection
import org.sempods.pods.store.spi.CommitReceipt
import org.sempods.pods.store.spi.GraphChange
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.pods.store.spi.PodGraphStores
import org.sempods.spec.PodRef

/**
 * A store that holds many pods, the way a shared triple store would: each pod context lives in one
 * or more internal graphs of [base], and graphs no pod owns (metadata) sit beside them.
 *
 * Each pod reads through a view of [base] that exposes its own internal graphs alone, under its
 * context IRIs. Queries are evaluated over that view, so nothing of the query text is rewritten —
 * a `FROM NAMED` naming another pod's context, or an internal graph, names nothing here.
 *
 * It serves reads only: a commit, a create and a drop fail.
 *
 * @param graphs per pod name: each context IRI and the internal graphs that hold it.
 */
class SharedStorePodGraphStores(
  private val base: Sail,
  private val graphs: Map<String, Map<IRI, Set<IRI>>>,
) : PodGraphStores {

  override fun forPod(pod: PodRef): PodGraphStore? {
    val contexts = graphs[pod.name] ?: return null
    val view = SailRepository(PodView(base, contexts)).apply { init() }
    return object : ConnectionGraphStore(WholeConnection) {
      override fun <T> withConnection(block: (RepositoryConnection) -> T): T = view.connection.use(block)
      override fun commit(change: GraphChange): CommitReceipt = throw UnsupportedOperationException("the shared store serves reads only")
    }
  }

  override fun create(pod: PodRef) = throw UnsupportedOperationException("the shared store serves reads only")

  override fun drop(pod: PodRef) = throw UnsupportedOperationException("the shared store serves reads only")

  /** [base] as one pod sees it. Initialising or shutting the view down leaves [base] alone. */
  private class PodView(base: Sail, private val contexts: Map<IRI, Set<IRI>>) : SailWrapper(base) {
    override fun init() = Unit
    override fun shutDown() = Unit
    override fun getConnection(): SailConnection = PodViewConnection(baseSail.connection, baseSail.valueFactory, contexts)
  }

  private class PodViewConnection(
    base: SailConnection,
    private val vf: ValueFactory,
    private val contexts: Map<IRI, Set<IRI>>,
  ) : SailConnectionWrapper(base) {

    private val contextOf: Map<IRI, IRI> = contexts.flatMap { (context, internal) -> internal.map { it to context } }.toMap()

    /**
     * The pod's statements matching the pattern, in its contexts. No context means all of the
     * pod's; a context the pod does not have, or the default graph, holds nothing. A triple that two
     * internal graphs of one context both hold is one statement of that context.
     */
    private fun read(subj: Resource?, pred: IRI?, obj: Value?, requested: Array<out Resource?>): List<Statement> {
      val internal = if (requested.isEmpty()) contextOf.keys else requested.flatMap { contexts[it as? IRI].orEmpty() }
      if (internal.isEmpty()) return emptyList()
      return wrappedConnection.getStatements(subj, pred, obj, false, *internal.toTypedArray()).use { statements ->
        statements.asSequence()
          .map { vf.createStatement(it.subject, it.predicate, it.`object`, contextOf.getValue(it.context as IRI)) }
          .distinct()
          .toList()
      }
    }

    private val source = object : TripleSource {
      override fun getStatements(subj: Resource?, pred: IRI?, obj: Value?, vararg contexts: Resource?): CloseableIteration<out Statement> =
        CloseableIteratorIteration(read(subj, pred, obj, contexts).iterator())

      override fun getContextIDs(): CloseableIteration<out Resource> = CloseableIteratorIteration(contexts.keys.iterator())

      override fun getValueFactory(): ValueFactory = vf
    }

    override fun evaluate(tupleExpr: TupleExpr, dataset: Dataset?, bindings: BindingSet, includeInferred: Boolean): CloseableIteration<out BindingSet> =
      DefaultEvaluationStrategy(source, dataset, null).evaluate(QueryRoot(tupleExpr.clone()), bindings)

    override fun getStatements(subj: Resource?, pred: IRI?, obj: Value?, includeInferred: Boolean, vararg contexts: Resource?): CloseableIteration<out Statement> =
      CloseableIteratorIteration(read(subj, pred, obj, contexts).iterator())

    override fun getStatements(order: StatementOrder?, subj: Resource?, pred: IRI?, obj: Value?, includeInferred: Boolean, vararg contexts: Resource?): CloseableIteration<out Statement> =
      throw UnsupportedOperationException("the view serves no ordered reads")

    override fun hasStatement(subj: Resource?, pred: IRI?, obj: Value?, includeInferred: Boolean, vararg contexts: Resource?): Boolean =
      read(subj, pred, obj, contexts).isNotEmpty()

    override fun getContextIDs(): CloseableIteration<out Resource> = CloseableIteratorIteration(contexts.keys.iterator())

    override fun size(vararg contexts: Resource?): Long = read(null, null, null, contexts).size.toLong()

    override fun size(context: Resource?): Long = read(null, null, null, arrayOf(context)).size.toLong()
  }
}
