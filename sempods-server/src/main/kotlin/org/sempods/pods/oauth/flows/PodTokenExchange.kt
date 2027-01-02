package org.sempods.pods.oauth.flows

import org.sempods.pods.ServedModules
import com.google.inject.Inject
import io.github.oshai.kotlinlogging.KotlinLogging
import org.sempods.pods.oauth.DynamicClientStore
import org.sempods.commons.logging.LogSafeText
import org.sempods.pods.oauth.PodTokenIssuer
import org.sempods.pods.oauth.serviceclients.PodServiceClientStore
import org.sempods.auth.core.AuthorizationCodeStore
import org.sempods.auth.core.ClientId
import org.sempods.auth.core.OAuthErrorCode
import org.sempods.auth.core.OAuthSyntax
import org.sempods.auth.core.Pkce
import org.sempods.auth.core.RefreshTokenStore
import org.sempods.commons.identity.WebIdUriDeriver
import org.sempods.pods.HostedPod
import org.sempods.pods.oauth.didweb.DidWebAssertion
import org.sempods.pods.oauth.didweb.DidWebClientAuthentication
import org.sempods.pods.oauth.serviceclients.ServiceClientRegistration
import org.sempods.pods.grants.OFFLINE_ACCESS_SCOPE
import org.sempods.pods.grants.PUBLIC_READ_SCOPE
import org.sempods.pods.grants.PodGrantsFacade
import org.sempods.pods.grants.PodScopeValidator
import org.sempods.pods.oauth.PodConsentDecisionStore
import org.sempods.pods.oauth.PrivilegedAuthorityRows
import org.sempods.pods.oauth.PodManagementAuthorityStore
import org.sempods.pods.oauth.PodRefreshTokenStore
import org.sempods.pods.oauth.PodRefreshToken
import org.sempods.pods.oauth.PodRefreshTokenStore.RevocationReason
import java.time.Duration
import java.time.Instant

/**
 * The three exchanges the token endpoint performs: redeeming an authorization code, rotating the
 * refresh token it seeded, and authenticating a service with its own credentials.
 *
 * **Every decision here is the pod's, and none of them is HTTP.** What a code is worth, which
 * scopes survive, how long a family lives, when a rotation is reuse and when a consent has moved
 * under an exchange already in flight — this class answers all of it and hands back a
 * [PodTokenResult] that says nothing about status codes, headers or JSON. The endpoint binds the
 * request and renders the answer.
 *
 * Exchanges sign before their final checks. Code exchange re-reads consent after seeding the
 * family; rotation checks its predecessor and grants after inserting the successor. Sign-out
 * writes in the order that lets those checks see it (`SPS-AUTH-062`, `SPS-AUTH-063`). Family-limit
 * cleanup follows insertion, and code exchange checks its family again before returning success.
 * [privilegedToken] signs and re-reads consent without seeding a family;
 * [exchangeServiceClient] authorizes no person.
 */
