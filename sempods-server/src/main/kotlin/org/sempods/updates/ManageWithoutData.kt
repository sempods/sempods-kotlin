package org.sempods.updates

import com.google.inject.Inject
import com.mongodb.ErrorCategory
import com.mongodb.MongoWriteException
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Updates
import io.github.oshai.kotlinlogging.KotlinLogging
import org.bson.Document
import org.bson.types.ObjectId
import org.sempods.SempodsCollections
import org.sempods.commons.logging.LogSafeText
import org.sempods.commons.net.SempodsPodRoutes
import org.sempods.pods.grants.ScopePermission
import org.sempods.pods.grants.persist.PodGrantDboFields
import org.sempods.pods.grants.persist.PodWebIdGrantDboFields
import org.sempods.pods.mongo.persist.PodDboFields
import org.sempods.pods.oauth.serviceclients.persist.PodServiceClientDboFields
import java.util.Date

/**
 * Turns every stored `R#manage` into `R#write**`, once: `manage` read, wrote and administered a
 * subtree before 0.4.0, and administers it only now (`SPS-GRANT-009`). `write**` is what reached the
 * data, so nobody loses access they had. Converted are the person grants, the application delegations
 * and the grants of service registrations.
 *
 * **A service keeps `manage` on its own area** `{pod}/_system/contexts/apps/{clientId}`, beside the
 * new `write**`: that is the sandbox root operator provisioning hands out, where the service creates
 * its own sub-contexts (`AdminPodsEndpoint.provisionServiceClient`). Only there, because what it means
 * anywhere else is the owner's to decide again.
 *
 * **Runs once, and records that it ran** in [SempodsCollections.UPDATES]: a `manage` granted after
 * it administers only and must stay that. A run that dies before the record is written runs again on
 * the next boot and converts what is left, a `manage` granted in between included. So does a run
 * that left a service registration whose grants kept changing under it: it fails, unrecorded. The
 * namespace `{pod}/_system/contexts` took no grant before, so a `manage` anchored there is one of the
 * new kind and is never converted.
 *
 * **Blocking**: until it has run, a person whose data access rests on `R#manage` is refused it. A run
 * that fails therefore stops startup ([SempodsUpdate.blocking]).
 *
 * Logs, per pod, the people, applications and services it converted: what the operator passes on
 * (`docs/migration/0.4.md`).
 *
 * @param collections the production names are the default; a test points an instance at collections
 *   of its own, for the reason `sempods-commons-mongo/docs/document-contract.md` §"Conventions" states.
 */
