package org.sempods.pods.grants

import com.google.inject.Inject
import com.mongodb.MongoWriteException
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Updates
import org.bson.Document
import org.bson.types.ObjectId
import org.junit.jupiter.api.Test
import org.sempods.SempodsCollections
import org.sempods.SempodsIntegrationTest
import org.sempods.SempodsModule
import org.sempods.api.pod.system.auth.ServiceAccessFlow
import org.sempods.commons.mongo.isDuplicateKey
import org.sempods.commons.okhttp.TestHttpClient
import org.sempods.commons.tests.TestUtil.randomId
import org.sempods.pods.grants.persist.PodGrantsDao
import org.sempods.pods.grants.persist.PodWebIdGrantsDao
import org.sempods.pods.mongo.persist.PodDbo
import org.sempods.pods.mongo.persist.podId
import org.sempods.pods.mongo.persist.toHostedPod
import org.sempods.pods.oauth.serviceclients.PodServiceClientStore
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * The grant conversion `docs/migration/0.4.md` asks an operator for, applied to fixture rows and then
 * asked over HTTP what it left. The server converts nothing itself: [convert] stands in for the
 * deployment's migration runner and follows the document's rules.
 */
class GrantConversionTest : SempodsIntegrationTest() {

  /** Which `manage` the stored rows mean: the one of 0.3 read and wrote, the one of a 0.4 snapshot only administered. */
  private enum class From { V0_3, SNAPSHOT }

  @Inject
  private lateinit var db: MongoDatabase

  @Inject
  private lateinit var http: TestHttpClient

  @Inject
  private lateinit var services: ServiceAccessFlow

  @Inject
  private lateinit var podGrantsFacade: PodGrantsFacade

  @Inject
  private lateinit var podGrantsDao: PodGrantsDao

  @Inject
  private lateinit var podWebIdGrantsDao: PodWebIdGrantsDao

  @Inject
  private lateinit var podServiceClientStore: PodServiceClientStore

  /** The document's table: what [grant] becomes, and for a service whose own area is [ownArea]. */
  private fun converted(grant: String, from: From, ownArea: String? = null): Set<String> {
    val anchor = grant.substringBeforeLast('#')
    return when (grant.substringAfterLast('#')) {
      "write" -> setOf("$anchor#read", "$anchor#write")
      "write**" -> setOf("$anchor#read**", "$anchor#write**")
      "manage" -> when {
        from == From.SNAPSHOT -> setOf("$anchor#manage**")
        anchor == ownArea -> setOf("$anchor#read**", "$anchor#write**", "$anchor#manage**")
        else -> setOf("$anchor#read**", "$anchor#write**")
      }
      else -> setOf(grant)
    }
  }

  /** Converts every grant of [pod]. A row is added before the one it replaces goes, so a run that stops can run again. */
  private fun convert(pod: PodDbo, from: From) {
    for (name in listOf(SempodsCollections.WEB_ID_GRANTS, SempodsCollections.GRANTS)) {
      val rows = db.getCollection(name)
      for (row in rows.find(Filters.eq("podId", pod.id)).toList()) {
        val held = row.getString("scope")
        val wanted = converted(held, from)
        (wanted - held).forEach { insertUnlessThere(rows, Document(row).append("_id", ObjectId()).append("scope", it)) }
        if (held !in wanted) rows.deleteOne(Filters.eq("_id", row.getObjectId("_id")))
      }
    }
    val registrations = db.getCollection(SempodsCollections.OAUTH_SERVICE_CLIENTS)
    for (row in registrations.find(Filters.eq("podId", pod.id)).toList()) {
      val held = row.getList("scopes", String::class.java).orEmpty().toSet()
      val ownArea = "${sempodsUriBuilder.buildContext(pod.name, "apps/${row.getString("clientId")}")}"
      val wanted = held.flatMapTo(linkedSetOf()) { converted(it, from, ownArea) }
      if (wanted != held) {
        registrations.updateOne(
          Filters.eq("_id", row.getObjectId("_id")),
          Updates.combine(Updates.set("scopes", wanted.toList()), Updates.inc("grantsVersion", 1L)),
        )
      }
    }
  }

  private fun insertUnlessThere(rows: MongoCollection<Document>, row: Document) {
    try {
      rows.insertOne(row)
    } catch (e: MongoWriteException) {
      if (!e.isDuplicateKey()) throw e
    }
  }