class PodTokenExchange @Inject internal constructor(
  private val authorizationCodeStore: AuthorizationCodeStore,
  private val refreshTokenStore: PodRefreshTokenStore,
  private val consentDecisionStore: PodConsentDecisionStore,
  private val podGrantsFacade: PodGrantsFacade,
  private val dynamicClientStore: DynamicClientStore,
  private val podTokenIssuer: PodTokenIssuer,
  private val serviceClients: PodServiceClientStore,
  private val managementAuthorities: PodManagementAuthorityStore,
  private val webIdUriDeriver: WebIdUriDeriver,
  private val didWebAuthentication: DidWebClientAuthentication,
  private val served: ServedModules,
) {

  /**
   * @param requestedGrants the grants the request's `authorization_details` name, or `null` where it
   *   sent none ([disagrees]).
   * @param clientAssertion the JWT the client authenticates with, or `null` for a public client. It
   *   binds the family this seeds (`PodRefreshTokenStore.Owner.clientAuthenticated`).
   */
  internal fun redeemCode(
    pod: HostedPod,
    code: String?,
    redirectUri: String?,
    clientId: String?,
    codeVerifier: String?,
    requestedGrants: Set<String>? = null,
    clientAssertion: String? = null,
  ): PodTokenResult {
    val podName = pod.name
    val normalizedCode = code?.trim()?.takeIf { it.isNotBlank() }
      ?: return PodTokenResult.Refused(OAuthErrorCode.INVALID_REQUEST, "missing code")
    val normalizedRedirectUri = redirectUri?.trim()?.takeIf { it.isNotBlank() }
      ?: return PodTokenResult.Refused(OAuthErrorCode.INVALID_REQUEST, "missing redirect_uri")
    // Held to the same rule `readClientId` holds one to: the token endpoint takes `client_id` as
    // an unauthenticated form parameter and never goes through that method.
    val normalizedClientId = clientId?.trim()?.takeIf(ClientId::isValid)
      ?: return PodTokenResult.Refused(OAuthErrorCode.INVALID_REQUEST, "missing or malformed client_id")

    // Before the code is spent: whoever holds a code and not the client's key must not be able to
    // use it up. An unknown code, and one issued to another client, costs no DID document read.
    if (clientAssertion != null) {
      val held = authorizationCodeStore.peek(normalizedCode)
        ?: return PodTokenResult.Refused(OAuthErrorCode.INVALID_GRANT, "invalid or expired authorization code")
      if (held.clientId != normalizedClientId) {
        return PodTokenResult.Refused(OAuthErrorCode.INVALID_GRANT, "client_id mismatch")
      }
      if (held.realm != podName) {
        return PodTokenResult.Refused(OAuthErrorCode.INVALID_GRANT, "pod mismatch")
      }
      assertionRefusal(pod, "authorization_code", held.clientId, clientAssertion)?.let { return it }
    }

    // Consume the authorization code (one-time use).
    val entry = authorizationCodeStore.consume(normalizedCode)
      ?: return PodTokenResult.Refused(OAuthErrorCode.INVALID_GRANT, "invalid or expired authorization code")

    // Validate that redirect_uri and client_id match the original authorize request.
    if (entry.redirectUri != normalizedRedirectUri) {
      return PodTokenResult.Refused(OAuthErrorCode.INVALID_GRANT, "redirect_uri mismatch")
    }
    if (entry.clientId != normalizedClientId) {
      return PodTokenResult.Refused(OAuthErrorCode.INVALID_GRANT, "client_id mismatch")
    }
    if (entry.realm != podName) {
      return PodTokenResult.Refused(OAuthErrorCode.INVALID_GRANT, "pod mismatch")
    }

    // PKCE verification. The challenge is bound to a local because the store lives in another
    // module now, where Kotlin will not smart-cast a public property across the boundary.
    val issuedChallenge = entry.codeChallenge
    if (issuedChallenge != null) {
      // Not trimmed, unlike every other form value here. RFC 7636 §4.1's alphabet has no
      // whitespace, so trimming would grant a leniency the rule does not — and grant it at two of
      // this repository's three token endpoints, since the third passes the value as sent.
      val verifier = codeVerifier?.takeIf { it.isNotBlank() }
        ?: return PodTokenResult.Refused(OAuthErrorCode.INVALID_REQUEST, "missing code_verifier")
      // `Pkce` rather than a local comparison: it compares in constant time. A byte-by-byte
      // early exit leaks the stored challenge one character per request, and the challenge is
      // what stands between an intercepted authorization code and a token. The method is
      // re-checked because a stored row is the only thing that says which one was agreed —
      // `/authorize` refuses anything else, so this is the integrity check, not the gate.
      if (!Pkce.isSupportedMethod(entry.codeChallengeMethod) ||
        !Pkce.verifyS256(verifier, issuedChallenge)
      ) {
        return PodTokenResult.Refused(OAuthErrorCode.INVALID_GRANT, "PKCE verification failed")
      }
    }

    // Anonymous public-read remains a short-lived special token because there
    // is no user grant row to bind refresh-token rotation against. Authenticated
    // public-read, including public-read-only consent, is a normal additive
    // scope and continues through the standard refresh-token path below.
    if (entry.scopes == setOf(PUBLIC_READ_SCOPE) && entry.subject.startsWith("urn:sempods:anon:")) {
      logger.info {
        "[oauth/token] public-read token issued: pod='${podName}', " +
            "clientId='${entry.clientId}', webId='${entry.subject}'"
      }
      if (disagrees(pod, requestedGrants, emptySet())) return OTHER_GRANTS_REQUESTED
      dynamicClientStore.touchLastAuthorized(pod.id, entry.clientId)
      return publicReadToken(podName = podName, clientId = entry.clientId, webId = entry.subject)
    }

    // A code is a request, not an authority: it must not pick up a consent given after it, so the
    // generation it carries is compared against the one standing now.
    //
    // **A code carrying none is refused outright.** Every code minted for a person comes from an
    // authorization that has been answered — consent records an answer, and auto-grant reaches its
    // code only where one is on record — so a code without a generation is the debris of a
    // half-written consent or older than the control itself. The anonymous `public-read` exchange
    // has no person and no answer, and returned above.
    val decision = consentDecisionStore.find(pod.id, entry.clientId, listOf(entry.subject))
    val issuedUnder = entry.consentGeneration
    if (decision == null || issuedUnder == null || decision.generation != issuedUnder) {
      logger.info {
        "[oauth/token] authorization code superseded by a later consent: pod='${podName}', " +
            "clientId='${entry.clientId}', webId='${entry.subject}', " +
            "codeGeneration=$issuedUnder, current=${decision?.generation ?: "(none)"}"
      }
      return PodTokenResult.Refused(OAuthErrorCode.INVALID_GRANT, "authorization code superseded by a later consent")
    }

    // Hard guarantee the access token is slim: keep only feature scopes, whatever the
    // authorization-code entry happens to carry. Context permissions are resolved per request
    // from the grant store, never echoed into the token. This also bounds the refresh row.
    val featureScopes = entry.scopes.intersect(PodScopeValidator.featureScopes)
    val privileged = featureScopes.intersect(PodScopeValidator.privilegedFeatureScopes)

    // A privileged token acts with no grant, whatever the app holds. Its answer still reports the app's.
    val actsWith = if (privileged.isEmpty()) currentGrants(pod, entry.clientId, entry.subject) else emptySet()
    if (disagrees(pod, requestedGrants, actsWith)) return OTHER_GRANTS_REQUESTED

    // ── A privileged authority takes its own exit ─────────────────────────
    // It is the one person-exchange that seeds no family, so it leaves before a family is
    // minted. A code that carries a privileged scope beside anything else
    // never came from a dialog — every screen that offers one offers nothing else — and a mixed
    // set is refused rather than narrowed, because narrowing is how an hour-long authority would
    // quietly acquire a renewable neighbour.
    if (privileged.isNotEmpty()) {
      if (featureScopes != privileged || privileged.size != 1) {
        logger.warn {
          "[oauth/token] mixed scope set on a privileged code: pod='$podName', " +
              "clientId='${entry.clientId}', scopes=${featureScopes.sorted().joinToString(" ")}"
        }
        return PodTokenResult.Refused(
          OAuthErrorCode.INVALID_GRANT,
          "a privileged authority cannot be combined with another scope",
        )
      }
      return privilegedToken(
        pod = pod,
        entry = entry,
        scopes = privileged,
        issuedUnder = issuedUnder,
      )
    }

    // Read from the stored consent, not from the code: a code carries what was asked for, never
    // the authority. What the answer settles is how long the family lives, not whether there is
    // one — an app the person keeps in front of them needs a way back that does not run through a
    // third-party cookie.
    // **An authorization nobody has answered mints nothing.** Before a privileged consent could
    // write a generation into this document without answering it, `decision == null` above caught
    // this case; a row with no lifetime answer is the same state wearing a generation, and the same
    // refusal. Picking a lifetime for it here would let a privileged screen settle a question it
    // never put to the person.
    val durable = decision.durable
      ?: return PodTokenResult.Refused(
        OAuthErrorCode.INVALID_GRANT,
        "this authorization has not been answered; re-authorize",
      )
    val lifetime =
      if (durable) PodRefreshTokenStore.Lifetime.DURABLE
      else PodRefreshTokenStore.Lifetime.SESSION

    val issuedRefresh = refreshTokenStore.issueNewFamily(
      pod = pod.id,
      podName = podName,
      clientId = entry.clientId,
      webId = entry.subject,
      scopes = featureScopes,
      lifetime = lifetime,
      consentGeneration = issuedUnder,
      clientAuthenticated = clientAssertion != null,
    )

    // Signed before the check below and sent only if it passes. A sign-out moves the generation
    // before it writes its last instant, so a token that passes was signed before that instant and
    // is refused wherever it is presented. Signed after the check, it could be dated after the
    // instant and live its hour (`PodSignOut.signOut`).
    val accessToken = signAccessToken(
      podName = podName,
      clientId = entry.clientId,
      webId = entry.subject,
      scopes = featureScopes,
      familyEndsAt = issuedRefresh.token.endsAt,
      consentGeneration = issuedUnder,
    )

    // The decision is read once more after the insert. Every write raises the generation,
    // so a consent change landing mid-exchange has already moved what this code carries.
    // A later lifetime choice applies only to its own new family.
    //
    // **Every exchange passes here, whatever lifetime it carries.** Only a consent that widens
    // administration recalls an access token (`SPS-AUTH-082`), so for every other one the moment to
    // refuse it is before it goes out (`SPS-AUTH-062`, `SPS-AUTH-063`) — and a bearer with a fresh
    // `jti` and `iat` satisfies `ReauthorizeChallengeStore`, so a client that got past this reads
    // "already authorized" and never meets the forced consent screen.
    //
    // Two gaps remain and neither grants authority the client did not hold: this read and the mint
    // are two moments, and the raise is one `updateMany` over the person's alias documents, atomic
    // per document. Closing them needs a generation spanning a person rather than a URI, bound to
    // issuance rather than compared before it; `recordDecision` keeps one answer per URI so a code
    // issued under an alias can go stale on its own.
    val standing = consentDecisionStore.find(pod.id, entry.clientId, listOf(entry.subject))
    if (standing?.generation != issuedUnder) {
      val revoked = refreshTokenStore.revokeFamily(issuedRefresh.token.familyId, reason = RevocationReason.CONSENT_CHANGED)
      logger.info {
        "[oauth/token] consent moved mid-exchange — nothing issued for this code: " +
            "pod='${podName}', clientId='${entry.clientId}', webId='${entry.subject}', " +
            "codeGeneration=$issuedUnder, revokedRows=$revoked"
      }
      return PodTokenResult.Refused(
        OAuthErrorCode.INVALID_GRANT,
        "authorization code superseded by a later consent",
      )
    }

    // SPS-AUTH-063: write the new family before retiring any excess. The cap bounds repeated
    // reconnects while allowing the same app to stay connected on several devices.
    refreshTokenStore.enforceConnectionLimit(
      pod = pod.id,
      clientId = entry.clientId,
      webIds = webIdUriDeriver.derivableAliases(entry.subject),
      newFamilyId = issuedRefresh.token.familyId,
    )
    if (refreshTokenStore.noLongerStands(issuedRefresh.token.tokenHash)) {
      return PodTokenResult.Refused(
        OAuthErrorCode.INVALID_GRANT,
        refreshTokenStore.revocationDescription(issuedRefresh.token.familyId),
      )
    }

    logger.info {
      "[oauth/token] Tokens issued (authorization_code): pod='${podName}', clientId='${entry.clientId}', " +
          "webId='${entry.subject}', scopes=${featureScopes.size}, lifetime=${lifetime.kind}, " +
          "familyId='${issuedRefresh.token.familyId}'"
    }

    // Liveness touch on the DCR row. Every completed flow reaches one of the four call sites —
    // this one, the anonymous public-read branch above, the privileged one below and the rotation
    // after it — so a connection stays as live under the short lifetime as under the long one, and
    // the shorter window is not mistaken for an abandoned app. Best-effort: did:web clients have no
    // DCR row and return false here, which is fine.
    dynamicClientStore.touchLastAuthorized(pod.id, entry.clientId)

    return issued(
      accessToken = accessToken,
      scopes = featureScopes,
      refreshToken = issuedRefresh.plaintext,
      grants = currentGrants(pod, entry.clientId, entry.subject),
    )
  }

  /**
   * The hour-long authority a privileged code is worth.
   *
   * **No family.** A refresh token would make the authority renewable, which is the one thing it
   * must not be; `offline_access` in the request preselected a control the privileged dialog does
   * not render, and there was never an answer for it to carry. `sempods-server/docs/auth/connections.md`
   * §"offline_access" lists this beside the two other exchanges that seed none.
   *
   * **The token is inert on its own.** It carries no context permission — `GrantStorePodAuthorizer`
   * resolves none for a bearer holding a privileged feature scope — and what it does carry stands
   * only while the row this writes does.
   *
   * @param issuedUnder the consent generation the code was minted under, compared once more here.
   */
  private fun privilegedToken(
    pod: HostedPod,
    entry: AuthorizationCodeStore.Entry,
    scopes: Set<String>,
    issuedUnder: Long,
  ): PodTokenResult {
    val podName = pod.name
    // Signed before the check below, the rule the two family exchanges follow and for the same
    // reason: a sign-out moves the generation before it writes its last instant, so a token that
    // passes was signed before that instant. `familyEndsAt` is null because there is no family —
    // the hour is the whole of this bearer's life.
    val accessToken = checkNotNull(
      signAccessToken(
        podName = podName,
        clientId = entry.clientId,
        webId = entry.subject,
        scopes = scopes,
        familyEndsAt = null,
        consentGeneration = issuedUnder,
      ),
    ) { "an access token with no family deadline always has a lifetime" }

    val standing = consentDecisionStore.find(pod.id, entry.clientId, listOf(entry.subject))
    if (standing?.generation != issuedUnder) {
      logger.info {
        "[oauth/token] privileged code superseded by a later consent: pod='$podName', " +
            "clientId='${entry.clientId}', webId='${entry.subject}', " +
            "codeGeneration=$issuedUnder, current=${standing?.generation ?: "(none)"}"
      }
      return PodTokenResult.Refused(OAuthErrorCode.INVALID_GRANT, "authorization code superseded by a later consent")
    }

    // Written after that check, which inverts the order the family exchanges use. They seed first
    // and revoke on a refusal, because a family is a thing to take back; this row is what makes
    // the bearer worth anything, so a run dying ahead of it leaves an inert token and the owner
    // approves again. Written first, it would leave a live authority behind a token this exchange
    // then refused to hand out.
    managementAuthorities.record(
      pod = pod.id,
      jti = accessToken.jti,
      clientId = entry.clientId,
      webId = entry.subject,
      disconnects = standing?.disconnects ?: 0L,
      subjectUris = entry.subjectUris,
      // The text the dialog showed, carried by the code; a code from before it carried one was
      // approved under the first.
      consent = entry.consentText ?: PrivilegedAuthorityRows.FIRST_CONSENT,
    )

    logger.info {
      "[oauth/token] Privileged authority issued: pod='$podName', clientId='${entry.clientId}', " +
          "webId='${entry.subject}', scopes='${scopes.sorted().joinToString(" ")}'"
    }

    dynamicClientStore.touchLastAuthorized(pod.id, entry.clientId)

    return issued(
      accessToken = accessToken,
      scopes = scopes,
      refreshToken = null,
      grants = currentGrants(pod, entry.clientId, entry.subject),
    )
  }

  /**
   * A service authenticating as itself (RFC 6749 §4.4), with no person behind it.
   *
   * The credentials arrive already parsed: HTTP Basic is the adapter's format, and what this
   * decides is whether they name a registration and what the token it mints may say.
   *
   * @param requestedScope rejected outright when present, rather than narrowed — see
   *   [issueServiceToken].
   * @param requestedGrants the grants the request's `authorization_details` name, or `null`.
   */
  internal fun exchangeServiceClient(
    pod: HostedPod,
    clientId: String,
    secret: String,
    requestedScope: String?,
    requestedGrants: Set<String>? = null,
  ): PodTokenResult {
    val client = serviceClients.authenticate(pod.id, clientId, secret)
    if (client == null) {
      logger.info {
        "[oauth/token] client_credentials auth failed: pod='${pod.name}', " +
            "clientId='${LogSafeText.of(clientId)}'"
      }
      return PodTokenResult.ClientAuthenticationRequired("unknown client_id or invalid secret")
    }
    return issueServiceToken(pod, client, requestedScope, requestedGrants)
  }

  /**
   * A `did:web` service authenticating as itself with a client assertion (RFC 7523 §2.2,
   * `private_key_jwt`): signed by a key its DID document names, for this pod's token endpoint or
   * issuer. What the assertion has to say is [DidWebClientAuthentication]'s.
   *
   * The registration is looked up before anything is fetched, so the DID document read here is
   * always one of a client this pod registered: an assertion naming a stranger costs a query and no
   * outbound call. Every refusal is `invalid_client` — the request carried no HTTP Basic, so it
   * answers 400 without a challenge (RFC 6749 §5.2).
   */
  internal fun exchangeServiceClientAssertion(
    pod: HostedPod,
    clientId: String,
    assertion: String,
    requestedScope: String?,
    requestedGrants: Set<String>? = null,
  ): PodTokenResult {
    val client = serviceClients.find(pod.id, clientId)?.takeIf { it.authenticatesWithKeys }
      ?: return refuseClient(pod, "client_credentials", clientId, "no did:web service client by that identifier on this pod")
    assertionRefusal(pod, "client_credentials", client.clientId, assertion)?.let { return it }
    return issueServiceToken(pod, client, requestedScope, requestedGrants)
  }

  /**
   * Why [assertion] does not authenticate [clientId], or `null` where it does. The same rules on
   * every grant ([DidWebClientAuthentication]), and one `jti` is spent across all of them.
   *
   * @param clientId the client this pod holds the registration, code or refresh token under.
   */
  private fun assertionRefusal(pod: HostedPod, grantType: String, clientId: String, assertion: String): PodTokenResult? =
    when (val verified = didWebAuthentication.verify(assertion, audiences = tokenAudiences(pod), expectedClientId = clientId)) {
      is DidWebAssertion.Verified -> null
      is DidWebAssertion.Refused -> refuseClient(pod, grantType, clientId, verified.reason)
      DidWebAssertion.Busy -> PodTokenResult.Busy("the pod is reading too many DID documents at once; retry later")
    }

  private fun refuseClient(pod: HostedPod, grantType: String, clientId: String, reason: String): PodTokenResult.Refused {
    logger.info {
      "[oauth/token] $grantType client authentication refused: pod='${pod.name}', " +
          "clientId='${LogSafeText.of(clientId)}', reason='${LogSafeText.of(reason)}'"
    }
    return PodTokenResult.Refused(OAuthErrorCode.INVALID_CLIENT, reason)
  }

  /** What a client assertion may name as its audience: the token endpoint, or the issuer it belongs to. */
  private fun tokenAudiences(pod: HostedPod): Set<String> {
    val issuer = pod.ref.uri.toString()
    return setOf("$issuer/_system/auth/token", issuer)
  }

  /** The token an authenticated service client gets, or why it gets none. */
  private fun issueServiceToken(
    pod: HostedPod,
    client: ServiceClientRegistration,
    requestedScope: String?,
    requestedGrants: Set<String>?,
  ): PodTokenResult {
    val podName = pod.name
    // Down-scoping is NOT supported on client_credentials. A slim service token carries no
    // per-token state to express a subset, and the resolver always grants the client's full
    // registered set from `PodServiceClientDao` at request time. Accepting `scope=` and
    // silently granting more than requested would be a confused-deputy footgun, so reject it
    // outright until per-token service down-scope state exists.
    // TODO: support per-token service down-scoping (carry the requested subset as a signed,
    //   resolver-honored claim) — then this rejection can relax to the subset path.
    if (!requestedScope.isNullOrBlank()) {
      return PodTokenResult.Refused(
        OAuthErrorCode.INVALID_SCOPE,
        "scope down-scoping is not supported on client_credentials; the token grants the " +
            "client's full registered scope set",
      )
    }

    // The management authority's scopes, while the owner who granted it still owns the pod: what
    // the owner approved, as far as this deployment serves it. The routes check the owner again on
    // every call; this keeps a token from claiming one that has already ended. Ended, it refuses the
    // token outright, context grants or not: a management token resolves none, and the person who
    // now owns the pod has not seen this service.
    val management = client.management?.let { authority ->
      if (!podGrantsFacade.isPodOwner(pod, authority.subjectUris)) {
        return PodTokenResult.Refused(
          OAuthErrorCode.INVALID_SCOPE,
          "the authority to manage this pod ended when its owner changed; the owner grants it again in the service consent",
        )
      }
      served.managementScopes(authority.scopes)
    }.orEmpty()

    // An authority this deployment serves none of refuses the token too: a token holding it reaches
    // no data either way, and one carrying no privileged scope would pass for an ordinary bearer.
    if (client.management != null && management.isEmpty()) {
      return PodTokenResult.Refused(
        OAuthErrorCode.INVALID_SCOPE,
        "this pod no longer serves the authority to manage it that this client holds",
      )
    }
    if (client.scopes.isEmpty() && management.isEmpty()) {
      return PodTokenResult.Refused(OAuthErrorCode.INVALID_SCOPE, "no scopes registered for this client")
    }
    // A management token acts with no grant, whatever the registration holds.
    if (disagrees(pod, requestedGrants, if (client.management == null) podGrantsFacade.contextGrants(pod, client.scopes) else emptySet())) {
      return OTHER_GRANTS_REQUESTED
    }

    // Only feature scopes travel in a slim service token: the management authority's, and none
    // a registration holds, since feature scopes are rejected there.
    val tokenFeatureScopes = client.scopes.intersect(PodScopeValidator.featureScopes) + management

    val accessToken = podTokenIssuer.issueServiceToken(
      pod = podName,
      clientId = client.clientId,
      scopes = tokenFeatureScopes,
      registrationId = client.id.value,
    )
    serviceClients.touchLastUsed(pod.id, client.clientId)

    logger.info {
      "[oauth/token] Service token issued (client_credentials): pod='$podName', " +
          "clientId='${client.clientId}', registeredScopes=${client.scopes.size}, " +
          "tokenFeatureScopes=${tokenFeatureScopes.size}, label='${client.label ?: "(unset)"}'"
    }

    return PodTokenResult.Issued(
      accessToken = accessToken,
      expiresInSeconds = PodTokenIssuer.SERVICE_TOKEN_TTL_SECONDS,
      scopes = tokenFeatureScopes,
      statesEmptyScope = true,
      // RFC 9396 §7: a request that names its details is answered with them.
      grants = requestedGrants,
    )
  }

  /**
   * @param requestedGrants as in [redeemCode].
   * @param clientAssertion the JWT the client authenticates with. The first valid one binds a family
   *   the code exchange left unbound. A bound one is refused `invalid_client` without an assertion.
   */
  internal fun refresh(
    pod: HostedPod,
    refreshToken: String?,
    clientId: String?,
    requestedScope: String?,
    requestedGrants: Set<String>? = null,
    clientAssertion: String? = null,
  ): PodTokenResult {
    val podName = pod.name
    val normalizedToken = refreshToken?.trim()?.takeIf { it.isNotBlank() }
      ?: return PodTokenResult.Refused(OAuthErrorCode.INVALID_REQUEST, "missing refresh_token")
    // Same rule as the authorization-code branch above, and load-bearing here: the refusals below
    // name this value before anything has matched it against a stored one.
    val normalizedClientId = clientId?.trim()?.takeIf(ClientId::isValid)
      ?: return PodTokenResult.Refused(OAuthErrorCode.INVALID_REQUEST, "missing or malformed client_id")

    val lookup = refreshTokenStore.lookup(normalizedToken)
    val presented = lookup.token

    // Before the token's state has any effect: a spent token presented without the client's key
    // must not end that client's connection, and neither must a refused assertion. An unknown token,
    // and one of another pod or client, costs no DID document read.
    if (presented != null && (clientAssertion != null || presented.owner.clientAuthenticated)) {
      misplacedToken(pod, normalizedClientId, presented)?.let { return it }
      val refusal = if (clientAssertion == null) {
        refuseClient(pod, "refresh_token", presented.owner.clientId, "this connection requires a client assertion")
      } else {
        assertionRefusal(pod, "refresh_token", presented.owner.clientId, clientAssertion)
      }
      if (refusal != null) return refusal
    }
    // An assertion that got here is valid.
    val token = if (presented != null && clientAssertion != null && !presented.owner.clientAuthenticated) {
      refreshTokenStore.bindToClient(presented)
    } else {
      presented
    }

    when (lookup.state) {
      // TODO: the line names the pod, the client and the token — and still cannot say *who* tried.
      //  On a miss the store returns no token, so there is no family id and no WebID, and the
      //  submitted `client_id` names an app rather than an installation. Attributing a failed
      //  attempt to a person would mean keeping durable tombstones for tokens that no longer
      //  exist — a retention design that has to answer what is worth keeping about a credential
      //  that failed, not a log line. What the store can say is in
      //  `sempods-server/docs/auth/connections.md` §"Refresh token rotation".
      RefreshTokenStore.LookupState.NOT_FOUND -> {
        // "unknown or expired", because the two are the same row-absence here: an expired token
        // reports EXPIRED only until the TTL index reaps it, and NOT_FOUND ever after. Reading
        // this line as "forged" would be wrong for the commoner of the two cases.
        logger.warn {
          "[oauth/token] refresh_token not recognized — unknown, or expired and already reaped: " +
              "pod='${podName}', clientId='$normalizedClientId', tokenFp='${lookup.fingerprint}'"
        }
        return PodTokenResult.Refused(OAuthErrorCode.INVALID_GRANT, "refresh token not recognized")
      }

      RefreshTokenStore.LookupState.EXPIRED -> {
        logger.info {
          "[oauth/token] refresh_token expired: pod='${podName}', clientId='$normalizedClientId', " +
              "familyId='${token!!.familyId}'"
        }
        return PodTokenResult.Refused(OAuthErrorCode.INVALID_GRANT, "refresh token expired")
      }

      RefreshTokenStore.LookupState.REVOKED -> {
        if (refreshTokenStore.wasSuperseded(token!!.tokenHash)) {
          return refuseRefreshReuse(token, lookup.fingerprint, superseded = true)
        }
        logger.warn {
          "[oauth/token] refresh_token revoked: pod='${podName}', clientId='$normalizedClientId', " +
              "familyId='${token.familyId}'"
        }
        return PodTokenResult.Refused(OAuthErrorCode.INVALID_GRANT, refreshTokenStore.revocationDescription(token.familyId))
      }

      RefreshTokenStore.LookupState.REUSED -> {
        if (!refreshTokenStore.canRetryWithGrace(token!!.tokenHash)) {
          return refuseRefreshReuse(token, lookup.fingerprint)
        }
      }

      RefreshTokenStore.LookupState.ACTIVE -> Unit
    }
    token!!

    misplacedToken(pod, normalizedClientId, token)?.let { return it }

    // Asked of the family's own generation, beside the revocation that the ending consent sweeps
    // through: a family inserted after that sweep is live, and has ended all the same.
    if (connectionEnded(pod, token)) return refuseEndedConnection(pod, token)

    // Context permissions are resolved per request from the durable grant store, so a partial
    // revocation needs no token change. The session is dead only when the user has revoked
    // EVERY grant for this app (context grants and feature scopes both live in the store) —
    // then force re-consent and revoke the family so a stray rotation cannot re-hydrate it.
    val currentGrants = podGrantsFacade.appGrants(pod.id, token.owner.clientId, listOf(token.owner.webId))
    if (currentGrants.isEmpty()) {
      refreshTokenStore.revokeFamily(token.familyId, reason = RevocationReason.WITHDRAWN_GRANT)
      logger.info {
        "[oauth/token] refresh_token grants revoked since issue — forcing re-consent: " +
            "pod='${podName}', clientId='$normalizedClientId', webId='${token.owner.webId}', " +
            "familyId='${token.familyId}'"
      }
      return PodTokenResult.Refused(OAuthErrorCode.INVALID_GRANT, "all previously granted scopes have been revoked")
    }

    // The slim token carries only feature scopes; keep the ones the user still grants
    // (e.g. drop public-read if it was revoked). The final `.intersect(featureScopes)` is a
    // hard guarantee against context scopes leaking from a legacy/seeded refresh row —
    // context permissions are resolved per request, never echoed into the token.
    //
    // Minus the privileged ones. A privileged authority seeds no family, so no row written by
    // this server carries one; what this answers for is a row that predates the rule. It is the
    // second half of the same promise the code exchange makes — an hour-long authority does not
    // become renewable, by a lifetime tick or by a scope set that happens to survive a rotation.
    val effectiveFeatureScopes = (token.scopes intersect currentGrants)
      .intersect(PodScopeValidator.featureScopes)
      .minus(PodScopeValidator.privilegedFeatureScopes)

    // Optional down-scoping of the feature scopes. Unknown scopes are rejected per RFC 6749
    // §6 ("The requested scope […] MUST NOT include any scope not originally granted").
    //
    // `offline_access` is taken out of that comparison first. Clients hold scope lists carrying it
    // and send them back, which is the standard thing to do with the `scope` of a token response, so
    // refusing the echo would break exactly the clients that behaved correctly. It is never a
    // feature scope, so it cannot be down-scoped *to*; what it names is the connection this request
    // is already proving it holds.
    val requested = OAuthSyntax.parseScope(requestedScope)
    val finalScopes = if (requestedScope.isNullOrBlank()) {
      effectiveFeatureScopes
    } else {
      val requestedFeatures = requested - OFFLINE_ACCESS_SCOPE
      val unknown = requestedFeatures - effectiveFeatureScopes
      if (unknown.isNotEmpty()) {
        return PodTokenResult.Refused(OAuthErrorCode.INVALID_SCOPE, "requested scopes not covered by this refresh token")
      }
      requestedFeatures
    }
    if (disagrees(pod, requestedGrants, podGrantsFacade.contextGrants(pod, currentGrants))) return OTHER_GRANTS_REQUESTED

    // Validate ownership, grants and requested scopes before spending either rotation or grace.
    // One concurrent loser may claim grace; every further replay ends the family.
    val rotation = refreshTokenStore.rotateWithGrace(token.tokenHash)
    if (rotation == RefreshTokenStore.RotationResult.SUPERSEDED) {
      return refuseRefreshReuse(token, lookup.fingerprint, superseded = true)
    }
    if (rotation == RefreshTokenStore.RotationResult.REJECTED) {
      return refuseRefreshReuse(token, lookup.fingerprint)
    }

    if (rotation == RefreshTokenStore.RotationResult.GRACE) {
      logger.info {
        "[oauth/token] refresh retry claimed within grace: pod='$podName', clientId='$normalizedClientId', " +
            "familyId='${token.familyId}'"
      }
    }

    val issuedRefresh = refreshTokenStore.issueInFamily(previous = token, scopes = finalScopes, rotation = rotation)

    // Signed before the checks below, for the reason the code exchange gives: the sign-out's sweep
    // lands before its last instant, so a token signed ahead of a check that passes is dated before it.
    val accessToken = signAccessToken(
      podName = podName,
      clientId = token.owner.clientId,
      webId = token.owner.webId,
      scopes = finalScopes,
      // The successor's deadline, not the predecessor's. A family that predates the terms acquires
      // one in this very rotation (`RefreshTokenStore.issueAfterRotation`), so the row that was read
      // still carries none — capping against that would hand out a full hour past a deadline that
      // came into existence one statement ago.
      familyEndsAt = issuedRefresh.token.endsAt,
      // The connection's generation, however many consents have been answered since: a refresh begins
      // no new connection, so what ends this one ends its next token too.
      consentGeneration = token.owner.consentGeneration,
    )

    // A retirement landing between the rotation and that insert revoked the rows it found, and this
    // successor appeared after it — alive, in a family that was just retired. `rotateWithGrace`
    // answers for a retirement arriving earlier, since it refuses a revoked row; this answers for
    // one arriving in between. The same check applies after a grace claim.
    if (refreshTokenStore.noLongerStands(token.tokenHash)) {
      val retirement = refreshTokenStore.revocationReason(token.familyId) ?: RevocationReason.RETIRED
      val revoked = refreshTokenStore.revokeFamily(
        token.familyId,
        reason = retirement,
      )
      logger.info {
        "[oauth/token] family retired mid-rotation — successor revoked: pod='${podName}', " +
            "clientId='$normalizedClientId', familyId='${token.familyId}', revokedRows=$revoked"
      }
      return PodTokenResult.Refused(OAuthErrorCode.INVALID_GRANT, retirement.description)
    }

    if (refreshTokenStore.noLongerStands(issuedRefresh.token.tokenHash)) {
      return PodTokenResult.Refused(OAuthErrorCode.INVALID_GRANT, refreshTokenStore.revocationDescription(token.familyId))
    }
    if (connectionEnded(pod, token)) return refuseEndedConnection(pod, token)

    // The grant cascade also needs a check after insertion. `currentGrants` was read before
    // any of this, and a context deletion writes in between: it removes the app's last grant, names
    // this family's live row, then finds it rotated and leaves it alone — deliberately, so that
    // reuse outside grace still ends the family. What that leaves behind is a successor for an
    // app holding nothing, and this is the last moment it can be answered for.
    val remainingGrants = podGrantsFacade.appGrants(pod.id, token.owner.clientId, listOf(token.owner.webId))
    if (remainingGrants.isEmpty()) {
      val revoked = refreshTokenStore.revokeFamily(token.familyId, reason = RevocationReason.WITHDRAWN_GRANT)
      logger.info {
        "[oauth/token] grants revoked mid-rotation — successor revoked: pod='${podName}', " +
            "clientId='$normalizedClientId', familyId='${token.familyId}', revokedRows=$revoked"
      }
      return PodTokenResult.Refused(OAuthErrorCode.INVALID_GRANT, "all previously granted scopes have been revoked")
    }

    logger.info {
      "[oauth/token] Tokens issued (refresh_token): pod='${podName}', clientId='${token.owner.clientId}', " +
          "webId='${token.owner.webId}', scopes=${finalScopes.size}, familyId='${token.familyId}'"
    }

    dynamicClientStore.touchLastAuthorized(pod.id, token.owner.clientId)

    return issued(
      accessToken = accessToken,
      scopes = finalScopes,
      refreshToken = issuedRefresh.plaintext,
      grants = podGrantsFacade.contextGrants(pod, remainingGrants),
    )
  }

  /**
   * The refusal for a token issued for another pod or to another client, or `null` where it belongs
   * to both. Ends nothing.
   */
  private fun misplacedToken(pod: HostedPod, clientId: String, token: PodRefreshToken): PodTokenResult.Refused? {
    if (token.owner.pod != pod.id) {
      logger.warn {
        "[oauth/token] refresh_token pod mismatch: tokenPod='${token.owner.podName}', requestPod='${pod.name}', " +
            "clientId='$clientId'"
      }
      return PodTokenResult.Refused(OAuthErrorCode.INVALID_GRANT, "refresh token does not belong to this pod")
    }
    if (token.owner.clientId != clientId) {
      logger.warn {
        "[oauth/token] refresh_token client mismatch: tokenClient='${token.owner.clientId}', " +
            "requestClient='$clientId', pod='${pod.name}'"
      }
      return PodTokenResult.Refused(OAuthErrorCode.INVALID_GRANT, "refresh token does not belong to this client")
    }
    return null
  }

  private fun connectionEnded(pod: HostedPod, token: PodRefreshToken): Boolean =
    !consentDecisionStore.connectionStands(pod.id, token.owner.clientId, token.owner.webId, token.owner.consentGeneration)

  private fun refuseEndedConnection(pod: HostedPod, token: PodRefreshToken): PodTokenResult.Refused {
    val revoked = refreshTokenStore.revokeFamily(token.familyId, reason = RevocationReason.ADMINISTRATION_WIDENED)
    logger.info {
      "[oauth/token] connection ended by a consent that widened administration: pod='${pod.name}', " +
          "clientId='${token.owner.clientId}', familyId='${token.familyId}', revokedRows=$revoked"
    }
    return PodTokenResult.Refused(OAuthErrorCode.INVALID_GRANT, RevocationReason.ADMINISTRATION_WIDENED.description)
  }

  /** The context grants [clientId] holds for [webId] now: what the answer reports (`SPS-AUTH-083`). */
  private fun currentGrants(pod: HostedPod, clientId: String, webId: String): Set<String> =
    podGrantsFacade.contextGrants(pod, podGrantsFacade.appGrants(pod.id, clientId, listOf(webId)))

  /**
   * Whether the request's `authorization_details` ask for more or less than [current], the grants the
   * token acts with (`SPS-AUTH-084`). Compared by what they allow, so `notes#read` beside
   * `notes#read**` makes no difference.
   */
  private fun disagrees(pod: HostedPod, requested: Set<String>?, current: Set<String>): Boolean =
    requested != null &&
        !(podGrantsFacade.covers(pod, current, requested) && podGrantsFacade.covers(pod, requested, current))

  /** Called for a presented credential, never for an issuer discovering its own superseded row. */
  private fun refuseRefreshReuse(
    token: PodRefreshToken,
    fingerprint: String,
    superseded: Boolean = false,
  ): PodTokenResult.Refused {
    val retirement = refreshTokenStore.revocationReason(token.familyId)
    val reason = retirement ?: RevocationReason.REUSE
    val revoked = refreshTokenStore.revokeFamily(token.familyId, reason)
    val event = when {
      superseded -> "superseded refresh token presented"
      reason == RevocationReason.REUSE -> "refresh_token reuse detected"
      else -> "refresh_token rotation refused"
    }
    logger.warn {
      "[oauth/token] $event — revoking family: cause='${reason.code}', pod='${token.owner.podName}', " +
          "clientId='${token.owner.clientId}', familyId='${token.familyId}', tokenFp='$fingerprint', revokedRows=$revoked"
    }
    val description = when {
      reason != RevocationReason.REUSE -> reason.description
      superseded -> "refresh token replaced by a retry; family revoked"
      else -> "refresh token reuse detected"
    }
    return PodTokenResult.Refused(OAuthErrorCode.INVALID_GRANT, description)
  }

  /**
   * The anonymous `scope=public-read` answer: [issued] without the refresh token.
   *
   * Public-read is unprivileged, so a long-lived family with reuse detection adds persistence cost
   * and no security. A client re-authorizes when the token expires.
   */
  private fun publicReadToken(podName: String, clientId: String, webId: String): PodTokenResult.Issued =
    PodTokenResult.Issued(
      accessToken = podTokenIssuer.issue(
        pod = podName,
        webId = webId,
        clientId = clientId,
        scopes = setOf(PUBLIC_READ_SCOPE),
      ),
      expiresInSeconds = PodTokenIssuer.USER_TOKEN_TTL_SECONDS,
      scopes = setOf(PUBLIC_READ_SCOPE),
      grants = emptySet(),
    )

  /**
   * How long an access token issued beside a family whose deadline is [familyEndsAt] may live: an
   * hour, or the rest of the family where that is less. `null` says the family is over.
   *
   * One number, spent twice — on `expires_in` and on the JWT's `exp`. Derived separately they drift,
   * and a client trusting the wrong one is what "seven days" turning into seven days and an hour
   * looks like.
   */
  private fun accessTokenTtl(familyEndsAt: Instant?): Long? {
    if (familyEndsAt == null) return PodTokenIssuer.USER_TOKEN_TTL_SECONDS
    val remaining = Duration.between(Instant.now(), familyEndsAt).seconds
    return if (remaining <= 0) null else minOf(PodTokenIssuer.USER_TOKEN_TTL_SECONDS, remaining)
  }

  /**
   * A signed access token, the lifetime it was signed with (which `expires_in` repeats) and the
   * `jti` it carries — the name [privilegedToken] records a privileged authority under.
   */
  private class SignedAccessToken(val token: String, val ttlSeconds: Long, val jti: String)

  /**
   * Signs the access token an exchange hands out, or answers null where its family is already over.
   *
   * Apart from [issued] so that an exchange can sign before its last check and answer after it.
   * The refusal of a null stays with the answer, so the checks in between keep their say.
   */
  private fun signAccessToken(
    podName: String,
    clientId: String,
    webId: String,
    scopes: Set<String>,
    familyEndsAt: Instant?,
    consentGeneration: Long,
  ): SignedAccessToken? {
    val ttlSeconds = accessTokenTtl(familyEndsAt) ?: return null
    val issued = podTokenIssuer.issueWithId(
      pod = podName,
      webId = webId,
      clientId = clientId,
      scopes = scopes,
      ttlSeconds = ttlSeconds,
      consentGeneration = consentGeneration,
    )
    return SignedAccessToken(issued.token, ttlSeconds, issued.jti)
  }

  private fun issued(
    accessToken: SignedAccessToken?,
    scopes: Set<String>,
    refreshToken: String?,
    grants: Set<String>,
  ): PodTokenResult {
    // Refused here only in the millisecond the deadline itself falls on: `RefreshTokenStore.lookup`
    // compares with `isBefore`, so a row is still ACTIVE exactly at its expiry, and the clamp holds
    // every expiry at or below the family's deadline. One millisecond later the refresh is already
    // answered `EXPIRED`. The branch stays because it is the structural half of the guarantee — no
    // bearer leaves this server outliving its family, whatever wrote the row.
    accessToken ?: return PodTokenResult.Refused(OAuthErrorCode.INVALID_GRANT, "the connection has ended")
    return PodTokenResult.Issued(
      accessToken = accessToken.token,
      expiresInSeconds = accessToken.ttlSeconds,
      scopes = scopes,
      refreshToken = refreshToken,
      grants = grants,
    )
  }

  private companion object {
    private val logger = KotlinLogging.logger {}

    val OTHER_GRANTS_REQUESTED = PodTokenResult.Refused(
      OAuthErrorCode.INVALID_AUTHORIZATION_DETAILS,
      "a token acts with the current grants; leave authorization_details out or name exactly those",
    )
  }
}

