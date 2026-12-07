package org.sempods.pods.store.impls.rdf4j

import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Model
import org.eclipse.rdf4j.model.Resource
import org.eclipse.rdf4j.model.impl.LinkedHashModel
import org.eclipse.rdf4j.model.vocabulary.RDF
import org.eclipse.rdf4j.query.GraphQueryResult
import org.eclipse.rdf4j.query.Query
import org.eclipse.rdf4j.query.QueryLanguage
import org.eclipse.rdf4j.query.TupleQueryResult
import org.eclipse.rdf4j.query.impl.SimpleDataset
import org.eclipse.rdf4j.repository.RepositoryConnection
import org.sempods.pods.store.spi.GraphScope
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.pods.store.spi.SparqlRead

/**
 * [PodGraphStore]'s reads over an RDF4J connection that exposes one pod's statements and no other
 * pod's. The in-memory store holds exactly one pod, and a connection from the deprecated
 * `PodConnections` promises the same.
 *
 * So [GraphScope.AllContexts] reads the whole connection, and a query's own `FROM` and `FROM NAMED`
 * apply within it. [GraphScope.Contexts] becomes the query's `Dataset`, which RDF4J lets win over
 * the query's own dataset clause.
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
      else -> types.any { type -> conn.hasStatement(subject, RDF.TYPE, type, false, *contexts) }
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
