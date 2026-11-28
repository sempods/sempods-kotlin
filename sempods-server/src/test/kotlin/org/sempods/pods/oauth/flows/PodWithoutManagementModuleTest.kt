package org.sempods.pods.oauth.flows

import com.google.inject.Inject
import com.nimbusds.jwt.SignedJWT
import jakarta.ws.rs.WebApplicationException
import org.junit.jupiter.api.Test
import org.sempods.SempodsFacade
import org.sempods.SempodsIntegrationTest
import org.sempods.admin.AdminAuthorization
import org.sempods.admin.AdminAuthorizer
import org.sempods.api.pod.system.auth.DidWebService
import org.sempods.api.pod.system.auth.DidWebServiceFixture
import org.sempods.api.system.admin.pods.AdminPodsEndpoint
import org.sempods.auth.ConsentTransactionStore
import org.sempods.auth.core.AuthorizationCodeStore
import org.sempods.auth.core.OAuthErrorCode
import org.sempods.commons.identity.WebIdUriDeriver
import org.sempods.pods.PodFacade
import org.sempods.pods.ServedModules
import org.sempods.pods.grants.CONTEXTS_MANAGE_SCOPE
import org.sempods.pods.grants.GRANTS_MANAGE_SCOPE
import org.sempods.pods.grants.PodGrantsFacade
import org.sempods.pods.grants.SERVICE_CLIENTS_MANAGE_SCOPE
import org.sempods.pods.grants.SempodsCredentials
import org.sempods.pods.mongo.persist.PodDao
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
import org.sempods.SempodsUriBuilder
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * A pod without `:sempods-pod-management`, and the authority it no longer offers.
 *
 * The suite's server installs the module, so each flow is built here from the suite's own parts with
 * another [ServedModules]: the token a service holding the authority gets, the owner authority a
 * bearer holds, the service consent's `authority=manage` and what it records, and the host's
 * `managementClient`. The
 * HTTP surface with the module is `ServiceManagementAuthorityHttpTest`.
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
  fun `without the module a service holding the authority gets no token`() {
    val (pod, service) = managed(approved = setOf(CONTEXTS_MANAGE_SCOPE, GRANTS_MANAGE_SCOPE))

    val result = token(contextsOnly, pod, service)

    val refused = assertIs<PodTokenResult.Refused>(result)
    assertEquals(OAuthErrorCode.INVALID_SCOPE, refused.code)
    assertEquals("this pod no longer serves the authority to manage it that this client holds", refused.description)
  }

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
  fun `without the module the service consent does not offer the authority`() {
    val (pod, service) = managed(approved = setOf(GRANTS_MANAGE_SCOPE))
    val request = PodServiceConsentRequest(clientId = service.did, redirectUri = null, state = "s-1", authority = "manage")

    val result = serviceConsent(contextsOnly).open(pod.hosted, request, session = null)

    assertEquals(PodServiceConsentResult.Refused(PodServiceConsentRefusal.UNKNOWN_AUTHORITY), result)
  }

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
      csrf = screen.csrfToken, clientId = service.did, scopes = null, newContexts = null, newContextScopes = null, action = null,
    )
    val confirmed = serviceConsent(both).submit(pod.hosted, form, ownerSession(pod))

    assertIs<PodServiceConsentResult.Answered>(confirmed)
    assertEquals(setOf(GRANTS_MANAGE_SCOPE), serviceClients.find(pod.hosted.id, service.did)?.management?.scopes)
  }

  @Test
  fun `without the module the host cannot provision a management client, and no pod is created`() {
    val name = "pod-${Instant.now().toEpochMilli()}"
    val owner = webIdUriDeriver.deriveFromEmail("${name}@test.com")
    val body = """{"ownerWebId":"$owner","managementClient":"did:web:console.example"}"""

    val status = try {
      adminPods(contextsOnly).createPod(authorization = "Bearer admin", pod = name, body = body).status
    } catch (e: WebApplicationException) {
      e.response.status
    }

    assertEquals(400, status)
    assertEquals(null, injector.getInstance(PodDao::class.java).fetchByName(name))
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

  private fun adminPods(served: ServedModules) = AdminPodsEndpoint(
    sempodsFacade = injector.getInstance(SempodsFacade::class.java),
    podDao = injector.getInstance(PodDao::class.java),
    podFacade = injector.getInstance(PodFacade::class.java),
    webIdUriDeriver = webIdUriDeriver,
    podServiceClientProvisioning = injector.getInstance(PodServiceClientProvisioning::class.java),
    sempodsUriBuilder = injector.getInstance(SempodsUriBuilder::class.java),
    served = served,
    adminAuthorizer = object : AdminAuthorizer {
      override fun authorize(authorizationHeader: String?) = AdminAuthorization.Authorized("admin")
    },
  )
}
