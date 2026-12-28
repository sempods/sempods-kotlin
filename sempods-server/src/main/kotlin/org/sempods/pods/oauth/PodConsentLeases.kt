package org.sempods.pods.oauth

import com.google.inject.Inject
import com.mongodb.ErrorCategory
import com.mongodb.MongoWriteException
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Filters
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import com.mongodb.client.model.UpdateOptions
import com.mongodb.client.model.Updates
import org.sempods.SempodsCollections
import org.sempods.pods.PodId
import org.sempods.pods.mongo.persist.objectId
import java.time.Duration
import java.time.Instant
import java.util.Date
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * One consent submission at a time for an app on a pod, across the server's replicas.
 *
 * A consent reads the app's grants, decides whether it widens administration, writes the grants and
 * records the answer, in several updates without a transaction. Two of them interleaved could leave
 * the union of two ordinary selections, or miss that a connection has to end (`SPS-AUTH-082`). A
 * submission waits for the one before it instead.
 *
 * The lease expires after [ttl], so a server that died while holding it blocks the app for that long
 * at most. A submission takes milliseconds, and one that outlives its lease loses the guarantee.
 *
 * It holds consents apart from each other and from nothing else: a cascade or a manager's disconnect
 * writes beside them, and each side checks again after its write.
 *
 * @param wait how long a submission waits for another before it gives up.
 */
class PodConsentLeases internal constructor(
  db: MongoDatabase,
  collectionName: String,
  private val ttl: Duration = Duration.ofSeconds(30),
  private val wait: Duration = Duration.ofSeconds(10),
) {

  @Inject
  internal constructor(db: MongoDatabase) : this(db, SempodsCollections.OAUTH_CONSENT_LEASES)

  private val leases = db.getCollection(collectionName).also {
    it.createIndex(Indexes.ascending(FIELD_EXPIRES_AT), IndexOptions().expireAfter(0, TimeUnit.SECONDS))
  }

  /** Runs [action] while no other consent for [clientId] on [pod] runs, or answers `null` without running it. */
  internal fun <T : Any> holding(pod: PodId, clientId: String, action: () -> T): T? {
    val id = "${pod.objectId().toHexString()} $clientId"
    val holder = UUID.randomUUID().toString()
    val deadline = System.nanoTime() + wait.toNanos()
    while (!acquire(id, holder)) {
      if (System.nanoTime() >= deadline) return null
      Thread.sleep(POLL_MILLIS)
    }
    return try {
      action()
    } finally {
      leases.deleteOne(Filters.and(Filters.eq("_id", id), Filters.eq(FIELD_HOLDER, holder)))
    }
  }

  private fun acquire(id: String, holder: String): Boolean {
    val now = Instant.now()
    return try {
      leases.updateOne(
        Filters.and(Filters.eq("_id", id), Filters.lt(FIELD_EXPIRES_AT, Date.from(now))),
        Updates.combine(
          Updates.set(FIELD_HOLDER, holder),
          Updates.set(FIELD_EXPIRES_AT, Date.from(now.plus(ttl))),
        ),
        UpdateOptions().upsert(true),
      )
      true
    } catch (e: MongoWriteException) {
      // The lease stands, so the filter matched nothing and the upsert met its `_id`.
      if (ErrorCategory.fromErrorCode(e.error.code) != ErrorCategory.DUPLICATE_KEY) throw e
      false
    }
  }

  private companion object {
    const val FIELD_HOLDER = "holder"
    const val FIELD_EXPIRES_AT = "expiresAt"
    const val POLL_MILLIS = 25L
  }
}
