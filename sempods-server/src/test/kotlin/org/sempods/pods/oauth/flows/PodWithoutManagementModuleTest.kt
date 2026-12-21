package org.sempods.pods.oauth.flows

import com.google.inject.Inject
import com.nimbusds.jwt.SignedJWT
import org.junit.jupiter.api.Test
import org.sempods.SempodsIntegrationTest
import org.sempods.api.pod.system.auth.DidWebService
import org.sempods.api.pod.system.auth.DidWebServiceFixture
import org.sempods.auth.ConsentTransactionStore
import org.sempods.auth.core.AuthorizationCodeStore
import org.sempods.auth.core.OAuthErrorCode
import org.sempods.commons.identity.WebIdUriDeriver
import org.sempods.pods.ServedModules
import org.sempods.pods.grants.CONTEXTS_MANAGE_SCOPE
import org.sempods.pods.grants.GRANTS_MANAGE_SCOPE
import org.sempods.pods.grants.PodGrantsFacade
import org.sempods.pods.grants.SERVICE_CLIENTS_MANAGE_SCOPE
import org.sempods.pods.grants.SempodsCredentials
import org.sempods.pods.mongo.persist.PodDbo
import org.sempods.pods.oauth.DynamicClientStore
import org.sempods.pods.oauth.PodConsentDecisionStore
import org.sempods.pods.oauth.PodManagementAuthorityStore
import org.sempods.pods.oauth.PodRefreshTokenStore
import org.sempods.pods.oauth.PodSignOut
import org.sempods.pods.oauth.SessionPrincipal
import org.sempods.pods.oauth.PodTokenIssuer
import org.sempods.pods.oauth.didweb.DidWebClientAuthentication
import org.sempods.pods.oauth.serviceclients.PodServiceClientStore
import org.sempods.pods.oauth.serviceclients.ServiceManagementAuthority
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * A pod without `:sempods-pod-management`, beside one with it: what a service's authority carries
 * as the composition changes, a context grant that does not keep it, the owner authority a bearer
 * holds, and what the management page lists and records. Each flow is built from the suite's own
 * parts with another [ServedModules]. A pod without either module is `PodCoreCompositionHttpTest`,
 * over HTTP; with both, `ServiceManagementAuthorityHttpTest`.
 */
class PodWithoutManagementModuleTest : SempodsIntegrationTest() {

  @Inject
  private lateinit var serviceClients: PodServiceClientStore

  @Inject
  private lateinit var podGrantsFacade: PodGrantsFacade

  @Inject
  private lateinit var webIdUriDeriver: WebIdUriDeriver

  private val both = ServedModules(contextLifecycle = true, podManagement = true)

  private val managementOnly = ServedModules(contextLifecycle = false, podManagement = true)

  private val contextsOnly = ServedModules(contextLifecycle = true, podManagement = false)

  // ── The service's token ────────────────────────────────────────────────────

  @Test
  fun `without the module a service holding the authority and a context grant gets no token either`() {
    val (pod, service) = managed(approved = setOf(GRANTS_MANAGE_SCOPE))
    val registration = checkNotNull(serviceClients.find(pod.hosted.id, service.did))
    val granted = serviceClients.replaceScopes(
      pod.hosted, service.did, registration.id, registration.grantsVersion,
      scopes = setOf("${sempodsTestFactory.publicContextUri(pod.name)}#read"), changedBy = pod.owner,
    )
    assertEquals(PodServiceClientStore.ScopeReplacement.Replaced, granted)

    val refused = assertIs<PodTokenResult.Refused>(token(contextsOnly, pod, service))

    assertEquals(OAuthErrorCode.INVALID_SCOPE, refused.code)
    assertEquals("this pod no longer serves the authority to manage it that this client holds", refused.description)
  }

  @Test
  fun `without context management the token carries grants manage alone`() {
    val (pod, service) = managed(approved = setOf(CONTEXTS_MANAGE_SCOPE, GRANTS_MANAGE_SCOPE))

    assertEquals(setOf(GRANTS_MANAGE_SCOPE), scopesOf(token(managementOnly, pod, service)))
  }

  @Test
  fun `an authority approved without context management gains nothing once the module is installed`() {
    val (pod, service) = managed(approved = setOf(GRANTS_MANAGE_SCOPE))

    assertEquals(setOf(GRANTS_MANAGE_SCOPE), scopesOf(token(both, pod, service)))
  }

  @Test
  fun `an authority stored before its scopes were carries both`() {
    val (pod, service) = managed(approved = emptySet())

    assertEquals(setOf(CONTEXTS_MANAGE_SCOPE, GRANTS_MANAGE_SCOPE), scopesOf(token(both, pod, service)))
  }

  // ── The owner authority a bearer holds ─────────────────────────────────────

  @Test
  fun `without the module a bearer carrying service-clients manage holds no authority`() {
    val pod = sempodsTestFactory.newPod()
    val bearer = SempodsCredentials(
      pod = pod.hosted.ref,
      restrictedContexts = emptySet(),
      oauthClientId = "did:web:tool.example",
      oauthScopes = setOf(SERVICE_CLIENTS_MANAGE_SCOPE),
      tokenJti = "jti-1",
      tokenSub = pod.owner,
    )

    val check = ownerAuthority(contextsOnly).check(pod.hosted, bearer, SERVICE_CLIENTS_MANAGE_SCOPE)

    assertEquals(PodOwnerAuthorityCheck.Refused(PodOwnerAuthorityRefusal.NOT_SERVED), check)
  }

