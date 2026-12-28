package org.sempods.api.pod.system.contexts

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import com.google.inject.Inject
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.Response
import org.eclipse.rdf4j.model.Model
import org.eclipse.rdf4j.model.util.Values
import org.sempods.ExperimentalSempodsServerApi
import org.sempods.SempodsConfig
import org.sempods.api.PodBearerRoutes
import org.sempods.api.pod.resources.RepresentationTags
import org.sempods.api.pod.resources.WriteConditions
import org.sempods.pods.ContextRemoval
import org.sempods.pods.PodFacade
import org.sempods.pods.contexts.ContextPathRules
import org.sempods.pods.contexts.persist.PodContextDbo
import org.sempods.pods.grants.CONTEXTS_MANAGE_SCOPE
import org.sempods.pods.grants.PodManageReach
import org.sempods.pods.grants.SempodsCredentials
import org.sempods.pods.oauth.flows.PodOwnerAuthority
import org.sempods.pods.oauth.flows.PodOwnerAuthorityCheck
import java.net.URI

/**
 * The context lifecycle as two checked operations, [put] and [remove], for the routes of the
 * spec's optional `context-management` module in `:sempods-context-management`.
 *
 * **Why the decisions stay here.** Who may manage a context is this implementation's grant model —
 * the owner's [CONTEXTS_MANAGE_SCOPE] authority or a covering `#manage**` grant — and deleting one
 * cascades into grants, refresh tokens, media assignments and the store ([ContextRemoval]).
 * Both hold whether a route asks or not; the consent dialog creates contexts too, under the same
 * naming rules ([ContextPathRules]). So each operation runs every check itself, in the order the
 * routes answer them, and a caller cannot mutate without them. The module owns the wire surface.
 *
 * Every refusal is thrown as a [WebApplicationException] carrying its answer, as the server's other
 * route helpers do ([PodBearerRoutes]).
 */
