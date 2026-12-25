package org.sempods.controlplane

import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import org.sempods.client.SempodsContent
import org.sempods.client.SempodsExchange
import org.sempods.client.SempodsPodBase
import org.sempods.client.SempodsRepeatable
import org.sempods.client.SempodsRequestAuth
import org.sempods.client.SempodsResponse
import org.sempods.client.SempodsSession
import java.io.IOException
import java.net.URI

/**
 * HTTP client for a sempods server's **host-level admin surface** — `{server}/_system/admin/pods/…`:
 * pod lifecycle, a pod's display name and description, the pods of an owner, and app provisioning.
 *
 * **This surface is not part of the pod specification and is not meant to become part of it.** A
 * pod's contract is what `:sempods-client` speaks: a graph, an addressing scheme and a
 * permission model under `{pod}/…`. Hosting *many* pods — creating them, deleting them, registering
 * apps on them — is a property of a deployment that hosts pods, and the reference implementation
 * ships one. That is why the two clients are two modules: a consumer implementing or consuming the
 * specification depends on `:sempods-client` alone, and nothing about this module can be
 * mistaken for the contract.
 *
 * ```java
 * OkHttpClient client = SempodsOkHttp.install(new OkHttpClient.Builder()).build();
 * var admin = new SempodsControlPlaneClient(
 *     new SempodsSession(SempodsPodBase.of("https://server.example"),
 *         SempodsRequestAuth.bearer(adminSecret)),
 *     client);
 *
 * if (admin.createPod("alice", "alice@example.com").getBody() == CreatePodResult.created) { … }
 * ```
 *
 * **The target is a host, and [SempodsPodBase] is the type that validates one.** Its clauses,
 * [SPS-CORE-019](https://github.com/sempods/sempods-spec/blob/main/spec/core/index.md#SPS-CORE-019)
 * and [SPS-CORE-020](https://github.com/sempods/sempods-spec/blob/main/spec/core/index.md#SPS-CORE-020),
 * ask for no pod segment — a pod may sit on the host root — so a server root such as
 * `https://server.example` is a base it accepts as it stands. What follows for confinement is that a
 * base with no path segment contains every URL on its scheme, host and port, which is exactly the
 * reach of host authority: it spans the host rather than a path under it. What follows for a
 * deployment is that `http` is usable only against a loopback address, as it is for a pod.
 *
 * **Bound to a server and a credential**, the way a pod client binds a pod and one.
 * A pod base URL varies per call in a backend serving many pods; a host admin credential does not —
 * it is one per deployment, read from configuration at startup, and threading it through every call
 * only creates opportunities to thread the wrong one.
 *
 * The credential is the host-level secret the server checks with its `AdminAuthorizer`
 * (`SEMPODS_ADMIN_CLIENTS` on the server side), carried as the session's [SempodsRequestAuth] — so a
 * deployment answering an API key, a bearer plus a header of its own, or a credential minted per
 * attempt supplies it through the interface a pod session uses, and this class needs no knowledge of
 * which. It grants **no** pod scopes and is not interchangeable with the pod-scoped service tokens
 * the data path uses: lifecycle authority cannot be expressed as a pod permission, because at
 * [createPod] the pod does not exist yet and there is nothing to scope against. See
 * `docs/concepts/modularity.md` §"The authority boundary".
 *
 * Every call runs on [session] and the client behind [calls], so it carries that credential and its
 * recovery, the confinement, the admission budget, the outbound guard and the call's deadline, and
 * `Call.cancel()` reaches it. A request built here therefore never reaches a pod under some other
 * session's credential, and no pod call carries this one.
 *
 * **A pod name and a client identifier are one path segment each.** One that
 * [SempodsSession.newRequest] cannot take as a segment — `..` among them, which would otherwise
 * address `{server}/_system/admin` — is an [IllegalArgumentException], and nothing is sent.
 *
 * An application backend uses this authority to provision pods for its users. Proposed
 * owner/operator surfaces are tracked in https://github.com/sempods/sempods-kotlin/issues/139.
 */
