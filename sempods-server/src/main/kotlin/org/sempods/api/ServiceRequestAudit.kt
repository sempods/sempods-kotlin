package org.sempods.api

import com.google.inject.Inject
import io.github.oshai.kotlinlogging.KotlinLogging
import jakarta.ws.rs.container.ContainerRequestContext
import jakarta.ws.rs.container.ContainerResponseContext
import jakarta.ws.rs.container.ContainerResponseFilter
import jakarta.ws.rs.ext.Provider
import org.sempods.commons.logging.LogSafeText
import org.sempods.pods.grants.SempodsCredentials
import org.sempods.pods.mongo.persist.PodDao
import org.sempods.pods.oauth.serviceclients.persist.AuditedGrantChange
import org.sempods.pods.oauth.serviceclients.persist.PodServiceAuditLogDao
import org.sempods.pods.oauth.serviceclients.persist.PodServiceAuditLogDbo
import java.time.Instant

/**
 * Marks a request a service client makes for the audit log, which [ServiceAuditResponseFilter]
 * writes once the answer is known. Every route that authenticates a bearer calls [note]
 * ([PodBaseEndpoint.authenticate], [PodBearerRoutes]); a route that changes grants adds the change
 * ([change]).
 */
internal object ServiceRequestAudit {

  private const val PROPERTY = "org.sempods.api.ServiceRequestAudit"

  /** Marks [request] for the audit log where [credentials] are a service client's. */
  fun note(request: ContainerRequestContext, credentials: SempodsCredentials) {
    if (!credentials.serviceClient) return
    val clientId = credentials.oauthClientId ?: return
    val api = podApiRequest(request)
    request.setProperty(
      PROPERTY,
      PendingServiceAudit(
        pod = credentials.pod.name,
        clientId = clientId,
        operation = api.method,
        path = "/${api.path}" + api.query?.takeIf { it.isNotBlank() }?.let { "?$it" }.orEmpty(),
      ),
    )
  }

  /** Adds what [request] changed in someone's grants to its audit row, where it has one. */
  fun change(request: ContainerRequestContext, change: AuditedGrantChange) {
    pending(request)?.change = change
  }

  fun pending(request: ContainerRequestContext): PendingServiceAudit? = request.getProperty(PROPERTY) as? PendingServiceAudit
}

/** A service request waiting for its answer. [ts] is when it was authenticated. */
internal class PendingServiceAudit(
  val pod: String,
  val clientId: String,
  val operation: String,
  val path: String,
  val ts: Instant = Instant.now(),
) {
  var change: AuditedGrantChange? = null
}

/**
 * Writes the audit row of a service request [ServiceRequestAudit] marked, with the status it was
 * answered with. Best-effort: a failure is logged and swallowed, since the audit must never break
 * the request. An unmapped exception still reaches here as a response (`ApiExceptionMapper`).
 */
@Provider
internal class ServiceAuditResponseFilter @Inject constructor(
  private val podDao: PodDao,
  private val auditLog: PodServiceAuditLogDao,
) : ContainerResponseFilter {

  override fun filter(request: ContainerRequestContext, response: ContainerResponseContext) {
    val pending = ServiceRequestAudit.pending(request) ?: return
    try {
      val podId = podDao.fetchByName(pending.pod)?.id ?: return
      auditLog.record(
        PodServiceAuditLogDbo(
          ts = pending.ts,
          podId = podId,
          clientId = pending.clientId,
          operation = pending.operation,
          path = pending.path,
          statusCode = response.status,
          grantChange = pending.change,
        ),
      )
    } catch (t: Throwable) {
      logger.warn(t) {
        "[oauth/access] Failed to write service-client audit entry for pod='${pending.pod}', " +
            "clientId='${LogSafeText.of(pending.clientId)}': ${t.message}"
      }
    }
  }

  private companion object {
    private val logger = KotlinLogging.logger {}
  }
}
