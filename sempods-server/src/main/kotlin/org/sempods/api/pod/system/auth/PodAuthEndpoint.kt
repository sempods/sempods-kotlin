package org.sempods.api.pod.system.auth

import org.sempods.api.PodBearerRoutes
import org.sempods.api.PodBaseEndpoint
import org.sempods.SempodsConfig
import jakarta.ws.rs.container.ContainerRequestContext
import com.google.inject.Inject
import io.github.oshai.kotlinlogging.KotlinLogging
import jakarta.ws.rs.*
import jakarta.ws.rs.core.Context
import jakarta.ws.rs.core.HttpHeaders
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.MultivaluedMap
import jakarta.ws.rs.core.Response
import jakarta.ws.rs.core.UriInfo
import org.sempods.auth.PendingLogin
import org.sempods.auth.PodBrowserCookies
import org.sempods.auth.core.BrowserSignIn
import org.sempods.auth.core.OAuthErrorCode
import org.sempods.auth.core.OAuthSyntax
import org.sempods.auth.core.Secrets
import org.sempods.commons.logging.LogSafeText
import org.sempods.pods.grants.SERVICE_CLIENTS_MANAGE_SCOPE
import org.sempods.pods.mongo.persist.PodDbo
import org.sempods.pods.mongo.persist.podId
import org.sempods.pods.oauth.SessionPrincipal
import org.sempods.pods.oauth.flows.PodAuthorizeFlow
import org.sempods.pods.oauth.flows.PodClientRegistration
import org.sempods.pods.oauth.flows.PodDeregistration
import org.sempods.pods.oauth.flows.PodConsentFlow
import org.sempods.pods.oauth.flows.PodRegistrationRequest
import org.sempods.pods.oauth.flows.PodServiceConsentFlow
import org.sempods.pods.oauth.flows.PodServiceConsentForm
import org.sempods.pods.oauth.flows.PodServiceConsentRequest
import org.sempods.pods.oauth.flows.PodServiceConsentResult
import org.sempods.pods.oauth.flows.PodSignInCompletion
import org.sempods.pods.oauth.flows.PodSignInResult
import org.sempods.pods.oauth.flows.PodSignInResumed
import org.sempods.pods.oauth.flows.PodConsentForm
import org.sempods.pods.oauth.flows.PodConsentResult
import org.sempods.pods.oauth.flows.PodAuthorizeResult
import org.sempods.pods.oauth.PodSignOut
import org.sempods.pods.oauth.PodTokenIssuer
import org.sempods.pods.oauth.flows.PodTokenExchange
import org.sempods.pods.oauth.flows.PodTokenResult

