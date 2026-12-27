package org.sempods.api.pod.system.auth

import com.google.inject.Inject
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.container.ContainerRequestContext
import jakarta.ws.rs.core.HttpHeaders
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.sempods.ExperimentalSempodsServerApi
import org.sempods.api.PodBearerRoutes
import org.sempods.api.ServiceRequestAudit
import org.sempods.commons.json.JsonMappers
import org.sempods.commons.utils.UriEncodingUtil
import org.sempods.mcp.core.BearerChallenge
import org.sempods.pods.HostedPod
import org.sempods.pods.grants.AppHolder
import org.sempods.pods.grants.PersonHolder
import org.sempods.pods.grants.ScopePermission
import org.sempods.pods.grants.GRANTS_MANAGE_SCOPE
import org.sempods.pods.grants.HolderCounts
import org.sempods.pods.grants.PodContextPermissionResolver
import org.sempods.pods.grants.ReachingGrant
import org.sempods.pods.grants.SempodsCredentials
import org.sempods.pods.mongo.persist.PodDbo
import org.sempods.pods.oauth.serviceclients.persist.AuditedGrantChange
import org.sempods.pods.oauth.flows.GrantChange
import org.sempods.pods.oauth.flows.PodGrantManagement
import org.sempods.pods.oauth.flows.PodGrantManagementDenial
import org.sempods.pods.oauth.flows.PodGrantManagementRefusal
import org.sempods.pods.oauth.flows.PodGrantManagementResult
import java.net.URI
import java.net.URISyntaxException
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * [PodGrantManagement] as the answers of `{pod}/_system/auth/grants`: who holds grants on each
 * context, the withdrawal of one direct grant, setting a person's, and revoking an app entirely. The routes are `:sempods-pod-management`'s; each
 * method here reads the pod and the bearer — one whose `manage**` grants reach the context, or one
 * carrying [GRANTS_MANAGE_SCOPE] — runs the operation and words the answer, so a route cannot reach
 * the operation without its checks. What each answers is
 * `sempods-server/docs/auth/service-clients.md` §"Managing grants".
 *
 * Context IRIs, WebIDs and client identifiers arrive as path segments in base64url without padding,
 * as on `_system/resources`: a WebID's slashes would not survive percent-encoding in a segment.
 */
