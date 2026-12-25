package org.sempods.api.system.admin.pods

import com.mongodb.MongoWriteException
import com.mongodb.ServerAddress
import com.mongodb.WriteError
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import jakarta.ws.rs.WebApplicationException
import org.bson.BsonDocument
import org.bson.types.ObjectId
import org.junit.jupiter.api.Test
import org.sempods.SempodsFacade
import org.sempods.SempodsUriBuilder
import org.sempods.admin.AdminAuthorizerObserver
import org.sempods.admin.AdminAuthorizerObserver.Companion.TEST_ADMIN_SECRET
import org.sempods.admin.AdminAuthorizerTestImpl
import org.sempods.commons.identity.WebIdUriDeriver
import org.sempods.pods.PodWriteBlocks
import org.sempods.pods.ServedModules
import org.sempods.pods.mongo.persist.PodDao
import org.sempods.pods.mongo.persist.PodDbo
import org.sempods.pods.oauth.flows.PodServiceClientProvisioning
import org.sempods.pods.store.spi.PodGraphStores
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * The owner-checked delete when another delete of the same pod removes its row first — the
 * interleaving an HTTP test cannot place: both read the row, and only one removes it. And what the
 * create stages around the row: the pod's store and its management client, set up before the row
 * and gone again when neither the store nor the row could be written, all in the pod's write block.
 */
class AdminPodsEndpointTest {

  private val webIdUriDeriver = WebIdUriDeriver("https://id.example")
  private val owner = webIdUriDeriver.deriveFromEmail("alice@example.org")
  private val podId = ObjectId()
  private val checked = PodDbo(id = podId, name = "alice", owner = owner)

  private val sempodsFacade = mockk<SempodsFacade>()
  private val podDao = mockk<PodDao>()
  private val podGraphStores = mockk<PodGraphStores>(relaxUnitFun = true) {
    every { forPod(any()) } returns null
  }
  private val provisioning = mockk<PodServiceClientProvisioning>(relaxed = true) {
    every { acceptsManagementClient(any()) } returns true
  }

  private val writeBlocks = PodWriteBlocks()

  private val endpoint = AdminPodsEndpoint(
    sempodsFacade = sempodsFacade,
    podDao = podDao,
    podFacade = mockk(),
    webIdUriDeriver = webIdUriDeriver,
    podServiceClientProvisioning = provisioning,
    sempodsUriBuilder = SempodsUriBuilder("https://pods.example"),
    served = ServedModules(contextLifecycle = true, podManagement = true),
    podGraphStores = podGraphStores,
    writeBlocks = writeBlocks,
    adminAuthorizer = AdminAuthorizerTestImpl(AdminAuthorizerObserver.suiteAuthorizer()),
  )

