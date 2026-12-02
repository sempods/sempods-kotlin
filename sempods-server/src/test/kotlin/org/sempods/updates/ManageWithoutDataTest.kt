package org.sempods.updates

import com.google.inject.Inject
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Filters
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import org.bson.Document
import org.bson.types.ObjectId
import org.junit.jupiter.api.Test
import org.sempods.SempodsIntegrationTest
import org.sempods.pods.grants.persist.PodGrantDboFields
import org.sempods.pods.grants.persist.PodWebIdGrantDboFields
import org.sempods.pods.mongo.persist.PodDboFields
import org.sempods.pods.oauth.serviceclients.persist.PodServiceClientDboFields
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * What the conversion of 0.4.0 leaves behind, on collections of the test's own: the update runs over
 * every pod, so pointed at the shared ones it would convert the grants other tests are using.
 */
class ManageWithoutDataTest : SempodsIntegrationTest() {

  @Inject
  private lateinit var db: MongoDatabase

  private val podId = ObjectId()
  private val contexts = "https://pods.example/alice/_system/contexts"
  private val notes = "$contexts/notes"

  private val collections by lazy {
    ManageWithoutData.Collections(
      updates = ownStore("updates"),
      pods = ownStore("pods"),
      webIdGrants = ownStore("webIdGrants"),
      grants = ownStore("grants"),
      serviceClients = ownStore("serviceClients"),
    )
  }

  @Test
  fun `manage becomes write** for people, apps and services, and a service keeps manage on its own area`() {
    db.getCollection(collections.pods).insertOne(Document("_id", podId).append(PodDboFields.name, "alice"))
    val people = db.getCollection(collections.webIdGrants)
    people.person("https://id.example/bob", "$notes#manage")
    people.person("https://id.example/bob", "$contexts/diary#read")
    // The namespace took no grant before 0.4.0: a `manage` there is one of the new kind.
    people.person("https://id.example/carol", "$contexts#manage")
    val apps = db.getCollection(collections.grants)
    apps.app("dyn:notes", "https://id.example/bob", "$notes#manage")
    val services = db.getCollection(collections.serviceClients)
    services.insertOne(
      Document(PodServiceClientDboFields.podId, podId)
        .append(PodServiceClientDboFields.clientId, "sync")
        .append(PodServiceClientDboFields.scopes, listOf("$contexts/apps/sync#manage", "$notes#manage", "$contexts/diary#read"))
        .append(PodServiceClientDboFields.grantsVersion, 4L),
    )

    run()

    assertEquals(setOf("$notes#write**", "$contexts/diary#read"), people.scopesOf("https://id.example/bob"))
    assertEquals(setOf("$contexts#manage"), people.scopesOf("https://id.example/carol"))
    assertEquals(listOf("$notes#write**"), apps.find().map { it.getString(PodGrantDboFields.scope) }.toList())
    val service = assertNotNull(services.find().first())
    assertEquals(
      listOf("$contexts/apps/sync#write**", "$contexts/apps/sync#manage", "$notes#write**", "$contexts/diary#read"),
      service.getList(PodServiceClientDboFields.scopes, String::class.java),
      "the service keeps creating sub-contexts in its own area, and manages nowhere else",
    )
    assertEquals(5L, service.getLong(PodServiceClientDboFields.grantsVersion), "a token it holds is checked against the new grants")
  }

  @Test
  fun `a manage whose write** is stored beside it goes, rather than failing the boot`() {
    val people = db.getCollection(collections.webIdGrants)
    people.createIndex(
      Indexes.ascending(PodWebIdGrantDboFields.podId, PodWebIdGrantDboFields.webId, PodWebIdGrantDboFields.scope),
      IndexOptions().unique(true),
    )
    people.person("https://id.example/bob", "$notes#manage")
    people.person("https://id.example/bob", "$notes#write**")

    run()

    assertEquals(listOf("$notes#write**"), people.find().map { it.getString(PodWebIdGrantDboFields.scope) }.toList())
  }

  @Test
  fun `it runs once, so a manage granted afterwards keeps its new meaning`() {
    val people = db.getCollection(collections.webIdGrants)
    people.person("https://id.example/bob", "$notes#manage")
    run()
    people.person("https://id.example/carol", "$notes#manage")

    run()

    assertEquals(setOf("$notes#write**"), people.scopesOf("https://id.example/bob"))
    assertEquals(setOf("$notes#manage"), people.scopesOf("https://id.example/carol"))
    assertEquals(1, db.getCollection(collections.updates).countDocuments(Filters.eq("_id", "manage-without-data")))
  }

  private fun run() {
    val update = ManageWithoutData(collections)
    // Reflection rather than `injectMembers`, as `DcrFingerprintUniquenessTest` does.
    ManageWithoutData::class.java.getDeclaredField("db").apply { isAccessible = true }.set(update, db)
    update.run()
  }

  private fun MongoCollection<Document>.person(webId: String, scope: String) {
    insertOne(
      Document(PodWebIdGrantDboFields.podId, podId)
        .append(PodWebIdGrantDboFields.webId, webId)
        .append(PodWebIdGrantDboFields.scope, scope),
    )
  }

  private fun MongoCollection<Document>.app(appId: String, webId: String, scope: String) {
    insertOne(
      Document(PodGrantDboFields.podId, podId)
        .append(PodGrantDboFields.appId, appId)
        .append(PodGrantDboFields.webId, webId)
        .append(PodGrantDboFields.scope, scope),
    )
  }

  private fun MongoCollection<Document>.scopesOf(webId: String): Set<String> =
    find(Filters.eq(PodWebIdGrantDboFields.webId, webId)).mapTo(mutableSetOf()) { it.getString(PodWebIdGrantDboFields.scope) }
}
