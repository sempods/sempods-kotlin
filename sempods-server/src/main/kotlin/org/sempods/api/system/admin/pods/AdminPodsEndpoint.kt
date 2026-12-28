package org.sempods.api.system.admin.pods

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import com.google.inject.Inject
import com.mongodb.MongoWriteException
import org.sempods.commons.identity.WebIdUriDeriver
import org.sempods.commons.json.JsonMappers
import org.sempods.commons.mongo.isDuplicateKey
import org.sempods.commons.logging.LogSafeText
import org.sempods.SempodsFacade
import org.sempods.SempodsUriBuilder
import org.bson.types.ObjectId
import org.sempods.admin.AdminAuthorizer
import org.sempods.api.system.admin.AdminAuthorizedEndpoint
import org.sempods.pods.HostedPod
import org.sempods.pods.IriSyntax
import org.sempods.pods.PodFacade
import org.sempods.pods.PodWriteBlocks
import org.sempods.pods.ServedModules
import org.sempods.pods.grants.ScopePermission
import org.sempods.pods.mongo.persist.PodDao
import org.sempods.pods.mongo.persist.PodDbo
import org.sempods.pods.mongo.persist.toHostedPod
import org.sempods.pods.oauth.flows.PodServiceClientProvisioning
import org.sempods.pods.oauth.flows.PodServiceClientRefusal
import org.sempods.pods.oauth.flows.PodServiceClientRequest
import org.sempods.pods.oauth.flows.PodServiceClientResult
import org.sempods.pods.store.spi.PodGraphStores
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.DELETE
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.PATCH
import jakarta.ws.rs.POST
import jakarta.ws.rs.PUT
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import java.net.URI
import io.github.oshai.kotlinlogging.KotlinLogging
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode

/**
 * Host-level pod lifecycle, a pod's display name and description, and app service-client
 * provisioning over HTTP, authorized through [AdminAuthorizer]. Its KDoc explains why pod-scoped
 * permissions cannot express this authority.
 *
 * Routes (all gated by [requireAdminOrThrow], see [AdminAuthorizedEndpoint]):
 *
 * ```
 * GET    /_system/admin/pods?owner={webId}[&owner={webId}…]
 * PUT    /_system/admin/pods/{pod}                             {ownerEmail | ownerWebId, displayName?, description?}
 * DELETE /_system/admin/pods/{pod}[?owner={webId}]
 * GET    /_system/admin/pods/{pod}
 * PATCH  /_system/admin/pods/{pod}[?owner={webId}]              {displayName?, description?}
 * POST   /_system/admin/pods/{pod}/service-clients/{clientId}   {expectedRegistrationId?, expectedSecretId?}
 * ```
 *
 * The only root resource under `_system/admin` since the maintenance route was retired with the
 * legacy decommission. JAX-RS selects root resources by literal character
 * count, so `_system/admin/pods` (18) still wins over `PodResourceEndpoint`'s `{pod: [^/]+}` (0) —
 * a pod may not be named `_system`. `AdminPodsEndpointHttpTest` guards that.
 *
 * Takes the module facades directly rather than a service abstraction over them: this endpoint *is*
 * where pod lifecycle happens, so it must never route back out over a pod-scoped HTTP binding —
 * that would be a request calling itself. With the facades named here there is no binding left that
 * could point anywhere else.
 */
