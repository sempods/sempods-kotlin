package org.sempods.pods

import org.junit.jupiter.api.Test
import org.sempods.api.pod.system.auth.PodAuthorizationDetailsMessages
import org.sempods.api.pod.system.auth.buildAuthorizationServerMetadata
import org.sempods.api.pod.system.auth.buildProtectedResourceMetadata
import org.sempods.pods.grants.CONTEXTS_MANAGE_SCOPE
import org.sempods.pods.grants.GRANTS_MANAGE_SCOPE
import org.sempods.pods.grants.SERVICE_CLIENTS_MANAGE_SCOPE
import org.sempods.pods.mongo.persist.PodDbo
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What a pod offers with each combination of the context-management and pod-management modules.
 *
 * All four, as [ServedModules] derives them: the scopes a request may name, what a service's
 * management authority carries, the two metadata documents, and the permissions every registry
 * representation reports. Over HTTP the suite runs both modules, and `testCore` neither
 * (`PodCoreCompositionHttpTest`); a pod with exactly one of them is pinned here alone.
 */
class ServedModulesTest {

  private val both = ServedModules(contextLifecycle = true, podManagement = true)

  private val contextsOnly = ServedModules(contextLifecycle = true, podManagement = false)

  private val managementOnly = ServedModules(contextLifecycle = false, podManagement = true)

  private val neither = ServedModules(contextLifecycle = false, podManagement = false)

  private val pod = PodDbo(name = "alice", owner = "https://id.example/alice")

  @Test
  fun `an app may ask for service management alone, and a managing service holds the other two`() {
    assertEquals(setOf(SERVICE_CLIENTS_MANAGE_SCOPE), both.requestablePrivilegedScopes)
    assertEquals(setOf(CONTEXTS_MANAGE_SCOPE, GRANTS_MANAGE_SCOPE), both.serviceManagementScopes)
    assertEquals(setOf(SERVICE_CLIENTS_MANAGE_SCOPE, CONTEXTS_MANAGE_SCOPE, GRANTS_MANAGE_SCOPE), both.servedPrivilegedScopes)
    assertTrue(SERVICE_CLIENTS_MANAGE_SCOPE in both.scopesSupported)
    assertFalse(CONTEXTS_MANAGE_SCOPE in both.scopesSupported, "an app asks for manage** on the namespace instead")
  }

  @Test
  fun `without context management contexts manage is no part of the management authority`() {
    assertEquals(setOf(SERVICE_CLIENTS_MANAGE_SCOPE), managementOnly.requestablePrivilegedScopes)
    assertEquals(setOf(GRANTS_MANAGE_SCOPE), managementOnly.serviceManagementScopes)
    assertTrue(SERVICE_CLIENTS_MANAGE_SCOPE in managementOnly.scopesSupported)
  }

  @Test
  fun `without pod management no privileged scope is served`() {
    for (served in listOf(contextsOnly, neither)) {
      assertEquals(emptySet(), served.servedPrivilegedScopes)
      assertTrue(served.scopesSupported.none { it in setOf(SERVICE_CLIENTS_MANAGE_SCOPE, CONTEXTS_MANAGE_SCOPE, GRANTS_MANAGE_SCOPE) })
    }
  }

  @Test
  fun `an authority carries what its owner approved, as far as the deployment still serves it`() {
    val approvedWithoutContexts = setOf(GRANTS_MANAGE_SCOPE)
    val approvedWithBoth = setOf(CONTEXTS_MANAGE_SCOPE, GRANTS_MANAGE_SCOPE)

    assertEquals(setOf(GRANTS_MANAGE_SCOPE), both.managementScopes(approvedWithoutContexts), "a module installed later adds nothing")
    assertEquals(setOf(GRANTS_MANAGE_SCOPE), managementOnly.managementScopes(approvedWithBoth), "a module removed takes its scope along")
    assertEquals(emptySet(), contextsOnly.managementScopes(approvedWithBoth), "no authority without pod management")
  }

  @Test
  fun `the metadata documents follow the modules`() {
    fun authorizationServer(served: ServedModules) =
      buildAuthorizationServerMetadata(pod, "https://pods.example/", served).entity as Map<*, *>
    fun protectedResource(served: ServedModules) =
      buildProtectedResourceMetadata(pod, "https://pods.example/", publicContextsCount = 0, served = served).entity as Map<*, *>

    assertEquals(listOf(CONTEXTS_MANAGE_SCOPE, GRANTS_MANAGE_SCOPE), authorizationServer(both)["sempods_service_management_scopes"])
    assertEquals(listOf(GRANTS_MANAGE_SCOPE), authorizationServer(managementOnly)["sempods_service_management_scopes"])
    assertNull(authorizationServer(contextsOnly)["sempods_service_management_scopes"], "no member: no such authority")
    for (served in listOf(contextsOnly, neither)) {
      for (document in listOf(authorizationServer(served), protectedResource(served))) {
        assertFalse(SERVICE_CLIENTS_MANAGE_SCOPE in (document["scopes_supported"] as List<*>), document.toString())
      }
    }
    // Every pod reads `manage**`, so an app may ask for it whichever modules serve what it is for.
    for (served in listOf(both, managementOnly, contextsOnly, neither)) {
      assertEquals(listOf(PodAuthorizationDetailsMessages.TYPE), authorizationServer(served)["authorization_details_types_supported"])
      for (document in listOf(authorizationServer(served), protectedResource(served))) {
        assertFalse(CONTEXTS_MANAGE_SCOPE in (document["scopes_supported"] as List<*>), document.toString())
      }
    }
  }
}