class SempodsControlPlaneClient(
  private val session: SempodsSession,
  calls: Call.Factory,
) {

  private val exchange = SempodsExchange(calls)

  /**
   * `PUT {server}/_system/admin/pods/{pod}` — creates [podName] owned by [ownerEmail].
   *
   * Idempotent by contract: an existing pod answers [CreatePodResult.alreadyExists] and keeps its
   * stored owner. The distinction is returned rather than thrown because the caller has to act on
   * it — a caller that treats "already exists" as success would go on to compensate away somebody
   * else's pod.
   *
   * A `409`, arriving as a `SempodsStatusException`, creates nothing: the store of an earlier pod of
   * that name is still there. [deletePod] without an owner removes it, with the statements in it.
   */
  @Throws(IOException::class)
  fun createPod(podName: String, ownerEmail: String): SempodsResponse<CreatePodResult> =
    create(podName, body = ControlPlaneJson.podOwnerEmail(ownerEmail))

  /**
   * As the email form, and names and describes the new pod: [displayName] and [description] are
   * what [updatePod] would set, and a null or blank one leaves the pod without it. An existing pod
   * keeps both as they are, as it keeps its owner; [updatePod] changes them.
   */
  @Throws(IOException::class)
  fun createPod(
    podName: String,
    ownerEmail: String,
    displayName: String?,
    description: String?,
  ): SempodsResponse<CreatePodResult> =
    create(podName, body = ControlPlaneJson.podOwnerEmail(ownerEmail, displayName, description))

  /**
   * `PUT {server}/_system/admin/pods/{pod}` — creates [podName] owned by [ownerWebId], for a caller
   * that signed its user in at the identity service and holds a WebID and no email.
   *
   * A WebID the server does not accept as an owner is a `400`, arriving as a
   * `SempodsStatusException`; which ones it accepts is the server's
   * `sempods-server/docs/host-provisioning.md` §"Creating a pod". Idempotent as the email form is.
   */
  @Throws(IOException::class)
  fun createPod(podName: String, ownerWebId: URI): SempodsResponse<CreatePodResult> =
    create(podName, body = ControlPlaneJson.podOwnerWebId(ownerWebId))

  /**
   * As the WebID form, and registers the `did:web` service [managementClient] on the new pod with
   * the lasting authority to manage it for [ownerWebId], which reads no data.
   * [managementClientName] is what the owner sees it called. The server writes the service before
   * the pod, so a pod exists only with it. A call the server refused created nothing; one that
   * failed in transport may have created the pod, and its retry then answers
   * [CreatePodResult.alreadyExists]. An existing pod is left as it is, the service included. What the authority
   * covers is the server's `sempods-server/docs/auth/service-clients.md` §"Managing a pod as a
   * service".
   */
  @Throws(IOException::class)
  fun createPod(
    podName: String,
    ownerWebId: URI,
    managementClient: String,
    managementClientName: String?,
  ): SempodsResponse<CreatePodResult> =
    create(podName, body = ControlPlaneJson.podOwnerWebId(ownerWebId, managementClient, managementClientName))

  /**
   * The WebID form with everything a creation can carry: the management service where
   * [managementClient] is not null, as the form above registers it, and [displayName] and
   * [description] as the email form takes them. [managementClientName] names a [managementClient]
   * and goes nowhere without one.
   *
   * @throws IllegalArgumentException for a [managementClientName] without a [managementClient];
   *   nothing is sent.
   */
  @Throws(IOException::class)
  fun createPod(
    podName: String,
    ownerWebId: URI,
    managementClient: String?,
    managementClientName: String?,
    displayName: String?,
    description: String?,
  ): SempodsResponse<CreatePodResult> {
    require(managementClient != null || managementClientName == null) {
      "managementClientName names a managementClient, and none is given."
    }
    return create(
      podName,
      body = ControlPlaneJson.podOwnerWebId(ownerWebId, managementClient, managementClientName, displayName, description),
    )
  }

  private fun create(podName: String, body: String): SempodsResponse<CreatePodResult> {
    val request = pods("PUT", podName)
      .header("Accept", APPLICATION_JSON)
      .put(json(body))
      .build()

    // The outcome is the status rather than the body, and a decoder is handed only the body — so the
    // answer is read here and its status closed over, which is what keeps the two in one object.
    val answer = exchange.bytes(request, 201, 200)
    return answer.map {
      if (answer.status == 201) CreatePodResult.created else CreatePodResult.alreadyExists
    }
  }

  /**
   * `DELETE {server}/_system/admin/pods/{pod}` — idempotent, 204 for a pod that was never there.
   *
   * **204 is the only answer listed**, because it is the only one the route has without an owner:
   * deleting an unknown pod answers 204 like any other removal, and removes the store an earlier pod
   * may have left under the name. A 200 therefore means something else answered — a proxy, or a
   * server whose contract has drifted — and reading it as a removal that happened is how a caller
   * comes to believe a pod is gone that is still there.
   *
   * Deletes pod-side state only. Callers holding their own per-pod rows (a stored credential, say)
   * clean those up themselves.
   */
  @Throws(IOException::class)
  fun deletePod(podName: String): SempodsResponse<ByteArray> =
    exchange.bytes(pods("DELETE", podName).build(), 204)

  /**
   * `DELETE {server}/_system/admin/pods/{pod}?owner=…` — deletes [podName] only while
   * [expectedOwner] owns it, for a caller that checked the owner first ([pod], [podsOwnedBy]) and
   * must not delete a pod that another owner created under the name since.
   *
   * [expectedOwner] is the stored `https` WebID or its `urn:sempods:` twin. **Three answers are
   * listed**: `204` deleted, `412` the precondition failed, `404` there is no pod of that name. A
   * `412` means the pod has another owner, or was created again under the name since the server
   * read it — possibly for the same owner. [pod] tells who owns it now. The last two arrive with a
   * null body, and in both nothing was deleted.
   *
   * @throws IllegalArgumentException for a blank [expectedOwner]; nothing is sent.
   */
  @Throws(IOException::class)
  fun deletePod(podName: String, expectedOwner: String): SempodsResponse<ByteArray> {
    require(expectedOwner.isNotBlank()) { "expectedOwner must name a WebID." }
    val built = pods("DELETE", podName).build()
    val url = built.url.newBuilder().addQueryParameter(OWNER, expectedOwner).build()

    return exchange.bytes(built.newBuilder().url(url).build(), 204, 404, 412)
  }

  /**
   * `PATCH {server}/_system/admin/pods/{pod}?owner=…` — names and describes [podName] while
   * [expectedOwner] owns it, and answers the pod as it is afterwards.
   *
   * Each of [displayName] and [description] is kept where it is null, cleared where it is blank,
   * and set otherwise, trimmed by the server. How long each may be is the server's
   * `sempods-server/docs/host-provisioning.md` §"Naming and describing a pod"; a longer one is a
   * `400`, arriving as a `SempodsStatusException`.
   *
   * [expectedOwner] is a precondition as in [deletePod], so **three answers are listed**: `200` with
   * the pod, `412` where the pod has another owner, `404` where no pod has the name. The last two
   * arrive with a null body, and in both nothing was changed.
   *
   * Marked [SempodsRepeatable], so a client [org.sempods.client.SempodsOkHttp] configured sends it
   * once more after a lost connection: it sets values, so a second delivery leaves what the first
   * did.
   *
   * @throws IllegalArgumentException for a blank [expectedOwner], or where both values are null;
   *   nothing is sent.
   */
  @Throws(IOException::class)
  fun updatePod(
    podName: String,
    expectedOwner: String,
    displayName: String?,
    description: String?,
  ): SempodsResponse<OwnedPod> {
    require(expectedOwner.isNotBlank()) { "expectedOwner must name a WebID." }
    require(displayName != null || description != null) { "displayName or description must be given." }
    val built = pods("PATCH", podName)
      .header("Accept", APPLICATION_JSON)
      .patch(SempodsContent.of(ControlPlaneJson.podPatch(displayName, description)).requestBody(MERGE_PATCH_JSON.toMediaType()))
      .build()
    val url = built.url.newBuilder().addQueryParameter(OWNER, expectedOwner).build()
    val request = SempodsRepeatable.mark(built.newBuilder().url(url)).build()

    return exchange.text(request, 200, 404, 412).map { ControlPlaneJson.hostedPod(it) }
  }

  /**
   * `GET {server}/_system/admin/pods/{pod}` — the authorized existence check, `200` for a pod the
   * server knows and `404` for one it does not.
   *
   * **Both are answers**, so the question is `getStatus() != 404`: the route answers a document
   * rather than `exists: false`, and a `404` therefore arrives with a null body like any listed
   * status outside 2xx. A refusal — an unconfigured admin authority, a bad credential — is neither,
   * and stays an exception.
   *
   * A caller on the data path asks `SempodsPodMetadata.exists` instead, which needs no
   * credential. Both questions exist on purpose: the answer here carries host authority, and code
   * that only needs to know whether a pod is there must not acquire that authority to find out.
   * [pod] asks the same route and reads the answer.
   */
  @Throws(IOException::class)
  fun podExists(podName: String): SempodsResponse<ByteArray> =
    exchange.bytes(pods("GET", podName).header("Accept", APPLICATION_JSON).build(), 200, 404)

  /**
   * `GET {server}/_system/admin/pods/{pod}` — the pod, its display name and description, and its
   * stored owner, so that a caller can confirm who owns an existing pod before it records that pod
   * for a user.
   *
   * Answers as [podExists] does: a `404` is an answer with a null body, a refusal stays an exception.
   * An answer without its `pod` or `owner` is a `SempodsDecodingException`.
   */
  @Throws(IOException::class)
  fun pod(podName: String): SempodsResponse<OwnedPod> =
    exchange.text(pods("GET", podName).header("Accept", APPLICATION_JSON).build(), 200, 404)
      .map { ControlPlaneJson.hostedPod(it) }

  /**
   * `GET {server}/_system/admin/pods?owner=…` — the pods owned under any of [owners], by pod name.
   *
   * [owners] is the identity set the caller's own verified sign-in produced for one person; the
   * server's `sempods-server/docs/host-provisioning.md` §"Listing an owner's pods" says why. How
   * many values one call may carry is the server's limit, and more is a `400`.
   *
   * @throws IllegalArgumentException for an empty [owners]; nothing is sent.
   */
  @Throws(IOException::class)
  fun podsOwnedBy(owners: Collection<String>): SempodsResponse<List<OwnedPod>> {
    require(owners.isNotEmpty()) { "owners must name at least one WebID." }
    val built = pods("GET").header("Accept", APPLICATION_JSON).build()
    val url = built.url.newBuilder().apply { owners.forEach { addQueryParameter(OWNER, it) } }.build()

    return exchange.text(built.newBuilder().url(url).build(), 200).map { ControlPlaneJson.ownedPods(it) }
  }

  /**
   * `POST {server}/_system/admin/pods/{pod}/service-clients/{clientId}` — registers [clientId] as a
   * service client on [podName] and returns the sandbox root it was scoped to.
   *
   * It creates; a later call leaves the grants and the app root to the pod owner. [expectedRegistrationId]
   * and [expectedSecretId] are the [ProvisionServiceClientResult.registrationId] and
   * [ProvisionServiceClientResult.secretId] an earlier answer gave, or `null` for "I hold nothing".
   * What each combination answers is the server's `sempods-server/docs/host-provisioning.md` §"Provisioning over
   * the admin surface".
   *
   * **Deliberately not repeatable.** A `POST` is resent after a lost connection only on
   * `SempodsRepeatable`, and this one carries no such mark: an attempt that reached the server before
   * the connection went already issued a secret, and a second attempt would issue another — leaving
   * the caller holding the one credential the server no longer accepts.
   *
   * An answer whose `result` is neither `provisioned` nor `alreadyProvisioned`, or a `provisioned` one
   * without its secret, is a `SempodsDecodingException`, as is one missing a member: a caller never
   * replaces its stored credential on an answer it cannot read.
   *
   * A `409` means a concurrent caller won the race. The server deliberately does not retry — only
   * the caller knows whether it now holds a usable credential — so it is not listed as an answer and
   * arrives as a `SempodsStatusException` with `status == 409` for the caller's own retry loop.
   */
  @Throws(IOException::class)
  fun provisionServiceClient(
    podName: String,
    clientId: String,
    expectedRegistrationId: String?,
    expectedSecretId: String?,
  ): SempodsResponse<ProvisionServiceClientResult> {
    val request = pods("POST", podName, SERVICE_CLIENTS, clientId)
      .header("Accept", APPLICATION_JSON)
      .post(json(ControlPlaneJson.provisionRequest(expectedRegistrationId, expectedSecretId)))
      .build()

    return exchange.text(request, 200).map { ControlPlaneJson.provisioned(it, clientId) }
  }

  /** The admin pods route under this server, with the segments a call addresses. */
  private fun pods(method: String, vararg segments: String): Request.Builder =
    session.newRequest(method, ADMIN_PODS, *segments)

  private fun json(body: String) = SempodsContent.of(body).requestBody(APPLICATION_JSON.toMediaType())

  private companion object {

    /**
     * This surface belongs to the reference implementation, so its path is spelled here.
     * `SempodsPodRoutes` holds the paths relative to a *pod*, which the specification owns.
     */
    const val ADMIN_PODS = "_system/admin/pods"

    const val SERVICE_CLIENTS = "service-clients"

    const val OWNER = "owner"

    const val APPLICATION_JSON = "application/json"

    /** RFC 7396's media type, which names what a `PATCH` body means. */
    const val MERGE_PATCH_JSON = "application/merge-patch+json"
  }
}

