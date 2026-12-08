package org.sempods.spike.fuseki

import org.eclipse.rdf4j.query.BindingSet
import org.eclipse.rdf4j.query.resultio.sparqljson.SPARQLResultsJSONParser
import org.eclipse.rdf4j.query.resultio.helpers.QueryResultCollector
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Duration
import kotlin.test.BeforeTest
import kotlin.test.Test

/**
 * The query time limit (`SPS-SPARQL-019`) against a remote store, and what a client receives when the
 * limit strikes after the first result went out (#404).
 */
class TimeoutTest {

  private val dataset = Fuseki.shared
  private val pod = Pod("slow")
  private val g = pod.context("g")
  private val n = ex("n")

  /** Nine million rows that stream as soon as they are found. */
  private val streaming get() = "SELECT ?a ?b WHERE { GRAPH ${nt(g)} { ?a ${nt(n)} ?x } GRAPH ${nt(g)} { ?b ${nt(n)} ?y } }"

  /** No row before the last: a count over a three-way product. */
  private val counting get() =
    "SELECT (COUNT(*) AS ?c) WHERE { GRAPH ${nt(g)} { ?a ${nt(n)} ?x } GRAPH ${nt(g)} { ?b ${nt(n)} ?y } GRAPH ${nt(g)} { ?c ${nt(n)} ?z } }"

  @BeforeTest
  fun seed() {
    dataset.updateOk(
      "INSERT DATA { GRAPH ${nt(g)} { ${(0 until 3_000).joinToString(" ") { "${nt(pod.resource("r$it"))} ${nt(n)} $it ." }} } }",
    )
  }

  @Test
  fun `a timeout after the first result went out`() {
    for (accept in listOf("application/sparql-results+json", "application/sparql-results+xml", "text/csv", "text/tab-separated-values")) {
      finding("timeout", "endpoint arq:queryTimeout=1000, $accept: ${probe(streaming, accept, endpoint = "timed")}")
    }
    finding("timeout", "request parameter timeout=1, json: ${probe(streaming, "application/sparql-results+json", params = "timeout=1")}")
  }

  @Test
  fun `a timeout before the first result`() {
    finding("timeout", "endpoint arq:queryTimeout=1000, json: ${probe(counting, "application/sparql-results+json", endpoint = "timed")}")
    finding("timeout", "request parameter timeout=1, json: ${probe(counting, "application/sparql-results+json", params = "timeout=1")}")
  }

  private data class Probe(
    val status: Int,
    val millis: Long,
    val bytes: Long,
    val capped: Boolean,
    val tail: String,
    val json: String?,
  ) {
    override fun toString() =
      "status $status after $millis ms, $bytes bytes${if (capped) " (stopped reading at the cap: no timeout)" else ""}, " +
        "ends with «${tail.replace("\r", "").replace("\n", "⏎")}»" + (json?.let { "; JSON: $it" } ?: "")
  }

  private fun probe(query: String, accept: String, endpoint: String = "", params: String = ""): Probe {
    val url = (if (endpoint.isEmpty()) dataset.url else "${dataset.url}/$endpoint") +
      "?query=" + URLEncoder.encode(query, UTF_8) + (if (params.isEmpty()) "" else "&$params")
    val start = System.nanoTime()
    val response = Fuseki.http.send(
      HttpRequest.newBuilder(URI(url)).header("Accept", accept).timeout(Duration.ofMinutes(2)).GET().build(),
      HttpResponse.BodyHandlers.ofInputStream(),
    )
    // JSON is kept to be parsed; the other formats are only counted, with their last bytes kept.
    val keep = accept.contains("json")
    val cap = if (keep) 256L * 1024 * 1024 else 2L * 1024 * 1024 * 1024
    val body = ByteArrayOutputStream()
    var tail = ByteArray(0)
    var count = 0L
    var capped = false
    response.body().use { input ->
      val buffer = ByteArray(64 * 1024)
      while (true) {
        val read = runCatching { input.read(buffer) }.getOrElse { -1 }
        if (read < 0) break
        if (keep) body.write(buffer, 0, read)
        tail = (tail + buffer.copyOf(read)).takeLast(240).toByteArray()
        count += read
        if (count > cap) {
          capped = true
          break
        }
      }
    }
    val took = (System.nanoTime() - start) / 1_000_000
    val json = if (keep && !capped) parseJson(body.toByteArray()) else null
    return Probe(response.statusCode(), took, count, capped, String(tail), json)
  }

  /** Whether the body parses, and how many rows came before it ended. */
  private fun parseJson(bytes: ByteArray): String {
    var rows = 0
    val parser = SPARQLResultsJSONParser().apply {
      setQueryResultHandler(object : QueryResultCollector() {
        override fun handleSolution(bindingSet: BindingSet) {
          rows++
        }
      })
    }
    return runCatching { parser.parseQueryResult(bytes.inputStream()) }
      .fold({ "parses, $rows rows" }, { "fails after $rows rows (${it.javaClass.simpleName}: ${it.message?.take(60)})" })
  }
}