@Path("_system/admin/pods")
@Consumes(MediaType.APPLICATION_JSON)
@Produces(MediaType.APPLICATION_JSON)
class AdminPodsEndpoint @Inject internal constructor(
  private val sempodsFacade: SempodsFacade,
  private val podDao: PodDao,
  private val podFacade: PodFacade,
  private val webIdUriDeriver: WebIdUriDeriver,
  private val podServiceClientProvisioning: PodServiceClientProvisioning,
  private val sempodsUriBuilder: SempodsUriBuilder,
  private val served: ServedModules,
  private val podGraphStores: PodGraphStores,
  private val writeBlocks: PodWriteBlocks,
  adminAuthorizer: AdminAuthorizer,
) : AdminAuthorizedEndpoint(adminAuthorizer) {

  /**
   * The pods whose stored owner is one of the `owner` WebIDs, by pod name. Why `owner` repeats is
   * `sempods-server/docs/host-provisioning.md` §"Listing an owner's pods". Each value is widened to
   * its URN twin ([WebIdUriDeriver.derivableAliases]), as the owner check at sign-in is.
   *
   * 400 for no `owner`, more than [MAX_OWNERS] values, or a value that is not an absolute IRI. A
   * well-formed WebID the host never stored as an owner is not an error; it matches nothing.
   */
  @GET
  fun listPodsByOwner(
    @HeaderParam("Authorization") authorization: String?,
    @QueryParam("owner") owners: List<String>?,
  ): Response {

    requireAdminOrThrow(authorization)
    val values = owners.orEmpty().map { it.trim() }
    if (values.isEmpty()) throw badRequest("owner is required")
    if (values.size > MAX_OWNERS) throw badRequest("at most $MAX_OWNERS owner values are accepted")
    values.forEach { value ->
      IriSyntax.rejectionReason(value)?.let { throw badRequest("invalid owner: $it") }
    }

    val pods = podDao.fetchByOwners(values.flatMap(webIdUriDeriver::derivableAliases).toSet())
      .map {
        OwnedPod(
          pod = it.name,
          displayName = it.displayName?.takeIf(String::isNotBlank),
          owner = it.owner,
          description = it.description?.takeIf(String::isNotBlank),
        )
      }
    return Response.ok(OwnedPodsResponse(pods = pods)).build()
  }

  /**
   * Creates the pod for the owner named by exactly one of `ownerEmail` and `ownerWebId`. The owner is
   * stored as a WebID — sempods knows persons only as WebID URIs, and the caller's own user ids must
   * not be sent here.
   *
   * The owner is checked before the pod is looked up, so a request naming an owner no pod can have
   * is a 400 whether or not the pod exists.
   *
   * Idempotent: an existing pod yields 200 `alreadyExists` and its stored owner is **not**
   * overwritten — this route creates pods, it does not transfer ownership. A fresh pod yields 201
   * `created`.
   *
   * `displayName` and `description` name and describe the fresh pod, as [updatePod] would. A blank
   * one counts as absent; one over its limit is a 400 whether or not the pod exists. An existing pod
   * keeps both as they are: this route creates pods, [updatePod] changes them.
   *
   * `managementClient` registers that `did:web` service on the fresh pod, holding the authority to
   * manage it for the owner. It is written before the pod's row, so a pod exists only with it
   * ([PodServiceClientProvisioning.provisionManagement]). An existing pod is left as it is, this
   * member included. A deployment without `:sempods-pod-management` offers no such authority, and
   * answers the member 400 ([ServedModules.serviceManagementScopes]).
   *
   * A name under which an earlier pod left its store is a 409, and nothing is created: the new owner
   * would read the earlier pod's statements. Deleting the name removes that store ([deletePod]).
   *
   * The pod's store is set up before its row as well ([PodGraphStores.create]). Each stage takes back
   * what was staged when it fails, the management client and the store:
   *
   * - A store that cannot be set up takes both back, the store only while no pod holds the name.
   * - A row the name's unique index refuses is a create that lost the race to another process. It
   *   answers `alreadyExists`, takes the management client back and keeps the store, the winner's.
   * - A row that fails otherwise takes both back once the row is known not to be there: a write that
   *   failed after the row landed leaves the pod whole.
   *
   * From the existence check on it runs in the pod's write block ([PodWriteBlocks]): no write to the
   * name and no other create or delete of it runs meanwhile in this process.
   */
  @PUT
  @Path("{pod}")
  fun createPod(
    @HeaderParam("Authorization") authorization: String?,
    @PathParam("pod") pod: String,
    body: String?,
  ): Response {

    val adminClientId = requireAdminOrThrow(authorization)
    val request = parseBody(body, CreatePodRequest::class.java)
      ?: throw badRequest("missing JSON request body")
    requireTextOrNull(JsonMappers.strict().readTree(checkNotNull(body)), DISPLAY_NAME, DESCRIPTION)
    val ownerWebId = ownerWebIdOf(request)
    // Every value sent is checked, a blank one included: read as absent, it would create the pod
    // without the service the caller asked for, and a corrected retry would find the pod there.
    val managementClient = request.managementClient?.trim()?.also {
      if (served.serviceManagementScopes.isEmpty()) {
        throw badRequest("managementClient is not served here: this deployment offers no authority to manage a pod")
      }
      if (!podServiceClientProvisioning.acceptsManagementClient(it)) {
        throw badRequest("managementClient must be a did:web identifier whose segments are letters, digits, '.', '-' and '_', with no port")
      }
    }
    val managementClientName = request.managementClientName?.trim()?.takeIf { it.isNotEmpty() }
    val displayName = request.displayName?.let { boundedText(it, DISPLAY_NAME, MAX_DISPLAY_NAME) }?.takeIf { it.isNotEmpty() }
    val description = request.description?.let { boundedText(it, DESCRIPTION, MAX_DESCRIPTION) }?.takeIf { it.isNotEmpty() }

    return writeBlocks.run(pod) {
      if (sempodsFacade.existsPod(pod)) {
        return@run Response.ok(PodLifecycleResponse(pod = pod, result = ALREADY_EXISTS)).build()
      }
      try {
        SempodsUriBuilder.checkPodName(pod)
      } catch (e: IllegalArgumentException) {
        throw badRequest(e.message ?: "invalid pod name")
      }

      // The management client first, under the id the row will have; see the KDoc.
      val podId = ObjectId()
      val hosted = PodDbo(id = podId, name = pod, owner = ownerWebId, displayName = displayName, description = description)
        .toHostedPod(sempodsUriBuilder)
      // No pod has the name, so a store that applied records is an earlier pod's: MongoDB was set up
      // anew over a kept store, say. Refused rather than dropped, since those statements may be the
      // only copy of a pod whose row this server cannot see.
      if (podGraphStores.forPod(hosted.ref)?.applied() != null) {
        logger.warn { "Admin '$adminClientId' was refused pod '$pod': the store of an earlier pod of that name is still there" }
        throw WebApplicationException(
          errorResponse(409, "the store of an earlier pod '$pod' is still there; delete '$pod' to remove it, then create the pod"),
        )
      }

      managementClient?.let { clientId ->
        podServiceClientProvisioning.provisionManagement(
          pod = hosted,
          clientId = clientId,
          label = managementClientName ?: clientId,
          owner = ownerWebId,
          ownerUris = webIdUriDeriver.derivableAliases(ownerWebId).toSet(),
          scopes = served.serviceManagementScopes,
        )
      }

      // Each stage takes back what was staged when it fails; see the KDoc.
      try {
        podGraphStores.create(hosted.ref)
      } catch (e: Exception) {
        // No row was written. A store under a name a pod holds is that pod's.
        val nameFree = runCatching { podDao.fetchByName(pod) == null }.getOrDefault(false)
        unstage(e, hosted, managementClient != null, dropStore = nameFree)
        throw if (e is IllegalArgumentException) badRequest(e.message ?: "invalid pod") else e
      }
      try {
        podDao.insert(
          name = pod,
          owner = ownerWebId,
          id = podId,
          serviceClientEpoch = managementClient?.let { PodServiceClientProvisioning.MANAGEMENT_EPOCH },
          displayName = displayName,
          description = description,
        )
      } catch (e: Exception) {
        // Unique index on the pod name — a concurrent create won the race. The post-condition the
        // caller asked for holds either way, so this stays idempotent rather than surfacing a 500.
        // Only for that case: another write failure reported as `alreadyExists` would tell the
        // caller a pod is there when none is.
        if (e is MongoWriteException && e.isDuplicateKey()) {
          unstage(e, hosted, managementClient != null, dropStore = false)
          return@run Response.ok(PodLifecycleResponse(pod = pod, result = ALREADY_EXISTS)).build()
        }
        // Any other failure may have come after the row was written, a lost acknowledgement say.
        // Where that cannot be ruled out, nothing goes.
        if (runCatching { podDao.fetchById(podId) == null }.getOrDefault(false)) {
          unstage(e, hosted, managementClient != null, dropStore = true)
        }
        throw if (e is IllegalArgumentException) badRequest(e.message ?: "invalid pod") else e
      }

      logger.info { "Admin '$adminClientId' created pod '$pod' for owner '$ownerWebId'" }
      Response.status(201).entity(PodLifecycleResponse(pod = pod, result = CREATED)).build()
    }
  }

  /**
   * Takes back what [createPod] staged before the row: the management client, and the store where
   * [dropStore]. Each is tried whatever the other did, and what fails is added to [cause].
   */
  private fun unstage(cause: Exception, hosted: HostedPod, managementClient: Boolean, dropStore: Boolean) {
    if (managementClient) {
      runCatching { podServiceClientProvisioning.discardManagement(hosted) }.onFailure(cause::addSuppressed)
    }
    if (dropStore) {
      runCatching { podGraphStores.drop(hosted.ref) }.onFailure(cause::addSuppressed)
    }
  }

  /**
   * Deletes the pod and everything cascading from it (RDF resources, contexts, grants, tokens,
   * service-client registrations, audit log — see [org.sempods.SempodsFacade.deletePod]).
   *
   * Without `owner`, idempotent: deleting an unknown pod answers 204 as well. It removes nothing but
   * the store an earlier pod may have left under the name, which [createPod] refuses to take over.
   * Callers keeping their own per-pod state (a stored credential row, say) clean that up on their
   * side — the server does not know about it.
   *
   * With `owner`, a precondition: the pod is deleted only while its stored owner is that WebID or
   * its URN twin ([WebIdUriDeriver.derivableAliases]), as the listing matches it. 204 deleted, 412
   * the pod has another owner, 404 there is no pod of that name; 400 for more than one `owner`, or
   * one that is not an absolute IRI. The owner is compared on the row read here, and
   * [SempodsFacade.deletePod] deletes that row's pod by its id and no other. That is atomic because
   * a stored owner never changes: [createPod] does not transfer ownership.
   *
   * Two such deletes can read the same row, and only the one that removes it answers 204. The other
   * reads the name again: 404 when no pod holds it, 412 when a pod created since does — the pod it
   * checked is gone either way.
   */
  @DELETE
  @Path("{pod}")
  fun deletePod(
    @HeaderParam("Authorization") authorization: String?,
    @PathParam("pod") pod: String,
    @QueryParam("owner") owners: List<String>?,
  ): Response {

    val adminClientId = requireAdminOrThrow(authorization)
    val expectedOwner = expectedOwnerOf(owners)
      ?: return deleteUnconditionally(adminClientId = adminClientId, pod = pod)

    val stored = podDao.fetchByName(pod)
      ?: throw WebApplicationException(errorResponse(404, "unknown pod '$pod'"))
    if (stored.owner !in webIdUriDeriver.derivableAliases(expectedOwner)) {
      throw WebApplicationException(errorResponse(412, "pod '$pod' is not owned by the expected owner"))
    }

    val podId = checkNotNull(stored.id) { "a stored pod has an id" }
    if (!sempodsFacade.deletePod(podId)) {
      podDao.fetchByName(pod)?.let {
        throw WebApplicationException(errorResponse(412, "pod '$pod' was created again since it was checked"))
      }
      throw WebApplicationException(errorResponse(404, "unknown pod '$pod'"))
    }

    logger.info { "Admin '$adminClientId' deleted pod '$pod' of owner '${stored.owner}'" }
    return Response.noContent().build()
  }

  private fun deleteUnconditionally(adminClientId: String, pod: String): Response {
    sempodsFacade.deletePod(pod)

    // Unlike the create above, this route never resolves the name: deleting an unknown pod still
    // answers 204, so nothing has vouched for `pod` by the time it is logged.
    logger.info { "Admin '$adminClientId' deleted pod '${LogSafeText.of(pod)}'" }
    return Response.noContent().build()
  }

  /** The one `owner` a delete names, or `null` for none. More than one, or a malformed one, is a 400. */
  private fun expectedOwnerOf(owners: List<String>?): String? {
    val values = owners.orEmpty().map { it.trim() }
    if (values.isEmpty()) return null
    if (values.size > 1) throw badRequest("at most one owner is accepted")
    IriSyntax.rejectionReason(values.single())?.let { throw badRequest("invalid owner: $it") }
    return values.single()
  }

  /** 200 with `{pod, exists:true, displayName?, description?, owner}` if the pod exists, 404 otherwise. */
  @GET
  @Path("{pod}")
  fun existsPod(
    @HeaderParam("Authorization") authorization: String?,
    @PathParam("pod") pod: String,
  ): Response {

    requireAdminOrThrow(authorization)

    val stored = podDao.fetchByName(pod)
      ?: throw WebApplicationException(errorResponse(404, "unknown pod '$pod'"))
    return Response.ok(existsResponse(stored)).build()
  }

  /**
   * Changes the pod's display name and description. The body is a JSON merge patch (RFC 7396) of
   * `{displayName, description}`: a member given replaces the value, `null` or a blank string clears
   * it, and a member left out stays as it is. At least one member is required, and any other is a
   * 400. Values are trimmed; one longer than [MAX_DISPLAY_NAME] or [MAX_DESCRIPTION] characters is
   * a 400. Answers 200 with the body of `GET` on the same address.
   *
   * `owner` is a precondition, as on [deletePod]: 412 where the pod has another owner, 404 where no
   * pod has the name. Without `owner` an unknown pod is a 404 as well. The owner is checked in the
   * update itself, so a pod that another process deletes and creates again for another owner in
   * between is answered 412 and left alone. It runs in the pod's write block ([PodWriteBlocks]), as
   * creating and deleting do.
   *
   * A cleared value is stored as `""`, which the metadata, like this route, reads as none.
   */
  @PATCH
  @Path("{pod}")
  @Consumes(MediaType.APPLICATION_JSON, MERGE_PATCH_JSON)
  fun updatePod(
    @HeaderParam("Authorization") authorization: String?,
    @PathParam("pod") pod: String,
    @QueryParam("owner") owners: List<String>?,
    body: String?,
  ): Response {

    val adminClientId = requireAdminOrThrow(authorization)
    val expectedOwner = expectedOwnerOf(owners)
    val patch = podPatchOf(body)

    return writeBlocks.run(pod) {
      val updated = podDao.setDisplayNameAndDescription(
        name = pod,
        owners = expectedOwner?.let(webIdUriDeriver::derivableAliases),
        displayName = patch.displayName,
        description = patch.description,
      ) ?: throw WebApplicationException(
        // Nothing was changed. A pod holding the name now is one the expected owner does not own.
        if (expectedOwner != null && podDao.fetchByName(pod) != null) {
          errorResponse(412, "pod '$pod' is not owned by the expected owner")
        } else {
          errorResponse(404, "unknown pod '$pod'")
        },
      )

      // The values stay out of the log: they are the owner's words.
      logger.info { "Admin '$adminClientId' changed the display name or description of pod '$pod'" }
      Response.ok(existsResponse(updated)).build()
    }
  }

  /** The answer of `GET` on a pod's address, for [stored]. */
  private fun existsResponse(stored: PodDbo) = PodExistsResponse(
    pod = stored.name,
    exists = true,
    displayName = stored.displayName?.takeIf(String::isNotBlank),
    owner = stored.owner,
    description = stored.description?.takeIf(String::isNotBlank),
  )

  /**
   * The merge patch of an [updatePod] body, each member as [PodDao.setDisplayNameAndDescription]
   * takes it: null where it was left out, `""` where it clears, the trimmed value otherwise. Read
   * as a tree, because a member left out and a member sent as `null` mean different things here.
   */
  private fun podPatchOf(body: String?): PodPatch {
    val raw = body?.takeIf { it.isNotBlank() } ?: throw badRequest("missing JSON request body")
    val root = try {
      JsonMappers.strict().readTree(raw)
    } catch (e: Exception) {
      throw badRequest("invalid request body: ${e.message?.substringBefore('\n') ?: "could not parse"}")
    }
    if (root !is ObjectNode) throw badRequest("the request body must be a JSON object")
    if (root.size() == 0) throw badRequest("at least one of $DISPLAY_NAME and $DESCRIPTION is required")
    root.propertyNames().firstOrNull { it != DISPLAY_NAME && it != DESCRIPTION }?.let {
      throw badRequest("unknown member '$it': only $DISPLAY_NAME and $DESCRIPTION can be changed")
    }
    requireTextOrNull(root, DISPLAY_NAME, DESCRIPTION)
    return PodPatch(
      displayName = patchedText(root, DISPLAY_NAME, MAX_DISPLAY_NAME),
      description = patchedText(root, DESCRIPTION, MAX_DESCRIPTION),
    )
  }

  private fun patchedText(root: ObjectNode, member: String, max: Int): String? {
    val value = root.get(member) ?: return null
    return if (value.isNull) "" else boundedText(value.stringValue(), member, max)
  }

  /**
   * A 400 where one of [members] is neither a string nor `null`. A body mapped onto a type reads a
   * number or a boolean as its text, and a pod would keep `"42"` as its name.
   */
  private fun requireTextOrNull(root: JsonNode, vararg members: String) {
    members.forEach { member ->
      val value = root.get(member) ?: return@forEach
      if (!value.isNull && !value.isString) throw badRequest("$member must be a string or null")
    }
  }

  /** [value] trimmed, and a 400 where that is longer than [max] characters. */
  private fun boundedText(value: String, member: String, max: Int): String =
    value.trim().also {
      if (it.codePointCount(0, it.length) > max) throw badRequest("$member must be at most $max characters")
    }

  /** One [updatePod]: for each text, the value to store, or null to keep the stored one. */
  private data class PodPatch(val displayName: String?, val description: String?)

  /**
   * The owner WebID a create request names. `ownerEmail` is derived and then dropped, never stored;
   * `ownerWebId` is taken as it stands once it is one [PodDao.insert] accepts. A blank member counts
   * as absent.
   */
  private fun ownerWebIdOf(request: CreatePodRequest): String {
    val ownerEmail = request.ownerEmail?.trim()?.takeIf { it.isNotEmpty() }
    val ownerWebId = request.ownerWebId?.trim()?.takeIf { it.isNotEmpty() }
    return when {
      ownerEmail != null && ownerWebId == null -> webIdUriDeriver.deriveFromEmail(ownerEmail)
      ownerWebId != null && ownerEmail == null -> try {
        webIdUriDeriver.requireEmailBasedWebId(ownerWebId)
        ownerWebId
      } catch (e: IllegalArgumentException) {
        throw badRequest(e.message ?: "invalid ownerWebId")
      }
      else -> throw badRequest("exactly one of ownerEmail and ownerWebId must be given")
    }
  }

  /**
   * Registers `clientId` as a service client on `pod`, sandboxed to its own app root: it reads and
   * writes there and below it, and creates and deletes contexts below it (`#read**`, `#write**` and
   * `#manage**` on `<pod>/_system/contexts/apps/{clientId}`). What each call writes and answers, and
   * the idempotency through `expectedRegistrationId` and `expectedSecretId`, is
   * `sempods-server/docs/host-provisioning.md` §"Provisioning over the admin surface".
   *
   * **Concurrency.** A `409` is not retried here, because only the caller knows whether it now
   * holds a usable credential; it re-reads and decides, as with the two identifiers.
   *
   * What that does **not** promise: that a `200` stays valid forever. Two calls without matching
   * identifiers that do not overlap both succeed and the later secret wins. Rejecting the second
   * would mean declaring a rotation invalid because another happened "recently", which is not a
   * notion this contract has. The caller detects it on its next run: the `secretId` it stored is no
   * longer the current one, so it is answered a new secret rather than `alreadyProvisioned`.
   */
  @POST
  @Path("{pod}/service-clients/{clientId}")
  fun provisionServiceClient(
    @HeaderParam("Authorization") authorization: String?,
    @PathParam("pod") podName: String,
    @PathParam("clientId") clientId: String,
    body: String?,
  ): Response {

    val adminClientId = requireAdminOrThrow(authorization)
    // The clientId becomes a context path segment below, so this is the path-traversal guard —
    // not merely input hygiene.
    if (!CLIENT_ID_PATTERN.matches(clientId)) {
      throw badRequest("clientId must match ${CLIENT_ID_PATTERN.pattern}")
    }
    val request = parseBody(body, ProvisionServiceClientRequest::class.java)
      ?: ProvisionServiceClientRequest()

    // Read once; every store call below takes the pod.
    val pod = podDao.fetchByName(podName)?.toHostedPod(sempodsUriBuilder)
      ?: throw WebApplicationException(errorResponse(404, "unknown pod '$podName'"))

    // This route's own policy, and deliberately not the provisioning contract's: an owner-facing
    // registration starts with no grants and gets them from the owner, where operator provisioning
    // had nobody to ask and derives a sandbox instead.
    val rootContextUri = sempodsUriBuilder.buildContext(podName, "$APP_CONTEXT_ROOT_PREFIX$clientId")

    val result = podServiceClientProvisioning.provision(
      pod = pod,
      request = PodServiceClientRequest(
        clientId = clientId,
        // The service uses and administers its area, and no right implies another (`SPS-GRANT-009`).
        scopes = setOf(ScopePermission.readSubtree, ScopePermission.writeSubtree, ScopePermission.manageSubtree)
          .mapTo(linkedSetOf()) { "$rootContextUri#${it.value}" },
        label = clientId,
        expectedRegistrationId = request.expectedRegistrationId,
        expectedSecretId = request.expectedSecretId,
      ),
      beforeCreating = { ensurePrivateAppRoot(podName = podName, clientId = clientId, rootContextUri = rootContextUri) },
    )

    // One answer, three ways of arriving at it — a field added to the response must not be
    // addable to one branch only.
    val (outcome, registration, secret) = when (result) {
      is PodServiceClientResult.AlreadyProvisioned ->
        Triple(ALREADY_PROVISIONED, result.registration, null)

      is PodServiceClientResult.Provisioned -> {
        logger.info {
          "Admin '$adminClientId' provisioned service client '$clientId' on pod '$podName' " +
              "(registration: ${result.registration.id}, scopes: ${result.registration.scopes})"
        }
        Triple(PROVISIONED, result.registration, result.secret)
      }

      is PodServiceClientResult.Refused -> throw conflict(
        when (result.reason) {
          PodServiceClientRefusal.MODIFIED_CONCURRENTLY ->
            "service client '$clientId' on pod '$podName' was modified concurrently"
          PodServiceClientRefusal.PROVISIONED_CONCURRENTLY ->
            "service client '$clientId' on pod '$podName' was provisioned concurrently"
        },
      )
    }
    return Response.ok(
      ProvisionServiceClientResponse(
        result = outcome,
        clientId = clientId,
        registrationId = registration.id.value,
        // An operator's identifier carries no `:`, so the registration is never a `did:web` one.
        secretId = checkNotNull(registration.secretId) { "an operator-provisioned client holds a secret" },
        // The stored set: an existing registration's grants are the owner's.
        scopes = registration.scopes,
        contextRoot = rootContextUri.toString(),
        secret = secret,
      ),
    ).build()
  }

  /**
   * Registers the app root context private, and demotes it if it already exists and is public.
   * `createContext` is create-only idempotent, so the demotion has to be explicit. Runs only before
   * a registration is created: afterwards the root is the owner's.
   */
  private fun ensurePrivateAppRoot(podName: String, clientId: String, rootContextUri: URI) {
    val created = podFacade.createContext(
      podName = podName,
      contextUri = rootContextUri,
      public = false,
      label = clientId,
      description = "Root of the $clientId-managed contexts (sandbox of the '$clientId' service client).",
    )
    if (!created && podFacade.getPublicContexts(podName).contains(rootContextUri)) {
      logger.warn { "Root context '$rootContextUri' on pod '$podName' was public — demoting to private." }
      podFacade.setContextPublic(podName = podName, contextUri = rootContextUri, public = false)
    }
  }

  /**
   * Parses an optional JSON body with [JsonMappers.strict]: a typo'd `expectedRegistrationId` must
   * not silently become "no assertion" and replace a healthy client's secret.
   */
  private fun <T> parseBody(body: String?, type: Class<T>): T? {
    val raw = body?.takeIf { it.isNotBlank() } ?: return null
    return try {
      JsonMappers.strict().readValue(raw, type)
    } catch (e: Exception) {
      throw badRequest("invalid request body: ${e.message?.substringBefore('\n') ?: "could not parse"}")
    }
  }

  private fun badRequest(message: String): WebApplicationException =
    WebApplicationException(errorResponse(400, message))

  /**
   * 409 — the registration changed between reading it and writing it. Deliberately not a retry
   * on the server: only the caller knows whether it now holds a usable credential, so it has to
   * re-read and decide (that is the same reasoning behind `expectedRegistrationId`).
   */
  private fun conflict(message: String): WebApplicationException =
    WebApplicationException(errorResponse(409, message))

  companion object {
    private val logger = KotlinLogging.logger {}

    /**
     * App-context convention (`sempods-server/docs/host-provisioning.md`): an app's sandbox root is
     * the `apps` type under the reserved context namespace, i.e.
     * `<pod>/_system/contexts/apps/<clientId>` once `SempodsUriBuilder.buildContext` prepends the
     * prefix. This is the only place a type root is created — the management route refuses to,
     * because host-level authority has no other way to create a context.
     */
    private const val APP_CONTEXT_ROOT_PREFIX = "apps/"

    /** How many `owner` values one listing takes — more than one person's identities ever need. */
    private const val MAX_OWNERS = 20

    /** How many characters a pod's display name may have, after trimming. */
    private const val MAX_DISPLAY_NAME = 100

    /** How many characters a pod's description may have, after trimming. */
    private const val MAX_DESCRIPTION = 1000

    private const val DISPLAY_NAME = "displayName"
    private const val DESCRIPTION = "description"

    /** RFC 7396's media type, which a `PATCH` may send as well as plain JSON. */
    private const val MERGE_PATCH_JSON = "application/merge-patch+json"

    /** Keeps the clientId a single, traversal-safe path segment. */
    private val CLIENT_ID_PATTERN = Regex("[A-Za-z0-9._-]+")

    private const val CREATED = "created"
    private const val ALREADY_EXISTS = "alreadyExists"
    private const val ALREADY_PROVISIONED = "alreadyProvisioned"
    private const val PROVISIONED = "provisioned"
  }
}

