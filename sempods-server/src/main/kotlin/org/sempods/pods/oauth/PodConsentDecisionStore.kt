package org.sempods.pods.oauth

import com.google.inject.Inject
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Aggregates
import com.mongodb.client.model.Field
import com.mongodb.client.model.Filters
import com.mongodb.client.model.FindOneAndUpdateOptions
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import com.mongodb.client.model.ReturnDocument
import com.mongodb.client.model.Sorts
import com.mongodb.client.model.Updates
import org.bson.Document
import org.bson.conversions.Bson
import org.sempods.SempodsCollections
import org.sempods.commons.mongo.getInstant
import org.sempods.pods.PodId
import org.sempods.pods.mongo.persist.objectId
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Date

/**
 * What a person decided about an app's credential lifetime, one document per authorization
 * `(podId, appId, webId)`.
 *
 * A lifetime answer is durable, shorter, or absent. An absent document or `durable` field means
 * no dialog has answered the lifetime question ([recordWithoutLifetime]). Only new families read
 * this choice; existing families keep their own stored lifetime class.
 *
 * [Decision.generation] rises with every answer, a refusal included, and with every other event
 * that resets what the authorization stands at — see [bumpGeneration]. It is written from the
 * first row because it cannot be reconstructed afterwards: it is what a later authorization code
 * or consent form is bound to, so that neither can outlive the consent that produced it.
 *
 * @param collectionName the production name sits on the `@Inject` constructor; a test points an
 *   instance at a collection of its own, for the reason `sempods-commons-mongo/docs/document-contract.md`
 *   §"Conventions" states.
 */
class PodConsentDecisionStore internal constructor(db: MongoDatabase, collectionName: String) {

  @Inject
  internal constructor(db: MongoDatabase) : this(db, SempodsCollections.OAUTH_CONSENT_DECISIONS)

  private val decisions = db.getCollection(collectionName)

  init {
    decisions.createIndex(
      Indexes.ascending(FIELD_POD_ID, FIELD_APP_ID, FIELD_WEB_ID),
      IndexOptions().unique(true),
    )
  }

  /**
   * @param durable whether new families use the durable lifetime, or
   *   `null` where this authorization has never been asked — see the note on this class.
   * @param generation how many times this authorization has been answered. Rises on every write.
   * @param disconnects how many times this app's access was ended outright, by the person or by a
   *   manager revoking it ([org.sempods.pods.oauth.flows.PodAppDisconnection]). A consent
   *   page carries the count it was rendered under, which is the only way to tell a page that
   *   would hand back removed access from one that is merely older than the current answer — the
   *   generation moves for things that remove nothing.
   * @param connectionsFrom the generation from which on a connection stands. One that began under an
   *   earlier generation has ended ([endConnections], `SPS-AUTH-082`). `0` where none was ended.
   */
  internal data class Decision(
    val durable: Boolean?,
    val generation: Long,
    val decidedAt: Instant,
    val disconnects: Long,
    val connectionsFrom: Long = 0,
  )

  /**
   * The decision this authorization holds, or null when none was ever recorded.
   *
   * [webIds] is a collection because a person is a set of equivalent URIs on every path that ends
   * access, and the newest answer wins where an alias carries one of its own — the same reason
   * `PodGrantsDao.fetchGrantStrings` takes a list rather than a WebID.
   */
  internal fun find(pod: PodId, appId: String, webIds: Collection<String>): Decision? {
    if (webIds.isEmpty()) return null
    return decisions.find(
      Filters.and(
        podFilter(pod),
        Filters.eq(FIELD_APP_ID, appId),
        Filters.`in`(FIELD_WEB_ID, webIds),
      ),
    ).sort(Sorts.descending(FIELD_GENERATION)).first()?.toDecision()
  }

