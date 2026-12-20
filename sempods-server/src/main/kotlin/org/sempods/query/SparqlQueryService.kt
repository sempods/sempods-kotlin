package org.sempods.query

import com.google.inject.Inject
import org.sempods.commons.jaxrs.errors.ApiErrors
import org.sempods.pods.store.spi.GraphScope
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.pods.JournaledStores
import org.sempods.pods.store.spi.PodGraphStores
import org.sempods.pods.store.spi.SparqlRead
import org.sempods.query.impls.connections.PodConnectionsGraphStores
import org.sempods.query.spi.PodConnections
import org.sempods.rdf.stream.RdfSource
import org.sempods.rdf.stream.write
import org.sempods.spec.PodRef
import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Model
import org.eclipse.rdf4j.model.Resource
import org.eclipse.rdf4j.model.Value
import org.eclipse.rdf4j.model.impl.LinkedHashModel
import org.eclipse.rdf4j.model.impl.SimpleValueFactory
import org.eclipse.rdf4j.query.MalformedQueryException
import org.eclipse.rdf4j.query.QueryInterruptedException
import org.eclipse.rdf4j.query.QueryLanguage
import org.eclipse.rdf4j.query.algebra.Service
import org.eclipse.rdf4j.query.algebra.TupleExpr
import org.eclipse.rdf4j.query.algebra.helpers.AbstractQueryModelVisitor
import org.eclipse.rdf4j.query.parser.ParsedBooleanQuery
import org.eclipse.rdf4j.query.parser.ParsedGraphQuery
import org.eclipse.rdf4j.query.parser.ParsedQuery
import org.eclipse.rdf4j.query.parser.ParsedTupleQuery
import org.eclipse.rdf4j.query.parser.QueryParserUtil
import org.eclipse.rdf4j.query.resultio.QueryResultIO
import org.eclipse.rdf4j.query.resultio.TupleQueryResultFormat
import org.eclipse.rdf4j.repository.RepositoryConnection
import org.eclipse.rdf4j.repository.sail.SailRepository
import org.eclipse.rdf4j.rio.RDFFormat
import org.eclipse.rdf4j.rio.RDFHandler
import org.eclipse.rdf4j.sail.memory.MemoryStore
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.time.Duration

/**
 * Single source of truth for SPARQL read-only execution against a pod. Owns parser-based
 * validation (Update- and SERVICE-rejection), query classification, and dispatch to the pod's
 * store.
 *
 * Two consumers share this service:
 * - [org.sempods.api.system.sparql.SparqlEndpoint] — REST `_system/sparql/query`
 * - [org.sempods.api.pod.system.mcp.McpEndpoint]  — MCP `sparql_select` / `sparql_graph`
 *
 * The endpoints stay thin (HTTP/JSON-RPC adaption, content negotiation, error format).
 * All read-only enforcement and execution flows through here so the two surfaces cannot
 * drift apart.
 *
 * The store comes from [PodGraphStores]; the validation, the time limit and the scope stay here,
 * whichever store is behind it. A scope that reads nothing never reaches a store: a caller answers
 * it with the `…OnEmptyStore` methods.
 *
 * A read that runs into the time limit fails with [SparqlExecutionBoundException], wherever the
 * result is being read when it does: in these methods, or in the writer and source they hand back.
 */
