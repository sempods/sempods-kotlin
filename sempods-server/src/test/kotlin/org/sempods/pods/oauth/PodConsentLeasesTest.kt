package org.sempods.pods.oauth

import com.google.inject.Inject
import com.mongodb.client.MongoDatabase
import org.bson.types.ObjectId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.sempods.SempodsStoreTest
import org.sempods.commons.tests.TestUtil.randomId
import org.sempods.pods.mongo.persist.toPodId
import org.sempods.pods.oauth.flows.concurrently
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** One holder at a time for an app on a pod, and what happens when the holder does not come back. */
class PodConsentLeasesTest : SempodsStoreTest() {

  @Inject
  private lateinit var db: MongoDatabase

  private val collection = "test.consentLeases.${randomId()}"
  private val pod = ObjectId().toPodId()
  private val app = "did:web:app.example"

  private fun leases(ttl: Duration = Duration.ofSeconds(30), wait: Duration = Duration.ofSeconds(10)) =
    PodConsentLeases(db, collection, ttl, wait)

  @AfterEach
  fun drop() = db.getCollection(collection).drop()

  @Test
  fun `many at once run one after another`() {
    val leases = leases()
    val inside = AtomicInteger()

    val seen = concurrently(times = 6) {
      leases.holding(pod, app) { inside.incrementAndGet().also { Thread.sleep(5); inside.decrementAndGet() } }
    }

    assertEquals(List(6) { 1 }, seen)
  }

  @Test
  fun `another app and another pod do not wait, and a second holder gives up`() {
    val leases = leases(wait = Duration.ofMillis(60))

    leases.holding(pod, app) {
      assertEquals("ran", leases.holding(pod, "did:web:other.example") { "ran" })
      assertEquals("ran", leases.holding(ObjectId().toPodId(), app) { "ran" })
      assertNull(leases.holding(pod, app) { "ran" })
    }

    assertEquals("ran", leases.holding(pod, app) { "ran" }, "released")
  }

  @Test
  fun `a failed action releases, and a lease nobody released is taken over when it expires`() {
    val leases = leases(ttl = Duration.ofMillis(150))
    assertFailsWith<IllegalStateException> { leases.holding<String>(pod, app) { error("failed") } }

    // A holder that never comes back, as a server that stopped here: the next one waits for the
    // expiry, and no longer.
    val next = leases.holding(pod, app) { checkNotNull(leases.holding(pod, app) { "taken over" }) }
    assertEquals("taken over", next)
  }
}
