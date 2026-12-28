package org.sempods.pods.oauth.flows

import org.sempods.pods.ServedModules
import com.google.inject.Inject
import io.github.oshai.kotlinlogging.KotlinLogging
import org.sempods.auth.ConsentBinding
import org.sempods.auth.ConsentTransactionStore
import org.sempods.auth.PendingLogin
import org.sempods.auth.PersonIdentity
import org.sempods.auth.core.OAuthErrorCode
import org.sempods.auth.core.OAuthErrorDelivery
import org.sempods.auth.core.OAuthErrors
import org.sempods.auth.core.OAuthSyntax
import org.sempods.auth.core.Pkce
import org.sempods.auth.core.Redirectable
import org.sempods.commons.logging.LogSafeText
import org.sempods.pods.HostedPod
import org.sempods.pods.PodFacade
import org.sempods.pods.grants.GrantReach
import org.sempods.pods.grants.GrantRecipient
import org.sempods.pods.grants.OFFLINE_ACCESS_SCOPE
import org.sempods.pods.grants.PUBLIC_READ_SCOPE
import org.sempods.pods.grants.PodGrantHolders
import org.sempods.pods.grants.PodGrantsFacade
import org.sempods.pods.grants.PodScopeValidator
import org.sempods.pods.grants.ScopeValidationResult
import org.sempods.pods.oauth.DynamicClientStore
import org.sempods.pods.oauth.PodConsentDecisionStore
import org.sempods.pods.oauth.PodConsentLeases
import org.sempods.pods.oauth.PodRefreshTokenStore
import org.sempods.pods.oauth.PrivilegedAuthorityRows
import java.util.UUID
import org.sempods.pods.oauth.SessionPrincipal

/**
 * What a pod does with `GET /authorize`: decide whether this client may be answered at all, who is
 * asking, and whether the answer is a code, the consent dialog, a trip to the id-server or a
 * refusal.
 *
 * **Every decision here is the pod's, and none of them is HTTP.** The endpoint binds the request
 * and renders the [PodAuthorizeResult] this hands back.
 *
 * **Entered twice for one sign-in**: once by the client's browser with no identity, and once by the
 * login callback with the one the id-server asserted. Everything is re-validated on the second
 * entry rather than trusted from the first — the request was parked for up to fifteen minutes, and
 * the pod's clients, grants and public contexts can have changed in that time. That is also why the
 * session arrives as a parameter instead of being read here: the second entry has no cookie yet,
 * only the identity it has just established.
 */
