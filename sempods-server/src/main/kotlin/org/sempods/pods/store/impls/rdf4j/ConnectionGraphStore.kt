package org.sempods.pods.store.impls.rdf4j

import org.eclipse.rdf4j.common.transaction.IsolationLevels
import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Model
import org.eclipse.rdf4j.model.Resource
import org.eclipse.rdf4j.model.Statement
import org.eclipse.rdf4j.model.impl.LinkedHashModel
import org.eclipse.rdf4j.model.vocabulary.RDF
import org.eclipse.rdf4j.query.GraphQueryResult
import org.eclipse.rdf4j.query.Query
import org.eclipse.rdf4j.query.QueryLanguage
import org.eclipse.rdf4j.query.TupleQueryResult
import org.eclipse.rdf4j.query.impl.SimpleDataset
import org.eclipse.rdf4j.repository.RepositoryConnection
import org.sempods.pods.store.spi.CommitReceipt
import org.sempods.pods.store.spi.GraphChange
import org.sempods.pods.store.spi.GraphScope
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.pods.store.spi.SparqlRead

/**
 * [PodGraphStore] over an RDF4J connection that exposes one pod's statements and no other pod's.
 * The in-memory store holds exactly one pod, and a connection from the deprecated `PodConnections`
 * promises the same.
 *
 * So [GraphScope.AllContexts] reads the whole connection, and a query's own `FROM` and `FROM NAMED`
 * apply within it. [GraphScope.Contexts] becomes the query's `Dataset`, which RDF4J lets win over
 * the query's own dataset clause.
 *
 * A [commit] is one `SNAPSHOT` transaction on the connection, so a reader sees it whole or not at
 * all. Inside it the store checks each statement of a delta against what it holds, which makes the
 * receipt net against the store.
 */
internal abstract class ConnectionGraphStore : PodGraphStore {

  /** Runs [block] with a connection to the pod's statements, and closes it when [block] returns. */
  protected abstract fun <T> withConnection(block: (RepositoryConnection) -> T): T

  override fun resource(subject: IRI, scope: GraphScope): Model = withConnection { conn ->
    LinkedHashModel().also { model ->
      conn.getStatements(subject, null, null, false, *scope.contextIds()).use { it.forEach(model::add) }
    }
  }

  override fun exists(subject: IRI, types: Set<IRI>?, scope: GraphScope): Boolean = withConnection { conn ->
    val contexts = scope.contextIds()
    when (types) {
      null -> conn.hasStatement(subject, null, null, false, *contexts)
      // One read of the subject's types, so a commit between two checks cannot hide both.
      else -> conn.getStatements(subject, RDF.TYPE, null, false, *contexts).use { held -> held.any { it.`object` in types } }
    }
  }

  override fun referencing(target: IRI, context: IRI): Set<IRI> = withConnection { conn ->
    conn.getStatements(null, null, target, false, context).use { statements ->
      statements.filter { it.predicate != RDF.TYPE }.mapNotNullTo(mutableSetOf()) { it.subject as? IRI }
    }
  }

  override fun <T> select(query: SparqlRead, scope: GraphScope, result: (TupleQueryResult) -> T): T =
    withConnection { conn ->
      conn.prepareTupleQuery(QueryLanguage.SPARQL, query.text).limitedTo(query, scope).evaluate().use(result)
    }

  override fun ask(query: SparqlRead, scope: GraphScope): Boolean = withConnection { conn ->
    conn.prepareBooleanQuery(QueryLanguage.SPARQL, query.text).limitedTo(query, scope).evaluate()
  }

  override fun <T> construct(query: SparqlRead, scope: GraphScope, result: (GraphQueryResult) -> T): T =
    withConnection { conn ->
      conn.prepareGraphQuery(QueryLanguage.SPARQL, query.text).limitedTo(query, scope).evaluate().use(result)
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
  protected open fun beforeCommit(conn: RepositoryConnection, receipt: CommitReceipt): () -> Unit = {}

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

  private fun GraphScope.contextIds(): Array<Resource> = when (this) {
    GraphScope.AllContexts -> emptyArray()
    is GraphScope.Contexts -> contexts.toTypedArray()
  }

  private fun <Q : Query> Q.limitedTo(query: SparqlRead, scope: GraphScope): Q = apply {
    // Whole seconds, rounded up: RDF4J reads zero as no limit at all.
    maxExecutionTime = ((query.timeout.toMillis() + 999) / 1000).coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
    if (scope is GraphScope.Contexts) {
      dataset = SimpleDataset().apply {
        scope.contexts.forEach { context ->
          addDefaultGraph(context)
          addNamedGraph(context)
        }
      }
    }
    query.bindings.forEach { (name, value) -> setBinding(name, value) }
  }
}