  @Test
  fun `a person and their app from 0_3 keep the data they reached, and need a fresh approval to administer`() {
    val pod = sempodsTestFactory.newPod()
    val family = context(pod, "family")
    val trip = context(pod, "family/trip")
    val notes = context(pod, "notes")
    val bob = person()
    val token = mintScopedToken(pod.name, emptyList(), webId = bob)
    podWebIdGrantsDao.addGrants(checkNotNull(pod.id), bob, listOf("$family#manage", "$notes#write"), grantedBy = pod.owner)
    podGrantsDao.addGrants(checkNotNull(pod.id), APP, bob, listOf("$family#manage", "$notes#write"), grantedBy = bob)
    assertEquals(emptyMap(), catalogue(pod, token) - notes, "0.4 knows no bare `manage`: unconverted, it gives nothing")

    convert(pod, From.V0_3)

    val expected = setOf("$family#read**", "$family#write**", "$notes#read", "$notes#write")
    assertEquals(expected, podWebIdGrantsDao.fetchGrantStrings(checkNotNull(pod.id), listOf(bob)))
    assertEquals(expected, appGrants(pod, bob))
    val data = setOf("read", "write")
    assertEquals(mapOf(family to data, trip to data, notes to data), catalogue(pod, token))
    assertEquals(200, read(pod, trip, token))
    assertEquals(201, write(pod, trip, token))
    assertEquals(403, createContext(pod, "family/kids", token), "administering `family` is the owner's to give again")
  }

  @Test
  fun `a person and their app from a 0_4 snapshot keep administering, and keep the reading their writes gave`() {
    val pod = sempodsTestFactory.newPod()
    val family = context(pod, "family")
    val trip = context(pod, "family/trip")
    val notes = context(pod, "notes")
    val bob = person()
    val token = mintScopedToken(pod.name, emptyList(), webId = bob)
    val held = listOf("$family#manage", "$notes#write**", "$trip#read")
    podWebIdGrantsDao.addGrants(checkNotNull(pod.id), bob, held, grantedBy = pod.owner)
    podGrantsDao.addGrants(checkNotNull(pod.id), APP, bob, held, grantedBy = bob)

    convert(pod, From.SNAPSHOT)

    val expected = setOf("$family#manage**", "$notes#read**", "$notes#write**", "$trip#read")
    assertEquals(expected, podWebIdGrantsDao.fetchGrantStrings(checkNotNull(pod.id), listOf(bob)))
    assertEquals(expected, appGrants(pod, bob))
    assertEquals(
      mapOf(family to setOf("manage"), trip to setOf("read", "manage"), notes to setOf("read", "write")),
      catalogue(pod, token),
    )
    assertEquals(404, read(pod, family, token), "managing gave no data on the snapshot, and gives none now")
    assertEquals(201, createContext(pod, "family/kids", token))
  }

  @Test
  fun `a service keeps all three rights on its own area from either start, and data access alone elsewhere from 0_3`() {
    for ((from, elsewhere) in listOf(From.V0_3 to setOf("read**", "write**"), From.SNAPSHOT to setOf("manage**"))) {
      val pod = sempodsTestFactory.newPod()
      val service = services.register(pod)
      val own = context(pod, "apps/${service.clientId}")
      val family = context(pod, "family")
      // What each server gave a provisioned service on its own area, beside a grant the owner added.
      val provisioned = if (from == From.V0_3) listOf("$own#manage") else listOf("$own#write**", "$own#manage")
      stored(service.clientId, provisioned + "$family#manage")
      val before = registration(pod, service.clientId)

      convert(pod, from)

      val after = registration(pod, service.clientId)
      assertEquals(
        setOf("$own#read**", "$own#write**", "$own#manage**") + elsewhere.map { "$family#$it" },
        after.scopes, "$from",
      )
      assertEquals(before.grantsVersion + 1, after.grantsVersion, "the change moves the version by one")
      val token = services.accessToken(pod, service)
      assertEquals(201, createContext(pod, "apps/${service.clientId}/inbox", token))
      assertEquals(201, write(pod, "$own/inbox", token))
      assertEquals(200, read(pod, "$own/inbox", token))
      assertEquals(if (from == From.V0_3) 200 else 404, read(pod, family, token), "$from")

      // A page that read the grants before the conversion is refused, as after any change to them.
      val stale = podServiceClientStore.replaceScopes(
        pod.toHostedPod(sempodsUriBuilder), service.clientId, before.id, before.grantsVersion, setOf("$family#read"), changedBy = pod.owner,
      )
      assertEquals(PodServiceClientStore.ScopeReplacement.Conflict, stale)
    }
  }

  @Test
  fun `a service whose grants the conversion leaves alone keeps its version`() {
    val pod = sempodsTestFactory.newPod()
    val service = services.register(pod)
    val notes = context(pod, "notes")
    stored(service.clientId, listOf("$notes#read"))
    val before = registration(pod, service.clientId)

    convert(pod, From.V0_3)

    assertEquals(before.grantsVersion, registration(pod, service.clientId).grantsVersion)
  }

  @Test
  fun `a read stored beside a write stays the row it was, and a run that stopped can run again`() {
    val pod = sempodsTestFactory.newPod()
    val podId = checkNotNull(pod.id)
    val notes = context(pod, "notes")
    val family = context(pod, "family")
    val bob = person()
    podWebIdGrantsDao.addGrants(podId, bob, listOf("$notes#read", "$notes#write", "$family#manage"), grantedBy = pod.owner)
    // Stopped after `family#read**` was added, and before `family#manage` went.
    podWebIdGrantsDao.addGrants(podId, bob, listOf("$family#read**"), grantedBy = pod.owner)
    val read = row(pod, bob, "$notes#read")

    repeat(2) { convert(pod, From.V0_3) }

    assertEquals(
      setOf("$notes#read", "$notes#write", "$family#read**", "$family#write**"),
      podWebIdGrantsDao.fetchGrantStrings(podId, listOf(bob)),
    )
    assertEquals(read, row(pod, bob, "$notes#read"))
    assertEquals(pod.owner, row(pod, bob, "$family#write**").getString("grantedBy"), "a new row keeps who granted it")
  }