@Path("{pod}/_system/auth")
class PodAuthEndpoint @Inject constructor(
  private val podAuthorizeFlow: PodAuthorizeFlow,
  private val podConsentFlow: PodConsentFlow,
  private val podTokenExchange: PodTokenExchange,
  private val podClientRegistration: PodClientRegistration,
  private val podServiceConsentFlow: PodServiceConsentFlow,
  private val templateRenderer: TemplateRenderer,
  private val podTokenIssuer: PodTokenIssuer,
  private val podSignOut: PodSignOut,
  private val tokenRateLimiter: PodTokenRateLimiter,
  private val registrationRateLimiter: PodRegistrationRateLimiter,
  private val podSignInCompletion: PodSignInCompletion,
  private val bearerRoutes: PodBearerRoutes,
  private val config: SempodsConfig,
) : PodBaseEndpoint() {

  // ─── OAuth Dynamic Client Registration (RFC 7591) ────────────────────────
  // One route: a pod has one registration endpoint, which is what `registration_endpoint` in
  // AS-metadata points at. What it answers is [PodClientRegistration]'s.

  @POST
  @Path("register")
  @Consumes(MediaType.APPLICATION_JSON)
  @Produces(MediaType.APPLICATION_JSON)
  fun register(
    @PathParam("pod") pod: String,
    @HeaderParam("User-Agent") userAgent: String?,
    @HeaderParam("X-Forwarded-For") forwardedFor: String?,
    // The raw body, so that a body which is not JSON earns RFC 7591's `invalid_client_metadata`
    // — an answer a registering client can act on.
    body: String?,
    @Context requestContext: ContainerRequestContext,
  ): Response {
    // Ahead of the pod row, as at `/token`, so a refused request costs no query at all.
    if (!registrationRateLimiter.tryAcquireAddress(forwardedFor, bearerPresented = bearerRoutes.bearerToken(requestContext) != null)) {
      return PodRegistrationResponses.rateLimited()
    }
    val podDbo = bearerRoutes.fetchPodOrThrow(pod)
    // Asked before the body is read, so that a caller which presented a credential hears about the
    // credential whatever its body looks like. It costs the unauthenticated profile nothing: with
    // no `Authorization` header this returns before anything is verified.
    val caller = bearerRoutes.resolveBearerOrNull(podDbo, requestContext)
    val result = when (val read = PodRegistrationMessages.read(body)) {
      is PodRegistrationRead.Unreadable -> read.refusal
      is PodRegistrationRead.Metadata -> podClientRegistration.register(
        pod = bearerRoutes.hosted(podDbo),
        request = PodRegistrationRequest(
          client = read.client,
          raw = read.raw,
          userAgent = userAgent,
          forwardedFor = forwardedFor,
          caller = caller,
        ),
      )
    }
    return PodRegistrationResponses.render(result) { reason ->
      bearerRoutes.ownerAuthorityRefused(podDbo.name, reason, SERVICE_CLIENTS_MANAGE_SCOPE, manages = "service clients")
    }
  }

  /** A service removing its own registration, with its own bearer — [PodClientRegistration.deregister]. */
  @DELETE
  @Path("register/{clientId}")
  @Produces(MediaType.APPLICATION_JSON)
  fun deregister(
    @PathParam("pod") pod: String,
    @PathParam("clientId") clientId: String,
    @Context requestContext: ContainerRequestContext,
  ): Response {
    val podDbo = bearerRoutes.fetchPodOrThrow(pod)
    val caller = bearerRoutes.requireBearerOrThrow(podDbo, requestContext)
    fun refused(status: Int, description: String) =
      Response.status(status).entity(mapOf("error_description" to description)).type(MediaType.APPLICATION_JSON).build()
    return when (podClientRegistration.deregister(bearerRoutes.hosted(podDbo), caller, clientId)) {
      PodDeregistration.REMOVED -> Response.noContent().build()
      PodDeregistration.NOT_FOUND -> refused(404, "no such service client on this pod")
      PodDeregistration.NOT_YOURS -> refused(403, "a service removes only its own registration, with its own token")
    }
  }

  // ─── OAuth authorize ──────────────────────────────────────────────────────

  @GET
  @Path("authorize")
  fun authorize(
    @PathParam("pod") pod: String,
    @CookieParam(PodBrowserCookies.SESSION) sessionCookie: String?,
    @Context uriInfo: UriInfo,
    @HeaderParam(HttpHeaders.ACCEPT_LANGUAGE) language: String?,
  ): Response {
    // Who the pod already knows, from a cookie on its own origin. Never from a parameter a browser
    // carried — that was the arrangement the OIDC cutover removed. A session saves the round trip
    // to the id-server and is what makes `prompt=none` answerable at all.
    val podDbo = bearerRoutes.fetchPodOrThrow(pod)
    val hosted = bearerRoutes.hosted(podDbo)
    val session = readSession(podDbo, sessionCookie)
    val answer = render(
      podDbo.name,
      podAuthorizeFlow.authorize(
        pod = hosted,
        request = PodAuthorizeMessages.read(uriInfo.queryParameters, hosted.baseUrl),
        session = session,
      ),
      ConsentLanguage.choose(language),
    )
    return withRenewedSession(pod, session, answer)
  }

  /**
   * Extends the sign-in this request arrived with, on whatever the request answered.
   *
   * **This endpoint alone, and that is enough for what this buys.** Every consent screen and every
   * authorization arrives here, so connecting a second app, reconnecting one or passing a dialog
   * resets the clock, and the form submission that follows a dialog needs no renewal of its own.
   * Ordinary work does not reach here: a connection holding a refresh token renews on that one and
   * calls `/authorize` never again, so somebody who authorizes nothing is still forgotten twelve
   * hours after their last. Nothing else on the pod reads the cookie.
   *
   * Attached the way [oidcCallback] attaches the original, and for the same reason:
   * [PodAuthorizeFlow] has a dozen exits and threading a cookie through each is how one gets
   * missed. An error is renewed alongside a code, because what the client asked for does not
   * change whether the person is here.
   *
   * [pod] is safe to build a cookie path from precisely where there is a session to renew:
   * [PodTokenIssuer.readSession] compares the issuer against this string, so a principal exists
   * only for a pod name that matched one this server minted.
   */
  private fun withRenewedSession(
    pod: String,
    session: SessionPrincipal?,
    answer: Response,
  ): Response {
    val renewed = session?.let { podTokenIssuer.renewSession(pod, it) } ?: return answer
    // `Max-Age` from the renewal, for the reason on [PodTokenIssuer.RenewedSession.ttlSeconds]:
    // near the absolute deadline it is shorter than the idle window.
    return Response.fromResponse(answer)
      .cookie(cookies.session(pod, renewed.token, renewed.ttlSeconds.toInt()))
      .build()
  }

  // ─── OAuth consent (form submit) ──────────────────────────────────────────

  @POST
  @Path("authorize/consent")
  @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
  fun consent(
    @PathParam("pod") pod: String,
    @FormParam("client_id") clientId: String?,
    @FormParam("redirect_uri") redirectUri: String?,
    @FormParam("state") state: String?,
    @FormParam("code_challenge") codeChallenge: String?,
    @FormParam("code_challenge_method") codeChallengeMethod: String?,
    @FormParam("authorization_details") authorizationDetails: String?,
    @FormParam("csrf") csrf: String?,
    @FormParam("language") language: String?,
    @HeaderParam(HttpHeaders.ACCEPT_LANGUAGE) browserLanguage: String?,
    @CookieParam(PodBrowserCookies.SESSION) sessionCookie: String?,
    @FormParam("scope") scopes: List<String>?,
    @FormParam("new_context") newContexts: List<String>?,
    @FormParam("new_context_scope") newContextScopes: List<String>?,
    @FormParam("durable") durable: String?,
    @FormParam("action") action: String?,
  ): Response {
    val podDbo = bearerRoutes.fetchPodOrThrow(pod)
    val hosted = bearerRoutes.hosted(podDbo)
    val session = readSession(podDbo, sessionCookie)
    return render(
      podDbo.name,
      podConsentFlow.submit(
        pod = hosted,
        form = PodConsentForm(
          clientId = clientId,
          redirectUri = redirectUri,
          state = state,
          codeChallenge = codeChallenge,
          codeChallengeMethod = codeChallengeMethod,
          details = PodAuthorizationDetailsMessages.read(authorizationDetails, hosted.baseUrl),
          csrf = csrf,
          scopes = scopes,
          newContexts = newContexts,
          newContextScopes = newContextScopes,
          // A legacy checkbox sends nothing for the shorter duration.
          durable = durable != null && durable != "0",
          action = action,
        ),
        session = session,
      ),
      ConsentLanguage.choose(browserLanguage, language),
    )
  }

  // ─── Service consent ──────────────────────────────────────────────────────

  /** A registered service's consent — [PodServiceConsentFlow]. */
  @GET
  @Path("service-consent")
  fun serviceConsent(
    @PathParam("pod") pod: String,
    @QueryParam("client_id") clientId: String?,
    @QueryParam("redirect_uri") redirectUri: String?,
    @QueryParam("state") state: String?,
    @QueryParam("authority") authority: String?,
    @HeaderParam(HttpHeaders.ACCEPT_LANGUAGE) language: String?,
    @CookieParam(PodBrowserCookies.SESSION) sessionCookie: String?,
  ): Response {
    val podDbo = bearerRoutes.fetchPodOrThrow(pod)
    val session = readSession(podDbo, sessionCookie)
    val answer = render(
      podDbo.name,
      podServiceConsentFlow.open(
        pod = bearerRoutes.hosted(podDbo),
        request = PodServiceConsentRequest(clientId = clientId, redirectUri = redirectUri, state = state, authority = authority),
        session = session,
      ),
      ConsentLanguage.choose(language),
    )
    return withRenewedSession(pod, session, answer)
  }

  @POST
  @Path("service-consent")
  @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
  fun serviceConsentSubmit(
    @PathParam("pod") pod: String,
    @FormParam("csrf") csrf: String?,
    @FormParam("language") language: String?,
    @HeaderParam(HttpHeaders.ACCEPT_LANGUAGE) browserLanguage: String?,
    @FormParam("client_id") clientId: String?,
    @FormParam("scope") scopes: List<String>?,
    @FormParam("new_context") newContexts: List<String>?,
    @FormParam("new_context_scope") newContextScopes: List<String>?,
    @FormParam("action") action: String?,
    @FormParam("approval") approval: String?,
    @FormParam("durable") durable: String?,
    @CookieParam(PodBrowserCookies.SESSION) sessionCookie: String?,
  ): Response {
    val podDbo = bearerRoutes.fetchPodOrThrow(pod)
    val session = readSession(podDbo, sessionCookie)
    return render(
      podDbo.name,
      podServiceConsentFlow.submit(
        pod = bearerRoutes.hosted(podDbo),
        form = PodServiceConsentForm(
          csrf = csrf,
          clientId = clientId,
          scopes = scopes,
          newContexts = newContexts,
          newContextScopes = newContextScopes,
          approved = approval == "manage",
          durable = durable != null,
          action = action,
        ),
        session = session,
      ),
      ConsentLanguage.choose(browserLanguage, language),
    )
  }

  // ─── OAuth token ──────────────────────────────────────────────────────────

  @POST
  @Path("token")
  @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
  fun token(
    @PathParam("pod") pod: String,
    @HeaderParam("Authorization") authorizationHeader: String?,
    @HeaderParam("X-Forwarded-For") forwardedFor: String?,
    form: MultivaluedMap<String, String>,
  ): Response {
    // Ahead of the pod row on purpose: `fetchPodOrThrow` reads it uncached, so a refused request
    // costs no query at all. That is most of what the budget buys — see [PodTokenRateLimiter].
    if (!tokenRateLimiter.tryAcquire(forwardedFor, form.getFirst("grant_type"), form.getFirst("client_id"), authorizationHeader, form.getFirst("client_assertion"))) {
      return PodTokenResponses.rateLimited()
    }

    val podDbo = bearerRoutes.fetchPodOrThrow(pod)
    val hosted = bearerRoutes.hosted(podDbo)

    return when (val read = PodTokenMessages.read(form, authorizationHeader, hosted.baseUrl)) {
      is PodTokenRead.Refused -> read.result

      is PodTokenRead.AuthorizationCode -> podTokenExchange.redeemCode(
        pod = hosted,
        code = read.code,
        redirectUri = read.redirectUri,
        clientId = read.clientId,
        codeVerifier = read.codeVerifier,
        requestedGrants = read.grants,
        clientAssertion = read.clientAssertion,
      )

      is PodTokenRead.Refresh -> podTokenExchange.refresh(
        pod = hosted,
        refreshToken = read.refreshToken,
        clientId = read.clientId,
        requestedScope = read.scope,
        requestedGrants = read.grants,
        clientAssertion = read.clientAssertion,
      )

      is PodTokenRead.ClientCredentials -> podTokenExchange.exchangeServiceClient(
        pod = hosted,
        clientId = read.clientId,
        secret = read.secret,
        requestedScope = read.scope,
        requestedGrants = read.grants,
      )

      is PodTokenRead.ClientAssertion -> podTokenExchange.exchangeServiceClientAssertion(
        pod = hosted,
        clientId = read.clientId,
        assertion = read.assertion,
        requestedScope = read.scope,
        requestedGrants = read.grants,
      )
    }.asResponse(podDbo.name)
  }

  /**
   * The exchange's answer on the wire.
   *
   * `scope` is omitted where the bearer carries no feature scope — the rule and its reason are
   * [PodTokenResponses.tokens]'.
   */
  private fun PodTokenResult.asResponse(realm: String): Response = when (this) {
    is PodTokenResult.Issued -> PodTokenResponses.tokens(
      accessToken = accessToken,
      expiresInSeconds = expiresInSeconds,
      scope = OAuthSyntax.formatScope(scopes).takeIf { statesEmptyScope || scopes.isNotEmpty() },
      refreshToken = refreshToken,
      grants = grants,
    )

    is PodTokenResult.Refused -> PodTokenResponses.error(code, description)

    is PodTokenResult.ClientAuthenticationRequired ->
      PodTokenResponses.clientAuthenticationRequired(realm, description)

    is PodTokenResult.Busy -> PodTokenResponses.rateLimited(description)
  }

  // ─── JWKS ─────────────────────────────────────────────────────────────────

  /** Where the id-server sends the browser back after a sign-in; [PodSignInCompletion] decides what it came to. */
  @GET
  @Path("oidc/callback")
  fun oidcCallback(
    @PathParam("pod") pod: String,
    @QueryParam("state") state: String?,
    @QueryParam("iss") iss: List<String>?,
    @QueryParam("code") code: String?,
    @QueryParam("error") error: String?,
    @QueryParam("error_description") errorDescription: String?,
    @Context httpHeaders: HttpHeaders,
  ): Response {
    val podDbo = bearerRoutes.fetchPodOrThrow(pod)
    // Whatever this callback answers, the pin that guarded it is spent. Cookie names now carry the
    // flow's `state`, so a pin left behind is not overwritten by the next attempt — it lingers for
    // its full fifteen minutes, and a handful of cancelled sign-ins would pile up on the callback
    // path until the browser starts evicting cookies, the session among them. Attached here rather
    // than at each `return`, because there are six of them and one will be missed. Kept only where
    // nothing was checked, so the browser can retry.
    val callback = BrowserSignIn.Callback(
      state = state,
      presentedPin = state?.let { httpHeaders.cookies[cookies.loginPinName(it)]?.value },
      iss = BrowserSignIn.responseIssuer(iss),
      code = code,
      error = error,
      errorDescription = errorDescription,
    )
    val result = podSignInCompletion.complete(bearerRoutes.hosted(podDbo), callback)
    val answer = answer(podDbo, result, ConsentLanguage.choose(httpHeaders.getHeaderString(HttpHeaders.ACCEPT_LANGUAGE)))
    return if (result == PodSignInResult.IdentityProviderUnavailable) answer else withPinCleared(podDbo.name, state, answer)
  }

  /**
   * Attaches the withdrawal of this flow's pin — when the flow can be named at all.
   *
   * The `state` came from a stranger and is about to become part of a cookie *name*, which has its
   * own grammar. JAX-RS happens to tolerate more than Ktor does here, so the pod server never
   * produced the 500 its sibling did; that is luck rather than design, and a malformed name in a
   * `Set-Cookie` is not something to emit on purpose. A value that cannot be one of ours could
   * never have matched a parked request either, so there is nothing to withdraw.
   */
  private fun withPinCleared(pod: String, state: String?, response: Response): Response {
    if (!Secrets.isWellFormed(state)) return response
    return Response.fromResponse(response).cookie(cookies.clearLoginPin(pod, checkNotNull(state))).build()
  }

  private fun answer(podDbo: PodDbo, result: PodSignInResult, language: ConsentLanguage): Response =
    when (result) {
      is PodSignInResult.Refused -> when (result.refusal) {
        BrowserSignIn.Refusal.UNKNOWN_STATE ->
          Response.status(400).entity("invalid or expired login state").type("text/plain").build()

        BrowserSignIn.Refusal.OTHER_BROWSER -> Response.status(400)
          .entity("this sign-in was not started in this browser — please start it again")
          // The charset is stated because the sentence carries a dash — see [PodAuthorizeResponses].
          .type("text/plain;charset=UTF-8")
          .build()

        BrowserSignIn.Refusal.WRONG_ISSUER ->
          Response.status(400).entity("this sign-in answer did not come from the identity server").type("text/plain").build()
      }

      PodSignInResult.IdentityProviderUnavailable ->
        Response.status(503).entity("identity provider unavailable").type("text/plain").build()

      is PodSignInResult.Failed ->
        oauthErrorToParked(result.pending, podDbo.name, result.error, result.description)

      is PodSignInResult.SignedIn -> {
        val answer = when (val resumed = result.resumed) {
          is PodSignInResumed.Authorize -> render(podDbo.name, resumed.result, language)
          is PodSignInResumed.ServiceConsent -> render(podDbo.name, resumed.result, language)
        }
        // Attached once to whatever the flow answered — consent page, auto-granted code, or an
        // error. [PodAuthorizeFlow] has a dozen exits and threading a cookie through each is how
        // one gets missed.
        Response.fromResponse(answer)
          .cookie(cookies.session(podDbo.name, result.sessionToken, PodTokenIssuer.SESSION_TTL_SECONDS.toInt()))
          .build()
      }
    }

  @GET
  @Path("jwks.json")
  fun jwks(): Response {
    return Response.ok(podTokenIssuer.jwksJson, MediaType.APPLICATION_JSON).build()
  }

  // ─── Helpers ──────────────────────────────────────────────────────────────

  /**
   * The person this browser already proved itself as on this pod, or null — also where they have
   * signed out since, which reads exactly like a session that expired.
   */
  private fun readSession(podDbo: PodDbo, cookieValue: String?): SessionPrincipal? =
    podTokenIssuer.readSession(podDbo.name, cookieValue)
      // The pod as the row this request read, because [PodSignOut] takes the id on it — see its
      // KDoc for what resolving the name again would cost.
      ?.takeIf { podSignOut.sessionStands(podDbo.podId(), it) }

  /**
   * Whether cookies may be marked `Secure`.
   *
   * Read from the configured base URL rather than from the request: behind a TLS-terminating proxy
   * every request arrives as http, so trusting the request would drop `Secure` on exactly the
   * deployment that needs it.
   */
  private val isSecureDeployment: Boolean get() = config.apiBaseUrl.startsWith("https://")

  /**
   * Cookie paths come from the same base URL the routes do — see [PodBrowserCookies]. Building
   * them from anything else is how a prefixed deployment ends up setting cookies the browser will
   * never send back.
   */
  private val cookies: PodBrowserCookies get() = PodBrowserCookies(config.apiBaseUrl, isSecureDeployment)

  /** Whatever the authorization decided, on the wire — see [PodAuthorizeResponses]. */
  private fun render(podName: String, result: PodAuthorizeResult, language: ConsentLanguage): Response =
    PodAuthorizeResponses.render(result, podName, cookies, templateRenderer, config, language)

  /** The service consent's answers. */
  private fun render(podName: String, result: PodServiceConsentResult, language: ConsentLanguage): Response =
    PodAuthorizeResponses.render(result, podName, cookies, templateRenderer, config, language)

  /** The same, for the submission that answers it. */
  private fun render(podName: String, result: PodConsentResult, language: ConsentLanguage): Response =
    PodAuthorizeResponses.render(result, podName, cookies, templateRenderer, config, language)

  /**
   * Reports [error] at the address a parked request was validated with.
   *
   * See [PodOAuthErrorResponses.renderToParked]: the parked record is the proof, and it is the
   * only thing that opens this door.
   */
  private fun oauthErrorToParked(
    pending: PendingLogin,
    podName: String,
    error: OAuthErrorCode,
    errorDescription: String,
  ): Response =
    PodOAuthErrorResponses.renderToParked(pending, podName, error, errorDescription, config)

  companion object {
    private val logger = KotlinLogging.logger {}
  }
}
