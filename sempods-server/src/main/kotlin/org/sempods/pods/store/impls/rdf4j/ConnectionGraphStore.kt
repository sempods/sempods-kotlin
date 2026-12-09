package org.sempods.pods.store.impls.rdf4j

import org.eclipse.rdf4j.common.transaction.IsolationLevels
import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Literal
import org.eclipse.rdf4j.model.Model
import org.eclipse.rdf4j.model.Resource
import org.eclipse.rdf4j.model.Statement
import org.eclipse.rdf4j.model.Value
import org.eclipse.rdf4j.model.impl.LinkedHashModel
import org.eclipse.rdf4j.model.impl.SimpleValueFactory
import org.eclipse.rdf4j.model.vocabulary.RDF
import org.eclipse.rdf4j.query.Dataset
import org.eclipse.rdf4j.query.GraphQueryResult
import org.eclipse.rdf4j.query.Query
import org.eclipse.rdf4j.query.QueryLanguage
import org.eclipse.rdf4j.query.TupleQueryResult
import org.eclipse.rdf4j.query.algebra.evaluation.ValueExprEvaluationException
import org.eclipse.rdf4j.query.algebra.evaluation.util.QueryEvaluationUtil
import org.eclipse.rdf4j.query.impl.SimpleDataset
import org.eclipse.rdf4j.query.parser.QueryParserUtil
import org.eclipse.rdf4j.repository.Repository
import org.eclipse.rdf4j.repository.RepositoryConnection
import org.eclipse.rdf4j.repository.sail.SailRepository
import org.eclipse.rdf4j.rio.helpers.NTriplesUtil
import org.eclipse.rdf4j.sail.memory.MemoryStore
import org.sempods.pods.contexts.ContextPathRules
import org.sempods.pods.store.spi.CommitReceipt
import org.sempods.pods.store.spi.GraphChange
import org.sempods.pods.store.spi.GraphScope
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.pods.store.spi.SparqlRead
import org.sempods.spec.PodRef

/**
 * [PodGraphStore] of one pod over an RDF4J connection: a repository per pod, or one that holds many
 * pods. A subclass names the connection in [withConnection]. Each context is a graph of the
 * connection, under its own IRI.
 *
 * The pod's contexts are the graphs under `{pod}/_system/contexts/`
 * ([`SPS-CTX-004`](https://github.com/sempods/sempods-spec/blob/main/spec/core/contexts.md#SPS-CTX-004)),
 * so the pod's IRI alone keeps it apart from every other pod the connection holds
 * ([ContextPathRules.isContextOf]). Every read stays within the pod's contexts:
 * - [GraphScope.AllContexts] reads the contexts [podContexts] lists. A query's own `FROM` and
 *   `FROM NAMED` narrow within those: a graph they name that is not among them is dropped.
 * - [GraphScope.Contexts] reads those of its contexts that are the pod's, and becomes the query's
 *   `Dataset`, which RDF4J lets win over the query's own dataset clause.
 * - A read that reaches no context of the pod reads nothing from the store, and one whose scope
 *   names no context of the pod takes no connection. A SPARQL read answers as an empty store would.
 *
 * Each SPARQL read sends its dataset with the query, so `GRAPH <iri>` in the query reaches the pod's
 * contexts alone, and the connection's default graph is never read.
 *
 * RDF4J's statement API does all of it, except over a connection that sends its queries on as text
 * ([RepositoryConnection.isQueryTextTransport]): RDF4J's `SPARQLRepository`, to a SPARQL 1.1
 * Protocol store, also behind a wrapper. There three reads are SPARQL text that names its graphs. A
 * resource read and what a dropped context held are, because there the statement API sends a read's
 * contexts as default graphs alone and loses the graph each statement is in, and reads the default
 * graph alone when a read names no context. The check a commit makes is, because there the
 * statement API asks the store once per statement.
 *
 * A [commit] to a graph that is not the pod's context is refused before the store is asked.
 * Otherwise it is one `SNAPSHOT` transaction on the connection. Inside it the store is asked which
 * statements of a delta it holds, so the receipt is net against the store: over SPARQL text, one
 * query per 500 statements. The change goes out when the transaction commits, over SPARQL 1.1
 * Protocol as one update request. The contract holds where the store hides a request from its
 * readers until it is applied whole, and reads what was last written to it. A store that applies a
 * write later, or answers reads from a replica that lags, does not meet it. Over SPARQL 1.1
 * Protocol the endpoint also answers with the statements written to it alone: RDF4J's client
 * cannot ask it to leave out statements it infers, and a commit would take one of those for a
 * statement it holds.
 */