class SparqlQueryService private constructor(
  private val forPod: (PodRef) -> PodGraphStore?,
) {

  /**
   * Reads the stores [stores] hands out as they are. The pod server's own composition provides one
   * that first brings a store to the head of its pod's journal.
   */
  @Inject
  constructor(stores: PodGraphStores) : this(stores::forPod)

  /** Reads each pod's store as [stores] brings it to the head of the pod's journal. */
  internal constructor(stores: JournaledStores) : this(stores::forPod)

  /** Reads through a deployment's [PodConnections], as before [PodGraphStores] existed. */
  @Suppress("DEPRECATION")
  @Deprecated("Pass a PodGraphStores; see docs/migration/0.4.md.")
  constructor(podConnections: PodConnections) : this(PodConnectionsGraphStores(podConnections))

  private val vf = SimpleValueFactory.getInstance()

  enum class ReadQueryType { TUPLE, BOOLEAN, GRAPH }

  data class ValidatedQuery(val parsed: ParsedQuery, val type: ReadQueryType)

  /**
   * Parse the query and reject Updates and SERVICE clauses.
   *
   * - SPARQL Update forms (INSERT/DELETE/LOAD/CLEAR/CREATE/DROP/COPY/MOVE/ADD) cannot
   *   be parsed as a Query production; [QueryParserUtil.parseQuery] throws
   *   [MalformedQueryException]. We translate that to [ForbiddenSparqlException].
   *   Bonus property: keyword strings inside literal values (`?p "create_resource"`)
   *   are correctly classified as `StringLiteral` tokens, not as SPARQL keywords.
   * - SERVICE clauses are walked over the algebra (anywhere in the tree) and rejected
   *   for SSRF reasons.
   *
   * @throws ForbiddenSparqlException if the query is an Update or contains SERVICE.
   */
  fun validateReadOnly(query: String): ValidatedQuery {
    val parsed = try {
      QueryParserUtil.parseQuery(QueryLanguage.SPARQL, query, null)
    } catch (e: MalformedQueryException) {
      // We can't reliably distinguish "is an Update" from "general syntax error" without
      // a second parse attempt against the Update grammar. Surface both as Forbidden so
      // a malicious INSERT cannot leak through as a 400 syntax error: a valid-looking
      // read query is the only path forward.
      throw ForbiddenSparqlException(
        "Write operations are not allowed or query is malformed: ${e.message}"
      )
    }
    if (containsServiceClause(parsed.tupleExpr)) {
      throw ForbiddenSparqlException("SERVICE keyword is not allowed for security reasons")
    }
    val type = when (parsed) {
      is ParsedTupleQuery -> ReadQueryType.TUPLE
      is ParsedBooleanQuery -> ReadQueryType.BOOLEAN
      is ParsedGraphQuery -> ReadQueryType.GRAPH
      else -> throw ForbiddenSparqlException("Unsupported read query type: ${parsed.javaClass.simpleName}")
    }
    return ValidatedQuery(parsed = parsed, type = type)
  }

  /**
   * A SELECT as a writer of its SPARQL JSON results. The pod's store is picked now, so a pod
   * without one fails before a response is begun; it is read only while the writer runs.
   */
  fun tupleWriter(pod: PodRef, query: String, scope: GraphScope): (OutputStream) -> Unit {
    val store = storeOf(pod)
    return { out ->
      bounded { store.select(read(query), scope) { res -> QueryResultIO.writeTuple(res, TupleQueryResultFormat.JSON, out) } }
    }
  }

  fun executeBoolean(pod: PodRef, query: String, scope: GraphScope): Boolean {
    val store = storeOf(pod)
    return bounded { store.ask(read(query), scope) }
  }

  /**
   * A CONSTRUCT/DESCRIBE as an [RdfSource]. The pod's store is picked now, as for [tupleWriter];
   * nothing runs until the source is written, and the store is read only while it is. The endpoint
   * hands it to the response body unevaluated.
   */
  fun graphSource(pod: PodRef, query: String, scope: GraphScope): RdfSource {
    val store = storeOf(pod)
    return RdfSource { handler ->
      bounded { store.construct(read(query), scope) { res -> res.forEach(handler::handleStatement) } }
    }
  }

  // Statements only, here and in [graphSource], not `prepared.evaluate(handler)`: that would start
  // and end the document, and pass on the query's PREFIX declarations as namespaces.
  private fun evaluateGraph(conn: RepositoryConnection, query: String, handler: RDFHandler) {
    val prepared = conn.prepareGraphQuery(QueryLanguage.SPARQL, query)
    prepared.maxExecutionTime = MAX_EXECUTION_TIME_SECONDS
    prepared.evaluate().use { res -> res.forEach(handler::handleStatement) }
  }

  /**
   * Execute a CONSTRUCT/DESCRIBE query and collect the result into an in-memory [Model].
   *
   * Unlike [graphSource] (which streams when written) this returns a Model that
   * callers can merge / inspect — used by the retrieval layer ([org.sempods.retrieval.FindService]
   * and its adapters), which fan out several graph queries and join the results before serializing.
   *
   * [bindings] are applied via [org.eclipse.rdf4j.query.GraphQuery.setBinding] so callers can
   * parameterize a fixed query template (injection-safe — values never get string-concatenated
   * into the query text). The query is trusted/server-generated here; read-only validation lives
   * at the endpoint boundary for caller-supplied SPARQL ([validateReadOnly]).
   */
  fun executeGraphToModel(
    pod: PodRef,
    query: String,
    scope: GraphScope,
    bindings: Map<String, Value> = emptyMap(),
  ): Model {
    val store = storeOf(pod)
    return bounded { store.construct(read(query, bindings), scope) { res -> res.toCollection(LinkedHashModel()) } }
  }

  /**
   * Execute a `SELECT ?s ?p ?o ?g` and assemble the rows into a **quad** [Model] — each statement
   * carries its source named graph `?g` as the RDF4J context. This is how `find` keeps per-edge
   * context provenance (a CONSTRUCT/[executeGraphToModel] can only emit context-less triples).
   * Rows missing any of the four bindings, or with the wrong term kind for subject/predicate/graph,
   * are skipped defensively. Same scope and bound-variable handling as the graph path.
   */
  fun executeSelectToQuadModel(
    pod: PodRef,
    query: String,
    scope: GraphScope,
    bindings: Map<String, Value> = emptyMap(),
  ): Model {
    val store = storeOf(pod)
    return bounded {
      store.select(read(query, bindings), scope) { res ->
        val model = LinkedHashModel()
        res.forEach { row ->
          val s = row.getValue("s") as? Resource
          val p = row.getValue("p") as? IRI
          val o = row.getValue("o")
          val g = row.getValue("g") as? Resource
          if (s != null && p != null && o != null && g != null) {
            model.add(vf.createStatement(s, p, o, g))
          }
        }
        model
      }
    }
  }

  private fun storeOf(pod: PodRef): PodGraphStore =
    forPod(pod) ?: throw ApiErrors.throwNotFoundError("pod", pod.name)

  private fun read(query: String, bindings: Map<String, Value> = emptyMap()) =
    SparqlRead(text = query, timeout = MAX_EXECUTION_TIME, bindings = bindings)

  /** [block], with a read that ran into the time limit failing as [SparqlExecutionBoundException]. */
  private inline fun <T> bounded(block: () -> T): T =
    try {
      block()
    } catch (e: QueryInterruptedException) {
      throw SparqlExecutionBoundException(MAX_EXECUTION_TIME, e)
    }

  fun executeTupleAsJsonOnEmptyStore(query: String): String {
    val out = ByteArrayOutputStream()
    withEmptyConnection { conn ->
      val prepared = conn.prepareTupleQuery(QueryLanguage.SPARQL, query)
      prepared.maxExecutionTime = MAX_EXECUTION_TIME_SECONDS
      prepared.evaluate().use { res ->
        QueryResultIO.writeTuple(res, TupleQueryResultFormat.JSON, out)
      }
    }
    return out.toString(Charsets.UTF_8)
  }

  /**
   * Execute an ASK query and serialize as SPARQL-Results-JSON
   * (https://www.w3.org/TR/sparql11-results-json/#boolean-results).
   */
  fun executeBooleanAsJson(pod: PodRef, query: String, scope: GraphScope): String {
    val value = executeBoolean(pod = pod, query = query, scope = scope)
    return """{"head":{},"boolean":$value}"""
  }

  fun executeBooleanAsJsonOnEmptyStore(query: String): String {
    val value = withEmptyConnection { conn ->
      val prepared = conn.prepareBooleanQuery(QueryLanguage.SPARQL, query)
      prepared.maxExecutionTime = MAX_EXECUTION_TIME_SECONDS
      prepared.evaluate()
    }
    return """{"head":{},"boolean":$value}"""
  }

  fun executeGraphAsStringOnEmptyStore(query: String, rdfFormat: RDFFormat = RDFFormat.JSONLD): String {
    val out = ByteArrayOutputStream()
    RdfSource { handler -> withEmptyConnection { conn -> evaluateGraph(conn, query, handler) } }
      .write(rdfFormat, out)
    return out.toString(Charsets.UTF_8)
  }

  private fun <T> withEmptyConnection(block: (RepositoryConnection) -> T): T {
    val repo = SailRepository(MemoryStore())
    repo.init()
    return try {
      bounded { repo.connection.use(block) }
    } finally {
      repo.shutDown()
    }
  }

  private fun containsServiceClause(expr: TupleExpr): Boolean {
    var found = false
    expr.visit(object : AbstractQueryModelVisitor<RuntimeException>() {
      override fun meet(node: Service) {
        found = true
      }
    })
    return found
  }

  companion object {
    private const val MAX_EXECUTION_TIME_SECONDS = 10
    private val MAX_EXECUTION_TIME: Duration = Duration.ofSeconds(MAX_EXECUTION_TIME_SECONDS.toLong())
  }
}
