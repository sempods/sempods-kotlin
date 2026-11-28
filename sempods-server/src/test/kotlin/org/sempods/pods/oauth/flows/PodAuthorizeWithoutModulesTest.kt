package org.sempods.pods.oauth.flows

import org.junit.jupiter.api.Test
import org.sempods.SempodsIntegrationTest
import org.sempods.auth.ConsentTransactionStore
import org.sempods.auth.core.OAuthErrorCode
import org.sempods.auth.core.OAuthErrorDelivery
import org.sempods.pods.ServedModules
import org.sempods.pods.grants.CONTEXTS_MANAGE_SCOPE
import org.sempods.pods.grants.GRANTS_MANAGE_SCOPE
import org.sempods.pods.grants.PodGrantsFacade
import org.sempods.pods.grants.PodScopeValidator
import org.sempods.pods.grants.SERVICE_CLIENTS_MANAGE_SCOPE
import org.sempods.pods.oauth.DynamicClientStore
import org.sempods.pods.oauth.PodConsentDecisionStore
import org.sempods.pods.oauth.PodRefreshTokenStore
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * `/authorize` on a pod without the context-management or the pod-management module.
 *
 * The suite's server installs both, so the flow is built here from the suite's own parts with one
 * absent. The HTTP half of the refusal is the one `PodGrantsEndpointHttpTest` pins for
 * `grants:manage`.
 */
class PodAuthorizeWithoutModulesTest : SempodsIntegrationTest() {

  private fun flow(served: ServedModules) = PodAuthorizeFlow(
    codes = injector.getInstance(PodAuthorizationCodes::class.java),
    podFacade = podFacade,
    podGrantsFacade = injector.getInstance(PodGrantsFacade::class.java),
    dynamicClientStore = injector.getInstance(DynamicClientStore::class.java),
    consentDecisionStore = injector.getInstance(PodConsentDecisionStore::class.java),
    refreshTokenStore = injector.getInstance(PodRefreshTokenStore::class.java),
    consentTransactionStore = injector.getInstance(ConsentTransactionStore::class.java),
    signIn = injector.getInstance(PodSignIn::class.java),
    podScopeValidator = injector.getInstance(PodScopeValidator::class.java),
    appHoldings = injector.getInstance(PodAppHoldings::class.java),
    consentSelection = injector.getInstance(ConsentSelection::class.java),
    served = served,
  )

  private fun request(scope: String) = PodAuthorizeRequest(
    clientId = "did:web:app.example",
    redirectUri = "https://app.example/callback",
    state = "s-1",
    terms = PodAuthorizeTerms.Read(
      responseType = setOf("code"),
      codeChallenge = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM",
      codeChallengeMethod = "S256",
      prompt = emptySet(),
      scopes = setOf(scope),
    ),
  )

  @Test
  fun `without context management contexts manage is invalid_scope at the client's address`() {
    assertNotServed(ServedModules(contextLifecycle = false, podManagement = true), CONTEXTS_MANAGE_SCOPE)
  }

  @Test
  fun `without pod management service-clients manage and grants manage are invalid_scope as not served`() {
    val contextsOnly = ServedModules(contextLifecycle = true, podManagement = false)
    assertNotServed(contextsOnly, SERVICE_CLIENTS_MANAGE_SCOPE)
    assertNotServed(contextsOnly, GRANTS_MANAGE_SCOPE)
  }

  @Test
  fun `with the modules the same request goes on to the sign-in`() {
    val pod = sempodsTestFactory.newPod(ownerUser = sempodsTestFactory.newOwner())
    val served = injector.getInstance(ServedModules::class.java)

    assertIs<PodAuthorizeResult.Login>(flow(served).authorize(pod.hosted, request(CONTEXTS_MANAGE_SCOPE), session = null))
    assertIs<PodAuthorizeResult.Login>(flow(served).authorize(pod.hosted, request(SERVICE_CLIENTS_MANAGE_SCOPE), session = null))
  }

  private fun assertNotServed(served: ServedModules, scope: String) {
    val pod = sempodsTestFactory.newPod(ownerUser = sempodsTestFactory.newOwner())

    val result = flow(served).authorize(pod.hosted, request(scope), session = null)

    val delivery = assertIs<OAuthErrorDelivery.Redirect>(assertIs<PodAuthorizeResult.Error>(result).delivery)
    assertEquals(OAuthErrorCode.INVALID_SCOPE, delivery.code)
    assertEquals("'$scope' is not served by this pod", delivery.description)
  }
}
