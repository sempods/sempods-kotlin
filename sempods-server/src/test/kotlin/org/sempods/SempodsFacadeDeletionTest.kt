package org.sempods

import com.google.inject.Provider
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bson.types.ObjectId
import org.junit.jupiter.api.Test
import org.sempods.pods.InMemoryPodRepository
import org.sempods.pods.JournaledStores
import org.sempods.pods.PodRepositoryCache
import org.sempods.pods.PodWriteBlocks
import org.sempods.pods.mongo.persist.PodDao
import org.sempods.pods.mongo.persist.PodDbo
import org.sempods.pods.journal.PodJournal
import org.sempods.pods.mongo.persist.RdfResourceBackupDao
import org.sempods.pods.mongo.persist.toPodId
import org.sempods.pods.oauth.PodRefreshTokenStore
import org.sempods.pods.store.impls.memory.InMemoryPodGraphStores
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.pods.store.spi.PodGraphStores
import org.sempods.spec.PodRef
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * [SempodsFacade.deletePod] against reads that run while it deletes — the interleavings an
 * integration test cannot place. The facade and the repository cache are the real ones; the stores
 * behind them are mocks holding one pod row.
 */
class SempodsFacadeDeletionTest {

  private val owner = "https://id.example/e/" + "0".repeat(64)
  private val checked = PodDbo(id = ObjectId(), name = "alice", owner = owner)
  private val checkedId = checkNotNull(checked.id)

  /** The row the name resolves to now. */
  private var row: PodDbo? = checked

  private val podDao = mockk<PodDao>(relaxed = true) {
    every { fetchByName("alice") } answers { row }
    every { fetchById(any()) } answers { row?.takeIf { it.id == firstArg() } }
    every { delete(any()) } answers { (row?.id == firstArg<ObjectId>()).also { if (it) row = null } }
  }
  private val refreshTokenStore = mockk<PodRefreshTokenStore>(relaxed = true)
  private val backupDao = mockk<RdfResourceBackupDao>(relaxed = true)

  private val journal = mockk<PodJournal>(relaxed = true)

  private lateinit var cache: PodRepositoryCache

  /** The deployment's binding: the in-memory one until a test binds another. */
  private var stores: () -> PodGraphStores = { InMemoryPodGraphStores(cache) }

  private val writeBlocks = PodWriteBlocks()

  private val facade = SempodsFacade(
    podDao = podDao,
    backupDao = backupDao,
    podJournal = journal,
    podMediaDao = mockk(relaxed = true),
    podContextsDao = mockk(relaxed = true),
    podGrantsDao = mockk(relaxed = true),
    podWebIdGrantsDao = mockk(relaxed = true),
    refreshTokenStore = refreshTokenStore,
    consentDecisionStore = mockk(relaxed = true),
    signOutStore = mockk(relaxed = true),
    dynamicClientRegistrationDao = mockk(relaxed = true),
    podServiceClientStore = mockk(relaxed = true),
    podServiceAuditLogDao = mockk(relaxed = true),
    podRepositoryCacheProvider = Provider { cache },
    journaledStoresProvider = Provider {
      JournaledStores(
        stores = stores(),
        sempodsFacade = facadeOf(),
        journal = journal,
        writer = mockk(relaxed = true),
        writeBlocks = writeBlocks,
      )
    },
    sempodsUriBuilder = SempodsUriBuilder("https://pods.example"),
    writeBlocks = writeBlocks,
  ).also {
    cache = PodRepositoryCache(
      sempodsFacade = it,
      rdfResourceBackupDao = backupDao,
      podDao = podDao,
      podJournal = journal,
      journalWriter = mockk(relaxed = true),
      restartBase = mockk(relaxed = true),
    )
  }

  /** The facade under test, for the stores it reaches through its provider. */
  private fun facadeOf(): SempodsFacade = facade

  private fun PodGraphStore?.id() = (assertNotNull(this) as InMemoryPodRepository).podId

  @Test
  fun `the delete drops the pod's store while its row is there`() {
    facade.deletePod(checkedId)

    verify { backupDao.deleteByPod(checkedId) }
    verify { journal.deleteByPod(checkedId.toPodId()) }
  }

