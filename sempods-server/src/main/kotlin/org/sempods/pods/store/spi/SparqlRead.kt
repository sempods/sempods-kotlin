package org.sempods.pods.store.spi

import org.eclipse.rdf4j.model.Value
import java.time.Duration

/**
 * A SPARQL read query as the pod layer hands it to a store.
 *
 * The pod layer has already refused updates and `SERVICE` in [text]
 * ([`SPS-SPARQL-005`](https://github.com/sempods/sempods-spec/blob/main/spec/core/sparql.md#SPS-SPARQL-005)).
 * The store binds [bindings] to the query's variables without splicing them into the text, and stops
 * the query once [timeout] has passed
 * ([`SPS-SPARQL-019`](https://github.com/sempods/sempods-spec/blob/main/spec/core/sparql.md#SPS-SPARQL-019)).
 * It reports that with RDF4J's [org.eclipse.rdf4j.query.QueryInterruptedException], whether before
 * the first row or while the result is read, so the pod layer can tell the caller the bound was
 * reached.
 *
 * Where [includeInferred] is `false`, the store answers from the statements written to it alone,
 * none it infers. The pod layer reads a pod's state that way to check it against the journal's hash,
 * which counts written statements only.
 */
data class SparqlRead @JvmOverloads constructor(
  val text: String,
  val timeout: Duration,
  val bindings: Map<String, Value> = emptyMap(),
  val includeInferred: Boolean = true,
)
