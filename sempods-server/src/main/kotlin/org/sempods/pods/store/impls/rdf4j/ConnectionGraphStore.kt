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
import org.eclipse.rdf4j.query.QueryEvaluationException
import org.eclipse.rdf4j.query.QueryInterruptedException
import org.eclipse.rdf4j.query.QueryLanguage
import org.eclipse.rdf4j.query.TupleQueryResult
import org.eclipse.rdf4j.query.impl.SimpleDataset
import org.eclipse.rdf4j.query.parser.QueryParserUtil
import org.eclipse.rdf4j.repository.DelegatingRepositoryConnection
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
import org.sempods.pods.store.spi.PodGraphStores
import org.sempods.pods.store.spi.SparqlRead
import org.sempods.spec.PodRef
import java.net.SocketTimeoutException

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
 * RDF4J's statement API does all of it, except over RDF4J's SPARQL 1.1 Protocol client: the
 * connection of a `SPARQLRepository`, also behind a wrapper that names it as its delegate
 * ([DelegatingRepositoryConnection]). There the store reads statements with SPARQL text that names
 * its graphs, because the statement API sends a read's contexts as default graphs alone and loses
 * the graph each statement is in, and reads the default graph alone when a read names no context.
 * The check [net] and [apply] make is SPARQL text too, because the statement API asks the store
 * once per statement. SPARQL text names no blank node, and an IRI or a language tag only where
 * SPARQL's grammar writes it as it is, so a change there cannot remove a statement stored before
 * the server checked what it writes. RDF4J's client to an RDF4J Server, `HTTPRepository`, keeps each
 * statement's graph and blank node, and the store uses its statement API.
 *
 * A change to a graph that is not the pod's context is refused before the store is asked. An
 * [apply] is one `SNAPSHOT` transaction on the connection, which also moves the sequence the store
 * applied: the statement `<{pod}/_system/journal> rdf:value n` in the graph of that IRI, outside the
 * pod's contexts, so no read sees it. Inside the transaction the store is asked which statements of
 * a delta it holds, so the receipt is net against the store: over SPARQL text, one query per 500
 * statements. The change goes out when the transaction commits, over SPARQL 1.1 Protocol as one
 * update request; there the sequence is read before the request, so two writers of the pod could
 * both apply on top of it, which one writer per pod rules out
 * ([#534](https://github.com/sempods/sempods-kotlin/issues/534)). A [PodGraphStores] over a
 * repository that holds many pods drops one with [clearPod].
 *
 * The contract holds where the store hides a request from its readers until it is applied whole,
 * reads what was last written to it, and has a commit on disk when it returns, while other
 * connections read. A store that applies a write later, or answers reads from a replica that lags,
 * does not meet it, and neither does RDF4J's NativeStore: it keeps a commit in memory until no
 * connection reads, and a crash in between loses records the journal deleted. LmdbStore meets it. A
 * store that holds a literal in another form than it was written, as TDB2 holds `"01"^^xsd:integer`
 * as `"1"`, meets it where a subclass names that form in [stored]. Over SPARQL 1.1 Protocol the
 * endpoint also answers with the statements written to it alone: RDF4J's client cannot ask it to
 * leave out statements it infers, and a change would take one of those for a statement it holds.
 */
abstract class ConnectionGraphStore private constructor(
  /** `{pod}/`, or `null` where the connection holds this pod alone under contexts of any shape. */
  private val podBaseUrl: String?,
) : PodGraphStore {

  /** The store of [pod]. */
  constructor(pod: PodRef) : this(podBaseUrl = "${pod.uri}/")

  /**
   * A store over a connection that holds one pod alone, under contexts of any shape:
   * [GraphScope.AllContexts] reads the whole connection, and a change may name any context. It keeps
   * no sequence in the connection, which a read of the whole connection would see: [applied] answers
   * `null` and [apply] fails unless a subclass keeps the sequence itself. For the server's in-memory
   * store, whose tests and seeds still write contexts outside the namespace. It takes
   * [WholeConnection] rather than nothing, so a Java subclass whose constructor calls no `super(…)`
   * does not land here.
   */
  internal constructor(@Suppress("UNUSED_PARAMETER") whole: WholeConnection) : this(podBaseUrl = null)

  /** Names the store over a connection that holds one pod alone. */
  internal object WholeConnection

  /** Runs [block] with a connection to the pod's statements, and closes it when [block] returns. */
  protected abstract fun <T> withConnection(block: (RepositoryConnection) -> T): T

  /**
   * [literal] in the form the store holds it, the form a read returns after it was written:
   * [literal] itself where the store keeps each literal as written. RDF4J's MemoryStore does, but for
   * a language tag it already holds in another case: it keeps the first spelling. LmdbStore holds a
   * language tag in lower case. [net] and [apply] check and answer each statement in this form.
   */
  protected open fun stored(literal: Literal): Literal = literal

  /**
   * The graphs a read of [GraphScope.AllContexts] reads, of which the store keeps the pod's contexts
   * alone. By default the connection's context IDs. On a connection that holds many pods that lists
   * every graph of the store, so a store that can list one pod's graphs, or keeps a catalogue of
   * them, overrides it.
   */
  protected open fun podContexts(conn: RepositoryConnection): Set<IRI> =
    conn.contextIDs.use { ids -> ids.filterIsInstance<IRI>().ofPod() }

  override fun resource(subject: IRI, scope: GraphScope): Model =
    inScope(scope, nothing = LinkedHashModel()) { conn, contexts -> conn.statements(subject, predicate = null, contexts) }

  override fun exists(subject: IRI, types: Set<IRI>?, scope: GraphScope): Boolean =
    types?.isEmpty() != true && inScope(scope, nothing = false) { conn, contexts -> conn.holdsAny(subject, types, contexts) }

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

  /** The graph that holds the sequence this store applied; `null` over a whole connection. */
  private val journal: IRI? = podBaseUrl?.let { values.createIRI("$it$JOURNAL_PATH") }

  override fun applied(): Long? = journal?.let { graph -> withConnection { conn -> conn.sequenceIn(graph) } }

  override fun net(change: GraphChange): CommitReceipt {
    require(change.context.isOfPod()) { "${change.context} is not a context of this pod" }
    return withConnection { conn -> conn.netOf(change) }
  }

  override fun apply(sequence: Long, change: GraphChange?): CommitReceipt? {
    val graph = journal ?: throw UnsupportedOperationException(
      "a store over a whole connection keeps no sequence; build it for its pod, or keep the sequence in the subclass",
    )
    change?.let { require(it.context.isOfPod()) { "${it.context} is not a context of this pod" } }
    return withConnection { conn ->
      conn.begin(IsolationLevels.SNAPSHOT)
      try {
        val applied = conn.sequenceIn(graph)
        if (applied != null && sequence <= applied) {
          conn.rollback()
          return@withConnection null
        }
        check(sequence == (applied ?: -1) + 1) { "the store applied ${applied ?: "no record"} and cannot apply record $sequence" }
        val receipt = change?.let { apply(conn, it) } ?: CommitReceipt.unchanged()
        applied?.let { conn.remove(graph, RDF.VALUE, values.createLiteral(it), graph) }
        conn.add(graph, RDF.VALUE, values.createLiteral(sequence), graph)
        conn.commit()
        receipt
      } catch (e: Exception) {
        if (conn.isActive) conn.rollback()
        throw e
      }
    }
  }

  /**
   * Applies [change] in one `SNAPSHOT` transaction and answers what it changed, without a sequence:
   * for a subclass over a whole connection that keeps its sequence itself, the server's in-memory
   * store.
   */
  internal fun applyUnsequenced(change: GraphChange): CommitReceipt = withConnection { conn ->
    conn.begin(IsolationLevels.SNAPSHOT)
    val receipt = try {
      apply(conn, change)
    } catch (e: Exception) {
      if (conn.isActive) conn.rollback()
      throw e
    }
    if (receipt.changed) conn.commit() else conn.rollback()
    receipt
  }

  /**
   * Clears the pod's contexts and the sequence this store applied, in one step: what a
   * [PodGraphStores] over a repository that holds many pods does to drop a pod.
   */
  fun clearPod() = withConnection { conn ->
    val graphs = podContexts(conn).ofPod() + listOfNotNull(journal?.takeIf { conn.sequenceIn(it) != null })
    // `clear()` without a graph clears the whole connection.
    if (graphs.isNotEmpty()) conn.clear(*graphs.toTypedArray())
  }

  /** The sequence held in [graph], or `null` where it holds none. */
  private fun RepositoryConnection.sequenceIn(graph: IRI): Long? =
    statements(subject = graph, predicate = RDF.VALUE, arrayOf(graph)).objects()
      .map { (it as Literal).longValue() }.maxOrNull()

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

  /** Applies [change] inside [conn]'s open transaction and answers what it changed. */
  private fun apply(conn: RepositoryConnection, change: GraphChange): CommitReceipt = conn.netOf(change).also { receipt ->
    when (change) {
      is GraphChange.Delta -> {
        conn.remove(receipt.removed)
        conn.add(receipt.added)
      }
      // A graph that holds nothing is not cleared: a SPARQL store may hold no such graph at all.
      is GraphChange.DropContext -> if (receipt.changed) conn.clear(change.context)
    }
  }

  /** What [change] changes on this connection now. */
  private fun RepositoryConnection.netOf(change: GraphChange): CommitReceipt = when (change) {
    is GraphChange.Delta -> netOf(change)
    is GraphChange.DropContext ->
      CommitReceipt.taking(added = LinkedHashModel(), removed = statements(subject = null, predicate = null, arrayOf(change.context)))
  }

  /**
   * The statements of [subject] and [predicate] where they are given, in [contexts], or on the whole
   * connection where there are none, each in its context.
   */
  private fun RepositoryConnection.statements(subject: Resource?, predicate: IRI?, contexts: Array<Resource>): Model {
    if (!isSparqlClient()) {
      return getStatements(subject, predicate, null, false, *contexts).use { it.toCollection(LinkedHashModel()) }
    }
    val query = "SELECT * WHERE { ${graphsOf(contexts)} GRAPH ?g { ${subject?.sparql() ?: "?s"} ${predicate?.sparql() ?: "?p"} ?o } }"
    return explicitRows(query).use { rows ->
      rows.mapTo(LinkedHashModel()) { row ->
        values.createStatement(
          subject ?: row.getValue("s") as Resource,
          predicate ?: row.getValue("p") as IRI,
          row.getValue("o"),
          row.getValue("g") as Resource,
        )
      }
    }
  }

  /**
   * Whether [subject] has a statement in [contexts], or on the whole connection where there are
   * none, and an `rdf:type` in [types] where they are given. One read that stops at the first match,
   * so a write between two checks cannot hide both of two types.
   */
  private fun RepositoryConnection.holdsAny(subject: Resource, types: Set<IRI>?, contexts: Array<Resource>): Boolean {
    if (!isSparqlClient()) {
      return if (types == null) {
        hasStatement(subject, null, null, false, *contexts)
      } else {
        getStatements(subject, RDF.TYPE, null, false, *contexts).use { statements -> statements.any { it.`object` in types } }
      }
    }
    val pattern = when (types) {
      null -> "${subject.sparql()} ?p ?o"
      else -> "VALUES ?t { ${types.joinToString(" ") { it.sparql() }} } ${subject.sparql()} ${RDF.TYPE.sparql()} ?t"
    }
    return explicitRows("SELECT ?g WHERE { ${graphsOf(contexts)} GRAPH ?g { $pattern } } LIMIT 1").use { it.hasNext() }
  }

  /**
   * `VALUES` for the `?g` of a query's `GRAPH ?g`: [contexts], or every named graph where there are
   * none, which RDF4J's SPARQL client would read as the default graph.
   */
  private fun graphsOf(contexts: Array<Resource>): String =
    if (contexts.isEmpty()) "" else "VALUES ?g { ${contexts.joinToString(" ") { it.sparql() }} }"

  /**
   * What of [change] the store does not hold yet, and what it holds to remove, in the form it holds
   * them ([stored]). A statement the change both removes and adds in that form stays as it is.
   */
  private fun RepositoryConnection.netOf(change: GraphChange.Delta): CommitReceipt {
    val toAdd = change.added.mapTo(LinkedHashModel()) { it.inStoredForm() }
    val toRemove = change.removed.mapTo(LinkedHashModel()) { it.inStoredForm() }
    toAdd.filter { it in toRemove }.forEach { st ->
      toAdd.remove(st)
      toRemove.remove(st)
    }
    if (!isSparqlClient()) {
      return CommitReceipt.taking(
        added = toAdd.filterNotTo(LinkedHashModel()) { holds(it) },
        removed = toRemove.filterTo(LinkedHashModel()) { holds(it) },
      )
    }
    val held = held(change.context, toAdd + toRemove)
    return CommitReceipt.taking(
      added = toAdd.filterNotTo(LinkedHashModel()) { it in held },
      removed = toRemove.filterTo(LinkedHashModel()) { it in held },
    )
  }

  private fun Statement.inStoredForm(): Statement = when (val o = `object`) {
    // By identity: two literals that differ in the case of their language tag are equal.
    is Literal -> stored(o).let { if (it === o) this else values.createStatement(subject, predicate, it, context) }
    else -> this
  }

  private fun RepositoryConnection.holds(st: Statement): Boolean =
    hasStatement(st.subject, st.predicate, st.`object`, false, st.context)

  /** Which of [statements], all in [context], the store holds. Each answer names a statement by its position. */
  private fun RepositoryConnection.held(context: IRI, statements: Collection<Statement>): Set<Statement> =
    statements.chunked(HELD_PER_QUERY).flatMapTo(HashSet()) { chunk ->
      val rows = chunk.withIndex().joinToString(" ") { (i, st) -> "($i ${st.subject.sparql()} ${st.predicate.sparql()} ${st.`object`.sparql()})" }
      explicitRows("SELECT ?i WHERE { VALUES (?i ?s ?p ?o) { $rows } GRAPH ${context.sparql()} { ?s ?p ?o } }").use { result ->
        result.map { row -> chunk[(row.getValue("i") as Literal).intValue()] }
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

  /**
   * This value in SPARQL text. A query names no blank node, and an IRI or a language tag only where
   * SPARQL's grammar writes it as it is, so no value can end the term it is written in.
   */
  private fun Value.sparql(): String = when (this) {
    is IRI -> {
      require(fitsIriRef()) { "SPARQL text cannot write the IRI $this" }
      "<${stringValue()}>"
    }
    is Literal -> {
      require(datatype.fitsIriRef() && language.map(LANGUAGE_TAG::matches).orElse(true)) { "SPARQL text cannot write the literal $this" }
      NTriplesUtil.toNTriplesString(this)
    }
    else -> throw IllegalArgumentException("a query cannot name $this, a value stored before the resource boundary")
  }

  /** Whether SPARQL's `IRIREF` holds this IRI as it is: without `<>"{}|^`\`, a space or a control character. */
  private fun IRI.fitsIriRef(): Boolean = stringValue().none { it <= ' ' || it in NOT_IN_IRIREF }

  /**
   * Whether this is RDF4J's SPARQL 1.1 Protocol client, or a wrapper that names it as its delegate.
   * Matched by name, so the server does not bring RDF4J's HTTP client to a deployment that never
   * uses it.
   */
  private fun RepositoryConnection.isSparqlClient(): Boolean =
    generateSequence(this) { (it as? DelegatingRepositoryConnection)?.delegate }.any { conn ->
      generateSequence<Class<*>>(conn.javaClass) { it.superclass }.any { it.name == SPARQL_CLIENT }
    }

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
   *
   * A query that runs past its time limit fails with [QueryInterruptedException], as RDF4J's own
   * stores report it. RDF4J's SPARQL 1.1 Protocol client sets the limit as its read timeout instead,
   * so a read timeout on that client is reported the same way.
   */
  private inline fun <Q : Query, T> queryIn(
    query: SparqlRead,
    scope: GraphScope,
    crossinline prepareOn: (RepositoryConnection) -> Q,
    crossinline evaluate: (Q) -> T,
  ): T {
    if (scope.namesNoContextOfPod()) return nothingAtAll.connection.use { empty -> evaluate(prepareOn(empty).limitedTo(query, within = null)) }
    return withConnection { conn ->
      try {
        when (val reach = reach(conn, scope, query.text)) {
          Reach.Connection -> evaluate(prepareOn(conn).limitedTo(query, within = null))
          Reach.NoGraph -> nothingAtAll.connection.use { empty -> evaluate(prepareOn(empty).limitedTo(query, within = null)) }
          is Reach.Graphs -> evaluate(prepareOn(conn).limitedTo(query, reach.dataset()))
        }
      } catch (e: QueryEvaluationException) {
        if (e !is QueryInterruptedException && conn.isSparqlClient() && e.timedOutReading()) {
          throw QueryInterruptedException("the store did not answer within the query's time limit", e)
        }
        throw e
      }
    }
  }

  private fun Throwable.timedOutReading(): Boolean = generateSequence(this) { it.cause }.any { it is SocketTimeoutException }

  /**
   * [query]'s time limit, bindings and inferred statements, and [within] as its dataset unless that
   * is `null`. RDF4J's SPARQL client does not pass the inferred statements on.
   */
  private fun <Q : Query> Q.limitedTo(query: SparqlRead, within: Dataset?): Q = apply {
    // Whole seconds, rounded up: RDF4J reads zero as no limit at all.
    maxExecutionTime = ((query.timeout.toMillis() + 999) / 1000).coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
    includeInferred = query.includeInferred
    if (within != null) dataset = within
    query.bindings.forEach { (name, value) -> setBinding(name, value) }
  }

  private companion object {

    /** The path below the pod of the graph that holds the sequence, outside the pod's contexts. */
    private const val JOURNAL_PATH = "_system/journal"

    /** Where a read that reaches no graph runs: never written, so a query answers as over an empty store. */
    private val nothingAtAll: Repository by lazy { SailRepository(MemoryStore()).apply { init() } }

    private val values: SimpleValueFactory = SimpleValueFactory.getInstance()

    /** Statements one query asks the store about, which bounds the size of the query. */
    private const val HELD_PER_QUERY = 500

    /** RDF4J's SPARQL 1.1 Protocol client, the connection of a `SPARQLRepository`. */
    private const val SPARQL_CLIENT = "org.eclipse.rdf4j.repository.sparql.SPARQLConnection"

    /** What SPARQL's `IRIREF` leaves out besides spaces and control characters. */
    private const val NOT_IN_IRIREF = "<>\"{}|^`\\"

    /** SPARQL's `LANGTAG`, without its `@`. */
    private val LANGUAGE_TAG = Regex("[a-zA-Z]+(-[a-zA-Z0-9]+)*")
  }
}