/**
 * What a token exchange answers.
 *
 * [Refused.description] is kept rather than left to the adapter because it is the protocol's own
 * `error_description` and not presentation: a client switches on the code and shows the sentence,
 * and every one of them is a value this server wrote.
 */
internal sealed interface PodTokenResult {

  /**
   * @param scopes the feature scopes the bearer carries — context permissions are resolved per
   *   request from the grant store and never travel in a token.
   * @param refreshToken null where the exchange hands none back, which is the anonymous
   *   public-read case.
   */
  data class Issued(
    val accessToken: String,
    val expiresInSeconds: Long,
    val scopes: Set<String>,
    val refreshToken: String? = null,
    /**
     * Whether `scope` is named even when [scopes] is empty — true for a service token, which
     * states its registered set either way. `PodTokenResponses.tokens` argues why the three
     * success shapes differ here and why making them agree would narrow this one.
     */
    val statesEmptyScope: Boolean = false,
    /**
     * The context grants the app holds for this person at this moment, or `null` where the answer
     * reports none: a service's, unless its request named them.
     */
    val grants: Set<String>? = null,
  ) : PodTokenResult

  data class Refused(val code: OAuthErrorCode, val description: String) : PodTokenResult

  /**
   * The caller must authenticate as a client before anything else is decided.
   *
   * Separate from [Refused] because it is a `401` carrying a challenge rather than an error
   * document: RFC 6749 §5.2 says an invalid client authentication answers that way, and the realm
   * is the pod, which the adapter knows and this does not.
   */
  data class ClientAuthenticationRequired(val description: String) : PodTokenResult

  /** Nothing was decided for want of room, and a retry shortly may be: `429` with `Retry-After`. */
  data class Busy(val description: String) : PodTokenResult
}