  /**
   * Write the answer a consent submission just produced, and return what now stands.
   *
   * `$inc` on the generation rather than a read-then-write: two screens submitting at once must
   * produce two generations, because the point of the counter is that the older submission can be
   * told apart from the newer one.
   *
   * @param endsEarlier whether the answer also ends every connection that began before it, as
   *   [endConnections] does.
   */
  internal fun record(
    pod: PodId,
    appId: String,
    webId: String,
    durable: Boolean,
    at: Instant = Instant.now(),
    endsEarlier: Boolean = false,
  ): Decision {
    val decidedAt = at.truncatedTo(ChronoUnit.MILLIS)
    if (endsEarlier) {
      return raiseAndEnd(
        pod, appId, webId,
        Document(FIELD_DURABLE, durable).append(FIELD_DECIDED_AT, Date.from(decidedAt)),
      )
    }
    val updated = decisions.findOneAndUpdate(
      Filters.and(
        podFilter(pod),
        Filters.eq(FIELD_APP_ID, appId),
        Filters.eq(FIELD_WEB_ID, webId),
      ),
      Updates.combine(
        Updates.set(FIELD_DURABLE, durable),
        Updates.set(FIELD_DECIDED_AT, Date.from(decidedAt)),
        Updates.inc(FIELD_GENERATION, 1L),
      ),
      FindOneAndUpdateOptions().upsert(true).returnDocument(ReturnDocument.AFTER),
    )
    return checkNotNull(updated) { "upsert returned no document" }.toDecision()
  }

  /**
   * The answer a disconnect produces: a refusal, and one more on the count of endings.
   *
   * Apart from [record] because the count is what a stale consent page is compared against, and
   * only this write may move it. Every other write moves the generation — an ordinary consent, a
   * privileged one, a forced review — and none of them removes anything, so a page that merely
   * predates one of those has nothing to hand back and submits as it always did.
   */
  internal fun recordDisconnect(
    pod: PodId,
    appId: String,
    webId: String,
    at: Instant = Instant.now(),
  ): Decision {
    val updated = decisions.findOneAndUpdate(
      Filters.and(
        podFilter(pod),
        Filters.eq(FIELD_APP_ID, appId),
        Filters.eq(FIELD_WEB_ID, webId),
      ),
      Updates.combine(
        Updates.set(FIELD_DURABLE, false),
        Updates.set(FIELD_DECIDED_AT, Date.from(at.truncatedTo(ChronoUnit.MILLIS))),
        Updates.inc(FIELD_GENERATION, 1L),
        Updates.inc(FIELD_DISCONNECTS, 1L),
      ),
      FindOneAndUpdateOptions().upsert(true).returnDocument(ReturnDocument.AFTER),
    )
    return checkNotNull(updated) { "upsert returned no document" }.toDecision()
  }

  /**
   * The same write, for a dialog that asked the person something other than the lifetime question.
   *
   * A privileged screen is the one that does: it carries no lifetime control, so it has no
   * answer to write. Writing `false` would select a shorter lifetime for later families without
   * asking the person.
   * The field is therefore left exactly as it stands: preserved where an answer is on record,
   * absent where none is.
   *
   * An upsert, unlike [bumpGeneration], because the caller needs a generation to bind its
   * authorization code to and there may be no document yet.
   */
  internal fun recordWithoutLifetime(
    pod: PodId,
    appId: String,
    webId: String,
    at: Instant = Instant.now(),
  ): Decision {
    val updated = decisions.findOneAndUpdate(
      Filters.and(
        podFilter(pod),
        Filters.eq(FIELD_APP_ID, appId),
        Filters.eq(FIELD_WEB_ID, webId),
      ),
      Updates.combine(
        Updates.set(FIELD_DECIDED_AT, Date.from(at.truncatedTo(ChronoUnit.MILLIS))),
        Updates.inc(FIELD_GENERATION, 1L),
      ),
      FindOneAndUpdateOptions().upsert(true).returnDocument(ReturnDocument.AFTER),
    )
    return checkNotNull(updated) { "upsert returned no document" }.toDecision()
  }

  /**
   * Raises the generation without answering anything — for an event that ends what this
   * authorization stood at while asking the person nothing. Returns how many documents moved.
   *
   * An explicit `authorize(reauthorize=true)` is one: every code bound to the generation before it
   * is spent, which is what the token endpoint compares against. A consent *form* is not — a
   * mismatched generation still submits wherever the app holds something, which is the coexistence
   * of screens `ConsentTransactionStore` allows on purpose.
   *
   * **No upsert.** An absent document is a state of its own, and writing one here would turn a
   * forced review into an answer nobody gave. The caller raises before it sweeps, so whichever of
   * the two lands second sees the first (`SPS-AUTH-063`) — a database `$inc` rather than a
   * timestamp, because the two calls can be served by different replicas.
   */
  internal fun bumpGeneration(pod: PodId, appId: String, webIds: Collection<String>): Long {
    if (webIds.isEmpty()) return 0
    return decisions.updateMany(
      Filters.and(
        podFilter(pod),
        Filters.eq(FIELD_APP_ID, appId),
        Filters.`in`(FIELD_WEB_ID, webIds),
      ),
      Updates.inc(FIELD_GENERATION, 1L),
    ).modifiedCount
  }

