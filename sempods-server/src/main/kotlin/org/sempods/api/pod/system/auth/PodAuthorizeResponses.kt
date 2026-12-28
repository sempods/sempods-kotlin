package org.sempods.api.pod.system.auth

import jakarta.ws.rs.core.Response
import org.sempods.SempodsConfig
import org.sempods.SempodsUriBuilder
import org.sempods.auth.PodBrowserCookies
import org.sempods.auth.PodLoginStateStore
import org.sempods.auth.core.OAuthErrorCode
import org.sempods.auth.core.OAuthErrorDelivery
import org.sempods.commons.net.UrlUtil
import org.sempods.pods.contexts.ContextPathRules
import org.sempods.pods.grants.GrantReach
import org.sempods.pods.grants.ScopePermission
import org.sempods.pods.grants.PUBLIC_READ_SCOPE
import org.sempods.pods.grants.SERVICE_CLIENTS_MANAGE_SCOPE
import org.sempods.pods.oauth.flows.PodAuthorizeRefusal
import org.sempods.pods.oauth.flows.PodAuthorizeResult
import org.sempods.pods.oauth.flows.DataChoice
import org.sempods.pods.oauth.flows.PodConsentRefusal
import org.sempods.pods.oauth.flows.PodConsentResult
import org.sempods.pods.oauth.flows.PodConsentScreen
import org.sempods.pods.oauth.flows.PodServiceConsentOutcome
import org.sempods.pods.oauth.flows.PodServiceConsentRefusal
import org.sempods.pods.oauth.flows.PodServiceConsentResult
import org.sempods.pods.oauth.flows.PodServiceConsentScreen
import java.net.URI
import java.time.temporal.ChronoUnit

/**
 * Every answer the pod's browser routes give — `GET authorize`, the consent submission it sends the
 * person to, and the service consent — built in one place.
 *
 * [PodAuthorizeFlow][org.sempods.pods.oauth.flows.PodAuthorizeFlow] decides *what* to answer —
 * whether a code was minted, which boxes the dialog ticks, where the browser goes to sign in. This
 * decides how that reaches the wire: the status, the media type, the words, and the one cookie an
 * answer carries.
 *
 */
internal object PodAuthorizeResponses {

  fun render(
    result: PodAuthorizeResult,
    podName: String,
    cookies: PodBrowserCookies,
    templates: TemplateRenderer,
    config: SempodsConfig,
    language: ConsentLanguage,
  ): Response = when (result) {
    is PodAuthorizeResult.Code -> codeRedirect(result.code, result.target.uri, result.state, podName, config)

    is PodAuthorizeResult.Login -> Response.temporaryRedirect(URI(result.authorizationUrl))
      .cookie(cookies.loginPin(podName, result.state, result.browserPin, LOGIN_PIN_TTL_SECONDS))
      .build()

    is PodAuthorizeResult.Consent ->
      dialog(consentPage(result.screen, templates, config, language), language)

    is PodAuthorizeResult.Error -> PodOAuthErrorResponses.render(result.delivery, podName, config)

    is PodAuthorizeResult.Refused -> refusal(result.reason, language)
  }

  fun render(
    result: PodConsentResult,
    podName: String,
    cookies: PodBrowserCookies,
    templates: TemplateRenderer,
    config: SempodsConfig,
    language: ConsentLanguage,
  ): Response = when (result) {
    is PodConsentResult.Code -> codeRedirect(result.code, result.target.uri, result.state, podName, config)

    is PodConsentResult.Error -> PodOAuthErrorResponses.render(result.delivery, podName, config)

    // The client is told the request was denied, and the browser is told the sign-in is over. Both
    // halves are this one answer: a person who signed out and kept their cookie signed out of
    // nothing.
    is PodConsentResult.SignedOut ->
      Response.fromResponse(PodOAuthErrorResponses.render(result.delivery, podName, config))
        .cookie(cookies.clearSession(podName))
        .build()

    is PodConsentResult.Refused -> refusal(result.reason, language)
  }

