package org.sempods.api.system.sparql

import com.google.inject.Inject
import org.eclipse.rdf4j.common.iteration.CloseableIteration
import org.eclipse.rdf4j.model.Statement
import org.eclipse.rdf4j.model.util.Values
import org.eclipse.rdf4j.query.BindingSet
import org.eclipse.rdf4j.query.GraphQueryResult
import org.eclipse.rdf4j.query.QueryInterruptedException
import org.eclipse.rdf4j.query.TupleQueryResult
import org.eclipse.rdf4j.query.algebra.evaluation.QueryBindingSet
import org.eclipse.rdf4j.query.impl.IteratingGraphQueryResult
import org.eclipse.rdf4j.query.impl.IteratingTupleQueryResult
import org.junit.jupiter.api.Test
import org.sempods.SempodsIntegrationTest
import org.sempods.SempodsModule
import org.sempods.SempodsTestSetup
import org.sempods.client.SempodsStatusException
import org.sempods.commons.json.JsonMappers
import org.sempods.commons.okhttp.TestHttpClient
import org.sempods.commons.okhttp.TestHttpResponse
import org.sempods.commons.tests.TestUtil
import org.sempods.pods.JournaledStores
import org.sempods.pods.store.spi.GraphScope
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.pods.store.spi.PodGraphStores
import org.sempods.pods.store.spi.SparqlRead
import org.sempods.query.SparqlExecutionBoundException
import org.sempods.spec.PodRef
import java.util.concurrent.atomic.AtomicBoolean
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * A query that runs into the pod's execution bound
 * ([`SPS-SPARQL-019`](https://github.com/sempods/sempods-spec/blob/main/spec/core/sparql.md#SPS-SPARQL-019))
 * never answers a `200` whose body looks complete. Up to [SparqlEndpoint]'s first part of a result it
 * answers `500` and says that the bound was reached; past it, the transfer breaks off, which a
 * client reads as an incomplete response.
 *
 * The store here hands over a number of rows and then fails as RDF4J's does when the bound is
 * reached, so a test need not wait for a real one.
 */
class SparqlExecutionBoundHttpTest : SempodsIntegrationTest() {

  @Inject
  private lateinit var http: TestHttpClient

  @Inject
  private lateinit var journaledStores: JournaledStores

  @Test
  fun `a SELECT that reaches the bound before its first row answers 500 and names the bound`() = withSetup {
    val pod = podWithBound(afterRows = 0)
    assertBoundReported(post(pod, "SELECT ?s WHERE { ?s ?p ?o }", SPARQL_RESULTS_JSON))
  }

  @Test
  fun `a SELECT that reaches the bound after a few rows still answers 500 and names the bound`() = withSetup {
    val pod = podWithBound(afterRows = 100)
    assertBoundReported(post(pod, "SELECT ?s WHERE { ?s ?p ?o }", SPARQL_RESULTS_JSON))
  }

  @Test
  fun `a SELECT that reaches the bound after a large part of its result breaks off the transfer`() = withSetup {
    val pod = podWithBound(afterRows = LARGE)
    assertBrokenOff(pod, "SELECT ?s WHERE { ?s ?p ?o }", SPARQL_RESULTS_JSON)
    assertBrokenOff(pod, "SELECT ?s WHERE { ?s ?p ?o }", SPARQL_RESULTS_JSON, encoding = "gzip")
  }

  @Test
  fun `an ASK that reaches the bound answers 500 and names the bound`() = withSetup {
    val pod = podWithBound(afterRows = 0)
    assertBoundReported(post(pod, "ASK { ?s ?p ?o }", SPARQL_RESULTS_JSON))
  }

  @Test
  fun `a CONSTRUCT that reaches the bound answers 500 and names the bound in either format`() = withSetup {
    val pod = podWithBound(afterRows = 100)
    assertBoundReported(post(pod, CONSTRUCT, "application/n-quads"))
    assertBoundReported(post(pod, CONSTRUCT, "application/ld+json"))
  }

  @Test
  fun `a CONSTRUCT that reaches the bound after a large part of its result breaks off the transfer`() = withSetup {
    val pod = podWithBound(afterRows = LARGE)
    assertBrokenOff(pod, CONSTRUCT, "application/n-quads")
  }

  @Test
  fun `the client reports the bound as the pod's answer`() = withSetup {
    val pod = podWithBound(afterRows = 100)
    val refused = assertFailsWith<SempodsStatusException> { podAs(pod).sparql().select("SELECT ?s WHERE { ?s ?p ?o }") }
    assertEquals(500, refused.status)
    assertTrue(refused.bodyExcerpt.contains(SparqlExecutionBoundException.ERROR_ID), refused.bodyExcerpt)
  }

  @Test
  fun `the MCP tools report the bound as a tool error`() = withSetup {
    val pod = podWithBound(afterRows = 100)
    listOf("sparql_select" to "SELECT ?s WHERE { ?s ?p ?o }", "sparql_graph" to CONSTRUCT).forEach { (tool, query) ->
      val call = mapOf(
        "jsonrpc" to "2.0",
        "id" to 1,
        "method" to "tools/call",
        "params" to mapOf("name" to tool, "arguments" to mapOf("query" to query)),
      )
      val response = http.preparePost("${SempodsModule.config.apiBaseUrl}$pod/_system/mcp")
        .addHeader("Content-Type", "application/json")
        .setBody(JsonMappers.default().writeValueAsString(call))
        .execute()
      assertEquals(200, response.statusCode, response.responseBody)
      assertTrue(response.responseBody.contains("\"isError\":true"), "$tool: ${response.responseBody}")
      assertTrue(response.responseBody.contains("execution bound"), "$tool: ${response.responseBody}")
    }
  }

  /**
   * A pod with a public statement, whose store from now on answers [afterRows] rows or statements to
   * every SPARQL read and then fails as a store does when the bound is reached. The bound holds once
   * the pod layer has brought the store to the head of the pod's journal, which reads the store whole.
   */
  private fun SempodsTestSetup.podWithBound(afterRows: Int): String {
    val pod = sempodsTestFactory.newPod()
    sempodsTestFactory.seedEvent(
      pod = pod.name,
      eventUri = sempodsTestFactory.eventUri(podName = pod.name),
      context = sempodsTestFactory.publicContextUri(pod.name),
      name = "Bound - ${TestUtil.randomId()}",
    )
    val real = graphStores.real
    val bound = AtomicBoolean(false)
    graphStores.answerWith(object : PodGraphStores {
      override fun forPod(pod: PodRef): PodGraphStore = checkNotNull(real.forPod(pod)).let { store ->
        object : PodGraphStore by store {
          override fun <T> select(query: SparqlRead, scope: GraphScope, result: (TupleQueryResult) -> T): T =
            if (!bound.get()) {
              store.select(query, scope, result)
            } else {
              IteratingTupleQueryResult(listOf("s"), rowsThenBound(afterRows) { i -> QueryBindingSet().apply { addBinding("s", row(i)) } })
                .use(result)
            }

          override fun <T> construct(query: SparqlRead, scope: GraphScope, result: (GraphQueryResult) -> T): T =
            IteratingGraphQueryResult(emptyMap(), rowsThenBound(afterRows) { i -> Values.getValueFactory().createStatement(row(i), NAME, Values.literal("row $i")) })
              .use(result)

          override fun ask(query: SparqlRead, scope: GraphScope): Boolean = throw boundReached()
        }
      }

      override fun create(pod: PodRef) = real.create(pod)
      override fun drop(pod: PodRef) = real.drop(pod)
    })
    journaledStores.forPod(sempodsTestFactory.ref(pod))
    bound.set(true)
    return pod.name
  }

  private fun <E : Any> rowsThenBound(rows: Int, element: (Int) -> E): CloseableIteration<E> = object : CloseableIteration<E> {
    private var next = 0
    override fun hasNext(): Boolean = true
    override fun next(): E = if (next < rows) element(next++) else throw boundReached()
    override fun remove() = throw UnsupportedOperationException()
    override fun close() = Unit
  }

  private fun boundReached() = QueryInterruptedException("Query evaluation took too long")

  private fun row(i: Int) = Values.iri("https://example.org/a-rather-long-subject-name-for-each-row/$i")

  private fun post(pod: String, query: String, accept: String, encoding: String = "identity"): TestHttpResponse =
    http.preparePost("${SempodsModule.config.apiBaseUrl}$pod/_system/sparql/query")
      .addHeader("Content-Type", "application/sparql-query")
      .addHeader("Accept", accept)
      .addHeader("Accept-Encoding", encoding)
      .setBody(query)
      .execute()

  private fun assertBoundReported(response: TestHttpResponse) {
    assertEquals(500, response.statusCode, response.responseBody.take(300))
    assertTrue(response.responseBody.contains(SparqlExecutionBoundException.ERROR_ID), response.responseBody)
  }

  private fun assertBrokenOff(pod: String, query: String, accept: String, encoding: String = "identity") {
    val response = try {
      post(pod, query, accept, encoding)
    } catch (expected: IOException) {
      return
    }
    fail("the $encoding transfer completed: ${response.statusCode}, ${response.responseBodyAsBytes.size} bytes, ending ${response.responseBody.takeLast(80)}")
  }

  private companion object {
    const val SPARQL_RESULTS_JSON = "application/sparql-results+json"
    const val CONSTRUCT = "CONSTRUCT { ?s ?p ?o } WHERE { ?s ?p ?o }"

    /** Rows enough to pass the part of a result the endpoint holds back. */
    const val LARGE = 50_000

    val NAME = Values.iri("https://schema.org/name")
  }
}