/** Body of `PUT /_system/admin/pods/{pod}`: exactly one of the two members names the owner. */
data class CreatePodRequest(
  /**
   * Email of the pod owner. The server derives the owner WebID from it
   * ([org.sempods.commons.identity.WebIdUriDeriver.deriveFromEmail]); it never stores the email itself.
   *
   * Only checked for being non-blank: derivation is a lowercase-and-hash, so any string yields a
   * well-formed WebID and the server has no way to tell a typo from a real address. Verifying that
   * the address belongs to the person is the caller's job.
   */
  val ownerEmail: String? = null,

  /**
   * WebID of the pod owner, stored as sent — what a caller holds once it has signed its user in at
   * the identity service, whose `id_token` names the WebID and carries no email.
   *
   * Only the email-based form `{idBaseUrl}/e/<sha256>` of this server's identity service is
   * accepted, as [org.sempods.pods.mongo.persist.PodDao.insert] requires. An `oidc/` WebID, its URN
   * twin, or a WebID under another identity service is a 400: a user whose provider gave no email
   * cannot own a pod yet.
   */
  val ownerWebId: String? = null,

  /**
   * A `did:web` service to register on the new pod with the lasting authority to manage it for the
   * owner: contexts and grants, never data (`sempods-server/docs/auth/service-clients.md` §"Managing a pod as a
   * service"). Optional; ignored where the pod exists already. Anything but a `did:web` is a 400.
   */
  val managementClient: String? = null,

  /** What the owner sees that service called; the identifier where absent. */
  val managementClientName: String? = null,

  /**
   * The new pod's display name, published as `name` in its protected-resource metadata. Optional;
   * trimmed, a blank one counts as absent, and more than 100 characters is a 400. Ignored where the
   * pod exists already: `PATCH` changes it.
   */
  val displayName: String? = null,

  /** The new pod's description, published as `description`. As [displayName], up to 1000 characters. */
  val description: String? = null,
)

