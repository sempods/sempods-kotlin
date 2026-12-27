package org.sempods.api.pod.system.contexts

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import jakarta.ws.rs.WebApplicationException
import org.bson.types.ObjectId
import org.junit.jupiter.api.Test
import org.sempods.SempodsConfig
import org.sempods.api.PodBearerRoutes
import org.sempods.api.pod.resources.WriteConditions
import org.sempods.pods.PodFacade
import org.sempods.pods.contexts.persist.PodContextDbo
import org.sempods.pods.grants.ManageReach
import org.sempods.pods.grants.PodManageReach
import org.sempods.pods.grants.SempodsCredentials
import org.sempods.spec.PodRef
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * What a `PUT` does when another request changes the context between its lookup and its write. The
 * HTTP tests cannot place a request in that gap, so the store and the grants are stood in for here.
 */
class PodContextLifecycleRoutesTest {

  private val notes = "https://pod.test/alice/_system/contexts/notes"
  private val manager = SempodsCredentials(
    pod = PodRef(uri = URI("https://pod.test/alice"), name = "alice", owner = "https://id.test/owner"),
    restrictedContexts = emptySet(),
    oauthClientId = "notes-app",
    oauthScopes = setOf("$notes#manage**"),
    tokenSub = "https://id.test/owner",
  )

  @Test
  fun `a write decided again after a deletion asks for the caller's authority again`() {
    val podFacade = mockk<PodFacade>()
    val stored = PodContextDbo(
      id = ObjectId(),
      podId = ObjectId(),
      contextUri = notes,
      label = "Notes",
      description = null,
      createdBy = "https://id.test/owner",
    )
    // The first lookup finds the context, and a deletion removes it before the replacement lands.
    every { podFacade.findContext("alice", any()) } returnsMany listOf(stored, null)
    every { podFacade.replaceContext(any(), any(), any(), any()) } returns null
    // The deletion also took the grant anchored at the context.
    val manageReach = mockk<PodManageReach> {
      every { of(any(), any()) } returnsMany listOf(reaching(true), reaching(false))
    }
    val bearerRoutes = mockk<PodBearerRoutes> {
      every { fetchPodOrThrow("alice") } returns mockk()
      every { hosted(any()) } returns mockk()
    }
    val routes = PodContextLifecycleRoutes(
      podFacade = podFacade,
      contextRemoval = mockk(),
      manageReach = manageReach,
      ownerAuthority = mockk(),
      bearerRoutes = bearerRoutes,
      config = mockk<SempodsConfig> { every { apiBaseUrl } returns "https://pod.test/" },
    )

    val refused = assertFailsWith<WebApplicationException> {
      routes.put(
        pod = "alice",
        contextPath = "notes",
        label = "Notes",
        description = null,
        public = true,
        accept = "application/ld+json",
        conditions = WriteConditions(ifMatch = null, ifNoneMatch = null),
      ) { manager }
    }

    assertEquals(403, refused.response.status)
    verify(exactly = 0) { podFacade.registerContext(any(), any(), any(), any(), any(), any()) }
  }

  private fun reaching(covers: Boolean): ManageReach = mockk { every { covers(any()) } returns covers }
}
