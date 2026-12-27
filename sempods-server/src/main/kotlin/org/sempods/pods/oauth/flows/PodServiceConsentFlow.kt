package org.sempods.pods.oauth.flows

import org.sempods.pods.ServedModules
import org.sempods.pods.grants.CONTEXTS_MANAGE_SCOPE
import com.google.inject.Inject
import io.github.oshai.kotlinlogging.KotlinLogging
import org.sempods.auth.ConsentBinding
import org.sempods.auth.ConsentServiceRecipient
import org.sempods.auth.ConsentTransactionStore
import org.sempods.auth.PendingLogin
import org.sempods.auth.PersonIdentity
import org.sempods.auth.core.OAuthErrors
import org.sempods.auth.core.Redirectable
import org.sempods.auth.core.RedirectUri
import org.sempods.commons.logging.LogSafeText
import org.sempods.pods.HostedPod
import org.sempods.pods.grants.GrantReach
import org.sempods.pods.grants.GrantRecipient
import org.sempods.pods.grants.GrantReplacement
import org.sempods.pods.grants.PodGrantsFacade
import org.sempods.pods.oauth.PodSignOut
import org.sempods.pods.oauth.SessionPrincipal
import org.sempods.pods.oauth.serviceclients.PodServiceClientStore
import org.sempods.pods.oauth.serviceclients.ServiceClientRegistration
import org.sempods.pods.oauth.serviceclients.ServiceClientRegistrationId
import org.sempods.pods.oauth.PrivilegedAuthorityRows
import org.sempods.pods.oauth.serviceclients.ServiceManagementAuthority
import java.net.URI
import java.time.Instant

/**
 * The service consent: a service sends the pod owner here, and the owner decides which contexts it
 * reaches — one registered at the pod (`svc:`) or one the operator provisioned. What a service sends and learns is `sempods-server/docs/auth/service-clients.md`
 * §"Consent".
 *
 * **Nothing is delivered to the service.** Confirming answers `state` alone, cancelling
 * `access_denied`, and every other outcome is a page for the person. The service learns what it may
 * do from the token endpoint and `GET /contexts`, the way it uses that access.
 *
 * Only the owner approves. An ordinary confirmation replaces individual context grants, keeping
 * those on the context namespace. `authority=manage-areas` adds `manage**` there alone. Both check the
 * version the screen was rendered at ([ConsentServiceRecipient]) and activate a provisional
 * registration in the same write.
 *
 * **With `authority=manage` the page offers the authority to manage the pod** instead of contexts
 * ([ServiceManagementAuthority]): no rows to tick, and confirming grants it and activates the
 * registration. Where the service holds it already, the page offers to remove the service, which is
 * how the authority ends. Only a service registered at the pod is offered it: an operator's client
 * keeps the registration the operator holds.
 */