class PodAuthorizeFlow @Inject internal constructor(
  private val codes: PodAuthorizationCodes,
  private val podFacade: PodFacade,
  private val podGrantsFacade: PodGrantsFacade,
  private val dynamicClientStore: DynamicClientStore,
  private val consentDecisionStore: PodConsentDecisionStore,
  private val refreshTokenStore: PodRefreshTokenStore,
  private val consentTransactionStore: ConsentTransactionStore,
  private val signIn: PodSignIn,
  private val podScopeValidator: PodScopeValidator,
  private val appHoldings: PodAppHoldings,
  private val holders: PodGrantHolders,
  private val consentSelection: ConsentSelection,
  private val served: ServedModules,
  private val consentLeases: PodConsentLeases,
) {

  internal fun authorize(
    pod: HostedPod,
    request: PodAuthorizeRequest,
    session: SessionPrincipal?,
  ): PodAuthorizeResult {
    val sessionIdentity = session?.let { PersonIdentity(webId = it.webId, alsoKnownAs = it.alsoKnownAs) }

    // R6: audit-log every authorize entry so cross-client spikes can replay the
    // exact request shape per MCP client. One line per request, kept short — the
    // outcome is logged separately by the matching error/issue path.
    // Ahead of `PodClientDirectory.identify`, which is the point of an audit line: the address is
    // the raw query parameters.
    val (loggedPrompt, loggedScope) = when (val terms = request.terms) {
      is PodAuthorizeTerms.Read -> terms.prompt.sorted().joinToString(" ") to OAuthSyntax.formatScope(terms.scopes)
      is PodAuthorizeTerms.Malformed -> "(unread)" to "(unread)"
    }
    logger.info {
      "[oauth/authorize-audit] outcome=start pod='${pod.name}' " +
          "client_id='${LogSafeText.of(request.clientId ?: "(none)")}' " +
          "redirect_uri='${LogSafeText.of(request.redirectUri ?: "(none)")}' " +
          "prompt='${loggedPrompt.ifEmpty { "(unset)" }}' " +
          "scope='${LogSafeText.of(loggedScope).ifEmpty { "(unset)" }}' " +
          "signed_in=${session != null}"
    }

    val clientState = suppliedState(request.state)

    // ── Validate required params ──────────────────────────────────────────
    // Order is load-bearing: address first, client second, and only then a [Redirectable]. Until
    // the redirect_uri is known to belong to the client that named it, nothing may be *delivered*
    // by redirecting there, not even an error — [OAuthErrorDelivery] says what that costs.
    // A request naming two clients or two addresses names none it can be answered at.
    if ("client_id" in request.repeated || "redirect_uri" in request.repeated) {
      return PodAuthorizeResult.Refused(PodAuthorizeRefusal.REPEATED_ADDRESS)
    }
    val normalizedRedirectUri = request.redirectUri?.trim()?.takeIf { it.isNotBlank() }
      ?: return PodAuthorizeResult.Refused(PodAuthorizeRefusal.MISSING_REDIRECT_URI)

    // Both refusals below stay direct answers for that reason. What differs between them is only
    // which of the two is said.
    val clients = PodClientDirectory.of(pod.id, dynamicClientStore)
    val normalizedClientId = when (val client = clients.identify(request.clientId)) {
      is PodClientIdentity.Known -> client.clientId
      PodClientIdentity.Unregistered -> {
        logger.info {
          "[oauth/authorize-audit] outcome=error error=invalid_client " +
              "error_description=\"client_id is not registered at this pod\" " +
              "pod='${pod.name}' client_id='${LogSafeText.of(request.clientId?.trim() ?: "(none)")}' " +
              "state=${LogSafeText.of(request.state ?: "(none)")}"
        }
        return PodAuthorizeResult.Refused(PodAuthorizeRefusal.UNREGISTERED_CLIENT)
      }

      PodClientIdentity.Malformed -> return PodAuthorizeResult.Refused(PodAuthorizeRefusal.MALFORMED_CLIENT_ID)
    }

    // Holding this is the proof the rule above asks for, and there is no other way to reach a
    // redirected error from here.
    val redirectTarget = OAuthErrors.redirectTargetFor(clients, normalizedClientId, normalizedRedirectUri)
      ?: return PodAuthorizeResult.Refused(PodAuthorizeRefusal.REDIRECT_URI_NOT_ALLOWED)

    // RFC 6749 §3.1 and §4.1.2.1: a parameter sent twice is `invalid_request`, even sent twice alike.
    // The client is known by now, so the error travels to it.
    if (request.repeated.isNotEmpty()) {
      return failed(
        redirectTarget, OAuthErrorCode.INVALID_REQUEST,
        "${request.repeated.sorted().joinToString(", ")} included more than once", clientState,
      )
    }

    // A request the adapter could not read is answered here, at the address validated above and
    // never at one the parser reported.
    val terms = when (val read = request.terms) {
      is PodAuthorizeTerms.Malformed -> return failed(redirectTarget, OAuthErrorCode.INVALID_REQUEST, read.description, clientState)
      is PodAuthorizeTerms.Read -> read
    }
    val promptValues = terms.prompt

    // The AS metadata advertises `response_types_supported: ["code"]`, and this is the flow that
    // has to make that true. The parameter was bound and never read, so anything at all —
    // including `token`, the implicit grant this project does not implement — reached the code
    // path for `code` and got an authorization code back. Now that the redirect address is
    // validated, the error can travel the way RFC 6749 §4.1.2.1 asks for.
    if (terms.responseType != setOf("code")) {
      return failed(
        redirectTarget, OAuthErrorCode.UNSUPPORTED_RESPONSE_TYPE,
        "response_type must be 'code'", clientState,
      )
    }
    // The grants the request names, `null` on an ordinary one. Whether a context among them exists,
    // or the person can delegate it, is never an error here: the client would learn it.
    val named = when (val details = terms.details) {
      null -> null
      is PodAuthorizationDetails.Requested -> details.grants
      is PodAuthorizationDetails.Malformed ->
        return failed(redirectTarget, OAuthErrorCode.INVALID_AUTHORIZATION_DETAILS, details.description, clientState)
    }

    // PKCE is mandatory for dynamic (public) clients. RFC 7591 dynamic clients always register
    // with `token_endpoint_auth_method=none`, so without PKCE an intercepted auth code can be
    // redeemed by anyone. Reject early before issuing a code.
    val codeChallenge = terms.codeChallenge
    val codeChallengeMethod = terms.codeChallengeMethod
    if (normalizedClientId.startsWith(PodClientDirectory.DYNAMIC_PREFIX) && codeChallenge == null) {
      return failed(
        redirectTarget, OAuthErrorCode.INVALID_REQUEST,
        "code_challenge is required for dynamic clients (PKCE)", clientState,
      )
    }
    // A challenge with a method this server cannot verify is refused here rather than at the
    // exchange. `S256` is case-sensitive (RFC 7636 §4.3) and it is the only method OAuth 2.1
    // allows, so `plain`, `s256` and an absent method are all unusable — and used to be found out
    // only at `/token`, after a code had been minted and the browser was gone. The client can act
    // on it here.
    if (codeChallenge != null && !Pkce.isSupportedMethod(codeChallengeMethod)) {
      return failed(
        redirectTarget, OAuthErrorCode.INVALID_REQUEST,
        "code_challenge_method must be ${Pkce.METHOD_S256}", clientState,
      )
    }
    // And a challenge no verifier can match is refused before a code carries it: with S256 the only
    // method, that is anything but 43 base64url characters ([Pkce.isLegalS256Challenge]). Asked of the
    // value as sent, so whitespace around it is refused too.
    if (codeChallenge != null && !Pkce.isLegalS256Challenge(codeChallenge)) {
      return failed(
        redirectTarget, OAuthErrorCode.INVALID_REQUEST,
        "code_challenge must be an S256 challenge: 43 base64url characters", clientState,
      )
    }

    // ── Requested scope (validation deferred) ─────────────────────────────
    // Validation comes after JWT resolution
    // so the precedence is: invalid JWT > invalid scope > missing JWT. That
    // way `scope=public-read` cannot mask a manipulated token, and a
    // malformed `scope` on an unauthenticated request still yields
    // `invalid_scope` instead of `login_required`.
    // TODO: an unknown scope is dropped in silence, so a typo (`offline-access`) is answered with
    // a working token and no explanation. RFC 6749 §4.1.2.1 would have this be `invalid_scope`;
    // what it costs is a refusal for clients that send scope names from their own world, and which
    // of the clients in `docs/mcp/clients.md` those are is what the `[oauth/authorize]` log line
    // accumulates.
    val requestedScopes = terms.scopes

    // ── A privileged feature scope stands alone ───────────────────────────
    // An authorization that administers service clients never holds data rights of its
    // own: a request for both is a request for an administrator that could write to the owner's
    // data itself. Refused rather than trimmed — a trim hands back a narrower token than was asked
    // for and gives the client nothing to notice it by.
    val privilegedRequested = requestedScopes.intersect(PodScopeValidator.privilegedFeatureScopes)
    if (privilegedRequested.isNotEmpty()) {
      val asked = privilegedRequested.sorted().joinToString(" ")
      // Known, but not served here: no installed module gives the scope a route to authorize.
      val unserved = privilegedRequested - served.servedPrivilegedScopes
      if (unserved.isNotEmpty()) {
        return failed(
          redirectTarget, OAuthErrorCode.INVALID_SCOPE,
          "'${unserved.sorted().joinToString(" ")}' is not served by this pod",
          clientState,
        )
      }
      // No screen offers it: it reaches a program only inside a service's management authority.
      val unrequestable = privilegedRequested - served.requestablePrivilegedScopes
      if (unrequestable.isNotEmpty()) {
        return failed(
          redirectTarget, OAuthErrorCode.INVALID_SCOPE,
          "'${unrequestable.sorted().joinToString(" ")}' is granted only as a service's authority to manage this pod",
          clientState,
        )
      }
      val reachesData = named != null || requestedScopes.any {
        it == PUBLIC_READ_SCOPE || podScopeValidator.validate(it, pod.baseUrl) is ScopeValidationResult.Context
      }
      if (reachesData) {
        return failed(
          redirectTarget, OAuthErrorCode.INVALID_SCOPE,
          "'$asked' cannot be combined with $PUBLIC_READ_SCOPE, a context scope or authorization_details", clientState,
        )
      }
    }

    // ── R1: forced re-authentication ──────────────────────────────────────
    // OIDC Core 1.0 §3.1.2.1 — `prompt=login` and `prompt=select_account` ask the upstream
    // provider to re-prompt. Honoured by discarding whatever identity is in hand and falling
    // through into the login branch below, which forwards the value to the id-server. The
    // re-entry after that login carries the prompt set with those values already removed, so it
    // takes the authenticated path instead of looping.
    // `prompt=login` must not be satisfied by a session either: the person asked to prove
    // themselves again, and a cookie is exactly what they are asking to bypass.
    val forceReauth = "login" in promptValues || "select_account" in promptValues
    val identity = if (forceReauth) null else sessionIdentity

    // Only the anonymous shortcut depends entirely on public contexts. A signed-in person
    // can delegate private access or reuse a standing grant even when the pod publishes nothing.
    if (identity == null && "none" in promptValues) {
      if (requestedScopes != setOf(PUBLIC_READ_SCOPE) || named != null) {
        return failed(redirectTarget, OAuthErrorCode.LOGIN_REQUIRED, "user is not authenticated", clientState)
      }
      if (podFacade.getPublicContexts(podName = pod.name).isEmpty()) {
        return failed(
          redirectTarget, OAuthErrorCode.CONSENT_REQUIRED,
          "pod has no public-read contexts", clientState,
        )
      }
      val anonymousPublicReadWebId = "urn:sempods:anon:${UUID.randomUUID()}"
      logger.info {
        "[oauth/authorize] public-read code issued: pod='${pod.name}', " +
            "clientId='$normalizedClientId', webId='$anonymousPublicReadWebId', anonymous=true"
      }
      return codes.issue(
        pod = pod,
        clientId = normalizedClientId,
        webId = anonymousPublicReadWebId,
        scopes = requestedScopes,
        target = redirectTarget,
        state = clientState,
        codeChallenge = codeChallenge,
        codeChallengeMethod = codeChallengeMethod,
        via = PodCodeIssuance.ANONYMOUS_PUBLIC_READ,
        session = null,
      ).asResult()
    }

    // ── Missing JWT → login flow (after scope is known to be well-formed) ─
    if (identity == null) {
      // Federate the login to the id-server as an ordinary OIDC relying party — [PodSignIn].
      //
      // It used to put this request's own URI into a `return_to` parameter and let the id-server
      // append an identity token to it — an address the id-server accepted from anyone, which is
      // what made that token collectable by whoever asked.
      //
      // Forward `prompt=login` / `prompt=select_account` so the upstream provider re-prompts (OIDC
      // Core 1.0 §3.1.2.1). If both are set, prefer `select_account`: it is the more specific
      // signal and implies login as well. Apple does not document `prompt`, so forced
      // re-authentication cannot currently be guaranteed for an Apple login; see the TODO on
      // `AppleOidcClient.authorizeUrl`.
      val forwardedPrompt = when {
        "select_account" in promptValues -> "select_account"
        "login" in promptValues -> "login"
        else -> null
      }
      val started = signIn.park(
        pod,
        forwardedPrompt,
        pending = PendingLogin(
          clientId = normalizedClientId,
          redirectUri = normalizedRedirectUri,
          clientState = clientState,
          scope = OAuthSyntax.formatScope(requestedScopes).takeIf { it.isNotEmpty() },
          // The force-reauth values are satisfied by the login now beginning, and carrying them
          // back would send the user straight into another one. `consent` and the rest survive,
          // because a login does not satisfy them.
          prompt = promptValues.minus(OAuthSyntax.FORCE_REAUTH_PROMPTS).sorted().joinToString(" ").takeIf { it.isNotEmpty() },
          codeChallenge = codeChallenge,
          codeChallengeMethod = codeChallengeMethod,
          requestedGrants = named,
        ),
      ) ?: return PodAuthorizeResult.Refused(PodAuthorizeRefusal.IDENTITY_PROVIDER_UNAVAILABLE)
      logger.info {
        "[oauth/authorize] Redirecting to login: pod='${pod.name}', " +
            "clientId='$normalizedClientId', forceReauth=$forceReauth, forwardedPrompt=${forwardedPrompt ?: "(none)"}"
      }
      logger.info {
        "[oauth/authorize-audit] outcome=login_redirect pod='${pod.name}' " +
            "client_id='$normalizedClientId' force_reauth=$forceReauth " +
            "forwarded_prompt='${forwardedPrompt ?: "(none)"}'"
      }
      return PodAuthorizeResult.Login(
        authorizationUrl = started.authorizationUrl,
        state = started.state,
        browserPin = started.browserPin,
      )
    }

    logger.info {
      "[oauth/authorize] JWT verified: pod='${pod.name}', clientId='$normalizedClientId', " +
          "webId='${identity.webId}', prompt=${promptValues.sorted().joinToString(" ").ifEmpty { "(unset)" }}, " +
          "scope=${LogSafeText.of(requestedScopes.sorted().joinToString(" ")).ifEmpty { "(unset)" }}"
    }

    // ── Resolve user's available contexts and existing grants ────────────
    val isOwner = podGrantsFacade.isPodOwner(pod, identity.allUris)
    val userGrants = podGrantsFacade.resolveUserGrants(pod, identity.allUris)

    // Deliberately the subject's own rows, not the person's. Auto-grant issues a code for this
    // WebID and does not re-key what it finds, while `PodContextPermissionResolver.resolve` and the
    // refresh path both query the token's subject — so counting an alias's rows here would
    // auto-grant a token with no context permissions whose first refresh fails. A dialog asks what the
    // app holds for the person, and its consent then writes that under this WebID too.
    val existingGrants = podGrantsFacade.appGrants(pod.id, normalizedClientId, listOf(identity.webId))

    logger.info {
      "[oauth/authorize] Grants pre-check: pod='${pod.name}', clientId='$normalizedClientId', " +
          "webId='${identity.webId}', isOwner=$isOwner, ownerExpected='${pod.owner}', " +
          "alsoKnownAs=${identity.alsoKnownAs}, userGrants=${userGrants.size}, " +
          "existingGrants=${existingGrants.size}"
    }

    // ── A privileged authority is always asked for ───────────────────────
    // Ahead of auto-grant, which is the branch that would otherwise answer a second request out of
    // a standing consent. It never reaches it: the dialog is what such an authority is granted in,
    // every time.
    if (privilegedRequested.isNotEmpty()) {
      val asked = privilegedRequested.sorted().joinToString(" ")
      if (!isOwner) {
        // Alias-aware, through `isOwner` above: the person may be signed in under any URI that
        // names them. Answered here rather than by leaving the item off the dialog, so a client
        // asking for an authority it cannot have learns that it cannot have it.
        return failed(
          redirectTarget, OAuthErrorCode.INVALID_SCOPE, "'$asked' is the pod owner's to grant", clientState,
        )
      }
      if ("none" in promptValues) {
        return failed(
          redirectTarget, OAuthErrorCode.CONSENT_REQUIRED, "'$asked' is granted at the dialog", clientState,
        )
      }
      return consentScreen(
        pod = pod,
        identity = identity,
        normalizedClientId = normalizedClientId,
        normalizedRedirectUri = normalizedRedirectUri,
        state = clientState,
        codeChallenge = codeChallenge,
        codeChallengeMethod = codeChallengeMethod,
        // The dialog shows the authority and nothing else. There is no data selection to make:
        // a request that carried one was refused above.
        publicContexts = emptyList(),
        durableRequested = false,
        userGrants = emptySet(),
        existingGrants = emptySet(),
        isOwner = true,
        privilegedFeatures = privilegedRequested.sorted(),
      )
    }

    // ── Auto-grant when existing grants cover the request ────────────────
    // prompt=none or prompt unset: skip consent UI if grants exist.
    // prompt=consent: always show consent UI (user explicitly wants to review).
    // Dynamic clients (`dyn:` — RFC 7591): ALWAYS render consent on /authorize.
    // Rationale: MCP clients only hit /authorize when the user just triggered an
    // OAuth flow (reconnect, explicit re-auth), so the user is already attentive
    // and benefits from seeing+adjusting grants every time. Existing grants are
    // pre-checked in the dialog, so repeat flows are one-click. /token exchanges
    // are unaffected (no dialog there), so in-session token refreshes stay silent.
    val isDynamicClient = normalizedClientId.startsWith(PodClientDirectory.DYNAMIC_PREFIX)
    // An authorization that predates the lifetime control has no lifetime answer on record, and this branch
    // renders nothing — so it could never acquire one. Once, therefore, it falls through to the
    // dialog instead, which is where it picks one up. Only where there is a dialog to fall through
    // to: `prompt=none` has none, so it keeps its silent code and the redirect looks unchanged.
    // What that code buys is nothing — the exchange refuses it for want of a generation or of an
    // answer — and
    // answering `consent_required` here instead is not worth changing a live contract for a state
    // the deployment step removes (`sempods-server/docs/auth/operations.md` §"Upgrading old delegations").
    val decisionRecorded = consentDecisionStore
      .find(pod.id, normalizedClientId, listOf(identity.webId))?.durable != null
    val mayAutoGrant = decisionRecorded || "none" in promptValues
    if ("consent" !in promptValues && !isDynamicClient && existingGrants.isNotEmpty()) {
      // Re-issue auth-code when the user still has a grant for this app. Per-context grants
      // stay in the durable store and are resolved server-side per request.
      //
      // Stale is judged over the URIs the consent recorded as well as this session's. A sign-in
      // whose identity service names fewer equivalent identities than the one before has not
      // revoked the others (`SPS-OIDC-017`), and the cascade this repairs judges the same set.
      val recordedUris = podGrantsFacade.consentedSubjectUris(pod.id, normalizedClientId, identity.webId, emptyList())
      val consentedUris = recordedUris + identity.allUris
      val backing = when (consentedUris) {
        identity.allUris.toSet() -> userGrants
        else -> podGrantsFacade.resolveUserGrants(pod, consentedUris)
      }
      // Narrowed: a delegation the person now backs only in part keeps that part, with its reach
      // (`SPS-GRANT-015`). One on a context that is gone is dropped: an owner, or a person holding a
      // subtree grant above it, still backs it (`SPS-GRANT-017`). What is no context grant at all is
      // not carried over.
      //
      // Of the feature scopes, those a row may still hand back without asking anyone. Privileged ones
      // never can: a privileged authority is granted at a dialog, every time, and a stored grant that
      // named one would let an ordinary reconnect hand it back in silence.
      val reusableFeatureScopes = PodScopeValidator.featureScopes - PodScopeValidator.privilegedFeatureScopes
      fun narrowed(stored: Set<String>): Set<String> {
        val contextGrants = podGrantsFacade.contextGrants(pod, stored) - podGrantsFacade.unanchored(pod, stored)
        return podGrantsFacade.narrow(pod, backing, contextGrants).result + stored.intersect(reusableFeatureScopes)
      }
      // Persist the narrowed set. `PodGrantsFacade` cascades an owner-level revocation into these
      // rows already, so this is a repair path rather than the primary enforcement: it is the
      // idempotent second chance for a cascade write that never landed (no Mongo transactions
      // here), and it keeps the store from carrying grants this branch has just decided are stale.
      // The facade re-derives after writing, so `persisted` may be narrower still if an
      // owner-level change raced us.
      var persisted = narrowed(existingGrants)
      if (persisted != existingGrants) {
        // Beside no consent for this app, and read again: writing back what stood before one would
        // undo what the person has just decided.
        persisted = consentLeases.holding(pod.id, normalizedClientId) {
          podGrantsFacade.replaceGrants(
            pod = pod,
            recipient = GrantRecipient.Delegation(clientId = normalizedClientId, webId = identity.webId, aliases = consentedUris),
            selection = narrowed(podGrantsFacade.appGrants(pod.id, normalizedClientId, listOf(identity.webId))),
            grantedBy = identity.webId,
          ).granted
        } ?: return failed(
          redirectTarget, OAuthErrorCode.TEMPORARILY_UNAVAILABLE,
          "a decision about this app is being saved; please re-authorize", clientState,
        )
        logger.info {
          "[oauth/auto-grant] Narrowed stale grants: pod='${pod.name}', clientId='$normalizedClientId', " +
              "webId='${identity.webId}', before=${existingGrants.size}, after=${persisted.size}"
        }
      } else if (!recordedUris.containsAll(consentedUris)) {
        // An equivalent identity this sign-in names for the first time, recorded although the grants
        // stand as they were: it may be what backs them now, and a later sign-in that omits it has
        // not withdrawn it (`SPS-OIDC-017`).
        podGrantsFacade.recordConsentedSubjectUris(pod.id, normalizedClientId, identity.webId, consentedUris)
      }
      // Auto-grant if anything is still granted and the person has answered once; the slim token
      // carries only feature scopes. Falls through to the consent UI when nothing survived, rather
      // than handing out a token that authorizes nothing — and when nothing has been answered,
      // which is the dialog this authorization needs. The repair above happens either way: it is
      // what a failed cascade is owed, and it has nothing to do with which of the two follows.
      //
      // A named request also has to be covered by what the app holds (`SPS-AUTH-085`). Only the app's
      // own grants are asked: an answer that depended on the person's, or on which contexts exist,
      // would let the client test for either without the person noticing.
      val covered = named == null || podGrantsFacade.covers(pod, held = persisted, wanted = named) &&
          (PUBLIC_READ_SCOPE !in requestedScopes || PUBLIC_READ_SCOPE in persisted)
      if (mayAutoGrant && covered && consentSelection.hasAccess(pod, persisted)) {
        return codes.issue(
          pod = pod,
          clientId = normalizedClientId,
          webId = identity.webId,
          scopes = persisted.intersect(reusableFeatureScopes),
          target = redirectTarget,
          state = clientState,
          codeChallenge = codeChallenge,
          codeChallengeMethod = codeChallengeMethod,
          via = PodCodeIssuance.AUTO_GRANT,
          session = session,
          // The subject's own document, because that is the one redemption will read: the newest
          // across the person's URIs is what the dialog wants, and binding to it would refuse a
          // code the moment an alias carried a higher count.
          consentGeneration = consentDecisionStore
            .find(pod.id, normalizedClientId, listOf(identity.webId))?.generation,
        ).asResult()
      }
    }

    // prompt=none but no (valid) grants → error.
    if ("none" in promptValues) {
      // One answer for every named request, for the reason its coverage check gives.
      if (named != null) {
        return failed(
          redirectTarget, OAuthErrorCode.CONSENT_REQUIRED,
          "the app does not hold everything it asks for", clientState,
        )
      }
      // Soft-fail: "no app-specific scopes" is always recoverable — the caller
      // can re-authorize interactively or with scope=public-read once the pod
      // publishes public contexts. Hard `access_denied` is reserved for signals
      // that mean "no, never" (invalid JWT, explicit user-side refusal at the
      // consent UI), not for "currently nothing matches".
      if (userGrants.isEmpty()) {
        val publicContexts = podFacade.getPublicContexts(podName = pod.name)
        val desc = if (publicContexts.isNotEmpty()) {
          "no app-specific scopes; re-authorize with scope=$PUBLIC_READ_SCOPE for read-only access"
        } else {
          "no app-specific scopes available for this user"
        }
        return failed(redirectTarget, OAuthErrorCode.CONSENT_REQUIRED, desc, clientState)
      }
      return failed(
        redirectTarget, OAuthErrorCode.CONSENT_REQUIRED, "user has not granted access to this app", clientState,
      )
    }

    val publicContextsForUi = podFacade.getPublicContexts(podName = pod.name).map { it.toString() }.sorted()
    if (named != null) {
      // What the app keeps: a named consent holds under every WebID this sign-in names.
      val kept = podGrantsFacade.appGrants(pod.id, normalizedClientId, identity.webIds)
      // Shown even where the person has nothing to give, for the same reason.
      val delegable = podGrantsFacade.delegatable(pod, userGrants, named)
      return consentScreen(
        pod = pod,
        identity = identity,
        normalizedClientId = normalizedClientId,
        normalizedRedirectUri = normalizedRedirectUri,
        state = clientState,
        codeChallenge = codeChallenge,
        codeChallengeMethod = codeChallengeMethod,
        publicContexts = publicContextsForUi,
        publicReadOffered = PUBLIC_READ_SCOPE in requestedScopes && PUBLIC_READ_SCOPE !in kept,
        durableRequested = OFFLINE_ACCESS_SCOPE in requestedScopes,
        userGrants = delegable - podGrantsFacade.unanchored(pod, delegable),
        existingGrants = kept,
        isOwner = isOwner,
        requestedGrants = named,
      )
    }
    // What confirming replaces: an ordinary consent decides on all the app holds for the person.
    val personUris = holders.personUris(pod, identity.allUris)
    val replaced = podGrantsFacade.appGrants(pod.id, normalizedClientId, personUris)
    val publicReadOffered = publicContextsForUi.isNotEmpty() || PUBLIC_READ_SCOPE in requestedScopes ||
        PUBLIC_READ_SCOPE in replaced
    if (!isOwner && userGrants.isEmpty() && publicContextsForUi.isEmpty()) {
      return failed(
        redirectTarget, OAuthErrorCode.CONSENT_REQUIRED,
        "no app-specific scopes available for this user", clientState,
      )
    }
    return consentScreen(
      pod = pod,
      identity = identity,
      normalizedClientId = normalizedClientId,
      normalizedRedirectUri = normalizedRedirectUri,
      state = clientState,
      codeChallenge = codeChallenge,
      codeChallengeMethod = codeChallengeMethod,
      publicContexts = publicContextsForUi,
      publicReadOffered = publicReadOffered,
      durableRequested = OFFLINE_ACCESS_SCOPE in requestedScopes,
      userGrants = userGrants,
      existingGrants = replaced,
      isOwner = isOwner,
      // Removing an app's access is only on offer where there is something to remove. Saying it
      // happened on a first authorization would be the same lie as saying nothing happened on a
      // later one. Asked over the person rather than over this URI, because that is what the
      // action itself clears: every URI that names them, as the grants listing groups them.
      disconnectAvailable = appHoldings.holdsAnything(pod.id, normalizedClientId, personUris),
    )
  }

  /**
   * Builds the consent dialog and binds the choices it offers to the submission.
   *
   * @param privilegedFeatures the privileged feature scopes this request asked for. A dialog that
   *   carries one carries nothing else: no lifetime control, because an hour-long authority must
   *   not be turned into a renewable one by an ordinary tick, and no way out, because ending an
   *   authorization this screen is not about is not one click's worth of decision.
   * @param existingGrants what the dialog shows as held, under any URI its consent decides about.
   * @param disconnectAvailable whether the dialog offers to end the app's access.
   * @param userGrants what the person can delegate. On a named dialog, what of it the request names.
   * @param requestedGrants the grants the request names, `null` on every dialog but a named one. That
   *   one creates no contexts and ends no authorization.
   */
  private fun consentScreen(
    pod: HostedPod,
    identity: PersonIdentity,
    normalizedClientId: String,
    normalizedRedirectUri: String,
    state: String?,
    codeChallenge: String?,
    codeChallengeMethod: String?,
    publicContexts: List<String>,
    durableRequested: Boolean,
    userGrants: Set<String>,
    existingGrants: Set<String>,
    isOwner: Boolean,
    privilegedFeatures: List<String> = emptyList(),
    requestedGrants: Set<String>? = null,
    publicReadOffered: Boolean = false,
    disconnectAvailable: Boolean = false,
  ): PodAuthorizeResult {
    val named = requestedGrants != null
    val ordinary = !named && privilegedFeatures.isEmpty()
    val contexts = when {
      ordinary -> consentSelection.rows(pod, userGrants, existingGrants)
      named -> consentSelection.additions(pod, userGrants, existingGrants)
      else -> emptyList()
    }
    val namespaceGrants = GrantReach(pod.baseUrl).namespaceGrants
    val namespaceChoices = if (named) consentSelection.namespaceChoices(pod, userGrants, existingGrants) else emptyList()
    // What the page offers and what the submission accepts, decided once: the template renders from
    // this, and the transaction records it.
    val binding = ConsentBinding(
      clientId = normalizedClientId,
      redirectUri = normalizedRedirectUri,
      state = state,
      codeChallenge = codeChallenge,
      codeChallengeMethod = codeChallengeMethod,
      offeredGrants = contexts.flatMapTo(mutableSetOf()) { it.offeredGrants } +
          // An ordinary dialog lets the person keep a grant on the namespace or clear it. It is given
          // only where a request names it.
          if (ordinary) existingGrants.intersect(namespaceGrants) else namespaceChoices.map { it.grant },
      publicReadOffered = publicReadOffered,
      contextCreationOffered = isOwner && ordinary,
      requestedGrants = requestedGrants,
    )
    val publicReadPreselected = binding.publicReadOffered && PUBLIC_READ_SCOPE in existingGrants
    val registration = dynamicClientStore.registrationOf(pod.id, normalizedClientId)
    val displayName = clientDisplayName(registration, normalizedClientId)

    // What the person decided last time outranks what the client asked for this time: a request
    // cannot quietly re-tick a box somebody cleared. With nothing recorded the request decides,
    // which is all `offline_access` does — it preselects, it does not grant.
    // Two reads, over two identity sets, and the difference is load-bearing. The control is
    // pre-ticked from the newest answer across every URI that names the person. What the page is
    // *bound* to comes from the subject's own document, because that is the one the submission
    // will compare it against — read over the person here, a page rendered under a fresh alias
    // would carry a count the submission cannot see and be refused the moment it was posted.
    val subjectDecision = consentDecisionStore.find(pod.id, normalizedClientId, listOf(identity.webId))
    val recordedDurable = consentDecisionStore.find(pod.id, normalizedClientId, identity.allUris)?.durable
    val durablePreselected = recordedDurable ?: durableRequested

    logger.info {
      "[oauth/authorize] Showing consent UI: pod='${pod.name}', clientId='$normalizedClientId', " +
          "clientName='${registration?.clientName ?: "(unset)"}', " +
          "webId='${identity.webId}', availableContexts=${contexts.size}, " +
          "publicContexts=${publicContexts.size}, publicReadPreselected=$publicReadPreselected, " +
          "durablePreselected=$durablePreselected, " +
          "privilegedFeatures=${privilegedFeatures.joinToString(" ").ifEmpty { "(none)" }}"
    }
    logger.info {
      "[oauth/authorize-audit] outcome=consent_ui pod='${pod.name}' " +
          "client_id='$normalizedClientId' web_id='${identity.webId}' " +
          "available_contexts=${contexts.size} existing_grants=${existingGrants.size} " +
          "public_read_preselected=$publicReadPreselected durable_preselected=$durablePreselected " +
          "privileged_features='${privilegedFeatures.joinToString(" ")}'"
    }
    return PodAuthorizeResult.Consent(
      PodConsentScreen(
        podName = pod.name,
        podBaseUrl = pod.baseUrl,
        clientId = normalizedClientId,
        clientName = displayName,
        binding = binding,
        // One screen, once — see [ConsentTransactionStore]. Not a credential on its own: spending
        // it also requires the session cookie it was rendered beside.
        csrfToken = consentTransactionStore.issue(
          pod.name,
          identity.webId,
          subjectDecision?.generation,
          // What this screen put to the person, so the submission can read its own kind from the
          // server rather than from a field the form carries.
          privilegedFeatures.toSet(),
          subjectDecision?.disconnects ?: 0L,
          binding,
          // The text this screen shows, which the authority it grants records.
          consentText = privilegedFeatures.singleOrNull()?.let(PrivilegedAuthorityRows::consentTextOf),
          // The management boxes say what the app does with others' access; a page that did not may
          // post no `manage**`.
          manageExplained = true,
        ),
        webId = identity.webId,
        contexts = contexts,
        isOwner = isOwner,
        publicContexts = publicContexts,
        publicReadPreselected = publicReadPreselected,
        durablePreselected = durablePreselected,
        sessionTerms = refreshTokenStore.termsOf(PodRefreshTokenStore.Lifetime.SESSION),
        durableTerms = refreshTokenStore.termsOf(PodRefreshTokenStore.Lifetime.DURABLE),
        disconnectAvailable = disconnectAvailable,
        privilegedFeatures = privilegedFeatures,
        durableSuggested = durableRequested && recordedDurable == null,
        managesAll = GrantReach(pod.baseUrl).manageAll in existingGrants,
        readsAll = GrantReach(pod.baseUrl).readAll in existingGrants,
        contextLifecycle = served.contextLifecycle,
        manageGivesAccess = served.podManagement,
        namespaceChoices = namespaceChoices,
        heldAccess = if (named) consentSelection.held(pod, existingGrants) else emptyList(),
        publicReadHeld = named && PUBLIC_READ_SCOPE in existingGrants,
      ),
    )
  }

  /** This route's answer to whatever minting a code said. */
  private fun PodCodeResult.asResult(): PodAuthorizeResult = when (this) {
    is PodCodeResult.Minted -> PodAuthorizeResult.Code(code, target, state)
    is PodCodeResult.Refused -> PodAuthorizeResult.Error(delivery)
  }

  /** An error at the client's own address — the rule [OAuthErrorDelivery] states. */
  private fun failed(
    target: Redirectable,
    error: OAuthErrorCode,
    description: String,
    state: String?,
  ): PodAuthorizeResult =
    PodAuthorizeResult.Error(OAuthErrorDelivery.Redirect(target, error, description, state))

  private companion object {
    private val logger = KotlinLogging.logger {}
  }
}

