package org.sempods.pods.store.impls.rdf4j

import org.eclipse.rdf4j.common.transaction.IsolationLevels
import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Model
import org.eclipse.rdf4j.model.Resource
import org.eclipse.rdf4j.model.Statement
import org.eclipse.rdf4j.model.impl.LinkedHashModel
import org.eclipse.rdf4j.model.vocabulary.RDF
import org.eclipse.rdf4j.query.Dataset
import org.eclipse.rdf4j.query.GraphQueryResult
import org.eclipse.rdf4j.query.Query
import org.eclipse.rdf4j.query.QueryLanguage
import org.eclipse.rdf4j.query.TupleQueryResult
import org.eclipse.rdf4j.query.impl.SimpleDataset
import org.eclipse.rdf4j.repository.Repository
import org.eclipse.rdf4j.repository.RepositoryConnection
import org.eclipse.rdf4j.repository.sail.SailRepository
import org.eclipse.rdf4j.sail.memory.MemoryStore
import org.sempods.pods.store.spi.CommitReceipt
import org.sempods.pods.store.spi.GraphChange
import org.sempods.pods.store.spi.GraphScope
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.pods.store.spi.SparqlRead

/**
 * [PodGraphStore] over an RDF4J connection that holds one pod: a repository per pod, in memory, on
 * disk or remote. A subclass names the connection in [withConnection]. A repository that holds many
 * pods builds on [SharedConnectionGraphStore] instead.
 *
 * [GraphScope.AllContexts] reads the whole connection, and a query's own `FROM` and `FROM NAMED`
 * apply within it. [GraphScope.Contexts] becomes the query's `Dataset`, which RDF4J lets win over
 * the query's own dataset clause.
 *
 * A [commit] is one `SNAPSHOT` transaction on the connection, so a reader sees it whole or not at
 * all. Inside it the store checks each statement of a delta against what it holds, which makes the
 * receipt net against the store. The contract holds where the repository keeps that isolation; a
 * repository that applies a transaction later, or on another replica, does not meet it.
 */
abstract class ConnectionGraphStore : PodGraphStore {

  /** Runs [block] with a connection to the pod's statements, and closes it when [block] returns. */
  protected abstract fun <T> withConnection(block: (RepositoryConnection) -> T): T

  override fun resource(subject: IRI, scope: GraphScope): Model = withConnection { conn ->
    conn.inScope(scope, nothing = LinkedHashModel()) { contexts ->
      LinkedHashModel().also { model ->
        conn.getStatements(subject, null, null, false, *contexts).use { it.forEach(model::add) }
      }
    }
  }

  override fun exists(subject: IRI, types: Set<IRI>?, scope: GraphScope): Boolean = withConnection { conn ->
    conn.inScope(scope, nothing = false) { contexts ->
      when (types) {
        null -> conn.hasStatement(subject, null, null, false, *contexts)
        // One read of the subject's types, so a commit between two checks cannot hide both.
        else -> conn.getStatements(subject, RDF.TYPE, null, false, *contexts).use { held -> held.any { it.`object` in types } }
      }
    }
  }

  override fun referencing(target: IRI, context: IRI): Set<IRI> = withConnection { conn ->
    conn.inScope(GraphScope.Contexts(listOf(context)), nothing = emptySet()) { contexts ->
      conn.getStatements(null, null, target, false, *contexts).use { statements ->
        statements.filter { it.predicate != RDF.TYPE }.mapNotNullTo(mutableSetOf()) { it.subject as? IRI }
      }
    }
  }

  override fun <T> select(query: SparqlRead, scope: GraphScope, result: (TupleQueryResult) -> T): T =
    withConnection { conn ->
      conn.queryIn(query, scope, { it.prepareTupleQuery(QueryLanguage.SPARQL, query.text) }) { it.evaluate().use(result) }
    }

  override fun ask(query: SparqlRead, scope: GraphScope): Boolean = withConnection { conn ->
    conn.queryIn(query, scope, { it.prepareBooleanQuery(QueryLanguage.SPARQL, query.text) }) { it.evaluate() }
  }

  override fun <T> construct(query: SparqlRead, scope: GraphScope, result: (GraphQueryResult) -> T): T =
    withConnection { conn ->
      conn.queryIn(query, scope, { it.prepareGraphQuery(QueryLanguage.SPARQL, query.text) }) { it.evaluate().use(result) }
    }

  override fun commit(change: GraphChange): CommitReceipt = withConnection { conn ->
    conn.begin(IsolationLevels.SNAPSHOT)
    val (receipt, afterCommit) = try {
      val receipt = apply(conn, change)
      if (!receipt.changed) {
        conn.rollback()
        return@withConnection receipt
      }
      receipt to beforeCommit(conn, receipt)
    } catch (e: Exception) {
      if (conn.isActive) conn.rollback()
      throw e
    }
    conn.commit()
    afterCommit()
    receipt
  }

