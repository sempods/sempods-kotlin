package org.sempods.api.system.admin.pods

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import jakarta.ws.rs.WebApplicationException
import org.bson.types.ObjectId
import org.junit.jupiter.api.Test
import org.sempods.SempodsFacade
import org.sempods.SempodsUriBuilder
import org.sempods.admin.AdminAuthorization
import org.sempods.admin.AdminAuthorizer
import org.sempods.commons.identity.WebIdUriDeriver
import org.sempods.pods.ServedModules
import org.sempods.pods.mongo.persist.PodDao
import org.sempods.pods.mongo.persist.PodDbo
import org.sempods.pods.store.spi.PodGraphStores
import kotlin.test.assertEquals

/**
 * The owner-checked delete when another delete of the same pod removes its row first — the
 * interleaving an HTTP test cannot place: both read the row, and only one removes it. And the pod's
 * store around the create: set up before the row, dropped again when the row is refused.
 */
class AdminPodsEndpointTest {

  private val webIdUriDeriver = WebIdUriDeriver("https://id.example")
  private val owner = webIdUriDeriver.deriveFromEmail("alice@example.org")
  private val podId = ObjectId()
  private val checked = PodDbo(id = podId, name = "alice", owner = owner)

  private val sempodsFacade = mockk<SempodsFacade>()
  private val podDao = mockk<PodDao>()
  private val podGraphStores = mockk<PodGraphStores>(relaxUnitFun = true)

  private val endpoint = AdminPodsEndpoint(
    sempodsFacade = sempodsFacade,
    podDao = podDao,
    podFacade = mockk(),
    webIdUriDeriver = webIdUriDeriver,
    podServiceClientProvisioning = mockk(),
    sempodsUriBuilder = SempodsUriBuilder("https://pods.example"),
    served = ServedModules(contextLifecycle = true, podManagement = true),
    podGraphStores = podGraphStores,
    adminAuthorizer = object : AdminAuthorizer {
      override fun authorize(authorizationHeader: String?) = AdminAuthorization.Authorized("admin")
    },
  )

  private fun delete(): Int = try {
    endpoint.deletePod(authorization = "Bearer admin", pod = "alice", owners = listOf(owner)).status
  } catch (e: WebApplicationException) {
    e.response.status
  }

  @Test
  fun `the delete that removes the row answers 204`() {
    every { podDao.fetchByName("alice") } returns checked
    every { sempodsFacade.deletePod(podId) } returns true

    assertEquals(204, delete())
  }

  @Test
  fun `the delete that finds the row gone answers 404 when no pod holds the name`() {
    every { podDao.fetchByName("alice") } returnsMany listOf(checked, null)
    every { sempodsFacade.deletePod(podId) } returns false

    assertEquals(404, delete())
  }

  @Test
  fun `the delete that finds the row gone answers 412 when a pod was created under the name since`() {
    every { podDao.fetchByName("alice") } returnsMany listOf(checked, PodDbo(id = ObjectId(), name = "alice", owner = owner))
    every { sempodsFacade.deletePod(podId) } returns false

    assertEquals(412, delete())
  }

  @Test
  fun `a refused delete deletes nothing`() {
    every { podDao.fetchByName("alice") } returns checked.copy(owner = webIdUriDeriver.deriveFromEmail("bob@example.org"))

    assertEquals(412, delete())
    verify(exactly = 0) { sempodsFacade.deletePod(any<ObjectId>()) }
  }

  private fun create(): Int = try {
    endpoint.createPod(authorization = "Bearer admin", pod = "alice", body = """{"ownerWebId":"$owner"}""").status
  } catch (e: WebApplicationException) {
    e.response.status
  }

  @Test
  fun `a created pod's store is set up before its row`() {
    every { sempodsFacade.existsPod("alice") } returns false
    every { podDao.insert(name = "alice", owner = owner, id = any(), serviceClientEpoch = null) } returns checked

    assertEquals(201, create())

    verifyOrder {
      podGraphStores.create(match { it.name == "alice" })
      podDao.insert(name = "alice", owner = owner, id = any(), serviceClientEpoch = null)
    }
    verify(exactly = 0) { podGraphStores.drop(any()) }
  }

  @Test
  fun `a row the store refuses drops the pod's store again`() {
    every { sempodsFacade.existsPod("alice") } returns false
    every { podDao.insert(name = "alice", owner = owner, id = any(), serviceClientEpoch = null) } throws IllegalArgumentException("refused")

    assertEquals(400, create())

    verify { podGraphStores.drop(match { it.name == "alice" }) }
  }
}
