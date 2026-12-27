package org.sempods.pods.grants

import org.sempods.pods.contexts.persist.PodContextDbo
import org.sempods.pods.contexts.persist.PodContextsDao
import org.sempods.pods.grants.persist.PodGrantsDao
import org.sempods.pods.mongo.persist.PodDbo
import org.sempods.pods.oauth.spi.PodAccessToken
import org.sempods.pods.oauth.spi.SERVICE_CLIENT_TYPE
import org.sempods.pods.oauth.serviceclients.persist.PodServiceClientDao
import org.sempods.pods.oauth.serviceclients.persist.PodServiceClientDbo
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bson.types.ObjectId
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Docker-free unit test of slash-delimited reach (`SPS-GRANT-007` (sempods-spec)): what a subtree
 * grant writes and administers, and how it expands over the registered contexts, including the
 * sibling-prefix isolation rule that a raw `startsWith` would violate (`tasks#write**` must not reach
 * `tasks-private`).
 */
class PodContextPermissionResolverTest {

  private val podId = ObjectId()
  private val podBaseUrl = "https://pods.test/mypod/"

  private val validator = PodScopeValidator()
  private val contextsDao = mockk<PodContextsDao>()
  private val grantsDao = mockk<PodGrantsDao>(relaxed = true)
  private val serviceClientDao = mockk<PodServiceClientDao>(relaxed = true)
  private val resolver = PodContextPermissionResolver(contextsDao, grantsDao, serviceClientDao, validator)

  private val podDbo = mockk<PodDbo> { every { id } returns podId }

  private fun ctx(path: String) = "${podBaseUrl}$path"
  private fun registered(vararg paths: String) {
    every { contextsDao.fetchByPod(podId) } returns paths.map {
      PodContextDbo(podId = podId, contextUri = ctx(it), label = null, description = null, createdBy = null)
    }
  }

  // --- writesContext, and what manage reaches ----------------------------------------------

  /** Whether a `manage**` grant among [scopes] reaches [contextUri], as [PodManageReach] asks over the grants [PodContextPermissionResolver.parse] validates. */
  private fun manages(scopes: Set<String>, podBaseUrl: String, contextUri: URI): Boolean =
    ManageReach(GrantReach(podBaseUrl), resolver.parse(scopes, podBaseUrl).filter { it.permission.administers }).covers(contextUri.toString())

  @Test
  fun `write** writes its anchor and slash-delimited descendants, and administers nothing`() {
    val scopes = setOf("${ctx("tasks")}#write**")
    assertTrue(resolver.writesContext(scopes, podBaseUrl, URI(ctx("tasks"))))
    assertTrue(resolver.writesContext(scopes, podBaseUrl, URI(ctx("tasks/today"))))
    assertFalse(manages(scopes, podBaseUrl, URI(ctx("tasks"))))
  }

  @Test
  fun `manage administers its anchor and descendants, and writes nothing`() {
    val scopes = setOf("${ctx("tasks")}#manage**")
    assertTrue(manages(scopes, podBaseUrl, URI(ctx("tasks"))))
    assertTrue(manages(scopes, podBaseUrl, URI(ctx("tasks/today"))))
    assertFalse(resolver.writesContext(scopes, podBaseUrl, URI(ctx("tasks"))), "manage reaches no data")
  }

  @Test
  fun `a plain write reaches its own context and no child of it`() {
    val scopes = setOf("${ctx("tasks")}#write")
    assertTrue(resolver.writesContext(scopes, podBaseUrl, URI(ctx("tasks"))))
    assertFalse(resolver.writesContext(scopes, podBaseUrl, URI(ctx("tasks/today"))))
    assertFalse(manages(scopes, podBaseUrl, URI(ctx("tasks"))))
    assertFalse(manages(emptySet(), podBaseUrl, URI(ctx("tasks"))))
  }

  @Test
  fun `manage on the context namespace administers every context, and nothing above it reaches anything`() {
    val namespace = "${podBaseUrl.trimEnd('/')}/_system/contexts"
    assertTrue(manages(setOf("$namespace#manage**"), podBaseUrl, URI("$namespace/notes")))
    assertTrue(manages(setOf("$namespace#manage**"), podBaseUrl, URI(ctx("tasks"))), "an older shape too")
    // The end-to-end half of the validator rule: reach is decided by routing every scope string
    // through `PodScopeValidator`, so a wildcard that somehow got persisted — an older row, a hand
    // edit — still cannot act. The rule is enforced where it is read, not only where it is written.
    assertFalse(resolver.writesContext(setOf("$namespace#write**"), podBaseUrl, URI(ctx("tasks"))))
    for (root in listOf("${podBaseUrl.trimEnd('/')}/_system", podBaseUrl.trimEnd('/'))) {
      for (permission in listOf("manage**", "write**")) {
        assertFalse(
          manages(setOf("$root#$permission"), podBaseUrl, URI(ctx("tasks"))) ||
            resolver.writesContext(setOf("$root#$permission"), podBaseUrl, URI(ctx("tasks"))),
          "'$root#$permission' must not reach an ordinary context",
        )
      }
    }
  }

  @Test
  fun `a subtree grant does not cross a sibling-prefix boundary`() {
    assertFalse(resolver.writesContext(setOf("${ctx("tasks")}#write**"), podBaseUrl, URI(ctx("tasks-private"))))
    assertFalse(manages(setOf("${ctx("tasks")}#manage**"), podBaseUrl, URI(ctx("tasks-private"))))
  }

  // --- expandSubtrees ---------------------------------------------------------------------

