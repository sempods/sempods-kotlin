package org.sempods.pods

import org.junit.jupiter.api.Test
import org.sempods.api.pod.system.auth.buildAuthorizationServerMetadata
import org.sempods.api.pod.system.auth.buildProtectedResourceMetadata
import org.sempods.pods.grants.CONTEXTS_MANAGE_SCOPE
import org.sempods.pods.grants.ContextPermissionEntry
import org.sempods.pods.grants.ContextPermissionSource
import org.sempods.pods.grants.EffectiveContextPermissions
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
  fun `with both modules every privileged scope is offered`() {
    assertEquals(setOf(SERVICE_CLIENTS_MANAGE_SCOPE, CONTEXTS_MANAGE_SCOPE), both.requestablePrivilegedScopes)
    assertEquals(setOf(CONTEXTS_MANAGE_SCOPE, GRANTS_MANAGE_SCOPE), both.serviceManagementScopes)
    assertEquals(setOf(SERVICE_CLIENTS_MANAGE_SCOPE, CONTEXTS_MANAGE_SCOPE, GRANTS_MANAGE_SCOPE), both.servedPrivilegedScopes)
    assertTrue(CONTEXTS_MANAGE_SCOPE in both.scopesSupported && SERVICE_CLIENTS_MANAGE_SCOPE in both.scopesSupported)
  }

  @Test
  fun `without context management contexts manage is neither requestable nor part of the management authority`() {
    assertEquals(setOf(SERVICE_CLIENTS_MANAGE_SCOPE), managementOnly.requestablePrivilegedScopes)
    assertEquals(setOf(GRANTS_MANAGE_SCOPE), managementOnly.serviceManagementScopes)
    assertFalse(CONTEXTS_MANAGE_SCOPE in managementOnly.scopesSupported)
    assertTrue(SERVICE_CLIENTS_MANAGE_SCOPE in managementOnly.scopesSupported, "the other privileged scope stays")
  }

  @Test
  fun `without pod management no service manages the pod, and the owner's first context stays reachable`() {
    assertEquals(setOf(CONTEXTS_MANAGE_SCOPE), contextsOnly.requestablePrivilegedScopes, "the owner's own short authority")
    assertEquals(emptySet(), contextsOnly.serviceManagementScopes)
    assertEquals(setOf(CONTEXTS_MANAGE_SCOPE), contextsOnly.servedPrivilegedScopes)
    assertFalse(SERVICE_CLIENTS_MANAGE_SCOPE in contextsOnly.scopesSupported)
  }

  @Test
  fun `without either module no privileged scope is served`() {
    assertEquals(emptySet(), neither.servedPrivilegedScopes)
    assertTrue(neither.scopesSupported.none { it in setOf(SERVICE_CLIENTS_MANAGE_SCOPE, CONTEXTS_MANAGE_SCOPE, GRANTS_MANAGE_SCOPE) })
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
    for (served in listOf(managementOnly, neither)) {
      for (document in listOf(authorizationServer(served), protectedResource(served))) {
        assertFalse(CONTEXTS_MANAGE_SCOPE in (document["scopes_supported"] as List<*>), document.toString())
      }
    }
    for (document in listOf(authorizationServer(both), protectedResource(both))) {
      assertTrue(CONTEXTS_MANAGE_SCOPE in (document["scopes_supported"] as List<*>), document.toString())
    }
  }

  @Test
  fun `without context management no representation reports manage, and a manage grant still reads and writes`() {
    val notes = "https://pods.example/alice/_system/contexts/notes"
    val resolved = EffectiveContextPermissions(
      byContext = mapOf(notes to ContextPermissionEntry(notes, listOf("read", "write", "manage"), ContextPermissionSource.MANAGE)),
      writableContexts = listOf(notes),
    )

    assertEquals(resolved, both.shown(resolved))
    val shown = managementOnly.shown(resolved)
    assertEquals(ContextPermissionEntry(notes, listOf("read", "write"), ContextPermissionSource.MANAGE), shown.byContext[notes])
    assertEquals(listOf(notes), shown.writableContexts)
  }
}
