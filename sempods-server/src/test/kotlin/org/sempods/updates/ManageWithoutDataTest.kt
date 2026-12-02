package org.sempods.updates

import com.google.inject.Inject
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Filters
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import com.mongodb.client.result.UpdateResult
import org.bson.Document
import org.bson.types.ObjectId
import org.junit.jupiter.api.Test
import org.sempods.SempodsIntegrationTest
import org.sempods.pods.grants.persist.PodGrantDboFields
import org.sempods.pods.grants.persist.PodWebIdGrantDboFields
import org.sempods.pods.mongo.persist.PodDboFields
import org.sempods.pods.oauth.serviceclients.persist.PodServiceClientDboFields
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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

  @Test
  fun `a service whose grants keep changing fails the run unrecorded, and the next run converts it`() {
    val services = db.getCollection(collections.serviceClients)
    services.insertOne(
      Document(PodServiceClientDboFields.podId, podId)
        .append(PodServiceClientDboFields.clientId, "sync")
        .append(PodServiceClientDboFields.scopes, listOf("$notes#manage"))
        .append(PodServiceClientDboFields.grantsVersion, 4L),
    )

    assertFailsWith<IllegalStateException> { run(changingUnderneath()) }
    assertEquals(0, db.getCollection(collections.updates).countDocuments())

    run()

    assertEquals(listOf("$notes#write**"), services.find().first()?.getList(PodServiceClientDboFields.scopes, String::class.java))
    assertEquals(1, db.getCollection(collections.updates).countDocuments())
  }

  private fun run(database: MongoDatabase = db) {
    val update = ManageWithoutData(collections)
    // Reflection rather than `injectMembers`, as `DcrFingerprintUniquenessTest` does.
    ManageWithoutData::class.java.getDeclaredField("db").apply { isAccessible = true }.set(update, database)
    update.run()
  }

  /**
   * [db], where every conditional write to a service registration matches nothing: what another
   * replica changing its grants between each read and write looks like.
   */
  private fun changingUnderneath(): MongoDatabase {
    val registrations = db.getCollection(collections.serviceClients)
    val conflicting = proxy<MongoCollection<*>>(registrations) { method, args ->
      if (method.name == "updateOne") UpdateResult.acknowledged(0, 0, null) else method.invoke(registrations, *args.orEmpty())
    }
    return proxy(db) { method, args ->
      if (method.name == "getCollection" && args?.firstOrNull() == collections.serviceClients) conflicting
      else method.invoke(db, *args.orEmpty())
    }
  }

  private inline fun <reified T : Any> proxy(target: T, crossinline handle: (Method, Array<Any?>?) -> Any?): T =
    Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
      try {
        handle(method, args)
      } catch (e: InvocationTargetException) {
        throw e.targetException
      }
    } as T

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