  private fun delete(): Int = try {
    endpoint.deletePod(authorization = "Bearer $TEST_ADMIN_SECRET", pod = "alice", owners = listOf(owner)).status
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

  private fun create(managementClient: String? = null): Int = try {
    val member = managementClient?.let { ""","managementClient":"$it"""" } ?: ""
    endpoint.createPod(authorization = "Bearer $TEST_ADMIN_SECRET", pod = "alice", body = """{"ownerWebId":"$owner"$member}""").status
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
  fun `a create runs in the pod's write block from its existence check on`() {
    val inBlock = mutableListOf<Boolean>()
    every { sempodsFacade.existsPod("alice") } answers { inBlock += writeBlocks.runs("alice"); false }
    every { podGraphStores.create(any()) } answers { inBlock += writeBlocks.runs("alice") }
    every { podDao.insert(name = "alice", owner = owner, id = any(), serviceClientEpoch = null) } returns checked

    assertEquals(201, create())

    assertEquals(listOf(true, true), inBlock)
  }

  @Test
  fun `a create that loses the race on the row answers that the pod exists, and keeps the store`() {
    every { sempodsFacade.existsPod("alice") } returns false
    every { podDao.insert(name = "alice", owner = owner, id = any(), serviceClientEpoch = any()) } throws duplicateKey()

    assertEquals(200, create(managementClient = "did:web:manager.example"))

    verify { provisioning.discardManagement(match { it.ref.name == "alice" }) }
    verify(exactly = 0) { podGraphStores.drop(any()) }
  }

  @Test
  fun `a row the store refuses drops the pod's store again`() {
    every { sempodsFacade.existsPod("alice") } returns false
    every { podDao.insert(name = "alice", owner = owner, id = any(), serviceClientEpoch = null) } throws IllegalArgumentException("refused")
    every { podDao.fetchById(any()) } returns null

    assertEquals(400, create())

    verify { podGraphStores.drop(match { it.name == "alice" }) }
  }

  @Test
  fun `a store that cannot be set up takes back the management client and the store, and writes no row`() {
    every { sempodsFacade.existsPod("alice") } returns false
    every { podGraphStores.create(any()) } throws IllegalStateException("store down")
    every { podDao.fetchByName("alice") } returns null

    assertFailsWith<IllegalStateException> { create(managementClient = "did:web:manager.example") }

    verify { provisioning.discardManagement(match { it.ref.name == "alice" }) }
    verify { podGraphStores.drop(match { it.name == "alice" }) }
    verify(exactly = 0) { podDao.insert(name = any(), owner = any(), id = any(), serviceClientEpoch = any()) }
  }

  @Test
  fun `a name whose store applied records is refused, and nothing is staged or dropped`() {
    every { sempodsFacade.existsPod("alice") } returns false
    every { podGraphStores.forPod(match { it.name == "alice" }) } returns mockk { every { applied() } returns 0L }

    assertEquals(409, create(managementClient = "did:web:manager.example"))

    verify(exactly = 0) { podGraphStores.create(any()) }
    verify(exactly = 0) { podGraphStores.drop(any()) }
    verify(exactly = 0) { provisioning.provisionManagement(any(), any(), any(), any(), any(), any()) }
    verify(exactly = 0) { podDao.insert(name = any(), owner = any(), id = any(), serviceClientEpoch = any()) }
  }

  @Test
  fun `a store that refuses a duplicate key is a failure, not a pod that exists`() {
    every { sempodsFacade.existsPod("alice") } returns false
    every { podGraphStores.create(any()) } throws duplicateKey()
    every { podDao.fetchByName("alice") } returns null

    assertFailsWith<MongoWriteException> { create() }

    verify { podGraphStores.drop(match { it.name == "alice" }) }
    verify(exactly = 0) { podDao.insert(name = any(), owner = any(), id = any(), serviceClientEpoch = any()) }
  }

  @Test
  fun `a store that cannot be set up under a name a pod holds stays`() {
    every { sempodsFacade.existsPod("alice") } returns false
    every { podGraphStores.create(any()) } throws IllegalStateException("store down")
    every { podDao.fetchByName("alice") } returns checked

    assertFailsWith<IllegalStateException> { create() }

    verify(exactly = 0) { podGraphStores.drop(any()) }
  }

  @Test
  fun `a management client that cannot be taken back still lets the store go`() {
    every { sempodsFacade.existsPod("alice") } returns false
    every { podDao.insert(name = "alice", owner = owner, id = any(), serviceClientEpoch = any()) } throws IllegalStateException("insert failed")
    every { podDao.fetchById(any()) } returns null
    every { provisioning.discardManagement(any()) } throws IllegalStateException("discard failed")

    val failure = assertFailsWith<IllegalStateException> { create(managementClient = "did:web:manager.example") }

    assertEquals("insert failed", failure.message)
    assertEquals(listOf("discard failed"), failure.suppressed.map { it.message })
    verify { podGraphStores.drop(match { it.name == "alice" }) }
  }

  @Test
  fun `a create that may have written its row leaves the pod whole`() {
    every { sempodsFacade.existsPod("alice") } returns false
    every { podDao.insert(name = "alice", owner = owner, id = any(), serviceClientEpoch = any()) } throws IllegalStateException("acknowledgement lost")
    every { podDao.fetchById(any()) } returns checked

    assertFailsWith<IllegalStateException> { create(managementClient = "did:web:manager.example") }

    verify(exactly = 0) { provisioning.discardManagement(any()) }
    verify(exactly = 0) { podGraphStores.drop(any()) }
  }

  private fun duplicateKey() = MongoWriteException(WriteError(11000, "duplicate key", BsonDocument()), ServerAddress(), emptySet())
}