class PodServiceConsentFlow @Inject internal constructor(
  private val serviceClients: PodServiceClientStore,
  private val podGrantsFacade: PodGrantsFacade,
  private val consentTransactionStore: ConsentTransactionStore,
  private val consentSelection: ConsentSelection,
  private val signIn: PodSignIn,
  private val podSignOut: PodSignOut,
  private val served: ServedModules,
) {

  /** Renders the dialog, parks the request behind a sign-in, or answers with a page. */
  internal fun open(
    pod: HostedPod,
    request: PodServiceConsentRequest,
    session: SessionPrincipal?,
  ): PodServiceConsentResult {
    // Both asked before any sign-in, and both answered to the browser: until they hold, nothing
    // names an address this service may be sent to.
    val registration = request.clientId?.trim()?.takeIf { it.isNotBlank() }
      ?.let { serviceClients.find(pod.id, it) }
      ?: return PodServiceConsentResult.Refused(PodServiceConsentRefusal.UNKNOWN_SERVICE)
    val redirectUri = request.redirectUri?.trim()?.takeIf { it.isNotBlank() }
    val target = redirectUri?.let {
      redirectTarget(registration, it) ?: return PodServiceConsentResult.Refused(PodServiceConsentRefusal.REDIRECT_URI_NOT_ALLOWED)
    }
    val state = suppliedState(request.state)
    val authority = request.authority?.trim()?.takeIf { it.isNotEmpty() }
    val manageAreas = authority == ConsentSelection.MANAGE_AREAS
    val reach = GrantReach(pod.baseUrl)
    val management = when (authority) {
      null, ConsentSelection.MANAGE_AREAS -> false
      // Offered only where `:sempods-pod-management` is installed: it serves what the authority does.
      MANAGE_AUTHORITY -> if (served.serviceManagementScopes.isNotEmpty()) true else {
        return PodServiceConsentResult.Refused(PodServiceConsentRefusal.UNKNOWN_AUTHORITY)
      }
      else -> return PodServiceConsentResult.Refused(PodServiceConsentRefusal.UNKNOWN_AUTHORITY)
    }
    // An operator's client keeps the registration the operator holds, as on the management API:
    // the variant could otherwise remove it.
    if (management && !registration.registered) {
      return PodServiceConsentResult.Refused(PodServiceConsentRefusal.PROVISIONED_BY_OPERATOR)
    }

    if (session == null) return parkForSignIn(pod, registration.clientId, redirectUri, state, authority)
    val identity = PersonIdentity(webId = session.webId, alsoKnownAs = session.alsoKnownAs)
    if (!podGrantsFacade.isPodOwner(pod, identity.allUris)) {
      logger.info {
        "[service-clients/consent] Not the owner: pod='${pod.name}', serviceClient='${registration.clientId}', " +
            "webId='${identity.webId}'"
      }
      return PodServiceConsentResult.Refused(PodServiceConsentRefusal.NOT_OWNER)
    }

    // An authority a former owner granted has ended: the person here now is asked afresh.
    val held = registration.management?.takeIf { podGrantsFacade.isPodOwner(pod, it.subjectUris) }
    // One approved under an earlier text is asked again, for what the page says now.
    val renewable = held != null && held.consent < ServiceManagementAuthority.CURRENT_CONSENT
    // What the management page lists: what a held authority carries here, or what confirming grants.
    val managementScopes = when {
      !management -> emptySet()
      held != null && !renewable -> served.managementScopes(held.scopes)
      else -> served.serviceManagementScopes
    }
    // Pre-ticked from what the service holds now. The request suggests no rows.
    val contexts = if (management || manageAreas) {
      emptyList()
    } else {
      consentSelection.rows(pod, podGrantsFacade.resolveUserGrants(pod, identity.allUris), registration.scopes)
    }
    val csrf = consentTransactionStore.issue(
      pod = pod.name,
      webId = identity.webId,
      consentGeneration = null,
      offeredFeatureScopes = emptySet(),
      disconnects = 0,
      binding = ConsentBinding(
        clientId = registration.clientId,
        redirectUri = target?.uri,
        state = state,
        codeChallenge = null,
        codeChallengeMethod = null,
        offeredGrants = contexts.flatMapTo(mutableSetOf()) { it.offeredGrants },
        publicReadOffered = false,
        contextCreationOffered = !management && !manageAreas,
        manageAreas = manageAreas,
        service = ConsentServiceRecipient(
          registration.id.value, registration.grantsVersion, management = management, managementScopes = managementScopes,
        ),
      ),
      // The text the management page shows, which confirming it records: a ticket can outlive a restart.
      consentText = if (management) ServiceManagementAuthority.CURRENT_CONSENT else null,
    )
    logger.info {
      "[service-clients/consent] Showing service consent: pod='${pod.name}', " +
          "serviceClient='${registration.clientId}', webId='${identity.webId}', version=${registration.grantsVersion}"
    }
    return PodServiceConsentResult.Screen(
      PodServiceConsentScreen(
        podName = pod.name,
        podBaseUrl = pod.baseUrl,
        clientId = registration.clientId,
        clientName = registration.label,
        registeredAt = registration.createdAt,
        activationExpiresAt = registration.pendingUntil,
        managesAll = reach.manageAll in registration.scopes,
        readsAll = reach.readAll in registration.scopes,
        manageAreas = manageAreas,
        contexts = contexts,
        csrfToken = csrf,
        webId = identity.webId,
        management = management,
        managementHeld = held != null,
        managementRenewable = renewable,
        contextLifecycle = if (management) CONTEXTS_MANAGE_SCOPE in managementScopes else served.contextLifecycle,
        manageSeesAccess = served.podManagement,
      ),
    )
  }

  /** Redeems the dialog. Everything but the ticked rows comes from the screen's transaction. */
  internal fun submit(
    pod: HostedPod,
    form: PodServiceConsentForm,
    session: SessionPrincipal?,
  ): PodServiceConsentResult {
    if (session == null) return PodServiceConsentResult.Refused(PodServiceConsentRefusal.SESSION_EXPIRED)
    val presented = form.csrf?.trim()?.takeIf { it.isNotBlank() }
    val transaction = presented?.let { consentTransactionStore.consume(it) }
    if (transaction == null || transaction.pod != pod.name || transaction.webId != session.webId) {
      logger.warn {
        "[service-clients/consent] rejected: token ${if (presented == null) "absent" else "unknown, spent or not this session's"} " +
            "(pod='${pod.name}')"
      }
      return PodServiceConsentResult.Refused(PodServiceConsentRefusal.FORM_EXPIRED)
    }
    val binding = transaction.binding
    val service = binding?.service
    val postedClientId = form.clientId?.trim()?.takeIf { it.isNotBlank() }
    if (binding == null || service == null || (postedClientId != null && postedClientId != binding.clientId)) {
      logger.warn {
        "[service-clients/consent] rejected: the form answers another screen " +
            "(pod='${pod.name}', clientId='${binding?.clientId}', posted='${LogSafeText.of(postedClientId ?: "(none)")}')"
      }
      return PodServiceConsentResult.Refused(PodServiceConsentRefusal.FORM_MISMATCH)
    }
    val clientId = binding.clientId
    val identity = PersonIdentity(webId = session.webId, alsoKnownAs = session.alsoKnownAs)
    if (form.action?.trim() == SIGN_OUT_ACTION) {
      podSignOut.signOut(pod.id, pod.name, identity.allUris)
      return PodServiceConsentResult.SignedOut
    }

    // Ahead of a cancel too: the service hears only the owner's decision.
    if (!podGrantsFacade.isPodOwner(pod, identity.allUris)) return PodServiceConsentResult.Refused(PodServiceConsentRefusal.NOT_OWNER)

    // Proven again against the registration the screen was rendered for. One removed since, or
    // re-created under the same identifier, is sent nothing.
    val registration = serviceClients.find(pod.id, clientId)?.takeIf { it.id.value == service.registrationId }
    val target = registration?.let { redirectTarget(it, binding.redirectUri) }
    if (form.action?.trim() == CANCEL_ACTION) {
      logger.info { "[service-clients/consent] Cancelled: pod='${pod.name}', serviceClient='$clientId'" }
      return PodServiceConsentResult.Answered(PodServiceConsentOutcome.CANCELLED, target, binding.state)
    }
    val scopes = ConsentSelection.postedScopes(form.scopes)
    val reach = GrantReach(pod.baseUrl)
    val namespaceGrant = reach.manageAll
    val creating = !form.newContexts.isNullOrEmpty() || !form.newContextScopes.isNullOrEmpty()
    if (service.management) {
      if (scopes.isNotEmpty() || creating || form.durable ||
        (!form.action.isNullOrBlank() && form.action != REMOVE_ACTION) ||
        (form.action != REMOVE_ACTION && !form.approved && transaction.consentText != null)
      ) return PodServiceConsentResult.Refused(PodServiceConsentRefusal.SELECTION_REFUSED)
      val consent = transaction.consentText ?: PrivilegedAuthorityRows.FIRST_CONSENT
      return submitManagement(pod, form, binding, registration, target, identity, consent)
    }

    val recipient = GrantRecipient.Service(ServiceClientRegistrationId(service.registrationId), clientId, service.grantsVersion)
    if (form.approved || form.durable || !form.action.isNullOrBlank()) {
      return PodServiceConsentResult.Refused(PodServiceConsentRefusal.SELECTION_REFUSED)
    }
    // The version check on replacement covers both the selection and the grants carried over.
    val (replacement, created) = if (binding.manageAreas) {
      if (scopes != setOf(namespaceGrant) || creating) {
        return PodServiceConsentResult.Refused(PodServiceConsentRefusal.SELECTION_REFUSED)
      }
      if (registration == null) return PodServiceConsentResult.Refused(PodServiceConsentRefusal.SERVICE_REMOVED)
      podGrantsFacade.replaceGrants(pod, recipient, registration.scopes + namespaceGrant, identity.webId) to emptyList()
    } else {
      if (scopes.any(reach.namespaceGrants::contains)) return PodServiceConsentResult.Refused(PodServiceConsentRefusal.SELECTION_REFUSED)
      val offer = ConsentSelection.Offer(binding.offeredGrants, publicRead = false, contextCreation = binding.contextCreationOffered)
      val submission = ConsentSelection.Submission(scopes, form.newContexts, form.newContextScopes)
      val kept = registration?.scopes.orEmpty().intersect(reach.namespaceGrants)
      fun confirmNothing() = podGrantsFacade.replaceGrants(pod, recipient, kept, grantedBy = identity.webId)
      when (val parsed = consentSelection.parse(pod, submission, offer)) {
        ConsentSelection.Parsed.Empty -> confirmNothing() to emptyList()
        is ConsentSelection.Parsed.Refused -> return PodServiceConsentResult.Refused(PodServiceConsentRefusal.SELECTION_REFUSED)
        is ConsentSelection.Parsed.Selection -> {
          val selection = parsed.copy(scopes = parsed.scopes + kept)
          val applied = consentSelection.apply(pod, selection, recipient, approverUris = identity.allUris, approver = identity.webId)
          (applied.replacement ?: confirmNothing()) to applied.created
        }
      }
    }

    return when (replacement) {
      is GrantReplacement.Replaced -> {
        logger.info {
          "[service-clients/consent] Confirmed: pod='${pod.name}', serviceClient='$clientId', webId='${identity.webId}', " +
              "scopes='${LogSafeText.of(replacement.granted.sorted().joinToString(" "))}'"
        }
        PodServiceConsentResult.Answered(PodServiceConsentOutcome.CONFIRMED, target, binding.state)
      }
      GrantReplacement.Conflict -> {
        logger.warn {
          "[service-clients/consent] rejected: the grants changed while the dialog was open " +
              "(pod='${pod.name}', serviceClient='$clientId', version=${service.grantsVersion})"
        }
        PodServiceConsentResult.Refused(PodServiceConsentRefusal.CHANGED_MEANWHILE, created)
      }
      GrantReplacement.NotFound -> {
        logger.warn {
          "[service-clients/consent] rejected: the registration went while the dialog was open " +
              "(pod='${pod.name}', serviceClient='$clientId')"
        }
        PodServiceConsentResult.Refused(PodServiceConsentRefusal.SERVICE_REMOVED, created)
      }
    }
  }

  /**
   * The management variant's answer: grant the authority, or remove the service that holds it. Both
   * act on the registration the screen was rendered for, and on nothing re-created since. The
   * authority records [consent], the text that screen showed; a ticket without one had the first.
   */
  private fun submitManagement(
    pod: HostedPod,
    form: PodServiceConsentForm,
    binding: ConsentBinding,
    registration: ServiceClientRegistration?,
    target: Redirectable?,
    identity: PersonIdentity,
    consent: Int,
  ): PodServiceConsentResult {
    val clientId = binding.clientId
    if (registration == null) return PodServiceConsentResult.Refused(PodServiceConsentRefusal.SERVICE_REMOVED)
    if (!registration.registered) return PodServiceConsentResult.Refused(PodServiceConsentRefusal.PROVISIONED_BY_OPERATOR)
    if (form.action?.trim() == REMOVE_ACTION) {
      if (registration.management?.let { podGrantsFacade.isPodOwner(pod, it.subjectUris) } != true) {
        return PodServiceConsentResult.Refused(PodServiceConsentRefusal.SELECTION_REFUSED)
      }
      if (!serviceClients.remove(pod.id, clientId, registration.id)) {
        return PodServiceConsentResult.Refused(PodServiceConsentRefusal.SERVICE_REMOVED)
      }
      logger.info { "[service-clients/consent] Removed: pod='${pod.name}', serviceClient='$clientId', webId='${identity.webId}'" }
      return PodServiceConsentResult.Answered(PodServiceConsentOutcome.REMOVED, target, binding.state)
    }
    // What the page listed, as far as this deployment still serves it: the ticket can outlive a
    // restart that changed the composition, and the owner approved nothing the page did not show.
    val scopes = served.managementScopes(checkNotNull(binding.service).managementScopes)
    if (scopes.isEmpty()) return PodServiceConsentResult.Refused(PodServiceConsentRefusal.UNKNOWN_AUTHORITY)
    if (!serviceClients.grantManagement(pod.id, clientId, registration.id, identity.webId, identity.allUris.toSet(), scopes, consent)) {
      return PodServiceConsentResult.Refused(PodServiceConsentRefusal.SERVICE_REMOVED)
    }
    logger.info {
      "[service-clients/consent] Management granted: pod='${pod.name}', serviceClient='$clientId', webId='${identity.webId}'"
    }
    return PodServiceConsentResult.Answered(PodServiceConsentOutcome.CONFIRMED, target, binding.state)
  }

  private fun parkForSignIn(
    pod: HostedPod,
    clientId: String,
    redirectUri: String?,
    state: String?,
    authority: String?,
  ): PodServiceConsentResult {
    val parked = signIn.park(
      pod,
      prompt = null,
      pending = PendingLogin(
        clientId = clientId,
        redirectUri = redirectUri,
        clientState = state,
        scope = null,
        prompt = null,
        codeChallenge = null,
        codeChallengeMethod = null,
        serviceConsent = true,
        serviceAuthority = authority,
      ),
    ) ?: return PodServiceConsentResult.Refused(PodServiceConsentRefusal.IDENTITY_PROVIDER_UNAVAILABLE)
    logger.info { "[service-clients/consent] Redirecting to login: pod='${pod.name}', serviceClient='$clientId'" }
    return PodServiceConsentResult.Login(parked.authorizationUrl, parked.state, parked.browserPin)
  }

  /**
   * [redirectUri] where the service registered it, compared as `/authorize` compares a `dyn:`
   * client's: a loopback address matches on any port (RFC 8252 §7.3).
   */
  private fun redirectTarget(registration: ServiceClientRegistration, redirectUri: String?): Redirectable? =
    OAuthErrors.redirectTargetFor(
      { _, uri -> RedirectUri.isValid(uri) && RedirectUri.matchesRegistered(uri, registration.redirectUris) },
      registration.clientId,
      redirectUri,
    )

  private companion object {
    private val logger = KotlinLogging.logger {}

    private const val CANCEL_ACTION = "cancel"
    private const val SIGN_OUT_ACTION = "signout"
    private const val REMOVE_ACTION = "remove"

    /** The lasting service authority, separate from a namespace grant. */
    const val MANAGE_AUTHORITY = "manage"
  }
}

