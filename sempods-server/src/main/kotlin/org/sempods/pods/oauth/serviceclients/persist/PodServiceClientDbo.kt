package org.sempods.pods.oauth.serviceclients.persist

import org.bson.types.ObjectId
import java.time.Instant

/**
 * A service client: a client acting as itself through `client_credentials`, with no person behind
 * its tokens.
 *
 * An operator provisions one through the host admin surface, or a service registers itself at
 * `POST {pod}/_system/auth/register` and waits for the owner to activate it ([pendingUntil]); see
 * `sempods-server/docs/auth/service-clients.md`. Public clients registered there live in
 * [org.sempods.pods.oauth.DynamicClientRegistrationDbo]. A row carries a bcrypt hash of the
 * shared secret, and the plaintext never persists here — except a `did:web` client's, which holds
 * no secret and authenticates with the keys of its DID document.
 *
 * Its grants live on this row, in [scopes], and nowhere else: the resolver reads them per request,
 * and a single-document update is what makes a replace of them optimistic ([grantsVersion]).
 *
 * A plain data class: the collection name, the unique index and the mapping onto a BSON document
 * live in [PodServiceClientDao], which talks to the driver.
 *
 * **The declaration order is the insert order**: `PodServiceClientDao.toDocument` writes the fields
 * in exactly this sequence. Fields set later by an update are appended after the ones already
 * there, in an order the server picks, so rows differ in order where their histories do.
 */
internal data class PodServiceClientDbo(
  val id: ObjectId? = null,

  val podId: ObjectId,

  val clientId: String,

  /**
   * bcrypt hash of the shared secret. Plaintext is never persisted. Absent on a `did:web` client,
   * which authenticates with `private_key_jwt` instead.
   */
  val secretHash: String?,

  /**
   * The context grants the client holds, stored under the field name `scopes`.
   *
   * May be empty, in either of two spellings: absent on a row inserted without grants and never
   * changed since, and `[]` on one an update emptied. Both read back as an empty set, and what such
   * a registration is worth is `PodServiceClientStore.register`'s.
   */
  val scopes: Set<String>,

  /** Human-readable label, e.g. the application's name. Free-form, for operator-side identification. */
  val label: String? = null,

  val createdAt: Instant = Instant.now(),

  /** Touched on every successful token issuance — feeds operator observability. */
  val lastUsedAt: Instant? = null,

  /**
   * How often [scopes] have been written since the row was inserted. **Every write to [scopes]
   * increments it**, so a replace prepared at one version writes nothing once anything else changed
   * them (`PodGrantsFacade.replaceGrants`). Absent until the first write; see
   * `sempods-server/docs/collections.md`. A registration re-created under the same `clientId`
   * starts again at `0` — except a `did:web` one, which names itself and so is re-created by the
   * service at will: it starts at the pod's next service-client epoch times 2^32
   * (`PodDao.nextServiceClientEpoch`), a range no earlier registration under that identifier used,
   * so an edit read from that one is stale here.
   */
  val grantsVersion: Long = 0,

  /** When a person last changed [scopes]. A change the server makes moves [grantsVersion] alone. */
  val grantsChangedAt: Instant? = null,

  /** The WebID behind [grantsChangedAt]. */
  val grantsChangedBy: String? = null,

  /**
   * The redirect URIs the service registered; empty where it registered none. The service consent
   * returns only to one of these (`PodServiceConsentFlow`).
   */
  val redirectUris: List<String> = emptyList(),

  /**
   * Until when a self-registered service waits for the owner's consent; `null` once activated, and
   * on every operator-provisioned row. A TTL index removes the row after it, and every read treats
   * a passed deadline as absent, because the TTL monitor lags. Activation removes it in the same
   * update that writes the grants (`PodServiceClientDao.replaceScopes`).
   */
  val pendingUntil: Instant? = null,

  /**
   * The WebID that granted this client the lasting authority to manage the pod, `null` where it
   * holds none. Set together with [managementSubjectUris], [managementGrantedAt] and
   * [managementScopes], and gone with
   * the row: removing the registration is how the authority ends.
   */
  val managementGrantedBy: String? = null,

  /** Every URI [managementGrantedBy] was recognised by when granting; the owner check reads these. */
  val managementSubjectUris: Set<String> = emptySet(),

  val managementGrantedAt: Instant? = null,

  /**
   * The management scopes the owner approved, as the page or the operator offered them then. A
   * token carries the part the deployment still serves. Empty on a row written before the field
   * existed, which is read as both scopes the authority covered then.
   */
  val managementScopes: Set<String> = emptySet(),

  /**
   * The version of the consent text the owner approved the authority under
   * (`PrivilegedAuthorityRows.GRANTS_CONSENT`). `null` on a row written before the field existed,
   * which is read as the first text: it promised listing and withdrawing grants only.
   */
  val managementConsent: Int? = null,
)