  /**
   * [bumpGeneration] for every app this person has answered on the pod — a sign-out, which ends
   * every authorization they hold at once. No upsert, for the same reason.
   */
  internal fun bumpGenerationForPerson(pod: PodId, webIds: Collection<String>): Long {
    if (webIds.isEmpty()) return 0
    return decisions.updateMany(
      Filters.and(
        podFilter(pod),
        Filters.`in`(FIELD_WEB_ID, webIds),
      ),
      Updates.inc(FIELD_GENERATION, 1L),
    ).modifiedCount
  }

  /**
   * Ends every connection [appId] holds under [webId]: its codes, and the access and refresh tokens
   * that began under a generation before the one this write produces. It answers nothing else, so the
   * lifetime on record stays.
   *
   * An upsert, unlike [bumpGeneration]: a connection may stand under a URI that has no document yet.
   */
  internal fun endConnections(pod: PodId, appId: String, webId: String): Decision =
    raiseAndEnd(pod, appId, webId, Document())

  /**
   * Whether a connection that began under [generation] still stands. `null` is a credential from
   * before connections named their generation, which any later [endConnections] ends.
   */
  internal fun connectionStands(pod: PodId, appId: String, webId: String, generation: Long?): Boolean =
    (generation ?: 0L) >= (find(pod, appId, listOf(webId))?.connectionsFrom ?: 0L)

  /**
   * Raises the generation and makes the raised one the first that stands, in one update: a pipeline,
   * because a second update could name a generation another write had moved past.
   */
  private fun raiseAndEnd(pod: PodId, appId: String, webId: String, set: Document): Decision {
    val updated = decisions.findOneAndUpdate(
      Filters.and(
        podFilter(pod),
        Filters.eq(FIELD_APP_ID, appId),
        Filters.eq(FIELD_WEB_ID, webId),
      ),
      listOf(
        Aggregates.set(
          Field(
            FIELD_GENERATION,
            Document("\$add", listOf(Document("\$ifNull", listOf("\$$FIELD_GENERATION", 0L)), 1L)),
          ),
        ),
        Document("\$set", Document(set).append(FIELD_CONNECTIONS_FROM, "\$$FIELD_GENERATION")),
      ),
      FindOneAndUpdateOptions().upsert(true).returnDocument(ReturnDocument.AFTER),
    )
    return checkNotNull(updated) { "upsert returned no document" }.toDecision()
  }

  /** The pod-cascade delete path, where the authorizations themselves are going away. */
  internal fun deleteByPod(pod: PodId): Long =
    decisions.deleteMany(podFilter(pod)).deletedCount

  private fun podFilter(pod: PodId): Bson = Filters.eq(FIELD_POD_ID, pod.objectId())

  private fun Document.toDecision() = Decision(
    // Absent where no dialog has put the question, which is a state of its own and not a refusal.
    durable = if (containsKey(FIELD_DURABLE)) getBoolean(FIELD_DURABLE, false) else null,
    generation = get(FIELD_GENERATION, Number::class.java)?.toLong() ?: 0L,
    decidedAt = getInstant(FIELD_DECIDED_AT) ?: Instant.EPOCH,
    // Absent on every row written before the count existed, which is the same as none: a page
    // rendered then compares equal and submits as it always did.
    disconnects = get(FIELD_DISCONNECTS, Number::class.java)?.toLong() ?: 0L,
    connectionsFrom = get(FIELD_CONNECTIONS_FROM, Number::class.java)?.toLong() ?: 0L,
  )

  private companion object {
    const val FIELD_POD_ID = "podId"
    const val FIELD_APP_ID = "appId"
    const val FIELD_WEB_ID = "webId"
    const val FIELD_DURABLE = "durable"
    const val FIELD_GENERATION = "generation"
    const val FIELD_DECIDED_AT = "decidedAt"
    const val FIELD_DISCONNECTS = "disconnects"
    const val FIELD_CONNECTIONS_FROM = "connectionsFrom"
  }
}
