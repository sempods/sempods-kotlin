package org.sempods.auth

/**
 * What the screen was rendered for, as normalized by `/authorize`.
 *
 * @param clientId the recipient, and [redirectUri] where its answer goes; `null` only on a service
 *   consent opened without one. The submission answers this client and no other.
 * @param state the client's `state`, `null` where it sent none.
 * @param codeChallenge the PKCE challenge the code will carry, and [codeChallengeMethod] its
 *   method; `null` where the request carried none.
 * @param offeredGrants every grant the screen's context rows could post: each row's choices of data
 *   access, and its `manage**` box where it had one. A permission a row did not offer is refused like
 *   a row the screen did not render. The privileged feature scopes are
 *   [ConsentTransactionStore.Transaction.offeredFeatureScopes].
 * @param publicReadOffered whether the screen rendered the `public-read` box.
 * @param contextCreationOffered whether the screen let the person create contexts.
 * @param service set on a service consent, `null` on a delegated one. Each submission route
 *   refuses the other's screen.
 */
data class ConsentBinding @JvmOverloads constructor(
  val clientId: String,
  val redirectUri: String?,
  val state: String?,
  val codeChallenge: String?,
  val codeChallengeMethod: String?,
  val offeredGrants: Set<String>,
  val publicReadOffered: Boolean,
  val contextCreationOffered: Boolean,
  val service: ConsentServiceRecipient? = null,
  /** On a service consent: a separate decision about the namespace grant, with no individual data rows. */
  val manageAreas: Boolean = false,
  /**
   * The grants the request named in `authorization_details`, which makes the screen a named consent:
   * what it posts is added to the app's grants. `null` on an ordinary one, which replaces them.
   */
  val requestedGrants: Set<String>? = null,
)

/**
 * The service registration a service consent was rendered for.
 *
 * @param registrationId the registration's own id, so a registration removed and re-created under
 *   the same `client_id` is not the one approved.
 * @param grantsVersion its grants' version when the screen was rendered. The replace writes only
 *   at this version.
 */
data class ConsentServiceRecipient(
  val registrationId: String,
  val grantsVersion: Long,
  /** Whether the screen offered the authority to manage the pod rather than contexts. */
  val management: Boolean = false,
  /** The management scopes the screen listed; empty on any other screen. */
  val managementScopes: Set<String> = emptySet(),
)
