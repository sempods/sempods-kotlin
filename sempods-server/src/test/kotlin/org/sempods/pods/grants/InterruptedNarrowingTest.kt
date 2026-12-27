package org.sempods.pods.grants

import com.google.inject.Inject
import io.mockk.every
import io.mockk.spyk
import org.junit.jupiter.api.Test
import org.sempods.SempodsIntegrationTest
import org.sempods.commons.identity.WebIdUriDeriver
import org.sempods.commons.tests.TestUtil.randomId
import org.sempods.pods.contexts.persist.PodContextsDao
import org.sempods.pods.grants.persist.PodGrantsDao
import org.sempods.pods.grants.persist.PodWebIdGrantsDao
import org.sempods.pods.mongo.persist.toHostedPod
import org.sempods.pods.oauth.PodRefreshTokenStore
import org.sempods.pods.oauth.serviceclients.PodServiceClientStore
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * A narrowing that dies between its two writes, which no HTTP request can arrange: the narrower
 * grant is written before the wider one goes, so the app keeps what it held, and running the
 * narrowing again, as sending a withdrawal again does, finishes it.
 */
class InterruptedNarrowingTest : SempodsIntegrationTest() {

  @Inject
  private lateinit var podGrantsDao: PodGrantsDao

  @Inject
  private lateinit var podGrantsFacade: PodGrantsFacade

  @Test
  fun `a narrowing that dies after its first write leaves the app what it held, and running it again finishes it`() {
    val pod = sempodsTestFactory.newPod()
    val hosted = pod.toHostedPod(sempodsUriBuilder)
    val notes = sempodsUriBuilder.buildContext(pod.name, "notes")
    podFacade.createContext(podName = pod.name, contextUri = notes, public = false, label = null, description = null)
    val bob = "https://id.test/${randomId()}"
    podGrantsFacade.addWebIdGrants(hosted, bob, listOf("$notes#read"), grantedBy = pod.owner)
    // What Bob's app holds once Bob was narrowed from `read**` to `read`, before the cascade ran.
    mintScopedToken(pod.name, listOf("$notes#read**"), webId = bob)
    fun delegated() = podGrantsDao.fetchGrantStrings(checkNotNull(pod.id), APP, listOf(bob))

    assertFailsWith<IllegalStateException> { narrowingWith(stoppingAtSecondWrite()).narrowDelegationsOn(hosted, setOf(bob), notes.toString()) }
    assertEquals(setOf("$notes#read**", "$notes#read"), delegated(), "the app keeps what it held, and the read it is left with")

    podGrantsFacade.narrowDelegationsOn(hosted, setOf(bob), notes.toString())

    assertEquals(setOf("$notes#read"), delegated())
  }

  /** [podGrantsDao], where the second write of either kind fails: the pod stopping between two writes. */
  private fun stoppingAtSecondWrite(): PodGrantsDao {
    var writes = 0
    fun write() = check(++writes != 2) { "the pod stopped" }
    val stopping = spyk(podGrantsDao)
    every { stopping.addGrants(any(), any(), any(), any(), any(), any()) } answers {
      write()
      callOriginal()
    }
    every { stopping.deleteGrants(any(), any(), any(), any()) } answers {
      write()
      callOriginal()
    }
    return stopping
  }

  /** A facade like the one the server runs, writing app grants through [dao]. */
  private fun narrowingWith(dao: PodGrantsDao) = PodGrantsFacade(
    podWebIdGrantsDao = injector.getInstance(PodWebIdGrantsDao::class.java),
    podGrantsDao = dao,
    podContextsDao = injector.getInstance(PodContextsDao::class.java),
    podServiceClientStore = injector.getInstance(PodServiceClientStore::class.java),
    podScopeValidator = injector.getInstance(PodScopeValidator::class.java),
    podContextPermissionResolver = injector.getInstance(PodContextPermissionResolver::class.java),
    refreshTokenStore = injector.getInstance(PodRefreshTokenStore::class.java),
    webIdUriDeriver = injector.getInstance(WebIdUriDeriver::class.java),
  )

  private companion object {
    /** The client [mintScopedToken] delegates to. */
    const val APP = "did:web:test.example"
  }
}