/** Response of `PUT /_system/admin/pods/{pod}`: `result` is `created` or `alreadyExists`. */
data class PodLifecycleResponse(
  val pod: String,
  val result: String,
)

/** Response of `GET /_system/admin/pods?owner=…`: the matching pods by name, possibly none. */
data class OwnedPodsResponse(
  val pods: List<OwnedPod>,
)

/** One pod in [OwnedPodsResponse]. */
data class OwnedPod(
  val pod: String,

  /** The pod's label, as its RFC 9728 metadata names it. Omitted when it has none or it was cleared. */
  @field:[JsonProperty JsonInclude(JsonInclude.Include.NON_NULL)]
  val displayName: String? = null,

  /**
   * The WebID the pod is stored under, which tells the caller which of the person's identities owns
   * it. Always the stored `https` form, also when the request named its `urn:sempods:e:` twin.
   */
  val owner: String,

  /**
   * What the pod is for, as its RFC 9728 metadata publishes it under `description`. Omitted when it
   * has none or it was cleared. Last, as it came last.
   */
  @field:[JsonProperty JsonInclude(JsonInclude.Include.NON_NULL)]
  val description: String? = null,
)

/**
 * Response of `GET /_system/admin/pods/{pod}` (404 when the pod is unknown), and of a `PATCH` on the
 * same address: an [OwnedPod] with `exists`, so one client type reads both this and
 * [OwnedPodsResponse]. [owner] is the one the creating `PUT` named; a later `PUT` never changes it.
 */