  @Test
  fun `no subtree grant returns input unchanged without a DAO round-trip`() {
    val scopes = setOf("${ctx("tasks")}#write", "public-read")
    val result = resolver.expandSubtrees(scopes, podId, podBaseUrl)
    assertEquals(scopes, result)
    verify(exactly = 0) { contextsDao.fetchByPod(any()) }
  }

  @Test
  fun `each subtree grant expands over the registered descendants to what it allows`() {
    registered("tasks", "tasks/today", "tasks-private", "notes", "notes/work", "archive", "archive/2025")
    val result = resolver.expandSubtrees(
      setOf("${ctx("tasks")}#write**", "${ctx("notes")}#manage**", "${ctx("archive")}#read**"),
      podId,
      podBaseUrl,
    )

    for (path in listOf("tasks", "tasks/today")) {
      assertTrue("${ctx(path)}#write" in result, "write** writes $path")
      assertFalse("${ctx(path)}#read" in result || "${ctx(path)}#manage**" in result, "write** neither reads nor administers $path")
    }
    for (path in listOf("notes", "notes/work")) {
      assertTrue("${ctx(path)}#manage**" in result)
      assertFalse("${ctx(path)}#read" in result || "${ctx(path)}#write" in result, "manage reaches no data on $path")
    }
    assertTrue("${ctx("archive/2025")}#read" in result)
    assertFalse("${ctx("archive/2025")}#write" in result)
    assertTrue(result.none { it.startsWith(ctx("tasks-private")) }, "tasks-private must stay out")
  }

  @Test
  fun `a subtree grant without matching registered contexts returns input unchanged`() {
    registered("notes", "notes/pinned")
    val scopes = setOf("${ctx("tasks")}#write**")
    assertEquals(scopes, resolver.expandSubtrees(scopes, podId, podBaseUrl))
  }

  // --- describeEffectivePermissions ------------------------------------------------------

  @Test
  fun `readable, writable and manageable are reported independently`() {
    registered("notes", "notes/work", "diary")
    val raw = setOf("${ctx("notes")}#manage**", "${ctx("diary")}#read")
    val effective = resolver.describeEffectivePermissions(
      effectiveScopes = resolver.expandSubtrees(raw, podId, podBaseUrl),
      rawScopes = raw,
      visibleContexts = setOf(URI(ctx("diary"))),
      podBaseUrl = podBaseUrl,
    )

    assertEquals(listOf(ctx("diary"), ctx("notes"), ctx("notes/work")), effective.byContext.keys.toList())
    assertEquals(ContextPermissionEntry(ctx("notes/work"), listOf("manage"), ContextPermissionSource.MANAGE), effective.byContext[ctx("notes/work")])
    assertEquals(ContextPermissionEntry(ctx("diary"), listOf("read"), ContextPermissionSource.GRANT), effective.byContext[ctx("diary")])
    assertEquals(emptyList(), effective.writableContexts)
  }

  @Test
  fun `the owner's registry authority is reported as manage alone`() {
    val effective = resolver.describeEffectivePermissions(
      effectiveScopes = emptySet(),
      rawScopes = emptySet(),
      visibleContexts = emptySet(),
      podBaseUrl = podBaseUrl,
      registryContexts = listOf(ctx("notes"), ctx("diary")),
    )

    assertEquals(listOf(ctx("diary"), ctx("notes")), effective.byContext.keys.toList())
    effective.byContext.values.forEach {
      assertEquals(listOf("manage"), it.permissions, "no read or write is implied: ${it.contextUri}")
      assertEquals(ContextPermissionSource.OWNER, it.source)
    }
    assertEquals(emptyList(), effective.writableContexts)
  }

  // --- resolve: one entry, the token's grant type names the recipient ---------------------

  @Test
  fun `a service token and a user token of the same client read different stores, once each`() {
    // The grant type decides, never the `client_id`: one registration may later carry both kinds
    // of access (#325), and a person's delegation must not leak into the service's tokens.
    registered()
    every { serviceClientDao.findByClientId(podId, "svc:notes") } returns PodServiceClientDbo(
      id = ObjectId(),
      podId = podId,
      clientId = "svc:notes",
      secretHash = "hash",
      scopes = setOf("${ctx("service")}#read"),
    )
    every { grantsDao.fetchGrantStrings(podId, "svc:notes", listOf("https://id.test/e/person")) } returns
      setOf("${ctx("person")}#read")

    val asService = resolver.resolve(podId, token(sub = null, clientType = SERVICE_CLIENT_TYPE), podBaseUrl)
    val asPerson = resolver.resolve(podId, token(sub = "https://id.test/e/person", clientType = null), podBaseUrl)

    assertEquals(setOf(URI(ctx("service"))), asService.contexts)
    assertEquals(setOf(URI(ctx("person"))), asPerson.contexts)
    verify(exactly = 1) { serviceClientDao.findByClientId(podId, "svc:notes") }
    verify(exactly = 1) { grantsDao.fetchGrantStrings(podId, "svc:notes", listOf("https://id.test/e/person")) }
  }

  @Test
  fun `a service token whose registration is gone resolves nothing`() {
    every { serviceClientDao.findByClientId(podId, "svc:notes") } returns null

    val resolved = resolver.resolve(podId, token(sub = null, clientType = SERVICE_CLIENT_TYPE), podBaseUrl)

    assertEquals(emptySet(), resolved.contexts)
  }

  private fun token(sub: String?, clientType: String?) = PodAccessToken(
    clientId = "svc:notes",
    sub = sub,
    clientType = clientType,
    scopeValues = emptySet(),
    jti = null,
    issuedAt = null,
  )
}