@ExperimentalSempodsServerApi
class PodGrantManagementRoutes @Inject internal constructor(
  private val management: PodGrantManagement,
  private val bearerRoutes: PodBearerRoutes,
  private val resolver: PodContextPermissionResolver,
) {

  /**
   * How many people, owner's apps and services reach each registered context's data, and in
   * `managers` how many only manage it: every context within the caller's reach.
   */
  fun counts(pod: String, requestContext: ContainerRequestContext): Response =
    answer(pod, requestContext, { p, caller -> management.counts(p, caller) }) { counts ->
      ok(mapOf("contexts" to counts.map {
        linkedMapOf<String, Any>("context_iri" to it.contextUri) + holderCounts(it.data) + ("managers" to holderCounts(it.managers))
      }))
    }

  private fun holderCounts(counts: HolderCounts): Map<String, Int> =
    linkedMapOf("people" to counts.people, "apps" to counts.ownerApps, "services" to counts.services)

  /** Who holds grants reaching one context, grouped. */
  fun holders(
    pod: String,
    context: String,
    requestContext: ContainerRequestContext,
  ): Response = answer(pod, requestContext, { p, caller -> management.holders(p, caller, decode(context, "context")) }) { holders ->
    ok(linkedMapOf(
      "context_iri" to holders.contextUri,
      "people" to holders.people.map(::person),
      "apps" to holders.ownerApps.map(::app),
      "services" to holders.services.map { service ->
        linkedMapOf<String, Any?>("client_id" to service.clientId).apply {
          service.name?.let { put("client_name", it) }
          // A service holding the management authority can do nothing with these: its tokens reach no data.
          put("permissions", if (service.reachesData) permissions(service.grants) else emptyList())
          put("grants", grants(service.grants))
          service.lastUsedAt?.let { put("last_used_at", iso(it)) }
          put("grants_version", service.grantsVersion)
        }
      },
    ))
  }

  /**
   * Makes the permissions in [body], `{"permissions": ["write", "read**"]}`, the person's direct grants
   * on the context, and answers their entry as [holders] does. `400` for a body that names none or
   * another, and for a WebID that is not an absolute `http` or `https` IRI.
   */
  fun setPerson(
    pod: String,
    context: String,
    webId: String,
    body: String?,
    requestContext: ContainerRequestContext,
  ): Response {
    val podDbo = bearerRoutes.fetchPodOrThrow(pod)
    val caller = bearerRoutes.requireBearerOrThrow(podDbo, requestContext)
    val contextUri = decode(context, "context")
    val subject = decode(webId, "WebID").takeIf(::isWebId)
      ?: return error(400, "the WebID segment is not an absolute http or https IRI")
    val permissions = permissionsOf(body)
      ?: return error(400, """the body is {"permissions": [...]} naming one or more of read, read**, write, write** and manage**""")
    return answer(podDbo, management.setPerson(bearerRoutes.hosted(podDbo), caller, contextUri, subject, permissions)) {
      val after = permissions.mapTo(mutableSetOf()) { permission -> "$contextUri#${permission.value}" }
      ServiceRequestAudit.change(requestContext, AuditedGrantChange(subject, contextUri, it.before, after))
      ok(person(it.value))
    }
  }

  /** Withdraws a person's direct grants on the context, with the apps acting for them there. */
  fun withdrawPerson(
    pod: String,
    context: String,
    webId: String,
    requestContext: ContainerRequestContext,
  ): Response {
    // Decoded once the pod and the bearer stood, as on every route here.
    lateinit var contextUri: String
    lateinit var subject: String
    return answer(pod, requestContext, { p, caller ->
      contextUri = decode(context, "context")
      subject = decode(webId, "WebID")
      management.withdrawPerson(p, caller, contextUri, subject)
    }) { withdrawn(requestContext, subject, contextUri, it) }
  }

  /** Withdraws one person's delegation to one app on the context, and keeps their own grants and other apps. */
  fun withdrawDelegation(
    pod: String,
    context: String,
    webId: String,
    clientId: String,
    requestContext: ContainerRequestContext,
  ): Response {
    lateinit var contextUri: String
    lateinit var app: String
    return answer(pod, requestContext, { p, caller ->
      contextUri = decode(context, "context")
      val subject = decode(webId, "WebID")
      app = decode(clientId, "client_id")
      management.withdrawDelegation(p, caller, contextUri, subject, app)
    }) { withdrawn(requestContext, app, contextUri, it) }
  }

  /** Withdraws one of the owner's own delegations on the context. */
  fun withdrawApp(
    pod: String,
    context: String,
    clientId: String,
    requestContext: ContainerRequestContext,
  ): Response {
    lateinit var contextUri: String
    lateinit var app: String
    return answer(pod, requestContext, { p, caller ->
      contextUri = decode(context, "context")
      app = decode(clientId, "client_id")
      management.withdrawOwnerApp(p, caller, contextUri, app)
    }) { withdrawn(requestContext, app, contextUri, it) }
  }

  /** Revokes one of the owner's apps entirely: its delegation on every context, its refresh-token families and its consent. */
  fun revokeApp(
    pod: String,
    clientId: String,
    requestContext: ContainerRequestContext,
  ): Response {
    lateinit var app: String
    return answer(pod, requestContext, { p, caller ->
      app = decode(clientId, "client_id")
      management.revokeOwnerApp(p, caller, app)
    }) { withdrawn(requestContext, app, contextUri = null, it) }
  }

  /** Revokes one person's app entirely, as [revokeApp] does the owner's, and keeps their own grants and other apps. */
  fun revokeDelegation(
    pod: String,
    webId: String,
    clientId: String,
    requestContext: ContainerRequestContext,
  ): Response {
    lateinit var app: String
    return answer(pod, requestContext, { p, caller ->
      val subject = decode(webId, "WebID")
      app = decode(clientId, "client_id")
      management.revokeDelegatedApp(p, caller, subject, app)
    }) { withdrawn(requestContext, app, contextUri = null, it) }
  }

  /**
   * Withdraws a service's direct grants on the context, at the grants version `If-Match` names —
   * the `grants_version` of the listing, or the `ETag` of `GET …/service-clients/{clientId}`.
   */
  fun withdrawService(
    pod: String,
    context: String,
    clientId: String,
    ifMatch: String?,
    requestContext: ContainerRequestContext,
  ): Response {
    val podDbo = bearerRoutes.fetchPodOrThrow(pod)
    val caller = bearerRoutes.requireBearerOrThrow(podDbo, requestContext)
    // A missing or malformed If-Match is refused only once the bearer's authority stood, so a bearer
    // without one is answered with its 403 challenge rather than a precondition it could not use.
    val contextUri = decode(context, "context")
    val service = decode(clientId, "client_id")
    val result = management.withdrawService(bearerRoutes.hosted(podDbo), caller, contextUri, service, ifMatch?.let(::grantsVersionOf))
    if (ifMatch != null && result is PodGrantManagementResult.Refused && result.reason == PodGrantManagementRefusal.VERSION_REQUIRED) {
      return error(400, "If-Match is one strong ETag holding the grants_version the listing answered")
    }
    return answer(podDbo, result) { withdrawn(requestContext, service, contextUri, it) }
  }

  /**
   * `204` for a withdrawal, with what it removed from [recipient] on [contextUri] in the audit row. A
   * revocation ends grants across the pod, so its row names no context (`null`).
   */
  private fun withdrawn(requestContext: ContainerRequestContext, recipient: String, contextUri: String?, change: GrantChange<Unit>): Response {
    ServiceRequestAudit.change(requestContext, AuditedGrantChange(recipient, contextUri, change.before, after = emptySet()))
    return Response.noContent().build()
  }

  /** Reads the pod and the bearer, runs [operation], and words a refusal; [done] renders the rest. */
  private inline fun <T> answer(
    pod: String,
    requestContext: ContainerRequestContext,
    operation: (HostedPod, SempodsCredentials) -> PodGrantManagementResult<T>,
    done: (T) -> Response,
  ): Response {
    val podDbo = bearerRoutes.fetchPodOrThrow(pod)
    val caller = bearerRoutes.requireBearerOrThrow(podDbo, requestContext)
    return answer(podDbo, operation(bearerRoutes.hosted(podDbo), caller), done)
  }

  private inline fun <T> answer(podDbo: PodDbo, result: PodGrantManagementResult<T>, done: (T) -> Response): Response =
    when (result) {
      is PodGrantManagementResult.Done -> done(result.value)
      is PodGrantManagementResult.Refused -> refused(result)
      is PodGrantManagementResult.Unauthorized ->
        bearerRoutes.ownerAuthorityRefused(podDbo.name, result.reason, GRANTS_MANAGE_SCOPE, manages = "grants")
      is PodGrantManagementResult.Denied -> denied(podDbo.name, result.reason)
    }

  /**
   * `403 insufficient_scope` with the pod's RFC 6750 challenge, the answer the management authority
   * gives when it does not stand: the token is valid, and what it holds does not cover this.
   */
  private fun denied(podName: String, reason: PodGrantManagementDenial): Response {
    val description = when (reason) {
      PodGrantManagementDenial.NO_MANAGE -> "this caller manages no context on this pod"
      PodGrantManagementDenial.OUT_OF_REACH -> "no manage** grant of this caller reaches this context"
      PodGrantManagementDenial.NOT_EVERY_GRANT ->
        "the manage** grants of this caller do not reach every grant this app holds, or its authority to manage " +
          "the pod; withdraw its grants on each context instead, and only manage** on every context ends the authority"
      PodGrantManagementDenial.SERVICE_SETS_NONE ->
        "a service's manage** grant lists and withdraws grants; it sets no person's"
    }
    return Response.status(403)
      .header(HttpHeaders.WWW_AUTHENTICATE, bearerRoutes.challenge(podName, BearerChallenge.INSUFFICIENT_SCOPE))
      .entity(mapOf("error" to BearerChallenge.INSUFFICIENT_SCOPE, "error_description" to description))
      .type(MediaType.APPLICATION_JSON)
      .build()
  }

  private fun refused(refusal: PodGrantManagementResult.Refused): Response = when (refusal.reason) {
    PodGrantManagementRefusal.UNKNOWN_CONTEXT -> error(404, "no context is registered at this IRI on this pod")
    PodGrantManagementRefusal.OWNER -> error(400, "this WebID owns the pod, which holds every permission on it already")
    PodGrantManagementRefusal.NAMESPACE -> error(400, "the context namespace takes read** and manage** alone, each on every context")
    PodGrantManagementRefusal.NOT_HELD -> error(404, "this holder holds no grant reaching this context")
    PodGrantManagementRefusal.APP_NOT_HELD -> error(404, "this app holds nothing for this holder within this caller's reach")
    PodGrantManagementRefusal.OWNERS_APP -> error(404, "this WebID names the owner, whose apps are revoked under apps, not people")
    PodGrantManagementRefusal.INHERITED -> Response.status(409)
      .entity(linkedMapOf(
        "error_description" to "this grant reaches the context from an ancestor's subtree grant; withdraw it there",
        "inherited_from" to refusal.inheritedFrom,
      ))
      .type(MediaType.APPLICATION_JSON)
      .build()
    PodGrantManagementRefusal.VERSION_MISMATCH -> error(412, "the grants changed since the version If-Match names; read them again")
    PodGrantManagementRefusal.VERSION_REQUIRED -> error(428, "send If-Match with the grants_version the listing answered, as a strong ETag")
  }

  private fun person(person: PersonHolder): Map<String, Any?> = linkedMapOf(
    "web_id" to person.webId,
    "permissions" to permissions(person.grants),
    "grants" to grants(person.grants),
    "delegations" to person.delegations.map(::app),
  )

  private fun app(app: AppHolder): Map<String, Any?> = linkedMapOf<String, Any?>("client_id" to app.clientId).apply {
    app.name?.let { put("client_name", it) }
    put("permissions", permissions(app.grants))
    put("grants", grants(app.grants))
    app.lastUsedAt?.let { put("last_used_at", iso(it)) }
  }

  /** What the holder can do on the context, in the form the context catalogue reports it. */
  private fun permissions(grants: List<ReachingGrant>): List<String> =
    resolver.collapse(grants.mapTo(mutableSetOf()) { it.permission })

  private fun grants(grants: List<ReachingGrant>): List<Map<String, Any?>> =
    grants.map { linkedMapOf("permission" to it.permission.value, "inherited_from" to it.inheritedFrom) }

  /** RFC 3339 in UTC, to the second: what a console shows, without the store's milliseconds. */
  private fun iso(instant: Instant): String = instant.truncatedTo(ChronoUnit.SECONDS).toString()

  /** A base64url segment as the string it encodes, or `400`. */
  private fun decode(segment: String, role: String): String = try {
    UriEncodingUtil.decodeUrlSafeBase64ToUriStrict(segment).toString()
  } catch (e: IllegalArgumentException) {
    throw WebApplicationException(error(400, "the $role segment is not base64url: ${e.message}"))
  }

  /** Whether [uri] can name a person: an absolute `http` or `https` IRI with a host, the scheme in any case (RFC 3986 §3.1). */
  private fun isWebId(uri: String): Boolean = try {
    val parsed = URI(uri)
    parsed.isAbsolute && parsed.scheme.lowercase() in WEB_ID_SCHEMES && !parsed.host.isNullOrEmpty()
  } catch (_: URISyntaxException) {
    false
  }

  /** The permissions in `{"permissions": [...]}`, one or more of the five; `null` for any other body. */
  private fun permissionsOf(body: String?): Set<ScopePermission>? {
    val raw = body?.takeIf { it.isNotBlank() } ?: return null
    val node = try {
      JsonMappers.strict().readTree(raw)
    } catch (_: Exception) {
      return null
    }
    val listed = node.takeIf { it.isObject && it.size() == 1 }?.get("permissions")?.takeIf { it.isArray }?.values() ?: return null
    val permissions = listed.map { element -> element.takeIf { it.isString }?.let { ScopePermission.of(it.stringValue()) } ?: return null }
    return permissions.toSet().takeIf { it.isNotEmpty() }
  }

  /** The version in an `If-Match` of one strong tag; `null` for anything else. */
  private fun grantsVersionOf(ifMatch: String): Long? =
    GRANTS_VERSION_TAG.matchEntire(ifMatch.trim())?.groupValues?.get(1)?.toLongOrNull()

  private fun ok(body: Any): Response =
    Response.ok(body).header(HttpHeaders.CACHE_CONTROL, "no-store").type(MediaType.APPLICATION_JSON).build()

  private fun error(status: Int, description: String): Response =
    Response.status(status).entity(mapOf("error_description" to description)).type(MediaType.APPLICATION_JSON).build()

  private companion object {
    /** A strong entity tag holding a grants version: `"3"`. */
    val GRANTS_VERSION_TAG = Regex(""""(\d{1,18})"""")

    val WEB_ID_SCHEMES = setOf("http", "https")
  }
}
