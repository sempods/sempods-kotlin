package org.sempods.spike.fuseki

import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets.UTF_8
import kotlin.test.Test

/**
 * How many contexts a scope can name. The protocol carries each as a parameter, twice (`default-graph-
 * uri` and `named-graph-uri`), and a pod with many contexts reads AllContexts in a shared dataset that
 * way. Three carriers: a form body, the URL, and the query text itself.
 */
class ScopeSizeTest {

  private val dataset = Fuseki.shared

  @Test
  fun `how many contexts a scope can name`() {
    val pod = Pod("many")
    val contexts = (0 until 5_000).map { pod.context("c$it") }
    val r = nt(pod.resource("r"))
    contexts.chunked(1_000).forEach { chunk ->
      dataset.updateOk("INSERT DATA { ${chunk.joinToString(" ") { "GRAPH ${nt(it)} { $r ${nt(ex("p"))} \"x\" }" }} }")
    }
    val query = "SELECT (COUNT(*) AS ?n) WHERE { GRAPH ?g { ?s ?p ?o } }"

    println("| contexts | form body | URL | FROM / FROM NAMED in the text |")
    println("|---|---|---|---|")
    for (k in listOf(100, 499, 500, 501, 999, 1_000, 1_001, 2_000, 5_000)) {
      val scope = contexts.take(k)
      val form = dataset.query(query, "application/sparql-results+json", ProtocolDataset.of(scope)).describe()

      val url = "${dataset.url}?query=${enc(query)}&" + ProtocolDataset.of(scope).params().joinToString("&") { (n, v) -> "$n=${enc(v)}" }
      val viaUrl = runCatching {
        Fuseki.http.send(
          HttpRequest.newBuilder(URI(url)).header("Accept", "application/sparql-results+json").GET().build(),
          HttpResponse.BodyHandlers.ofByteArray(),
        ).describe()
      }.getOrElse { "fails: ${it.javaClass.simpleName}" } + " (${url.length / 1024} KiB)"

      val inText = "SELECT (COUNT(*) AS ?n) " + scope.joinToString(" ") { "FROM ${nt(it)} FROM NAMED ${nt(it)}" } +
        " WHERE { GRAPH ?g { ?s ?p ?o } }"
      val viaText = Fuseki.http.send(
        HttpRequest.newBuilder(URI(dataset.url))
          .header("Content-Type", "application/sparql-query")
          .header("Accept", "application/sparql-results+json")
          .POST(HttpRequest.BodyPublishers.ofString(inText))
          .build(),
        HttpResponse.BodyHandlers.ofByteArray(),
      ).describe()
      println("| $k | $form | $viaUrl | $viaText |")
    }
    finding("scope size", "see the table above")
  }

  private fun HttpResponse<ByteArray>.describe(): String =
    if (statusCode() == 200) {
      "200, ${parseSelect(body()).single().getValue("n").stringValue()} read"
    } else {
      "${statusCode()} ${String(body()).lineSequence().firstOrNull { it.isNotBlank() }?.take(80)}"
    }

  private fun enc(s: String) = URLEncoder.encode(s, UTF_8)
}
