package org.sempods.query

import org.sempods.commons.jaxrs.errors.ApiErrorDto
import org.sempods.commons.jaxrs.errors.ApiException
import java.time.Duration

/**
 * A SPARQL read ran into the pod's execution bound
 * ([`SPS-SPARQL-019`](https://github.com/sempods/sempods-spec/blob/main/spec/core/sparql.md#SPS-SPARQL-019)).
 *
 * It answers `500`, the status [`SPS-CORE-014`](https://github.com/sempods/sempods-spec/blob/main/spec/core/index.md#SPS-CORE-014)
 * gives a server-side failure, with [ERROR_ID] as its error code, so a caller can tell the bound
 * from any other failure. The message names the bound and nothing of the query or the store.
 */
class SparqlExecutionBoundException(bound: Duration, cause: Throwable) : ApiException(
  statusCode = 500,
  errors = listOf(
    ApiErrorDto(
      code = ERROR_ID,
      message = "The query exceeded the pod's execution bound of ${bound.toSeconds()} seconds.",
    ),
  ),
  cause = cause,
  message = "SPARQL query exceeded the execution bound of ${bound.toSeconds()} s",
) {

  companion object {
    const val ERROR_ID = "sparql.execution-bound-exceeded"
  }
}