  /**
   * The service consent's answers. Only the owner's decision is redirected, and it carries `state`
   * and `iss` and nothing else: `access_denied` beside them on a cancel. Every other answer is a page.
   */
  fun render(
    result: PodServiceConsentResult,
    podName: String,
    cookies: PodBrowserCookies,
    templates: TemplateRenderer,
    config: SempodsConfig,
    language: ConsentLanguage,
  ): Response = when (result) {
    is PodServiceConsentResult.Screen ->
      dialog(serviceConsentPage(result.screen, templates, config, language), language)

    is PodServiceConsentResult.Login -> Response.temporaryRedirect(URI(result.authorizationUrl))
      .cookie(cookies.loginPin(podName, result.state, result.browserPin, LOGIN_PIN_TTL_SECONDS))
      .build()

    is PodServiceConsentResult.Answered -> {
      val target = result.target
      when {
        target == null -> finishedPage(templates, language, 200, result.outcome.name)
        // A removed service hears what a cancelled one hears: it holds nothing from this page.
        result.outcome != PodServiceConsentOutcome.CONFIRMED -> PodOAuthErrorResponses.render(
          OAuthErrorDelivery.Redirect(
            target, OAuthErrorCode.ACCESS_DENIED,
            if (result.outcome == PodServiceConsentOutcome.REMOVED) "removed" else "cancelled",
            result.state,
          ),
          podName, config,
        )
        else -> {
          // Overwriting, never appending, for the reason [codeRedirect] gives.
          var uri = URI(target.uri)
          result.state?.let { uri = UrlUtil.addOrUpdateQueryParameter(uri, "state", it) }
          uri = UrlUtil.addOrUpdateQueryParameter(uri, "iss", PodOAuthErrorResponses.issuerOf(podName, config))
          Response.seeOther(uri).build()
        }
      }
    }

    PodServiceConsentResult.SignedOut ->
      Response.fromResponse(
        finishedPage(templates, language, 200, "SIGNED_OUT"),
      ).cookie(cookies.clearSession(podName)).build()

    is PodServiceConsentResult.Refused -> refusalPage(result.reason, result.created, templates, language)
  }

  private fun refusalPage(
    reason: PodServiceConsentRefusal,
    created: List<URI>,
    templates: TemplateRenderer,
    language: ConsentLanguage,
  ): Response {
    val status = when (reason) {
      PodServiceConsentRefusal.IDENTITY_PROVIDER_UNAVAILABLE -> 503
      PodServiceConsentRefusal.PROVISIONED_BY_OPERATOR, PodServiceConsentRefusal.NOT_OWNER,
      PodServiceConsentRefusal.FORM_EXPIRED -> 403
      PodServiceConsentRefusal.SESSION_EXPIRED -> 401
      PodServiceConsentRefusal.CHANGED_MEANWHILE -> 409
      PodServiceConsentRefusal.SERVICE_REMOVED -> 404
      PodServiceConsentRefusal.UNKNOWN_SERVICE, PodServiceConsentRefusal.UNKNOWN_AUTHORITY,
      PodServiceConsentRefusal.REDIRECT_URI_NOT_ALLOWED, PodServiceConsentRefusal.FORM_MISMATCH,
      PodServiceConsentRefusal.SELECTION_REFUSED -> 400
    }
    return finishedPage(templates, language, status, reason.name, created)
  }

  private fun dialog(page: String, language: ConsentLanguage, status: Int = 200): Response =
    Response.status(status).entity(page).type("text/html;charset=UTF-8")
      .language(language.tag)
      .header("Vary", "Accept-Language")
      .header("Cache-Control", "no-store")
      .header("Referrer-Policy", "no-referrer")
      .header("Content-Security-Policy", "frame-ancestors 'none'")
      .header("X-Frame-Options", "DENY")
      .build()