abstract class ConnectionGraphStore private constructor(
  /** `{pod}/`, or `null` where the connection holds this pod alone under contexts of any shape. */
  private val podBaseUrl: String?,
) : PodGraphStore {

  /** The store of [pod]. */
  constructor(pod: PodRef) : this(podBaseUrl = "${pod.uri}/")

  /**
   * A store over a connection that holds one pod alone, under contexts of any shape:
   * [GraphScope.AllContexts] reads the whole connection, and a commit may name any context. For the
   * server's in-memory store and the 0.3 adapter, whose tests and seeds still write contexts outside
   * the namespace. It takes [WholeConnection] rather than nothing, so a Java subclass whose
   * constructor calls no `super(…)` does not land here.
   */
  internal constructor(@Suppress("UNUSED_PARAMETER") whole: WholeConnection) : this(podBaseUrl = null)

  /** Names the store over a connection that holds one pod alone. */
  internal object WholeConnection

  /** Runs [block] with a connection to the pod's statements, and closes it when [block] returns. */
  protected abstract fun <T> withConnection(block: (RepositoryConnection) -> T): T

  /**
   * The graphs a read of [GraphScope.AllContexts] reads, of which the store keeps the pod's contexts
   * alone. By default the connection's context IDs. On a connection that holds many pods that lists
   * every graph of the store, so a store that can list one pod's graphs, or keeps a catalogue of
   * them, overrides it.
   */
  protected open fun podContexts(conn: RepositoryConnection): Set<IRI> =
    conn.contextIDs.use { ids -> ids.filterIsInstance<IRI>().ofPod() }

  override fun resource(subject: IRI, scope: GraphScope): Model =
    inScope(scope, nothing = LinkedHashModel()) { conn, contexts ->
      when {
        conn.isQueryTextTransport -> conn.statementsAbout(subject, contexts)
        else -> LinkedHashModel().also { model ->
          conn.getStatements(subject, null, null, false, *contexts).use { it.forEach(model::add) }
        }
      }
    }

  override fun exists(subject: IRI, types: Set<IRI>?, scope: GraphScope): Boolean =
    inScope(scope, nothing = false) { conn, contexts ->
      when {
        // RDF4J's SPARQL client asks the default graph alone when a read names no graph.
        conn.isQueryTextTransport && contexts.isEmpty() ->
          conn.statementsAbout(subject, contexts).let { held -> held.any { types == null || it.predicate == RDF.TYPE && it.`object` in types } }
        types == null -> conn.hasStatement(subject, null, null, false, *contexts)
        // One read of the subject's types, so a commit between two checks cannot hide both.
        else -> conn.getStatements(subject, RDF.TYPE, null, false, *contexts).use { held -> held.any { it.`object` in types } }
      }
    }

  override fun referencing(target: IRI, context: IRI): Set<IRI> =
    inScope(GraphScope.Contexts(listOf(context)), nothing = emptySet()) { conn, contexts ->
      conn.getStatements(null, null, target, false, *contexts).use { statements ->
        statements.filter { it.predicate != RDF.TYPE }.mapNotNullTo(mutableSetOf()) { it.subject as? IRI }
      }
    }

  override fun <T> select(query: SparqlRead, scope: GraphScope, result: (TupleQueryResult) -> T): T =
    queryIn(query, scope, { it.prepareTupleQuery(QueryLanguage.SPARQL, query.text) }) { it.evaluate().use(result) }

  override fun ask(query: SparqlRead, scope: GraphScope): Boolean =
    queryIn(query, scope, { it.prepareBooleanQuery(QueryLanguage.SPARQL, query.text) }) { it.evaluate() }

  override fun <T> construct(query: SparqlRead, scope: GraphScope, result: (GraphQueryResult) -> T): T =
    queryIn(query, scope, { it.prepareGraphQuery(QueryLanguage.SPARQL, query.text) }) { it.evaluate().use(result) }

  override fun commit(change: GraphChange): CommitReceipt {
    require(change.context.isOfPod()) { "${change.context} is not a context of this pod" }
    return withConnection { conn ->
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
  }

  /**
   * Runs in the transaction of a [commit] that changed the store, before it commits, so a failure
   * here rolls the change back. What it answers runs after the commit, on the same connection.
   * Nothing, by default.
   */
  internal open fun beforeCommit(conn: RepositoryConnection, receipt: CommitReceipt): () -> Unit = {}

  /**
   * The graphs of [conn] that a read in [scope] reaches. [query] is the text of a SPARQL read, and
   * `null` for a read of statements.
   */
  private fun reach(conn: RepositoryConnection, scope: GraphScope, query: String?): Reach = when (scope) {
    is GraphScope.Contexts -> scope.contexts.ofPod().let { graphs(it, it) }
    GraphScope.AllContexts -> when {
      podBaseUrl == null -> Reach.Connection
      else -> when (val clause = query?.let(::datasetClause)) {
        null -> podContexts(conn).ofPod().let { graphs(it, it) }
        else -> {
          val listed = podContexts(conn).ofPod()
          graphs(clause.defaultGraphs.filterTo(LinkedHashSet()) { it in listed }, clause.namedGraphs.filterTo(LinkedHashSet()) { it in listed })
        }
      }
    }
  }

  private fun graphs(defaultGraphs: Set<IRI>, namedGraphs: Set<IRI>): Reach =
    if (defaultGraphs.isEmpty() && namedGraphs.isEmpty()) Reach.NoGraph else Reach.Graphs(defaultGraphs, namedGraphs)

  private fun IRI.isOfPod(): Boolean = podBaseUrl == null || ContextPathRules.isContextOf(podBaseUrl, stringValue())

  /** Whether this scope names its contexts and none of them is the pod's, which needs no connection to tell. */
  private fun GraphScope.namesNoContextOfPod(): Boolean = this is GraphScope.Contexts && contexts.none { it.isOfPod() }

  private fun Collection<IRI>.ofPod(): Set<IRI> = filterTo(LinkedHashSet()) { it.isOfPod() }

  /** The `FROM` and `FROM NAMED` of [query], or `null` when it has neither. */
  private fun datasetClause(query: String) = QueryParserUtil.parseQuery(QueryLanguage.SPARQL, query, null).dataset

  /** What a read reaches of a connection. */
  private sealed interface Reach {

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
        // Otherwise RDF4J fills a side left empty here from the query's own `FROM` or `FROM NAMED`,
        // which may name a graph of another pod.
        dataset.isExplicitReadDataset = true
        return dataset
      }
    }
  }

  /**
   * Applies [change] inside [conn]'s open transaction and answers what it changed. The writes go
   * through the connection's transaction, which a SPARQL 1.1 Protocol connection keeps until
   * [commit] and then sends as one request, so a rollback still discards them.
   */
  private fun apply(conn: RepositoryConnection, change: GraphChange): CommitReceipt = when (change) {
    is GraphChange.Delta -> {
      val held = when {
        conn.isQueryTextTransport -> conn.held(change.context, change.added + change.removed)
        else -> (change.added + change.removed).filterTo(HashSet()) { conn.holds(it) }
      }
      val removed = change.removed.filterTo(LinkedHashModel()) { it in held }
      // A store that matches a literal by its value, as TDB2 does, finds a removal and an addition
      // that write one value two ways in the one statement it holds. The removal goes first, so the
      // addition goes too, or the value is gone.
      val added = change.added.filterNotTo(LinkedHashModel()) { it in held && !(conn.isQueryTextTransport && removed.holdsAnotherFormOf(it)) }
      conn.remove(removed)
      conn.add(added)
      CommitReceipt(added = added, removed = removed)
    }
    is GraphChange.DropContext -> {
      val removed = when {
        conn.isQueryTextTransport -> conn.statementsIn(change.context)
        else -> LinkedHashModel().also { model ->
          conn.getStatements(null, null, null, false, change.context).use { it.forEach(model::add) }
        }
      }
      conn.clear(change.context)
      CommitReceipt(added = LinkedHashModel(), removed = removed)
    }
  }

  private fun RepositoryConnection.holds(st: Statement): Boolean =
    hasStatement(st.subject, st.predicate, st.`object`, false, st.context)

  /**
   * Which of [statements], all in [context], the store holds: one query per [HELD_PER_QUERY]
   * statements rather than one per statement. Each answer names a statement by its position, so a
   * store that holds a literal in another lexical form of the same value, and matches it, answers for
   * the statement as the change wrote it. A statement a query cannot name, a blank node stored before
   * the resource boundary say, is asked through the statement API, as before.
   */
  private fun RepositoryConnection.held(context: IRI, statements: Collection<Statement>): Set<Statement> {
    val (named, unnamed) = statements.partition { it.isNamed() }
    val held = unnamed.filterTo(HashSet()) { holds(it) }
    named.chunked(HELD_PER_QUERY).forEach { chunk ->
      val rows = chunk.withIndex().joinToString(" ") { (i, st) -> "($i ${st.subject.nt()} ${st.predicate.nt()} ${st.`object`.nt()})" }
      explicitRows("SELECT ?i WHERE { VALUES (?i ?s ?p ?o) { $rows } GRAPH ${context.nt()} { ?s ?p ?o } }").use { result ->
        result.forEach { row -> held.add(chunk[(row.getValue("i") as Literal).intValue()]) }
      }
    }
    return held
  }

  /**
   * [subject]'s statements in [graphs], or in every named graph when there are none, each in its
   * graph. The query names the graphs itself: RDF4J's SPARQL client sends the contexts of a statement
   * read as default graphs alone, which loses the graph each statement is in, and reads the default
   * graph alone when there are none.
   */
  private fun RepositoryConnection.statementsAbout(subject: IRI, graphs: Array<Resource>): Model {
    val within = if (graphs.isEmpty()) "" else "VALUES ?g { ${graphs.joinToString(" ") { it.nt() }} }"
    val query = "SELECT ?p ?o ?g WHERE { GRAPH ?g { ${subject.nt()} ?p ?o } $within }"
    return explicitRows(query).use { rows ->
      rows.mapTo(LinkedHashModel()) { row ->
        values.createStatement(subject, row.getValue("p") as IRI, row.getValue("o"), row.getValue("g") as IRI)
      }
    }
  }

  /** Every statement in [context], in [context]. */
  private fun RepositoryConnection.statementsIn(context: IRI): Model =
    explicitRows("SELECT ?s ?p ?o WHERE { GRAPH ${context.nt()} { ?s ?p ?o } }").use { rows ->
      rows.mapTo(LinkedHashModel()) { row ->
        values.createStatement(row.getValue("s") as Resource, row.getValue("p") as IRI, row.getValue("o"), context)
      }
    }

  /**
   * The rows of [query], which names its graphs itself. It runs on the store's own dataset: a wrapper
   * that reads within contexts, RDF4J's `ContextAwareConnection` say, would otherwise make them the
   * default graph and leave no named graph to match. It asks for no inferred statements, which
   * RDF4J's SPARQL client does not pass on.
   */
  private fun RepositoryConnection.explicitRows(query: String): TupleQueryResult =
    prepareTupleQuery(QueryLanguage.SPARQL, query).apply {
      dataset = SimpleDataset()
      includeInferred = false
    }.evaluate()

  /** Whether this holds [st] with a literal object [st] writes another way: equal in value, not in form. */
  private fun Model.holdsAnotherFormOf(st: Statement): Boolean {
    val value = st.`object` as? Literal ?: return false
    return filter(st.subject, st.predicate, null, st.context).any { held ->
      val other = held.`object`
      other is Literal && other != value && try {
        QueryEvaluationUtil.compareLiteralsEQ(other, value)
      } catch (e: ValueExprEvaluationException) {
        false
      }
    }
  }

  /** Whether a query can name this statement: its subject is an IRI, and its object an IRI or a literal. */
  private fun Statement.isNamed(): Boolean = subject is IRI && (`object` is IRI || `object` is Literal)

  private fun Value.nt(): String = NTriplesUtil.toNTriplesString(this)

  /**
   * Runs [read] on a connection with the contexts a statement read in [scope] names to RDF4J, none
   * for the whole connection, or answers [nothing] when [scope] reaches no graph. A scope that names
   * no context of the pod takes no connection.
   */
  private inline fun <T> inScope(scope: GraphScope, nothing: T, crossinline read: (RepositoryConnection, Array<Resource>) -> T): T =
    if (scope.namesNoContextOfPod()) {
      nothing
    } else {
      withConnection { conn ->
        when (val reach = reach(conn, scope, query = null)) {
          Reach.Connection -> read(conn, emptyArray())
          Reach.NoGraph -> nothing
          is Reach.Graphs -> read(conn, (reach.defaultGraphs + reach.namedGraphs).toTypedArray())
        }
      }
    }

  /**
   * Prepares [query] with [prepareOn] on what [scope] reaches and hands it to [evaluate]. A scope
   * that reaches no graph evaluates it against an empty repository, so it answers as an empty store
   * would: no statement matches, and a `BIND` or an aggregate still yields its row. A scope that
   * names no context of the pod takes no connection.
   */
  private inline fun <Q : Query, T> queryIn(
    query: SparqlRead,
    scope: GraphScope,
    crossinline prepareOn: (RepositoryConnection) -> Q,
    crossinline evaluate: (Q) -> T,
  ): T {
    if (scope.namesNoContextOfPod()) return nothingAtAll.connection.use { empty -> evaluate(prepareOn(empty).limitedTo(query, within = null)) }
    return withConnection { conn ->
      when (val reach = reach(conn, scope, query.text)) {
        Reach.Connection -> evaluate(prepareOn(conn).limitedTo(query, within = null))
        Reach.NoGraph -> nothingAtAll.connection.use { empty -> evaluate(prepareOn(empty).limitedTo(query, within = null)) }
        is Reach.Graphs -> evaluate(prepareOn(conn).limitedTo(query, reach.dataset()))
      }
    }
  }

  /** [query]'s time limit and bindings, and [within] as its dataset unless that is `null`. */
  private fun <Q : Query> Q.limitedTo(query: SparqlRead, within: Dataset?): Q = apply {
    // Whole seconds, rounded up: RDF4J reads zero as no limit at all.
    maxExecutionTime = ((query.timeout.toMillis() + 999) / 1000).coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
    if (within != null) dataset = within
    query.bindings.forEach { (name, value) -> setBinding(name, value) }
  }

  private companion object {
    /** Where a read that reaches no graph runs: never written, so a query answers as over an empty store. */
    val nothingAtAll: Repository by lazy { SailRepository(MemoryStore()).apply { init() } }

    val values: SimpleValueFactory = SimpleValueFactory.getInstance()

    /** Statements one query asks the store about, which bounds the size of the query. */
    const val HELD_PER_QUERY = 500
  }
}