  // ── Where the authority is granted ─────────────────────────────────────────

  @Test
  fun `a held authority's page lists what it carries, not what the pod could grant now`() {
    val (pod, service) = managed(approved = setOf(GRANTS_MANAGE_SCOPE))

    val screen = managementScreen(both, pod, service.did)

    assertEquals(true, screen.managementHeld)
    assertEquals(false, screen.contextLifecycle, "the owner approved no context creation and deletion")
  }

  @Test
  fun `a confirmation grants what the page listed, though the pod serves more by then`() {
    val pod = sempodsTestFactory.newPod()
    val service = DidWebServiceFixture.newService()
    serviceClients.registerDidWeb(pod.hosted, service.did, label = "console", redirectUris = emptyList(), provisional = true)
    val screen = managementScreen(managementOnly, pod, service.did)
    assertEquals(false, screen.contextLifecycle)

    val form = PodServiceConsentForm(
      csrf = screen.csrfToken, clientId = service.did, scopes = null, newContexts = null, newContextScopes = null, action = null, approved = true,
    )
    val confirmed = serviceConsent(both).submit(pod.hosted, form, ownerSession(pod))

    assertIs<PodServiceConsentResult.Answered>(confirmed)
    assertEquals(setOf(GRANTS_MANAGE_SCOPE), serviceClients.find(pod.hosted.id, service.did)?.management?.scopes)
  }

  // ── Helpers ────────────────────────────────────────────────────────────────

  /** A pod with a `did:web` service holding the authority, [approved] as stored; empty stores none. */
  private fun managed(approved: Set<String>): Pair<PodDbo, DidWebService> {
    val pod = sempodsTestFactory.newPod()
    val service = DidWebServiceFixture.newService()
    serviceClients.registerDidWeb(
      pod.hosted, service.did, label = "console", redirectUris = emptyList(), provisional = false,
      management = ServiceManagementAuthority(
        grantedBy = pod.owner,
        subjectUris = setOf(pod.owner),
        grantedAt = Instant.now(),
        scopes = approved,
        consent = ServiceManagementAuthority.CURRENT_CONSENT,
      ),
    )
    return pod to service
  }

  private fun ownerSession(pod: PodDbo) = SessionPrincipal(webId = pod.owner, alsoKnownAs = emptyList(), authTime = Instant.now())

  private fun managementScreen(served: ServedModules, pod: PodDbo, clientId: String): PodServiceConsentScreen {
    val request = PodServiceConsentRequest(clientId = clientId, redirectUri = null, state = "s-1", authority = "manage")
    return assertIs<PodServiceConsentResult.Screen>(serviceConsent(served).open(pod.hosted, request, ownerSession(pod))).screen
  }

  private fun token(served: ServedModules, pod: PodDbo, service: DidWebService): PodTokenResult =
    exchange(served).exchangeServiceClientAssertion(pod.hosted, service.did, service.assertion(pod), requestedScope = null)

  private fun scopesOf(result: PodTokenResult): Set<String> {
    val issued = assertIs<PodTokenResult.Issued>(result)
    val claimed = SignedJWT.parse(issued.accessToken).jwtClaimsSet.getStringClaim("scope").split(" ").toSet()
    assertEquals(issued.scopes, claimed, "the answer names what the token carries")
    return claimed
  }

  private fun exchange(served: ServedModules) = PodTokenExchange(
    authorizationCodeStore = injector.getInstance(AuthorizationCodeStore::class.java),
    refreshTokenStore = injector.getInstance(PodRefreshTokenStore::class.java),
    consentDecisionStore = injector.getInstance(PodConsentDecisionStore::class.java),
    podGrantsFacade = podGrantsFacade,
    dynamicClientStore = injector.getInstance(DynamicClientStore::class.java),
    podTokenIssuer = injector.getInstance(PodTokenIssuer::class.java),
    serviceClients = serviceClients,
    managementAuthorities = injector.getInstance(PodManagementAuthorityStore::class.java),
    webIdUriDeriver = webIdUriDeriver,
    didWebAuthentication = injector.getInstance(DidWebClientAuthentication::class.java),
    served = served,
  )

  private fun ownerAuthority(served: ServedModules) = PodOwnerAuthority(
    authorities = injector.getInstance(PodManagementAuthorityStore::class.java),
    podGrantsFacade = podGrantsFacade,
    serviceClients = serviceClients,
    served = served,
  )

  private fun serviceConsent(served: ServedModules) = PodServiceConsentFlow(
    serviceClients = serviceClients,
    podGrantsFacade = podGrantsFacade,
    consentTransactionStore = injector.getInstance(ConsentTransactionStore::class.java),
    consentSelection = injector.getInstance(ConsentSelection::class.java),
    signIn = injector.getInstance(PodSignIn::class.java),
    podSignOut = injector.getInstance(PodSignOut::class.java),
    served = served,
  )
}