/** The consent URL's parameters as the browser sent them. Anything else is ignored. */
internal data class PodServiceConsentRequest(
  val clientId: String?,
  val redirectUri: String?,
  val state: String?,
  /** `manage` for pod administration, `manage-areas` for `manage**` on the namespace, absent for data. */
  val authority: String? = null,
)

/**
 * The dialog's answer as the browser posted it.
 *
 * @param clientId not rendered; a value posted by hand must name the screen's service.
 * @param approved whether the owner checked the box for the service's pod management authority.
 * @param durable whether a connection lifetime was submitted. Service consent never offers one.
 * @param action `cancel`, `signout`, `remove` on the management variant, or `null` for the
 *   confirmation.
 */
internal data class PodServiceConsentForm(
  val csrf: String?,
  val clientId: String?,
  val scopes: List<String>?,
  val newContexts: List<String>?,
  val newContextScopes: List<String>?,
  val action: String?,
  val approved: Boolean = false,
  val durable: Boolean = false,
)

/**
 * Everything the service consent shows.
 *
 * @param clientName the name the service registered with: its own claim, which any registration may
 *   make. [clientId] and [registeredAt] are the pod's facts beside it.
 * @param activationExpiresAt when a provisional registration expires, `null` on an active one.
 * @param managesAll whether the service holds `manage**` on the context namespace, and [readsAll]
 *   whether it holds `read**` there. Saving the areas keeps both.
 * @param manageAreas whether this screen offers `manage**` on the context namespace alone.
 * @param management whether the page offers the authority to manage the pod instead of contexts.
 * @param managementHeld whether the service holds that authority already.
 */
