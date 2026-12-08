package org.sempods.spike.fuseki

import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Model
import org.eclipse.rdf4j.model.Value
import org.eclipse.rdf4j.query.BindingSet
import org.eclipse.rdf4j.query.resultio.BooleanQueryResultFormat
import org.eclipse.rdf4j.query.resultio.QueryResultIO
import org.eclipse.rdf4j.query.resultio.helpers.QueryResultCollector
import org.eclipse.rdf4j.query.resultio.sparqljson.SPARQLResultsJSONParser
import org.eclipse.rdf4j.rio.RDFFormat
import org.eclipse.rdf4j.rio.Rio
import org.eclipse.rdf4j.rio.helpers.NTriplesUtil
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse
import java.net.http.HttpResponse.BodyHandlers
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Duration

/** The Fuseki under test, and a plain SPARQL 1.1 Protocol client for it. Nothing Jena-specific on this side. */
object Fuseki {

  val base: String = System.getProperty("spike.fuseki.url") ?: "http://localhost:3330"

  val http: HttpClient = HttpClient.newBuilder()
    .version(HttpClient.Version.HTTP_1_1)
    .connectTimeout(Duration.ofSeconds(5))
    .build()

  val shared = Dataset("shared")
  val podA = Dataset("pod-a")
  val podB = Dataset("pod-b")
  val replica = Dataset("replica")
  val mem = Dataset("mem")
}

/** What the protocol's `default-graph-uri` and `named-graph-uri` carry. */
data class ProtocolDataset(
  val defaultGraphs: Collection<IRI>,
  val namedGraphs: Collection<IRI>,
) {

  fun params(): List<Pair<String, String>> =
    defaultGraphs.map { "default-graph-uri" to it.stringValue() } +
      namedGraphs.map { "named-graph-uri" to it.stringValue() }

  companion object {
    /** A scope's contexts: their union is the default graph, and each is a named graph. */
    fun of(contexts: Collection<IRI>) = ProtocolDataset(contexts, contexts)
  }
}

class Dataset(val name: String) {

  val url = "${Fuseki.base}/$name"

  fun update(text: String, timeout: Duration = Duration.ofMinutes(5)): HttpResponse<String> =
    Fuseki.http.send(
      HttpRequest.newBuilder(URI(url))
        .timeout(timeout)
        .header("Content-Type", "application/sparql-update")
        .POST(BodyPublishers.ofString(text))
        .build(),
      BodyHandlers.ofString(),
    )

  fun updateOk(text: String, timeout: Duration = Duration.ofMinutes(5)): HttpResponse<String> =
    update(text, timeout).also { check(it.statusCode() in 200..299) { "update answered ${it.statusCode()}: ${it.body()}" } }

  /** A query as an HTML form would send it: the protocol parameters in a `POST` body. */
  fun query(
    query: String,
    accept: String,
    dataset: ProtocolDataset? = null,
    endpoint: String = "",
    params: List<Pair<String, String>> = emptyList(),
    timeout: Duration = Duration.ofMinutes(5),
  ): HttpResponse<ByteArray> {
    val form = (listOf("query" to query) + (dataset?.params() ?: emptyList()) + params)
      .joinToString("&") { (k, v) -> "${enc(k)}=${enc(v)}" }
    return Fuseki.http.send(
      HttpRequest.newBuilder(URI(if (endpoint.isEmpty()) url else "$url/$endpoint"))
        .timeout(timeout)
        .header("Content-Type", "application/x-www-form-urlencoded")
        .header("Accept", accept)
        .POST(BodyPublishers.ofString(form))
        .build(),
      BodyHandlers.ofByteArray(),
    )
  }

  fun select(query: String, dataset: ProtocolDataset? = null, endpoint: String = ""): List<BindingSet> {
    val response = query(query, "application/sparql-results+json", dataset, endpoint)
    check(response.statusCode() == 200) { "query answered ${response.statusCode()}: ${String(response.body())}" }
    return parseSelect(response.body())
  }

  fun ask(query: String, dataset: ProtocolDataset? = null): Boolean {
    val response = query(query, "application/sparql-results+json", dataset)
    check(response.statusCode() == 200) { "query answered ${response.statusCode()}: ${String(response.body())}" }
    return QueryResultIO.parseBoolean(response.body().inputStream(), BooleanQueryResultFormat.JSON)
  }

  fun construct(query: String, dataset: ProtocolDataset? = null): Model {
    val response = query(query, "application/n-triples", dataset)
    check(response.statusCode() == 200) { "query answered ${response.statusCode()}: ${String(response.body())}" }
    return Rio.parse(response.body().inputStream(), "", RDFFormat.NTRIPLES)
  }

  /** Statements in [graph], counted by the store. */
  fun count(graph: IRI): Long =
    select("SELECT (COUNT(*) AS ?n) WHERE { GRAPH ${nt(graph)} { ?s ?p ?o } }").single().getValue("n").stringValue().toLong()

  /** Loads quads through the Graph Store Protocol on the dataset, as a bulk loader would. */
  fun load(nquads: String) {
    val response = Fuseki.http.send(
      HttpRequest.newBuilder(URI("$url/data"))
        .timeout(Duration.ofMinutes(10))
        .header("Content-Type", "application/n-quads")
        .POST(BodyPublishers.ofString(nquads))
        .build(),
      BodyHandlers.ofString(),
    )
    check(response.statusCode() in 200..299) { "load answered ${response.statusCode()}: ${response.body()}" }
  }
}

fun parseSelect(body: ByteArray): List<BindingSet> {
  val collector = QueryResultCollector()
  SPARQLResultsJSONParser().apply { setQueryResultHandler(collector) }.parseQueryResult(body.inputStream())
  return collector.bindingSets
}

fun nt(value: Value): String = NTriplesUtil.toNTriplesString(value)

private fun enc(s: String) = URLEncoder.encode(s, UTF_8)
