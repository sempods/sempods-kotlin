package org.sempods.api.pod.system.auth

import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.sempods.SempodsConfig
import org.sempods.SempodsUriBuilder
import org.sempods.auth.PodBrowserCookies
import org.sempods.auth.PodLoginStateStore
import org.sempods.auth.core.OAuthErrorCode
import org.sempods.auth.core.OAuthErrorDelivery
import org.sempods.commons.net.UrlUtil
import org.sempods.pods.contexts.ContextPathRules
import org.sempods.pods.grants.PUBLIC_READ_SCOPE
import org.sempods.pods.grants.CONTEXTS_MANAGE_SCOPE
import org.sempods.pods.grants.SERVICE_CLIENTS_MANAGE_SCOPE
import org.sempods.pods.oauth.flows.PodAuthorizeRefusal
import org.sempods.pods.oauth.flows.PodAuthorizeResult
import org.sempods.pods.oauth.flows.PodConsentContext
import org.sempods.pods.oauth.flows.PodConsentRefusal
import org.sempods.pods.oauth.flows.PodConsentResult
import org.sempods.pods.oauth.flows.PodConsentScreen
import org.sempods.pods.oauth.flows.PodServiceConsentOutcome
import org.sempods.pods.oauth.flows.PodServiceConsentRefusal
import org.sempods.pods.oauth.flows.PodServiceConsentResult
import org.sempods.pods.oauth.flows.PodServiceConsentScreen
import java.net.URI
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeFormatter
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
  ): Response = when (result) {
    is PodAuthorizeResult.Code -> codeRedirect(result.code, result.target.uri, result.state, podName, config)

    is PodAuthorizeResult.Login -> Response.temporaryRedirect(URI(result.authorizationUrl))
      .cookie(cookies.loginPin(podName, result.state, result.browserPin, LOGIN_PIN_TTL_SECONDS))
      .build()

    is PodAuthorizeResult.Consent ->
      dialog(consentPage(result.screen, templates, config))

    is PodAuthorizeResult.Error -> PodOAuthErrorResponses.render(result.delivery, podName, config)

    is PodAuthorizeResult.Refused -> refusal(result.reason)
  }

  fun render(
    result: PodConsentResult,
    podName: String,
    cookies: PodBrowserCookies,
    templates: TemplateRenderer,
    config: SempodsConfig,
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

    is PodConsentResult.Refused -> refusal(result.reason)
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
  ): Response = when (result) {
    is PodServiceConsentResult.Screen ->
      dialog(serviceConsentPage(result.screen, templates, config))

    is PodServiceConsentResult.Login -> Response.temporaryRedirect(URI(result.authorizationUrl))
      .cookie(cookies.loginPin(podName, result.state, result.browserPin, LOGIN_PIN_TTL_SECONDS))
      .build()

    is PodServiceConsentResult.Answered -> {
      val target = result.target
      when {
        target == null -> finishedPage(
          templates, 200,
          when (result.outcome) {
            PodServiceConsentOutcome.CONFIRMED -> "Access saved"
            PodServiceConsentOutcome.CANCELLED -> "Nothing changed"
            PodServiceConsentOutcome.REMOVED -> "Service removed"
          },
          "You can close this page and go back to the program that sent you here.",
        )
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
        finishedPage(templates, 200, "Signed out", "Nothing changed. You are signed out of this pod everywhere."),
      ).cookie(cookies.clearSession(podName)).build()

    is PodServiceConsentResult.Refused -> refusalPage(result.reason, result.created, templates)
  }

  private fun refusalPage(reason: PodServiceConsentRefusal, created: List<URI>, templates: TemplateRenderer): Response =
    when (reason) {
      PodServiceConsentRefusal.UNKNOWN_SERVICE -> finishedPage(
        templates, 400, "Unknown service",
        "This pod holds no service under that identifier. It may have expired: a service that nobody " +
            "confirms within a day is removed. Ask the program to register again.",
      )
      PodServiceConsentRefusal.UNKNOWN_AUTHORITY -> finishedPage(
        templates, 400, "Unknown request", "This link asks for an authority this pod does not offer.",
      )
      PodServiceConsentRefusal.PROVISIONED_BY_OPERATOR -> finishedPage(
        templates, 403, "Set up by your host",
        "Your host set up this service and holds its registration, so it cannot manage your pod from here.",
      )
      PodServiceConsentRefusal.REDIRECT_URI_NOT_ALLOWED -> finishedPage(
        templates, 400, "Unknown return address", "The service did not register the address this link returns to.",
      )
      PodServiceConsentRefusal.IDENTITY_PROVIDER_UNAVAILABLE ->
        finishedPage(templates, 503, "Sign-in unavailable", "The identity provider cannot be reached. Try again later.")
      PodServiceConsentRefusal.NOT_OWNER -> finishedPage(
        templates, 403, "Only the owner decides", "Only the owner of this pod can give a service access to it.",
      )
      PodServiceConsentRefusal.SESSION_EXPIRED ->
        finishedPage(templates, 401, "Signed out", "Your sign-in ended. Open the link again.")
      PodServiceConsentRefusal.FORM_EXPIRED ->
        finishedPage(templates, 403, "Page expired", "This page is no longer valid. Open the link again.")
      PodServiceConsentRefusal.FORM_MISMATCH ->
        finishedPage(templates, 400, "Wrong page", "This form was not issued for this service. Open the link again.")
      PodServiceConsentRefusal.SELECTION_REFUSED ->
        finishedPage(templates, 400, "Not saved", "This selection cannot be saved. Nothing changed. Open the link again.")
      PodServiceConsentRefusal.CHANGED_MEANWHILE -> finishedPage(
        templates, 409, "Access changed meanwhile",
        "The service's access changed while this page was open, so nothing was granted. Open the link again " +
            "to see what it holds now.",
        created,
      )
      PodServiceConsentRefusal.SERVICE_REMOVED -> finishedPage(
        templates, 404, "Service removed", "The service was removed while this page was open. Nothing was granted.", created,
      )
    }

  /**
   * A consent dialog, which no other page may frame: a framed dialog lets that page steer the
   * signed-in person's clicks onto its buttons (clickjacking). Both headers, for browsers that read
   * only the older one.
   */
  private fun dialog(page: String): Response = Response.ok(page, MediaType.TEXT_HTML)
    .header("Content-Security-Policy", "frame-ancestors 'none'")
    .header("X-Frame-Options", "DENY")
    .build()

  /**
   * A page ending the service consent. [created] names contexts created before a refused
   * submission: they stay, private and without grants.
   */
  private fun finishedPage(
    templates: TemplateRenderer,
    status: Int,
    title: String,
    message: String,
    created: List<URI> = emptyList(),
  ): Response = Response.status(status)
    .entity(
      templates.render(
        "service-consent-finished",
        mapOf("title" to title, "message" to message, "created" to created.map { it.toString() }),
      ),
    )
    .type("text/html;charset=UTF-8")
    .build()

  /** The service consent dialog. The rows and context creation are [grantSelectionModel]'s. */
  private fun serviceConsentPage(
    screen: PodServiceConsentScreen,
    templates: TemplateRenderer,
    config: SempodsConfig,
  ): String = if (screen.management) serviceManagementPage(screen, templates, config) else templates.render(
    "service-consent", mapOf(
      "consentAction" to "${config.apiBaseUrl}${screen.podName}/_system/auth/service-consent",
      "clientId" to screen.clientId,
      "clientName" to (screen.clientName ?: ""),
      "registeredAt" to instantInWords(screen.registeredAt),
      "activationExpiresAt" to (screen.activationExpiresAt?.let(::instantInWords) ?: ""),
      // Named as the rows name them.
      "held" to screen.held.map { "${PodConsentContext.relativePathOf(it.substringBeforeLast('#'))} (${it.substringAfterLast('#')})" },
      "csrfToken" to screen.csrfToken,
      "webId" to screen.webId,
    ) + grantSelectionModel(
      screen.contexts,
      screen.podBaseUrl,
      contextCreationAvailable = true,
      othersAccess = if (screen.manageSeesAccess) OthersAccess.SEES_AND_WITHDRAWS else OthersAccess.NONE,
    ))

  /** The management variant: the authority in words, and no rows. */
  private fun serviceManagementPage(
    screen: PodServiceConsentScreen,
    templates: TemplateRenderer,
    config: SempodsConfig,
  ): String = templates.render(
    "service-management-consent", mapOf(
      "consentAction" to "${config.apiBaseUrl}${screen.podName}/_system/auth/service-consent",
      "clientId" to screen.clientId,
      "clientName" to (screen.clientName ?: ""),
      "registeredAt" to instantInWords(screen.registeredAt),
      "activationExpiresAt" to (screen.activationExpiresAt?.let(::instantInWords) ?: ""),
      "held" to screen.managementHeld,
      "renewable" to screen.managementRenewable,
      "contextLifecycle" to screen.contextLifecycle,
      "csrfToken" to screen.csrfToken,
      "webId" to screen.webId,
    ),
  )

  private fun instantInWords(instant: Instant): String =
    DateTimeFormatter.ISO_INSTANT.format(instant.truncatedTo(ChronoUnit.SECONDS))

  /**
   * What the `grant-selection` fragments read, for either dialog.
   *
   * What is not on the screen is what is the same on every request: the rules a typed context path
   * is validated against. They are passed as data rather than hardcoded in the template, so a change
   * to [ContextPathRules] reaches the dialog on its own.
   *
   * @param othersAccess what the recipient's `manage` does with others' access, which the `manage`
   *   boxes say and, where it gives access, the note above them.
   */
  private fun grantSelectionModel(
    contexts: List<PodConsentContext>,
    podBaseUrl: String,
    contextCreationAvailable: Boolean,
    othersAccess: OthersAccess,
  ): Map<String, Any> = mapOf(
    "contexts" to contexts,
    "manageGivesAccess" to (othersAccess == OthersAccess.GIVES),
    "manageOffered" to contexts.any { it.manageOffered },
    "manageEveryContextLabel" to othersAccess.everyContextLabel,
    "manageContextLabel" to othersAccess.contextLabel,
    "podBaseUrl" to podBaseUrl,
    // For the preview the form shows while a context is being typed. The posted value is the
    // relative path — the consent submission builds the IRI, there and nowhere else.
    "contextPathPrefix" to SempodsUriBuilder.CONTEXT_PATH_PREFIX,
    // The reserved names, so the form can say *why* a name is refused before the server refuses
    // the whole submission.
    "reservedSegment" to ContextPathRules.RESERVED_SEGMENT,
    "delegationTypes" to ContextPathRules.DELEGATION_TYPES.joinToString(","),
    "implementedTypes" to ContextPathRules.IMPLEMENTED_TYPES.joinToString(","),
    "contextCreationAvailable" to contextCreationAvailable,
  )

  /**
   * What a `manage` box says the recipient does with others' access to the context, beside creating,
   * publishing and deleting contexts: [everyContextLabel] on the row of every context, [contextLabel] on any
   * other and on a context the person creates. An app's `manage` gives access without asking each
   * time, a service's sees and withdraws it ([org.sempods.pods.oauth.flows.PodGrantManagement.setPerson]),
   * and neither reaches anyone's access where this pod serves no grant routes.
   */
  private enum class OthersAccess(val everyContextLabel: String, val contextLabel: String) {
    GIVES(
      everyContextLabel = "Manage every context: create and delete contexts, make them public, and give others access, without access to the data",
      contextLabel = "Manage: delete this context or make it public, create and delete its sub-contexts, and give others access, without access to the data",
    ),
    SEES_AND_WITHDRAWS(
      everyContextLabel = "Manage every context: create and delete contexts, make them public, and see and withdraw others' access, without access to the data",
      contextLabel = "Manage: delete this context or make it public, create and delete its sub-contexts, and see and withdraw others' access, without access to the data",
    ),
    NONE(
      everyContextLabel = "Manage every context: create and delete contexts and make them public, without access to the data",
      contextLabel = "Manage: delete this context or make it public, and create and delete its sub-contexts, without access to the data",
    ),
  }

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

  /** `/authorize`'s wording for a [PodAuthorizeRefusal], as plain text to whoever holds the browser. */
  private fun refusal(reason: PodAuthorizeRefusal): Response = when (reason) {
    PodAuthorizeRefusal.REPEATED_ADDRESS -> text(400, "invalid_request: client_id and redirect_uri must each be sent once")
    PodAuthorizeRefusal.MISSING_REDIRECT_URI -> text(400, "missing redirect_uri")
    PodAuthorizeRefusal.UNREGISTERED_CLIENT -> text(400, UNREGISTERED_CLIENT_MESSAGE)
    PodAuthorizeRefusal.MALFORMED_CLIENT_ID -> text(400, "client_id must be a did:web or dyn: identity")
    PodAuthorizeRefusal.REDIRECT_URI_NOT_ALLOWED -> text(400, "redirect_uri not allowed for this client_id")
    PodAuthorizeRefusal.IDENTITY_PROVIDER_UNAVAILABLE -> text(503, "identity provider unavailable")
  }

  /**
   * The consent submission's wording.
   *
   * It shares three sentences with the table above. The fourth differs: a cleared registration is
   * "invalid client_id" here and a complaint about the format at `/authorize`.
   */
  private fun refusal(reason: PodConsentRefusal): Response = when (reason) {
    PodConsentRefusal.MISSING_REDIRECT_URI -> text(400, "missing redirect_uri")
    PodConsentRefusal.UNREGISTERED_CLIENT -> text(400, UNREGISTERED_CLIENT_MESSAGE)
    PodConsentRefusal.MALFORMED_CLIENT_ID -> text(400, "invalid client_id")
    PodConsentRefusal.REDIRECT_URI_NOT_ALLOWED -> text(400, "redirect_uri not allowed for this client_id")
    PodConsentRefusal.SESSION_EXPIRED -> text(401, "session expired — please re-authorize")
    PodConsentRefusal.FORM_EXPIRED -> text(403, "this form is no longer valid — please re-authorize")
    PodConsentRefusal.FORM_MISMATCH -> text(400, "this form was not issued for this request — please re-authorize")
  }

  /**
   * A refusal in words, with the charset stated.
   *
   * These sentences carry an em-dash and Jersey writes UTF-8. Leave the charset out and a client
   * that falls back to ISO-8859-1 shows `session expired â€” please re-authorize`.
   */
  private fun text(status: Int, body: String): Response =
    Response.status(status).entity(body).type("text/plain;charset=UTF-8").build()

  /** The delegated dialog, rendered. The rows and context creation are [grantSelectionModel]'s. */
  private fun consentPage(
    screen: PodConsentScreen,
    templates: TemplateRenderer,
    config: SempodsConfig,
  ): String = templates.render(
    "consent", mapOf(
      "consentAction" to "${config.apiBaseUrl}${screen.podName}/_system/auth/authorize/consent",
      "clientId" to screen.clientId,
      "clientName" to screen.clientName,
      "clientUri" to (screen.clientUri ?: ""),
      "logoUri" to (screen.logoUri ?: ""),
      "csrfToken" to screen.csrfToken,
      "webId" to screen.webId,
      "isOwner" to screen.isOwner,
      "publicContexts" to screen.publicContexts,
      "publicReadAvailable" to screen.binding.publicReadOffered,
      "publicReadPreselected" to screen.publicReadPreselected,
      "publicReadScope" to PUBLIC_READ_SCOPE,
      "durablePreselected" to screen.durablePreselected,
      "lifetimeAvailable" to screen.lifetimeAvailable,
      "sessionIdle" to durationInWords(screen.sessionTerms.idle),
      "sessionAbsolute" to durationInWords(screen.sessionTerms.absolute),
      "durableIdle" to durationInWords(screen.durableTerms.idle),
      "durableAbsolute" to durationInWords(screen.durableTerms.absolute),
      "disconnectAvailable" to screen.disconnectAvailable,
      // A flag per feature: the template's sentence says what this one allows, and a generic one
      // over a list would say nothing a person could weigh.
      "managementRequested" to (SERVICE_CLIENTS_MANAGE_SCOPE in screen.privilegedFeatures),
      "managementScope" to SERVICE_CLIENTS_MANAGE_SCOPE,
      "contextsManagementRequested" to (CONTEXTS_MANAGE_SCOPE in screen.privilegedFeatures),
      "contextsManagementScope" to CONTEXTS_MANAGE_SCOPE,
    ) + grantSelectionModel(
      screen.contexts,
      screen.podBaseUrl,
      // The owner may build a context, on a dialog that is about contexts. A privileged screen is
      // not: `PodConsentFlow.privilegedAuthority` refuses a `new_context` it is posted, so the form and
      // the script behind it would only offer work that cannot land.
      contextCreationAvailable = screen.binding.contextCreationOffered,
      othersAccess = if (screen.manageGivesAccess) OthersAccess.GIVES else OthersAccess.NONE,
    ))

  /**
   * A connection's term as the consent dialog says it: in days where it is whole days, in hours
   * otherwise — "4 days", "30 hours". The configuration states every term in whole hours or days.
   */
  internal fun durationInWords(duration: Duration): String {
    val hours = duration.toHours()
    return if (hours % 24 == 0L) counted(hours / 24, "day") else counted(hours, "hour")
  }

  private fun counted(count: Long, unit: String): String = if (count == 1L) "1 $unit" else "$count ${unit}s"

  private val LOGIN_PIN_TTL_SECONDS = PodLoginStateStore.TTL.toSeconds().toInt()

  /**
   * What a well-formed `dyn:` client_id with no registration behind it is answered with.
   *
   * It names the RFC 6749 code in prose because the response cannot be the error *document* that
   * would normally carry it: at this point in `/authorize` the redirect address is not yet known
   * to belong to the client, so nothing may travel by redirect (`PodAuthorizeFlow` has the note).
   * Plain text going to whoever is holding the browser, then — and it says the one thing that
   * actually fixes it.
   */
  internal const val UNREGISTERED_CLIENT_MESSAGE =
    "invalid_client: this pod holds no registration for that client_id. It was removed, it " +
        "expired, or it belongs to a different pod. Register again at the registration_endpoint " +
        "and restart authorization."
}