internal data class PodServiceConsentScreen(
  val podName: String,
  val podBaseUrl: String,
  val clientId: String,
  val clientName: String?,
  val registeredAt: Instant,
  val activationExpiresAt: Instant?,
  val managesAll: Boolean,
  val readsAll: Boolean,
  val manageAreas: Boolean,
  val contexts: List<PodConsentContext>,
  val csrfToken: String,
  val webId: String,
  val management: Boolean = false,
  val managementHeld: Boolean = false,
  /** Whether that authority was approved under an earlier consent text, and the page asks again. */
  val managementRenewable: Boolean = false,
  /**
   * Whether the management authority covers creating and deleting contexts: only where this pod
   * serves them, and for an authority held already, only where its owner approved that. Seeing
   * every context's name it covers either way, through the grant counts.
   */
  val contextLifecycle: Boolean = true,
  /**
   * Whether a `manage**` this service holds sees and withdraws others' access: only where this pod
   * serves the grant routes (`:sempods-pod-management`). It gives none either way
   * ([PodGrantManagement.setPerson]).
   */
  val manageSeesAccess: Boolean = true,
)

/** What the service consent answers. */
internal sealed interface PodServiceConsentResult {

  data class Screen(val screen: PodServiceConsentScreen) : PodServiceConsentResult