  private fun finishedPage(
    templates: TemplateRenderer,
    language: ConsentLanguage,
    status: Int,
    outcome: String,
    created: List<URI> = emptyList(),
  ): Response = dialog(
    templates.render(
      "service-consent-finished",
      language.model() + mapOf(
        "title" to outcome,
        "message" to if (status == 200 && outcome != "SIGNED_OUT") "close" else outcome + "_message",
        "created" to created.map { it.toString() },
      ),
    ),
    language, status,
  )

  private fun serviceConsentPage(
    screen: PodServiceConsentScreen,
    templates: TemplateRenderer,
    config: SempodsConfig,
    language: ConsentLanguage,
  ): String = with(screen) {
    val title = when {
      management && managementHeld -> "serviceHeld"
      management -> "serviceManagement"
      manageAreas -> "serviceAreas"
      else -> "serviceData"
    }
    templates.render(
      "consent",
      language.model(registered = registeredAt, expires = activationExpiresAt) +
        common(podBaseUrl, clientName.orEmpty(), clientId, webId, csrfToken, managesAll, readsAll, manageAreas, contextLifecycle, manageSeesAccess) +
        mapOf(
          "consentAction" to "${config.apiBaseUrl}$podName/_system/auth/service-consent",
          "service" to true,
          "title" to title,
          "pending" to (activationExpiresAt != null),
          "registeredAt" to registeredAt.truncatedTo(ChronoUnit.SECONDS),
          "contexts" to contexts,
          "management" to management,
          "held" to managementHeld,
          "renewable" to managementRenewable,
          "named" to false,
          "contextCreationAvailable" to (!management && !manageAreas),
          "special" to (management || manageAreas),
          "clients" to false,
          "disconnectAvailable" to false,
          "joiningEndsConnections" to false,
          "publicReadAvailable" to false,
        ),
    )
  }

  private fun consentPage(
    screen: PodConsentScreen,
    templates: TemplateRenderer,
    config: SempodsConfig,
    language: ConsentLanguage,
  ): String = with(screen) {
    val clients = SERVICE_CLIENTS_MANAGE_SCOPE in privilegedFeatures
    val title = when {
      clients -> "appClients"
      named -> "appAsks"
      else -> "appData"
    }
    val callback = URI(checkNotNull(binding.redirectUri))
    templates.render(
      "consent",
      language.model(sessionTerms, durableTerms) +
        common(podBaseUrl, clientName, clientId, webId, csrfToken, managesAll, readsAll, manageAreas = false, contextLifecycle, manageGivesAccess) +
        mapOf(
          "consentAction" to "${config.apiBaseUrl}$podName/_system/auth/authorize/consent",
          "service" to false,
          "title" to title,
          "returnTo" to (callback.host?.let { it + if (callback.port >= 0) ":${callback.port}" else "" } ?: callback.scheme + ":"),
          "contexts" to contexts,
          "contextCreationAvailable" to binding.contextCreationOffered,
          "manageOffered" to
              (binding.contextCreationOffered || contexts.any { it.manageOffered } || namespaceChoices.any { it.manages }),
          "named" to named,
          "namespaceChoices" to namespaceChoices,
          "heldAccess" to heldAccess,
          "publicReadHeld" to publicReadHeld,
          "nothingOffered" to (contexts.isEmpty() && namespaceChoices.isEmpty() && !binding.publicReadOffered),
          "publicReadAvailable" to binding.publicReadOffered,
          "publicReadPreselected" to publicReadPreselected,
          "publicReadScope" to PUBLIC_READ_SCOPE,
          "beforePublication" to publicContexts.isEmpty(),
          "durablePreselected" to durablePreselected,
          "durableSuggested" to durableSuggested,
          "disconnectAvailable" to disconnectAvailable,
          "joiningEndsConnections" to joiningEndsConnections,
          "special" to !lifetimeAvailable,
          "clients" to clients,
          "management" to false,
          "held" to false,
          "renewable" to false,
          "feature" to privilegedFeatures.singleOrNull().orEmpty(),
        ),
    )
  }