  @Test
  fun `what was withdrawn before the conversion stays withdrawn, and each half is withdrawn on its own after it`() {
    val pod = sempodsTestFactory.newPod()
    val hosted = pod.toHostedPod(sempodsUriBuilder)
    val notes = context(pod, "notes")
    val diary = context(pod, "diary")
    val bob = person()
    val token = mintScopedToken(pod.name, emptyList(), webId = bob)
    podWebIdGrantsDao.addGrants(checkNotNull(pod.id), bob, listOf("$notes#write", "$diary#write"), grantedBy = pod.owner)
    podGrantsDao.addGrants(checkNotNull(pod.id), APP, bob, listOf("$notes#write", "$diary#write"), grantedBy = bob)
    podGrantsFacade.withdrawWebIdGrantsOn(hosted, listOf(bob), setOf(bob), diary)

    convert(pod, From.V0_3)

    assertEquals(mapOf(notes to setOf("read", "write")), catalogue(pod, token))
    podGrantsFacade.revokeWebIdGrants(hosted, bob, listOf("$notes#read"))
    assertEquals(mapOf(notes to setOf("write")), catalogue(pod, token))
    assertEquals(404, read(pod, notes, token))
    assertEquals(201, write(pod, notes, token))
  }

  private fun context(pod: PodDbo, path: String): String {
    val uri = sempodsUriBuilder.buildContext(pod.name, path)
    podFacade.createContext(podName = pod.name, contextUri = uri, public = false, label = null, description = null)
    return uri.toString()
  }

  private fun person() = "https://id.test/${randomId()}"

  private fun appGrants(pod: PodDbo, webId: String): Set<String> =
    podGrantsDao.fetchGrantStrings(checkNotNull(pod.id), APP, listOf(webId))

  private fun row(pod: PodDbo, webId: String, grant: String): Document =
    assertNotNull(
      db.getCollection(SempodsCollections.WEB_ID_GRANTS)
        .find(Filters.and(Filters.eq("podId", pod.id), Filters.eq("webId", webId), Filters.eq("scope", grant))).toList().singleOrNull(),
    )

  /** Gives [clientId] the grants an earlier server stored, which this one would refuse to write. */
  private fun stored(clientId: String, scopes: List<String>) {
    db.getCollection(SempodsCollections.OAUTH_SERVICE_CLIENTS).updateOne(
      Filters.eq("clientId", clientId),
      Updates.combine(Updates.set("scopes", scopes), Updates.unset("pendingUntil"), Updates.set("grantsVersion", 3L)),
    )
  }

  private fun registration(pod: PodDbo, clientId: String) = assertNotNull(podServiceClientStore.find(pod.podId(), clientId))

  private fun base(pod: PodDbo) = "${SempodsModule.config.apiBaseUrl}${pod.name}"

  /** The rights the catalogue lists per context, contexts every visitor reads left out. */
  private fun catalogue(pod: PodDbo, token: String): Map<String, Set<String>> {
    val public = sempodsTestFactory.publicContextUri(pod.name).toString()
    val listed = http.prepareGet("${base(pod)}/_system/contexts")
      .addHeader("Accept", "application/json").addHeader("Authorization", "Bearer $token").execute()
    assertEquals(200, listed.statusCode, listed.responseBody)
    return Document.parse(listed.responseBody).getList("contexts", Document::class.java)
      .associate { it.getString("context_iri") to it.getList("permissions", String::class.java).toSet() } - public
  }

  private fun read(pod: PodDbo, context: String, token: String): Int {
    val event = sempodsTestFactory.seedEvent(pod = pod.name, context = URI(context), name = "event-${randomId()}")
    return http.followingRedirects.prepareGet(event.toString())
      .addHeader("Accept", "application/n-quads").addHeader("Authorization", "Bearer $token").execute().statusCode
  }

  private fun write(pod: PodDbo, context: String, token: String): Int {
    val resource = "${base(pod)}/things/${randomId()}"
    return http.preparePut("$resource?context=${enc(context)}")
      .addHeader("Content-Type", "application/ld+json").addHeader("Authorization", "Bearer $token")
      .setBody("""{"@id":"$resource","https://schema.org/name":"written"}""").execute().statusCode
  }

  private fun createContext(pod: PodDbo, path: String, token: String): Int =
    http.preparePut("${base(pod)}/_system/contexts/$path")
      .addHeader("Content-Type", "application/json").addHeader("Authorization", "Bearer $token").setBody("{}").execute().statusCode

  private companion object {
    /** The client [mintScopedToken] delegates to. */
    const val APP = "did:web:test.example"
  }
}