  /** Parked behind a sign-in; see [PodAuthorizeResult.Login]. */
  data class Login(val authorizationUrl: String, val state: String, val browserPin: String) : PodServiceConsentResult

  /**
   * The owner decided. With a [target] the browser returns there with `state` (and `access_denied`
   * on a cancel); without one the pod shows the finish page.
   */
  data class Answered(val outcome: PodServiceConsentOutcome, val target: Redirectable?, val state: String?) :
    PodServiceConsentResult

  /** The person signed out on the dialog. The service is told nothing. */
  data object SignedOut : PodServiceConsentResult

  /** A page and no redirect. [created] names contexts a refused submission created all the same. */
  data class Refused(val reason: PodServiceConsentRefusal, val created: List<URI> = emptyList()) : PodServiceConsentResult
}

/** [REMOVED]: the owner removed the service from the management variant. */
internal enum class PodServiceConsentOutcome { CONFIRMED, CANCELLED, REMOVED }

/** Why the service consent answered with a page. */
internal enum class PodServiceConsentRefusal {
  /** Not a live service registration on this pod. */
  UNKNOWN_SERVICE,

  /** An unknown authority or one this deployment does not serve. */
  UNKNOWN_AUTHORITY,

  /** The management variant for a client the operator provisioned, whose registration is the operator's. */
  PROVISIONED_BY_OPERATOR,
  REDIRECT_URI_NOT_ALLOWED,
  IDENTITY_PROVIDER_UNAVAILABLE,
  NOT_OWNER,
  SESSION_EXPIRED,

  /** The one-time ticket is absent, spent or another session's. */
  FORM_EXPIRED,

  /** The ticket belongs to another screen: a delegated one, or another service's. */
  FORM_MISMATCH,

  /** A selection the dialog could not have produced. Nothing was written. */
  SELECTION_REFUSED,

  /** The service's grants changed after the screen was rendered. Nothing was granted. */
  CHANGED_MEANWHILE,

  /** The registration was removed after the screen was rendered. */
  SERVICE_REMOVED,
}