  @Test
  fun `the backup rows go by the pod's id whatever store the deployment binds`() {
    val dropped = mutableListOf<PodRef>()
    stores = {
      object : PodGraphStores {
        override fun forPod(pod: PodRef): PodGraphStore? = null
        override fun create(pod: PodRef) = Unit
        override fun drop(pod: PodRef) {
          dropped += pod
        }
      }
    }

    facade.deletePod(checkedId)

    assertEquals(listOf("alice"), dropped.map { it.name })
    verify { backupDao.deleteByPod(checkedId) }
    verify { journal.deleteByPod(checkedId.toPodId()) }
  }

  @Test
  fun `a delete by a name no pod has drops the store that applied records, and no other`() {
    row = null
    val dropped = mutableListOf<String>()
    stores = {
      object : PodGraphStores {
        override fun forPod(pod: PodRef): PodGraphStore = mockk { every { applied() } returns if (pod.name == "left") 3L else null }
        override fun create(pod: PodRef) = Unit
        override fun drop(pod: PodRef) {
          dropped += pod.name
        }
      }
    }
    every { podDao.fetchByName(any()) } returns null

    listOf("left", "empty", "../no-pod-name").forEach(facade::deletePod)

    assertEquals(listOf("left"), dropped)
  }

  @Test
  fun `the store is dropped in the pod's write block, so a store that resolves the pod by name finds this one`() {
    val inBlock = mutableListOf<Boolean>()
    stores = {
      object : PodGraphStores {
        override fun forPod(pod: PodRef): PodGraphStore? = null
        override fun create(pod: PodRef) = Unit
        override fun drop(pod: PodRef) {
          inBlock += writeBlocks.runs(pod.name)
        }
      }
    }

    facade.deletePod(checkedId)

    assertEquals(listOf(true), inBlock)
  }

  @Test
  fun `the delete waits for a write running in the pod's write block`() {
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    val write = thread { writeBlocks.run("alice") { entered.countDown(); release.await() } }
    entered.await()

    val delete = thread { facade.deletePod(checkedId) }
    delete.join(200)
    assertTrue(delete.isAlive, "the delete started while the write ran")
    assertNotNull(row, "the row is still there")

    release.countDown()
    delete.join(10_000)
    write.join(10_000)
    assertFalse(delete.isAlive)
    assertNull(row, "the delete ran once the write was done")
  }

  @Test
  fun `a delete by name evicts nothing while a write runs in the pod's write block`() {
    val repository = assertNotNull(cache.get("alice"))
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    val write = thread { writeBlocks.run("alice") { entered.countDown(); release.await() } }
    entered.await()

    val delete = thread { facade.deletePod("alice") }
    delete.join(200)
    assertTrue(delete.isAlive, "the delete started while the write ran")
    assertSame(repository, cache.get("alice"), "the write's repository is still the cached one")

    release.countDown()
    delete.join(10_000)
    write.join(10_000)
    assertFalse(delete.isAlive)
    assertNull(row, "the delete ran once the write was done")
  }

  @Test
  fun `a repository loaded while the pod is deleted does not outlive the delete`() {
    // A read arriving after the first eviction, while the row still resolves.
    var loadedDuring: PodGraphStore? = null
    every { refreshTokenStore.deleteByPod(any()) } answers { loadedDuring = cache.get("alice"); 0L }

    facade.deletePod(checkedId)
    assertEquals(checkedId.toPodId(), loadedDuring.id(), "the read loaded the pod being deleted")

    val recreated = PodDbo(id = ObjectId(), name = "alice", owner = owner)
    row = recreated
    assertEquals(checkNotNull(recreated.id).toPodId(), cache.get("alice").id(), "the pod created later gets its own repository")
  }

  @Test
  fun `a lookup that read the row before the delete does not cache its id after it`() {
    // The lookup reads the row, and the whole delete runs before its result is cached.
    every { podDao.fetchByName("alice") } answers {
      val read = row
      every { podDao.fetchByName("alice") } answers { row }
      facade.deletePod(checkedId)
      read
    }

    assertEquals(checkedId, facade.getPodId("alice"), "the lookup answers what it read")
    assertEquals(null, facade.getPodId("alice"), "the next one reads again and finds no pod")
    // The lookup, the delete's own one while it drops the pod's store, and the next lookup.
    verify(exactly = 3) { podDao.fetchByName("alice") }
  }
}