@ExperimentalSempodsServerApi
class PodContextLifecycleRoutes @Inject internal constructor(
  private val podFacade: PodFacade,
  private val contextRemoval: ContextRemoval,
  private val manageReach: PodManageReach,
  private val ownerAuthority: PodOwnerAuthority,
  private val bearerRoutes: PodBearerRoutes,
  private val config: SempodsConfig,
) {

  /**
   * Creates the context [contextPath] names on [pod], or replaces the [label], [description] and
   * [public] of the one registered there: `201` or `200` with its registry description in the
   * representation [accept] selects (`SPS-CTX-015`, `SPS-CTX-016`, `SPS-CTX-037`). A replacement
   * clears what the request leaves out, makes the context private without [public]
   * (`SPS-CTX-027`), and leaves its statements and the grants anchored at it alone.
   *
   * The checks, in order: `406` for an [accept] nothing here satisfies, so nothing changes for an
   * answer nobody can read; `404` for an unknown pod; `400` for a path that cannot be a context;
   * then [caller], authenticated by the route; `403` without the authority, whether the context
   * exists or not (`SPS-CORE-018`); `400` for a name the rules refuse, on creation only
   * (`SPS-CTX-010`, `SPS-CTX-013`, `SPS-CTX-014`); and `412` where [conditions] do not hold.
   *
   * **[conditions] are evaluated as RFC 9110 §13 says** (sempods-spec#181), against the strong
   * validator of the representation [accept] selects ([ContextRegistryResponses.tag]), so a tag
   * read as JSON-LD does not match an N-Quads request. The tag of a compressed read matches too
   * ([RepresentationTags.withCompressed]). `If-None-Match: *` creates only, and
   * `If-Match: *` replaces only. Authorization comes first, so `412` tells nothing to a caller who
   * may not manage the context.
   *
   * **The write lands on the row the conditions were evaluated against.** A replacement names the
   * row it read ([PodFacade.replaceContext]), and a creation loses to a row created first. Where
   * another request got in between, the request is authorized and decided again on what is there
   * now, a few times before it gives up with `500`.
   */
  fun put(
    pod: String,
    contextPath: String,
    label: String?,
    description: String?,
    public: Boolean,
    accept: String?,
    conditions: WriteConditions,
    caller: () -> SempodsCredentials,
  ): Response {
    val format = ContextRegistryNegotiation.select(accept) ?: return ContextRegistryResponses.notAcceptable()
    val contextUri = contextUri(pod, contextPath)
    val newLabel = label?.trim()?.ifBlank { null }
    val newDescription = description?.trim()?.ifBlank { null }

    repeat(WRITE_ATTEMPTS) {
      // Authorized on every attempt: a deletion that got in first took the grants anchored at the context.
      val createdBy = authorize(pod, contextUri, caller())
      val current = podFacade.findContext(pod, contextUri)
      if (current == null) {
        ContextPathRules.rejectionReason(ContextPathRules.normalize(contextPath))?.let { throw ContextRegistryResponses.badContextPath(it) }
      }
      conditions.requireHold(
        current = RepresentationTags.withCompressed(listOfNotNull(current?.let { ContextRegistryResponses.tag(format, registryModel(it, pod)) })),
        exists = current != null,
      )
      if (current == null) {
        podFacade.registerContext(
          podName = pod,
          contextUri = contextUri,
          label = newLabel,
          description = newDescription,
          public = public,
          createdBy = createdBy,
        )?.let { return description(status = 201, row = it, format = format, pod = pod) }
      } else {
        podFacade.replaceContext(current = current, label = newLabel, description = newDescription, public = public)
          ?.let { return description(status = 200, row = it, format = format, pod = pod) }
      }
      // Another request created, replaced or deleted the context between the lookup and the write.
    }
    throw WebApplicationException(
      Response.status(500).entity("the context $contextUri kept changing; send the request again").type("text/plain").build()
    )
  }

  /**
   * Deletes the context [contextPath] names on [pod], with everything that hangs on it
   * ([ContextRemoval.remove]): `204`. The checks, in order: `404` for an unknown pod, `400` for a
   * path that cannot be a context, then [caller], `403` without the authority, and `404` where no
   * such context is registered. A removal that stopped halfway counts as registered: this one
   * resumes it. One still running holds the pod's write block, and this request waits for it and
   * then answers `404`, also where the context was created again meanwhile: it removes the row it
   * found when it arrived.
   */
  fun remove(pod: String, contextPath: String, caller: () -> SempodsCredentials): Response {
    val contextUri = contextUri(pod, contextPath)
    authorize(pod, contextUri, caller())
    if (!contextRemoval.remove(podName = pod, context = contextUri)) throw ContextRegistryResponses.unknownContext()
    return Response.noContent().build()
  }

  /** The context IRI [contextPath] names on [pod]: `404` for an unknown pod, then `400`. */
  private fun contextUri(pod: String, contextPath: String): URI {
    bearerRoutes.fetchPodOrThrow(pod)
    return ContextRegistryResponses.contextUri(podBaseUrl(pod), contextPath)
  }

  /**
   * Authorizes creating, replacing or deleting [contextUri] and returns the subject to record as its
   * creator. Making a context public or private is a replacement and needs nothing more
   * (`SPS-CTX-019`).
   *
   * Two allow paths, both read off the same pod access token:
   * 1. The owner's own authority, held by a service that manages the pod: its token carries
   *    [CONTEXTS_MANAGE_SCOPE], and the authority still stands and names the pod's current owner
   *    ([PodOwnerAuthority]). It reaches every context, registered or not, and needs nothing granted.
   * 2. A `manage**` grant reaching [contextUri] — on it, on an ancestor by the slash-delimited rule, or
   *    on the context namespace — a service client, or an app the owner or another person delegated
   *    it to, as far as that person still holds it ([PodManageReach]). On the namespace it lets an
   *    app give a fresh pod its first context (`SPS-CTX-019`). It needs no write grant:
   *    replacing or deleting a context is administration, not a write into it (`SPS-CTX-019`). The
   *    grant routes ask the same.
   *
   * **Ownership alone is neither.** A bearer whose `sub` owns the pod is an application holding
   * what was approved for it (`SPS-GRANT-011`, `SPS-GRANT-013`); an app approved for one context
   * must not delete the rest because the person behind its token could.
   *
   * [credentials] are authenticated already. A withdrawn [CONTEXTS_MANAGE_SCOPE] authority is
   * `401`; a caller holding neither path `403`, whether the context exists or not (`SPS-CORE-018`).
   */
  private fun authorize(pod: String, contextUri: URI, credentials: SempodsCredentials): String {
    val podDbo = bearerRoutes.fetchPodOrThrow(pod)
    if (CONTEXTS_MANAGE_SCOPE in credentials.oauthScopes) {
      when (val check = ownerAuthority.check(bearerRoutes.hosted(podDbo), credentials, CONTEXTS_MANAGE_SCOPE)) {
        is PodOwnerAuthorityCheck.Standing -> return check.authority.webId
        is PodOwnerAuthorityCheck.Refused ->
          throw WebApplicationException(bearerRoutes.ownerAuthorityRefused(pod, check.reason, CONTEXTS_MANAGE_SCOPE, manages = "contexts"))
      }
    }

    if (manageReach.of(bearerRoutes.hosted(podDbo), credentials).covers(contextUri.toString())) {
      return credentials.tokenSub ?: credentials.oauthClientId ?: throw WebApplicationException(
        Response.status(403).entity("this caller carries no identity to record as the context's creator").type("text/plain").build()
      )
    }

    throw WebApplicationException(
      Response.status(403).entity("missing manage** permission for context '$contextUri'").type("text/plain").build()
    )
  }

  private fun podBaseUrl(pod: String): String = "${config.apiBaseUrl}${pod}/"

  private companion object {
    /** How often a `PUT` is decided again after another request changed the context first. */
    const val WRITE_ATTEMPTS = 3
  }

  private fun registryModel(row: PodContextDbo, pod: String): Model =
    PodContextRegistryRdf.describe(row = row, podBaseUrl = podBaseUrl(pod))

  /** A created or replaced context, as its registry description (`SPS-CTX-037`). */
  private fun description(status: Int, row: PodContextDbo, format: RegistryFormat, pod: String): Response {
    val builder = Response.status(status)
      .entity(ContextRegistryResponses.entity(format, registryModel(row, pod), Values.iri(row.contextUri)) { row.toPutResponse() })
      .type(format.contentType)
    // No `ETag` here: the stored state differs from the request body, and RFC 9110 §9.3.4 gives
    // such a write no validator (`SPS-CTX-037`). A client reads the context for its next `If-Match`.
    return ContextRegistryResponses.deprecationHeaders(builder, format).build()
  }

  private fun PodContextDbo.toPutResponse(): PutPodContextResponse = PutPodContextResponse(
    contextIri = contextUri,
    label = label,
    description = description,
    public = isPublic,
    createdAt = createdAt.toString(),
  )
}

/**
 * The transitional `application/json` answer to a context `PUT`: the created or replaced context's
 * metadata. Goes with [#184](https://github.com/sempods/sempods-kotlin/issues/184) like the
 * listing's envelopes.
 */
data class PutPodContextResponse(
  @field:JsonProperty("context_iri")
  val contextIri: String,

  @field:[JsonProperty JsonInclude(JsonInclude.Include.NON_EMPTY)]
  val label: String?,

  @field:[JsonProperty JsonInclude(JsonInclude.Include.NON_EMPTY)]
  val description: String?,

  val public: Boolean = false,

  val createdAt: String,
)