/**
 * An authorization request: the address to answer at, as the browser sent it, and what it asks for,
 * as the protocol adapter read it.
 *
 * [clientId], [redirectUri] and [state] are raw, any of them absent. The address is this flow's to
 * validate before anything travels to it, and `state` goes back exactly as it came (RFC 6749
 * §4.1.2), so neither is read on the way in.
 */
internal data class PodAuthorizeRequest(
  val clientId: String?,
  val redirectUri: String?,
  val state: String?,
  val terms: PodAuthorizeTerms,
  /**
   * The names among `/authorize`'s own parameters that the request carried more than once. The
   * fields hold the first value of each; RFC 6749 §3.1 forbids the rest, and the flow refuses the
   * request.
   */
  val repeated: Set<String> = emptySet(),
)

/** What an authorization request asks for, or why it could not be read. */
internal sealed interface PodAuthorizeTerms {

  /**
   * @property codeChallenge as sent, absent when blank: whitespace around one is refused, not trimmed.
   * @property codeChallengeMethod trimmed, absent when blank.
   * @property prompt OIDC Core 1.0 §3.1.2.1's values; `none` alone or not at all.
   * @property details what `authorization_details` asks for; `null` where the request sent none.
   */
  data class Read(
    val responseType: Set<String>,
    val codeChallenge: String?,
    val codeChallengeMethod: String?,
    val prompt: Set<String>,
    val scopes: Set<String>,
    val details: PodAuthorizationDetails? = null,
  ) : PodAuthorizeTerms