  /**
   * Runs in the transaction of a [commit] that changed the store, before it commits, so a failure
   * here rolls the change back. What it answers runs after the commit, on the same connection.
   * Nothing, by default.
   */
  internal open fun beforeCommit(conn: RepositoryConnection, receipt: CommitReceipt): () -> Unit = {}

  /**
   * The graphs of [conn] that a read in [scope] reaches. [query] is the text of a SPARQL read, and
   * `null` for a read of statements. The whole connection, by default: it holds this pod alone.
   */
  internal open fun reach(conn: RepositoryConnection, scope: GraphScope, query: String?): Reach = when (scope) {
    GraphScope.AllContexts -> Reach.Connection
    is GraphScope.Contexts -> Reach.Graphs(defaultGraphs = scope.contexts, namedGraphs = scope.contexts)
  }

  /** What a read reaches of a connection. */
  internal sealed interface Reach {

    /** The whole connection; a query's own dataset clause applies within it. */
    data object Connection : Reach

    /** No graph: the read reads nothing, and the store is not asked. */
    data object NoGraph : Reach

    /**
     * These graphs, as a query's dataset: [defaultGraphs] make up its default graph, and
     * [namedGraphs] are its named graphs. At least one of them is not empty, because RDF4J reads a
     * dataset with neither as the whole store.
     */
    class Graphs(val defaultGraphs: Set<IRI>, val namedGraphs: Set<IRI>) : Reach {
      init {
        require(defaultGraphs.isNotEmpty() || namedGraphs.isNotEmpty()) { "a dataset without graphs reads the whole store" }
      }

      fun dataset(): Dataset {
        // Not in `SimpleDataset().apply { }`: there `defaultGraphs` is the new dataset's own, empty.
        val dataset = SimpleDataset()
        defaultGraphs.forEach(dataset::addDefaultGraph)
        namedGraphs.forEach(dataset::addNamedGraph)
        return dataset
      }
    }
  }

  /** Applies [change] inside [conn]'s open transaction and answers what it changed. */
  private fun apply(conn: RepositoryConnection, change: GraphChange): CommitReceipt = when (change) {
    is GraphChange.Delta -> {
      val removed = change.removed.filterTo(LinkedHashModel()) { conn.holds(it) }
      val added = change.added.filterNotTo(LinkedHashModel()) { conn.holds(it) }
      conn.remove(removed)
      conn.add(added)
      CommitReceipt(added = added, removed = removed)
    }
    is GraphChange.DropContext -> {
      val removed = LinkedHashModel()
      conn.getStatements(null, null, null, false, change.context).use { it.forEach(removed::add) }
      conn.clear(change.context)
      CommitReceipt(added = LinkedHashModel(), removed = removed)
    }
  }

  private fun RepositoryConnection.holds(st: Statement): Boolean =
    hasStatement(st.subject, st.predicate, st.`object`, false, st.context)

  /**
   * Runs [read] with the contexts a statement read in [scope] names to RDF4J, none for the whole
   * connection, or answers [nothing] when [scope] reaches no graph.
   */
  private inline fun <T> RepositoryConnection.inScope(scope: GraphScope, nothing: T, read: (Array<Resource>) -> T): T =
    when (val reach = reach(this, scope, query = null)) {
      Reach.Connection -> read(emptyArray())
      Reach.NoGraph -> nothing
      is Reach.Graphs -> read((reach.defaultGraphs + reach.namedGraphs).toTypedArray())
    }

  /**
   * Prepares [query] with [prepareOn] on what [scope] reaches and hands it to [evaluate]. A scope
   * that reaches no graph runs it on an empty repository, so its result has the query's shape and
   * no rows.
   */
  private inline fun <Q : Query, T> RepositoryConnection.queryIn(
    query: SparqlRead,
    scope: GraphScope,
    prepareOn: (RepositoryConnection) -> Q,
    evaluate: (Q) -> T,
  ): T = when (val reach = reach(this, scope, query.text)) {
    Reach.Connection -> evaluate(prepareOn(this).limitedTo(query, within = null))
    Reach.NoGraph -> nothingAtAll.connection.use { empty -> evaluate(prepareOn(empty).limitedTo(query, within = null)) }
    is Reach.Graphs -> evaluate(prepareOn(this).limitedTo(query, reach.dataset()))
  }

  /** [query]'s time limit and bindings, and [within] as its dataset unless that is `null`. */
  private fun <Q : Query> Q.limitedTo(query: SparqlRead, within: Dataset?): Q = apply {
    // Whole seconds, rounded up: RDF4J reads zero as no limit at all.
    maxExecutionTime = ((query.timeout.toMillis() + 999) / 1000).coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
    if (within != null) dataset = within
    query.bindings.forEach { (name, value) -> setBinding(name, value) }
  }

  private companion object {
    /** Where a read that reaches no graph runs: never written, so every query finds nothing. */
    val nothingAtAll: Repository by lazy { SailRepository(MemoryStore()).apply { init() } }
  }
}