data class PodExistsResponse(
  val pod: String,
  val exists: Boolean,

  /** As [OwnedPod.displayName]. */
  @field:[JsonProperty JsonInclude(JsonInclude.Include.NON_NULL)]
  val displayName: String? = null,

  val owner: String,

  /** As [OwnedPod.description]. */
  @field:[JsonProperty JsonInclude(JsonInclude.Include.NON_NULL)]
  val description: String? = null,
)

/** Body of `POST /_system/admin/pods/{pod}/service-clients/{clientId}`. */
data class ProvisionServiceClientRequest(
  /**
   * The registration id the caller believes it holds a secret for. Absent means "I hold nothing",
   * which answers a new secret whether or not a registration exists. See
   * [AdminPodsEndpoint.provisionServiceClient] for the full idempotency contract.
   */
  val expectedRegistrationId: String? = null,

  /**
   * The `secretId` of the secret the caller holds. Absent means "I do not know", which answers a new
   * secret wherever a registration exists.
   */
  val expectedSecretId: String? = null,
)

/**
 * Response of `POST /_system/admin/pods/{pod}/service-clients/{clientId}`.
 *
 * [secret] is present **only** when [result] is `provisioned` — it is the one and only time the
 * plaintext exists outside the caller. On `alreadyProvisioned` nothing was written and no secret
 * can be produced. [registrationId] stays the same across calls until the registration is removed.
 */