class ManageWithoutData(
  private val collections: Collections = Collections(),
) : SempodsUpdate {

  /** The collections this update reads and writes. */
  data class Collections(
    val updates: String = SempodsCollections.UPDATES,
    val pods: String = SempodsCollections.PODS,
    val webIdGrants: String = SempodsCollections.WEB_ID_GRANTS,
    val grants: String = SempodsCollections.GRANTS,
    val serviceClients: String = SempodsCollections.OAUTH_SERVICE_CLIENTS,
  )

  @Inject
  private lateinit var db: MongoDatabase

  override val name = "manage-without-data"

  override val blocking = true

  override fun run() {
    val updates = db.getCollection(collections.updates)
    if (updates.find(Filters.eq(ID, name)).first() != null) return

    val converted = mutableMapOf<ObjectId, Converted>()
    convertRows(db.getCollection(collections.webIdGrants), PodWebIdGrantDboFields.scope) { row ->
      converted.of(row.getObjectId(PodWebIdGrantDboFields.podId)).people += row.getString(PodWebIdGrantDboFields.webId)
    }
    convertRows(db.getCollection(collections.grants), PodGrantDboFields.scope) { row ->
      converted.of(row.getObjectId(PodGrantDboFields.podId)).apps += row.getString(PodGrantDboFields.appId)
    }
    val left = convertServices(db.getCollection(collections.serviceClients)) { row ->
      converted.of(row.getObjectId(PodServiceClientDboFields.podId)).services += row.getString(PodServiceClientDboFields.clientId)
    }
    report(converted)

    // Unrecorded, so the next boot converts what is left.
    check(left.isEmpty()) { "$name: the grants of service registrations kept changing; not converted: ids=$left" }
    updates.insertOne(Document(ID, name).append(COMPLETED_AT, Date()))
  }

  /**
   * Rewrites each row of [rows] whose [scope] is `R#manage` to `R#write**`, and tells [converted]
   * about it. A row whose `R#write**` exists already beside it is the same grant twice: it goes.
   */
  private fun convertRows(rows: MongoCollection<Document>, scope: String, converted: (Document) -> Unit) {
    rows.find(Filters.regex(scope, MANAGE_SUFFIX_PATTERN)).forEach { row ->
      val grant = row.getString(scope) ?: return@forEach
      val replacement = converting(grant) ?: return@forEach
      try {
        rows.updateOne(Filters.eq(ID, row.getObjectId(ID)), Updates.set(scope, replacement))
      } catch (e: MongoWriteException) {
        if (e.error.category != ErrorCategory.DUPLICATE_KEY) throw e
        rows.deleteOne(Filters.eq(ID, row.getObjectId(ID)))
      }
      converted(row)
    }
  }

  /**
   * Rewrites the grants of each service registration naming an `R#manage`, as one write that moves
   * its `grantsVersion`: a change the server makes (`PodServiceClientDbo.grantsChangedAt`). The
   * write holds to the grants it read; one another replica changed in between is read again.
   * Answers the registrations whose grants kept changing over [ATTEMPTS] writes, left unconverted.
   */
  private fun convertServices(registrations: MongoCollection<Document>, converted: (Document) -> Unit): List<ObjectId> {
    val left = mutableListOf<ObjectId>()
    registrations.find(Filters.regex(PodServiceClientDboFields.scopes, MANAGE_SUFFIX_PATTERN)).forEach { found ->
      var row: Document? = found
      repeat(ATTEMPTS) {
        val current = row ?: return@forEach
        val clientId = current.getString(PodServiceClientDboFields.clientId)
        val scopes = current.getList(PodServiceClientDboFields.scopes, String::class.java).orEmpty()
        val replaced = scopes.flatMap { grant ->
          val replacement = converting(grant) ?: return@flatMap listOf(grant)
          if (grant.removeSuffix(MANAGE_SUFFIX).endsWith("/$SANDBOX_PREFIX$clientId")) listOf(replacement, grant) else listOf(replacement)
        }.distinct()
        if (replaced == scopes) return@forEach
        val id = current.getObjectId(ID)
        val written = registrations.updateOne(
          Filters.and(Filters.eq(ID, id), Filters.eq(PodServiceClientDboFields.scopes, scopes)),
          Updates.combine(Updates.set(PodServiceClientDboFields.scopes, replaced), Updates.inc(PodServiceClientDboFields.grantsVersion, 1L)),
        )
        if (written.matchedCount > 0) {
          converted(current)
          return@forEach
        }
        row = registrations.find(Filters.eq(ID, id)).first()
      }
      left += found.getObjectId(ID)
    }
    return left
  }

  /** `R#write**` for `R#manage`; `null` for any other grant, and for `manage` on the context namespace. */
  private fun converting(grant: String): String? {
    if (!grant.endsWith(MANAGE_SUFFIX)) return null
    val anchor = grant.removeSuffix(MANAGE_SUFFIX)
    if (anchor.endsWith("/$NAMESPACE")) return null
    return "$anchor#${ScopePermission.writeSubtree.value}"
  }

  private fun report(converted: Map<ObjectId, Converted>) {
    if (converted.isEmpty()) {
      logger.info { "[sempods/updates] $name: no stored manage grant to convert" }
      return
    }
    val pods = db.getCollection(collections.pods)
      .find(Filters.`in`(ID, converted.keys))
      .associate { it.getObjectId(ID) to it.getString(PodDboFields.name) }
    converted.forEach { (podId, holders) ->
      logger.info {
        "[sempods/updates] $name: manage became write** on pod='${pods[podId] ?: podId}': " +
            "people=${holders.people.sorted().map(LogSafeText::of)}, " +
            "apps=${holders.apps.sorted().map(LogSafeText::of)}, " +
            "services=${holders.services.sorted().map(LogSafeText::of)}"
      }
    }
  }

  /** Who held a converted grant on one pod. */
  private class Converted {
    val people = sortedSetOf<String>()
    val apps = sortedSetOf<String>()
    val services = sortedSetOf<String>()
  }

  private fun MutableMap<ObjectId, Converted>.of(podId: ObjectId): Converted = getOrPut(podId) { Converted() }

  private companion object {

    private val logger = KotlinLogging.logger {}

    const val ID = "_id"

    const val COMPLETED_AT = "completedAt"

    val MANAGE_SUFFIX = "#${ScopePermission.manage.value}"

    val MANAGE_SUFFIX_PATTERN = "#${ScopePermission.manage.value}$"

    /** The context namespace's path below the pod: `_system/contexts`. */
    val NAMESPACE = SempodsPodRoutes.CONTEXT_PATH_PREFIX.trimEnd('/')

    /** Where a service's own area lies below the pod: `_system/contexts/apps/`. */
    val SANDBOX_PREFIX = "${SempodsPodRoutes.CONTEXT_PATH_PREFIX}apps/"

    /** Writes of one registration's grants before another replica's changes are somebody's problem. */
    const val ATTEMPTS = 3
  }
}