  private fun common(
    podBaseUrl: String,
    name: String,
    clientId: String,
    webId: String,
    csrf: String,
    managesAll: Boolean,
    readsAll: Boolean,
    manageAreas: Boolean,
    lifecycle: Boolean,
    access: Boolean,
  ): Map<String, Any> = mapOf(
    "pod" to podBaseUrl.substringAfter("://").trimEnd('/'),
    "clientId" to clientId,
    "clientName" to name.ifBlank { clientId },
    "initial" to (name.ifBlank { clientId }.firstOrNull(Char::isLetterOrDigit)?.uppercase() ?: "•"),
    "webId" to webId,
    "csrfToken" to csrf,
    "managesAll" to managesAll,
    "readsAll" to readsAll,
    "manageAreas" to manageAreas,
    "namespaceGrant" to GrantReach(podBaseUrl).manageAll,
    "namespaceReadGrant" to GrantReach(podBaseUrl).readAll,
    "contextLifecycle" to lifecycle,
    "othersAccess" to access,
    "contextPrefix" to podBaseUrl + SempodsUriBuilder.CONTEXT_PATH_PREFIX,
    "reservedSegment" to ContextPathRules.RESERVED_SEGMENT,
    "delegationTypes" to ContextPathRules.DELEGATION_TYPES.joinToString(","),
    "implementedTypes" to ContextPathRules.IMPLEMENTED_TYPES.joinToString(","),
    "choices" to DataChoice.forNewContext,
    "managePermission" to ScopePermission.manageSubtree.value,
  )

  /**
   * Where the code goes, with `state` beside it exactly as
   * [suppliedState][org.sempods.pods.oauth.flows.suppliedState] left it, and the pod's `iss`.
   *
   * Overwriting and never appending, for the reason [PodOAuthErrorResponses] gives: a registered
   * address may carry a query of its own, and a client registered as `…/cb?code=…` must not receive
   * its own value back looking like a code this server issued.
   */
  private fun codeRedirect(
    code: String,
    redirectUri: String,
    state: String?,
    podName: String,
    config: SempodsConfig,
  ): Response {
    var callbackUri = UrlUtil.addOrUpdateQueryParameter(URI(redirectUri), "code", code)
    state?.let { callbackUri = UrlUtil.addOrUpdateQueryParameter(callbackUri, "state", it) }
    callbackUri = UrlUtil.addOrUpdateQueryParameter(callbackUri, "iss", PodOAuthErrorResponses.issuerOf(podName, config))
    return Response.seeOther(callbackUri).build()
  }

  private fun refusal(reason: PodAuthorizeRefusal, language: ConsentLanguage): Response {
    val status = if (reason == PodAuthorizeRefusal.IDENTITY_PROVIDER_UNAVAILABLE) 503 else 400
    return text(status, language, "authorize_" + reason.name)
  }

  private fun refusal(reason: PodConsentRefusal, language: ConsentLanguage): Response {
    val status = when (reason) {
      PodConsentRefusal.SESSION_EXPIRED -> 401
      PodConsentRefusal.FORM_EXPIRED -> 403
      else -> 400
    }
    val prefix = when (reason) {
      PodConsentRefusal.MISSING_REDIRECT_URI, PodConsentRefusal.UNREGISTERED_CLIENT,
      PodConsentRefusal.REDIRECT_URI_NOT_ALLOWED -> "authorize_"
      else -> "consent_"
    }
    return text(status, language, prefix + reason.name)
  }

  private fun text(status: Int, language: ConsentLanguage, key: String): Response =
    Response.status(status).entity(language[key]).type("text/plain;charset=UTF-8").language(language.tag).build()

  private val LOGIN_PIN_TTL_SECONDS = PodLoginStateStore.TTL.toSeconds().toInt()
}