data class ProvisionServiceClientResponse(
  val result: String,
  val clientId: String,
  val registrationId: String,

  /**
   * Names the secret that authenticates now: the one in [secret], or on `alreadyProvisioned` the one
   * the caller holds. It changes with every secret issued, and says nothing about the secret itself.
   */
  val secretId: String,

  /**
   * The registration's scope set, verbatim — what the client may actually request at the token
   * endpoint. A statement about *state*, mirroring `ServiceClientRegistration.scopes`. The sandbox
   * scope on the creating call; afterwards whatever the owner left, possibly nothing.
   */
  val scopes: Set<String>,

  /**
   * The sandbox root, where the app hangs its own sub-contexts. The creating call created it; a later
   * one names it without looking, so it may since have been deleted or made public by the owner.
   * Separate from [scopes], which states what the client holds now. It is the one context
   * host-level authority creates, because it cannot create contexts any other way
   * (the lifecycle route authorizes on a service's `contexts:manage` authority or a `manage**` grant
   * reaching the context, and an admin bearer is neither — see `PodContextLifecycleRoutes.authorize`).
   *
   * Returned on **both** results, because the caller needs it either way. Sent rather than left to
   * be derived so the naming convention lives in one place: a caller that rebuilds this string is
   * silently wrong the day the convention moves — it would keep writing under the old root while
   * its scope points at the new one, surfacing as runtime 403s instead of a compile error. The
   * convention has moved once (contexts into `_system/contexts/`), which is what made the point
   * concrete rather than hypothetical.
   */
  val contextRoot: String,

  // Omitted entirely (not serialized as null) so `alreadyProvisioned` responses carry no hint of
  // a secret at all.
  @field:[JsonProperty JsonInclude(JsonInclude.Include.NON_NULL)]
  val secret: String? = null,
)
