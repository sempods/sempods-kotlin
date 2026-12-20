package org.sempods.pods.contexts

import org.sempods.commons.jaxrs.errors.ApiErrorDto
import org.sempods.commons.jaxrs.errors.ApiException
import java.net.URI

/**
 * A creation under [context], or a write into it, met the context's removal in progress
 * ([org.sempods.pods.ContextRemoval]). It answers `409`: the request was authorized, and the pod's
 * state changed underneath it (`SPS-CORE-014`). Once the removal ends, the IRI is free again.
 */
internal class ContextRemovalInProgressException(context: URI) : ApiException(
  statusCode = 409,
  errors = listOf(
    ApiErrorDto(
      code = ERROR_ID,
      message = "the context <$context> is being removed",
    ),
  ),
  message = "the context $context is being removed",
) {

  companion object {
    const val ERROR_ID = "pod.context.removal-in-progress"
  }
}