  /** Outside the protocol's grammar. An error at the client's address, once that is validated. */
  data class Malformed(val description: String) : PodAuthorizeTerms
}

/**
 * What an authorization answers.
 *
 * [Error] carries a [Redirectable] and [Refused] does not — [OAuthErrorDelivery]'s rule as a type.
 */
internal sealed interface PodAuthorizeResult {

  /** A code was minted. [target] is where it goes; the adapter assembles the address. */
  data class Code(val code: String, val target: Redirectable, val state: String?) : PodAuthorizeResult

  /** The dialog, with everything it has to show already decided. */
  data class Consent(val screen: PodConsentScreen) : PodAuthorizeResult

  /**
   * The person is not signed in, so the request is parked and the browser goes to the id-server.
   *
   * [browserPin] ties the callback to *this* browser — see where it is minted. The adapter is what
   * puts it somewhere the browser will send back.
   */
  data class Login(val authorizationUrl: String, val state: String, val browserPin: String) : PodAuthorizeResult

  /** An OAuth error, delivered the way [OAuthErrorDelivery] says it may be. */
  data class Error(val delivery: OAuthErrorDelivery) : PodAuthorizeResult

  /** A refusal that is not an OAuth error document — see [PodAuthorizeRefusal]. */
  data class Refused(val reason: PodAuthorizeRefusal) : PodAuthorizeResult
}

/**
 * Why an authorization was refused without an OAuth error document: four by the ordering rule at
 * the top of [PodAuthorizeFlow.authorize], one because the id-server was unreachable.
 *
 * The reason is named and the sentence is not. `/authorize` answers a malformed `client_id` with
 * "client_id must be a did:web or dyn: identity" and the consent submission with "invalid
 * client_id"; each route keeps its own wording.
 */
internal enum class PodAuthorizeRefusal {
  /** `client_id` or `redirect_uri` sent more than once: there is no single address to answer. */
  REPEATED_ADDRESS,
  MISSING_REDIRECT_URI,
  UNREGISTERED_CLIENT,
  MALFORMED_CLIENT_ID,
  REDIRECT_URI_NOT_ALLOWED,
  IDENTITY_PROVIDER_UNAVAILABLE,
}