/**
 * A pod as [SempodsControlPlaneClient.pod], [SempodsControlPlaneClient.podsOwnedBy] and
 * [SempodsControlPlaneClient.updatePod] read it. [displayName] is null for a pod without a label,
 * and [description] for one without a description; the pod's metadata publishes them as `name` and
 * `description`. [owner] is the WebID the pod is stored under, in its stored `https` form also when
 * the call named the URN twin. A later `PUT` never changes it.
 *
 * [description] is last because it came last, so a three-argument construction still compiles.
 */
data class OwnedPod @JvmOverloads constructor(
  val pod: String,
  val displayName: String?,
  val owner: String,
  val description: String? = null,
)

/** Outcome of [SempodsControlPlaneClient.createPod] — `PUT` answers 201 for a fresh pod and 200 for one that was already there. */
enum class CreatePodResult { created, alreadyExists }

/**
 * Outcome of [SempodsControlPlaneClient.provisionServiceClient], the server's answer as it came.
 * What each member means is the server's `sempods-server/docs/host-provisioning.md` §"Provisioning over the
 * admin surface". [secret] is the secret a fresh provisioning issued, and null on [alreadyProvisioned];
 * a caller stores [registrationId] and [secretId] beside the secret it holds and sends them back.
 */
data class ProvisionServiceClientResult(
  val alreadyProvisioned: Boolean,
  val clientId: String,
  val registrationId: String,
  val secretId: String,
  val scopes: Set<String>,
  val contextRoot: URI,
  val secret: String?,
)
