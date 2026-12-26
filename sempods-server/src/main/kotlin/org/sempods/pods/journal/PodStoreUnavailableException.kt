package org.sempods.pods.journal

import jakarta.ws.rs.core.Response
import org.sempods.commons.jaxrs.errors.ApiErrorDto
import org.sempods.commons.jaxrs.errors.ApiException
import org.sempods.pods.PodId
import java.time.Duration

/**
 * A request needs a pod's store, and the store does not hold the state at the head of the pod's
 * journal. It answers `503`, to reads and writes alike (`write-through.md` §"When the store is not at
 * the head"):
 *
 * - [behind]: the store could not apply a decided record. Each request has it try again, so the
 *   answer says when to come back, in `Retry-After`.
 * - [damaged]: recovery found that the store does not match the journal. Waiting does not help, so
 *   the answer carries no `Retry-After`.
 *
 * The message, for the log, names the pod and the record or the finding. The response names neither.
 */
internal class PodStoreUnavailableException private constructor(
  message: String,
  answer: String,
  private val retryAfter: Duration?,
  cause: Throwable? = null,
) : ApiException(
  statusCode = 503,
  errors = listOf(ApiErrorDto(code = ERROR_ID, message = answer)),
  cause = cause,
  message = message,
  logAsError = true,
) {

  override fun buildResponse(): Response {
    val response = super.buildResponse()
    if (retryAfter == null) return response
    return Response.fromResponse(response).header("Retry-After", retryAfter.toSeconds()).build()
  }

  companion object {
    const val ERROR_ID = "pod.store.unavailable"

    /** Above 0: OkHttp repeats a `503` with `Retry-After: 0` at once. */
    private val RETRY_AFTER = Duration.ofSeconds(10)

    /** The store of [pod] failed with [cause] to apply record [sequence], which the journal decided. */
    fun behind(pod: PodId, sequence: Long, cause: Exception) = PodStoreUnavailableException(
      message = "the store of pod $pod cannot apply record $sequence: ${cause.message}",
      answer = "The pod cannot be read or written at the moment. Try again later.",
      retryAfter = RETRY_AFTER,
      cause = cause,
    )

    /** Recovery ended with [finding], of a kind that refuses requests. */
    fun damaged(finding: RecoveryFinding) = PodStoreUnavailableException(
      message = "the store does not match its journal: $finding",
      answer = "The pod cannot be read or written until its host has repaired it.",
      retryAfter = null,
    )
  }
}
