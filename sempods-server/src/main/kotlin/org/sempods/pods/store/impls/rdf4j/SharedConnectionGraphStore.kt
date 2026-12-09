package org.sempods.pods.store.impls.rdf4j

import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.query.QueryLanguage
import org.eclipse.rdf4j.query.parser.QueryParserUtil
import org.eclipse.rdf4j.repository.RepositoryConnection
import org.sempods.pods.contexts.ContextPathRules
import org.sempods.pods.store.spi.CommitReceipt
import org.sempods.pods.store.spi.GraphChange
import org.sempods.pods.store.spi.GraphScope
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.spec.PodRef

/**
 * [PodGraphStore] of [pod] over an RDF4J connection that holds many pods, a shared SPARQL store
 * say. A subclass names the connection in [withConnection]. Each context is a graph of the store,
 * under its own IRI.
 *
 * The pod's contexts are the graphs under `{pod}/_system/contexts/`
 * ([`SPS-CTX-004`](https://github.com/sempods/sempods-spec/blob/main/spec/core/contexts.md#SPS-CTX-004)),
 * so the pod's IRI alone keeps the pods apart: no list of contexts is asked for that
 * ([ContextPathRules.isContextOf]). Every read stays within the pod's contexts:
 * - [GraphScope.AllContexts] reads the contexts [podContexts] lists. A query's own `FROM` and
 *   `FROM NAMED` narrow within the pod: a graph they name that is not the pod's is dropped.
 * - [GraphScope.Contexts] reads those of its contexts that are the pod's, and wins over the query's
 *   own dataset clause, as in [ConnectionGraphStore].
 * - A read that reaches no context of the pod does not ask the store. A SPARQL read answers as an
 *   empty store would.
 *
 * Each SPARQL read sends its dataset with the query, so `GRAPH <iri>` in the query reaches the pod's
 * contexts alone, and the store's default graph is never read.
 *
 * A [commit] to a graph that is not the pod's context is refused before the store is asked.
 * Otherwise it commits as [ConnectionGraphStore] does, under the same condition on the repository's
 * isolation.
 */
abstract class SharedConnectionGraphStore(pod: PodRef) : ConnectionGraphStore() {

  private val podBaseUrl = "${pod.uri}/"

  /**
   * The graphs a read of [GraphScope.AllContexts] reads, of which the store keeps the pod's contexts
   * alone. By default the connection's context IDs: that lists every graph of the store, so a store
   * that can list one pod's graphs, or keeps a catalogue of them, overrides it.
   */
  protected open fun podContexts(conn: RepositoryConnection): Set<IRI> =
    conn.contextIDs.use { ids -> ids.filterIsInstance<IRI>().ofPod() }

  override fun commit(change: GraphChange): CommitReceipt {
    require(change.context.isOfPod()) { "${change.context} is not a context of this pod" }
    return super.commit(change)
  }

  final override fun reach(conn: RepositoryConnection, scope: GraphScope, query: String?): Reach = when (scope) {
    is GraphScope.Contexts -> scope.contexts.ofPod().let { graphs(it, it) }
    GraphScope.AllContexts -> when (val clause = query?.let(::datasetClause)) {
      null -> podContexts(conn).ofPod().let { graphs(it, it) }
      else -> graphs(clause.defaultGraphs.ofPod(), clause.namedGraphs.ofPod())
    }
  }

  private fun graphs(defaultGraphs: Set<IRI>, namedGraphs: Set<IRI>): Reach =
    if (defaultGraphs.isEmpty() && namedGraphs.isEmpty()) Reach.NoGraph else Reach.Graphs(defaultGraphs, namedGraphs)

  private fun IRI.isOfPod(): Boolean = ContextPathRules.isContextOf(podBaseUrl, stringValue())

  private fun Collection<IRI>.ofPod(): Set<IRI> = filterTo(LinkedHashSet()) { it.isOfPod() }

  /** The `FROM` and `FROM NAMED` of [query], or `null` when it has neither. */
  private fun datasetClause(query: String) = QueryParserUtil.parseQuery(QueryLanguage.SPARQL, query, null).dataset
}
