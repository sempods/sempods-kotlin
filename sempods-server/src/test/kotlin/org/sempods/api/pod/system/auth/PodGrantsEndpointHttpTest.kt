package org.sempods.api.pod.system.auth

import com.google.inject.Inject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.sempods.SempodsIntegrationTest
import org.sempods.SempodsModule
import org.sempods.auth.ConsentTransactionStore
import org.sempods.client.SempodsPermission
import org.sempods.client.SempodsRequestAuth
import org.sempods.client.SempodsStatusException
import org.sempods.commons.identity.WebIdUriDeriver
import org.sempods.commons.json.JsonMappers
import org.sempods.commons.okhttp.TestHttpClient
import org.sempods.commons.okhttp.TestHttpResponse
import org.sempods.commons.utils.UriEncodingUtil
import org.sempods.management.SempodsPodGrants
import org.sempods.pods.grants.GRANTS_MANAGE_SCOPE
import org.sempods.pods.grants.PodGrantsFacade
import org.sempods.pods.grants.persist.PodGrantsDao
import org.sempods.pods.grants.persist.PodWebIdGrantsDao
import org.sempods.pods.mongo.persist.PodDao
import org.sempods.pods.mongo.persist.PodDbo
import org.sempods.pods.mongo.persist.toHostedPod
import org.sempods.pods.mongo.persist.toPodId
import org.sempods.pods.oauth.PodRefreshTokenStore
import org.sempods.pods.oauth.serviceclients.persist.PodServiceAuditLogDao
import org.sempods.pods.oauth.serviceclients.persist.AuditedGrantChange
import org.sempods.pods.oauth.serviceclients.ServiceManagementAuthority
import org.sempods.pods.oauth.serviceclients.PodServiceClientStore
import org.sempods.pods.oauth.PrivilegedAuthorityRows
import java.net.URI
import java.net.URLEncoder
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The owner's grant management under `{pod}/_system/auth/grants`, through the management authority
 * a service client holds for the owner: the grants on each context, grouped by person, the
 * withdrawal of one direct grant, which holds on the holder's next request, and setting the grants
 * a person holds on one context.
 */
class PodGrantsEndpointHttpTest : SempodsIntegrationTest() {

  @Inject
  private lateinit var http: TestHttpClient

  @Inject
  private lateinit var services: ServiceAccessFlow

  @Inject
  private lateinit var delegated: DelegatedAccessFlow

  @Inject
  private lateinit var didWeb: DidWebAccessFlow

  @Inject
  private lateinit var webIdUriDeriver: WebIdUriDeriver

  @Inject
  private lateinit var podDao: PodDao

  @Inject
  private lateinit var podGrantsFacade: PodGrantsFacade

  @Inject
  private lateinit var refreshTokenStore: PodRefreshTokenStore

  @Inject
  private lateinit var podGrantsDao: PodGrantsDao

  @Inject
  private lateinit var webIdGrantsDao: PodWebIdGrantsDao

  @Inject
  private lateinit var serviceClientStore: PodServiceClientStore

  @Inject
  private lateinit var auditLog: PodServiceAuditLogDao

  @Inject
  private lateinit var consentTransactionStore: ConsentTransactionStore


  // ── Authorization ───────────────────────────────────────────────────────────

  @Test
  fun `the management authority carries grants manage and the pod advertises it`() {
    val owned = ownedPod()
    val service = managing(owned)

    val minted = didWeb.json(didWeb.token(owned.pod, service.assertion(owned.pod)))
    assertTrue(GRANTS_MANAGE_SCOPE in (minted["scope"] as String).split(" "), "token scope: ${minted["scope"]}")
    val metadata = http.prepareGet("${podBase(owned)}/.well-known/oauth-authorization-server").execute()
    assertEquals(listOf("contexts:manage", GRANTS_MANAGE_SCOPE), didWeb.json(metadata)["sempods_service_management_scopes"])
  }

  @Test
  fun `every route answers 401 without a token`() {
    val owned = ownedPod()
    val notes = owned.context("notes")

    for (response in everyRoute(owned, notes, bearer = null)) {
      assertEquals(401, response.statusCode, response.responseBody)
      assertNotNull(response.getHeader("WWW-Authenticate"))
    }
  }

  @Test
  fun `every route answers 403 to a bearer without the authority`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val bob = person()
    podGrantsFacade.addWebIdGrants(owned.hosted(), bob, listOf("$notes#write"), grantedBy = owned.webId)

    for (bearer in listOf(
      mintOwnerPodToken(owned.pod.name, owned.webId),
      mintScopedToken(owned.pod.name, listOf("$notes#read"), webId = bob),
      mintServiceClientsManagerToken(owned.pod.name, owned.webId),
    )) {
      for (response in everyRoute(owned, notes, bearer)) {
        assertEquals(403, response.statusCode, response.responseBody)
      }
    }
  }

  @Test
  fun `after a change of owner the authority answers 403`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val token = didWeb.accessToken(owned.pod, managing(owned))

    podDao.setOwner(checkNotNull(owned.pod.id), webIdUriDeriver.deriveFromEmail(sempodsTestFactory.newOwner().email))

    for (response in everyRoute(owned, notes, token)) {
      assertEquals(403, response.statusCode, response.responseBody)
    }
  }

  @Test
  fun `an authorization request may not ask for grants manage`() {
    val owned = ownedPod()
    val app = delegated.register(owned.pod)

    val response = delegated.authorize(owned.pod, app, owned.cookie, scope = GRANTS_MANAGE_SCOPE)

    assertEquals(303, response.statusCode, response.responseBody)
    assertEquals("invalid_scope", delegated.query(response)["error"])
  }

  // ── Listing ─────────────────────────────────────────────────────────────────

  @Test
  fun `the holders of a context are grouped into people with their apps, the owner's apps, and services`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val token = didWeb.accessToken(owned.pod, managing(owned))
    val bob = person()
    podGrantsFacade.addWebIdGrants(owned.hosted(), bob, listOf("$notes#read", "$notes#write"), grantedBy = owned.webId)
    mintScopedToken(owned.pod.name, listOf("$notes#read"), webId = bob)
    mintScopedToken(owned.pod.name, listOf("$notes#read", "$notes#write"), webId = owned.webId)
    val sync = services.register(owned.pod, name = "Notes Sync")
    services.confirm(owned.pod, sync.clientId, owned.cookie, setOf("$notes#read"))
    services.accessToken(owned.pod, sync)

    val holders = holders(owned, notes, token)

    assertEquals(notes, holders["context_iri"])
    val person = list(holders["people"]).single()
    assertEquals(bob, person["web_id"])
    assertEquals(listOf("read", "write"), person["permissions"])
    assertEquals(
      listOf(mapOf("permission" to "read", "inherited_from" to null), mapOf("permission" to "write", "inherited_from" to null)),
      person["grants"],
    )
    val delegation = list(person["delegations"]).single()
    assertEquals(MINTED_CLIENT_ID, delegation["client_id"])
    assertEquals(listOf("read"), delegation["permissions"])
    val ownerApp = list(holders["apps"]).single()
    assertEquals(MINTED_CLIENT_ID, ownerApp["client_id"])
    assertEquals(listOf("read", "write"), ownerApp["permissions"])
    val service = list(holders["services"]).single()
    assertEquals(sync.clientId, service["client_id"])
    assertEquals("Notes Sync", service["client_name"])
    assertNotNull(service["last_used_at"], "the token it just received")
    assertTrue((service["last_used_at"] as String).endsWith("Z"), "RFC 3339 in UTC: ${service["last_used_at"]}")
    assertTrue(service["grants_version"] is Number)
  }

  @Test
  fun `an app's last use is when it last received a refresh token for that person`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val token = didWeb.accessToken(owned.pod, managing(owned))
    mintScopedToken(owned.pod.name, listOf("$notes#write"), webId = owned.webId)
    assertNull(list(holders(owned, notes, token)["apps"]).single()["last_used_at"], "no refresh token yet")

    refreshTokenStore.issueNewFamily(
      pod = checkNotNull(owned.pod.id).toPodId(),
      podName = owned.pod.name,
      clientId = MINTED_CLIENT_ID,
      webId = owned.webId,
      scopes = emptySet(),
      lifetime = PodRefreshTokenStore.Lifetime.SESSION,
    )

    assertNotNull(list(holders(owned, notes, token)["apps"]).single()["last_used_at"])
  }

  @Test
  fun `a grant from an ancestor's subtree grant names the ancestor, and manage alone reads nothing`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val work = owned.context("notes/work")
    val token = didWeb.accessToken(owned.pod, managing(owned))
    val (bob, carol) = person() to person()
    podGrantsFacade.addWebIdGrants(owned.hosted(), bob, listOf("$notes#write**", "$work#read"), grantedBy = owned.webId)
    podGrantsFacade.addWebIdGrants(owned.hosted(), carol, listOf("$notes#manage**"), grantedBy = owned.webId)

    val people = list(holders(owned, work, token)["people"]).associateBy { it["web_id"] }

    assertEquals(listOf("read", "write"), people.getValue(bob)["permissions"])
    assertEquals(
      listOf(mapOf("permission" to "read", "inherited_from" to null), mapOf("permission" to "write**", "inherited_from" to notes)),
      people.getValue(bob)["grants"],
    )
    assertEquals(listOf("manage"), people.getValue(carol)["permissions"])
    assertEquals(listOf(mapOf("permission" to "manage**", "inherited_from" to notes)), people.getValue(carol)["grants"])
  }

  @Test
  fun `the counts answer every context in one request`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val work = owned.context("notes/work")
    val empty = owned.context("empty")
    val token = didWeb.accessToken(owned.pod, managing(owned))
    podGrantsFacade.addWebIdGrants(owned.hosted(), person(), listOf("$notes#write**"), grantedBy = owned.webId)
    podGrantsFacade.addWebIdGrants(owned.hosted(), person(), listOf("$work#read"), grantedBy = owned.webId)
    podGrantsFacade.addWebIdGrants(owned.hosted(), person(), listOf("$notes#manage**"), grantedBy = owned.webId)
    mintScopedToken(owned.pod.name, listOf("$work#write"), webId = owned.webId)

    val response = http.prepareGet("${podBase(owned)}/_system/auth/grants").addHeader("Authorization", "Bearer $token").execute()

    assertEquals(200, response.statusCode, response.responseBody)
    assertEquals("no-store", response.getHeader("Cache-Control"))
    val contexts = list(json(response)["contexts"])
    val counts = contexts.associate { it["context_iri"] to listOf(it["people"], it["apps"], it["services"]) }
    assertEquals<Map<Any?, List<Any?>>>(mapOf(empty to listOf(0, 0, 0), notes to listOf(1, 0, 0), work to listOf(2, 1, 0)), counts)
    // The person holding `manage**` alone reaches no data, so the counts above leave them out.
    @Suppress("UNCHECKED_CAST")
    val managers = contexts.associate { (it["context_iri"]) to (it["managers"] as Map<String, Any?>).let { m -> listOf(m["people"], m["apps"], m["services"]) } }
    assertEquals<Map<Any?, List<Any?>>>(mapOf(empty to listOf(0, 0, 0), notes to listOf(1, 0, 0), work to listOf(1, 0, 0)), managers)
  }

  @Test
  fun `an unregistered context is 404 and a segment that is not base64url is 400`() {
    val owned = ownedPod()
    val token = didWeb.accessToken(owned.pod, managing(owned))

    assertEquals(404, get("${podBase(owned)}/_system/auth/grants/${b64(owned.contextIri("missing"))}", token).statusCode)
    assertEquals(400, get("${podBase(owned)}/_system/auth/grants/not+base64", token).statusCode)
  }

  // ── Withdrawing ─────────────────────────────────────────────────────────────

  @Test
  fun `withdrawing a person cascades, and their app is refused on its next request`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val note = sempodsTestFactory.seedEvent(pod = owned.pod.name, context = URI(notes))
    val token = didWeb.accessToken(owned.pod, managing(owned))
    val bob = person()
    podGrantsFacade.addWebIdGrants(owned.hosted(), bob, listOf("$notes#write"), grantedBy = owned.webId)
    val bobsApp = mintScopedToken(owned.pod.name, listOf("$notes#read"), webId = bob)
    assertEquals(200, read(note, bobsApp).statusCode, "reachable before")

    val withdrawn = delete("${grantsOf(owned, notes)}/people/${b64(bob)}", token)

    assertEquals(204, withdrawn.statusCode, withdrawn.responseBody)
    assertRefused(read(note, bobsApp))
    assertTrue(list(holders(owned, notes, token)["people"]).none { it["web_id"] == bob }, "no longer listed")
  }

  @Test
  fun `narrowing a person re-intersects their app's delegation and keeps what they still hold`() {
    // `SPS-GRANT-015`, `SPS-GRANT-028`: the delegation is intersected per permission and reach, so
    // Bob's app keeps writing `notes` and reading below it, and writes nothing below it any more.
    val owned = ownedPod()
    val notes = owned.context("notes")
    val work = owned.context("notes/work")
    val token = didWeb.accessToken(owned.pod, managing(owned))
    val bob = person()
    podGrantsFacade.addWebIdGrants(owned.hosted(), bob, listOf("$notes#read**", "$notes#write**"), grantedBy = owned.webId)
    mintScopedToken(owned.pod.name, listOf("$notes#read**", "$notes#write**"), webId = bob)

    val narrowed = put("${grantsOf(owned, notes)}/people/${b64(bob)}", token, """{"permissions": ["write", "read**"]}""")

    assertEquals(200, narrowed.statusCode, narrowed.responseBody)
    val onNotes = list(json(narrowed)["delegations"]).single()
    assertEquals<Set<Any?>>(setOf("write", "read**"), list(onNotes["grants"]).mapTo(mutableSetOf()) { it["permission"] })
    val onWork = list(list(holders(owned, work, token)["people"]).single { it["web_id"] == bob }["delegations"]).single()
    assertEquals(listOf("read"), onWork["permissions"], "below notes the app reads and no longer writes")
  }

  @Test
  fun `withdrawing a person again finishes a withdrawal that was interrupted`() {
    // `#494`: the person's grant went, and the pod stopped before their app's delegation followed.
    // The owner's console sends the same withdrawal again, and it ends the delegation.
    val owned = ownedPod()
    val notes = owned.context("notes")
    val note = sempodsTestFactory.seedEvent(pod = owned.pod.name, context = URI(notes))
    val token = didWeb.accessToken(owned.pod, managing(owned))
    val bob = person()
    podGrantsFacade.addWebIdGrants(owned.hosted(), bob, listOf("$notes#read"), grantedBy = owned.webId)
    val bobsApp = mintScopedToken(owned.pod.name, listOf("$notes#read"), webId = bob)
    webIdGrantsDao.deleteGrants(checkNotNull(owned.pod.id), bob, listOf("$notes#read"))
    assertEquals(200, read(note, bobsApp).statusCode, "the interrupted withdrawal left the delegation reading")

    val again = delete("${grantsOf(owned, notes)}/people/${b64(bob)}", token)

    assertEquals(204, again.statusCode, again.responseBody)
    assertRefused(read(note, bobsApp))
    assertEquals(404, delete("${grantsOf(owned, notes)}/people/${b64(bob)}", token).statusCode, "nothing is left to withdraw")
  }

  @Test
  fun `withdrawing a person again finishes an interrupted withdrawal beside an inherited grant`() {
    // `#494` where an inherited grant stays: Bob reads `notes` and below it, and writes
    // `notes/work`. His write went, and the pod stopped before his app's delegation followed. His
    // read still lists him on `notes/work`, and sending the withdrawal again takes the app's write.
    val owned = ownedPod()
    val notes = owned.context("notes")
    val work = owned.context("notes/work")
    val token = didWeb.accessToken(owned.pod, managing(owned))
    val bob = person()
    podGrantsFacade.addWebIdGrants(owned.hosted(), bob, listOf("$notes#read**", "$work#write"), grantedBy = owned.webId)
    mintScopedToken(owned.pod.name, listOf("$work#read", "$work#write"), webId = bob)
    webIdGrantsDao.deleteGrants(checkNotNull(owned.pod.id), bob, listOf("$work#write"))

    val again = delete("${grantsOf(owned, work)}/people/${b64(bob)}", token)

    assertEquals(204, again.statusCode, again.responseBody)
    val delegation = list(list(holders(owned, work, token)["people"]).single()["delegations"]).single()
    assertEquals(listOf("read"), delegation["permissions"], "the app keeps what Bob's inherited read backs")
    val refused = delete("${grantsOf(owned, work)}/people/${b64(bob)}", token)
    assertEquals(409, refused.statusCode, "only the inherited grant is left: ${refused.responseBody}")
  }

  @Test
  fun `an inherited grant is refused with the ancestor it comes from`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val work = owned.context("notes/work")
    val token = didWeb.accessToken(owned.pod, managing(owned))
    val bob = person()
    podGrantsFacade.addWebIdGrants(owned.hosted(), bob, listOf("$notes#manage**"), grantedBy = owned.webId)

    val refused = delete("${grantsOf(owned, work)}/people/${b64(bob)}", token)

    assertEquals(409, refused.statusCode, refused.responseBody)
    assertEquals(listOf(notes), json(refused)["inherited_from"])
    assertEquals(bob, list(holders(owned, work, token)["people"]).single()["web_id"], "nothing withdrawn")
  }

  @Test
  fun `withdrawing a direct grant leaves an inherited one standing`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val work = owned.context("notes/work")
    val token = didWeb.accessToken(owned.pod, managing(owned))
    val bob = person()
    podGrantsFacade.addWebIdGrants(owned.hosted(), bob, listOf("$notes#manage**", "$work#read"), grantedBy = owned.webId)

    assertEquals(204, delete("${grantsOf(owned, work)}/people/${b64(bob)}", token).statusCode)

    val person = list(holders(owned, work, token)["people"]).single()
    assertEquals(listOf(mapOf("permission" to "manage**", "inherited_from" to notes)), person["grants"])
  }

  @Test
  fun `withdrawing the owner's delegation refuses that app on its next request`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val note = sempodsTestFactory.seedEvent(pod = owned.pod.name, context = URI(notes))
    val token = didWeb.accessToken(owned.pod, managing(owned))
    val ownersApp = mintScopedToken(owned.pod.name, listOf("$notes#read", "$notes#write"), webId = owned.webId)
    assertEquals(200, read(note, ownersApp).statusCode, "reachable before")

    val withdrawn = delete("${grantsOf(owned, notes)}/apps/${b64(MINTED_CLIENT_ID)}", token)

    assertEquals(204, withdrawn.statusCode, withdrawn.responseBody)
    assertRefused(read(note, ownersApp))
    assertEquals(emptyList<Map<String, Any?>>(), list(holders(owned, notes, token)["apps"]))
    assertEquals(404, delete("${grantsOf(owned, notes)}/apps/${b64(MINTED_CLIENT_ID)}", token).statusCode, "nothing left to withdraw")
  }

  @Test
  fun `withdrawing one person's delegation leaves their grants, their other apps and another person's delegation to the same app`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val note = sempodsTestFactory.seedEvent(pod = owned.pod.name, context = URI(notes))
    val token = didWeb.accessToken(owned.pod, managing(owned))
    val podId = checkNotNull(owned.pod.id)
    val (bob, carol) = person() to person()
    listOf(bob, carol).forEach { podGrantsFacade.addWebIdGrants(owned.hosted(), it, listOf("$notes#read"), grantedBy = owned.webId) }
    // Bob and Carol signed in to one app, and Bob to another as well.
    val bobsApp = mintScopedToken(owned.pod.name, listOf("$notes#read"), webId = bob)
    val carolsApp = mintScopedToken(owned.pod.name, listOf("$notes#read"), webId = carol)
    podGrantsDao.replaceGrants(podId, "did:web:other.example", bob, setOf("$notes#read"), listOf(bob), bob)
    val route = "${grantsOf(owned, notes)}/people/${b64(bob)}/apps/${b64(MINTED_CLIENT_ID)}"

    val withdrawn = delete(route, token)

    assertEquals(204, withdrawn.statusCode, withdrawn.responseBody)
    assertRefused(read(note, bobsApp))
    assertEquals(200, read(note, carolsApp).statusCode, "Carol's delegation to the same app stays")
    assertEquals(setOf("$notes#read"), podGrantsFacade.resolveUserGrants(owned.hosted(), listOf(bob)).toSet(), "Bob's own grant stays")
    val people = list(holders(owned, notes, token)["people"]).associateBy { it["web_id"] }
    assertEquals(listOf("did:web:other.example"), list(people.getValue(bob)["delegations"]).map { it["client_id"] })
    assertEquals(listOf(MINTED_CLIENT_ID), list(people.getValue(carol)["delegations"]).map { it["client_id"] })
    assertEquals(404, delete(route, token).statusCode, "nothing left to withdraw")
    val audited = auditLog.findRecent(podId).first { it.grantChange != null }.grantChange
    assertEquals(AuditedGrantChange(MINTED_CLIENT_ID, notes, before = setOf("$notes#read"), after = emptySet()), audited)
  }

  @Test
  fun `a person's delegation from an ancestor is refused with that ancestor, and withdrawn there`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val work = owned.context("notes/work")
    val token = didWeb.accessToken(owned.pod, managing(owned))
    val bob = person()
    podGrantsFacade.addWebIdGrants(owned.hosted(), bob, listOf("$notes#read**"), grantedBy = owned.webId)
    mintScopedToken(owned.pod.name, listOf("$notes#read**"), webId = bob)
    fun route(context: String) = "${grantsOf(owned, context)}/people/${b64(bob)}/apps/${b64(MINTED_CLIENT_ID)}"

    val refused = delete(route(work), token)

    assertEquals(409, refused.statusCode, refused.responseBody)
    assertEquals(listOf(notes), json(refused)["inherited_from"])
    assertEquals(204, delete(route(notes), token).statusCode)
    val onWork = list(holders(owned, work, token)["people"]).single()
    assertEquals(emptyList<Any?>(), onWork["delegations"], "the app reaches notes/work no longer")
    assertEquals(listOf(mapOf("permission" to "read**", "inherited_from" to notes)), onWork["grants"], "Bob still does")
  }

  @Test
  fun `manage on every context is listed and withdrawn at the namespace the 409 names, and the app keeps its other grants`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val diary = owned.context("diary")
    val namespace = "${podBase(owned)}/_system/contexts"
    val token = didWeb.accessToken(owned.pod, managing(owned))
    mintScopedToken(owned.pod.name, listOf("$namespace#manage**", "$notes#read"), webId = owned.webId)
    val refused = delete("${grantsOf(owned, diary)}/apps/${b64(MINTED_CLIENT_ID)}", token)
    assertEquals(409, refused.statusCode, refused.responseBody)
    assertEquals(listOf(namespace), json(refused)["inherited_from"])
    assertEquals(listOf("manage"), list(holders(owned, namespace, token)["apps"]).single()["permissions"])

    val withdrawn = delete("${grantsOf(owned, namespace)}/apps/${b64(MINTED_CLIENT_ID)}", token)

    assertEquals(204, withdrawn.statusCode, withdrawn.responseBody)
    assertEquals(emptyList<Map<String, Any?>>(), list(holders(owned, diary, token)["apps"]))
    assertEquals(listOf("read"), list(holders(owned, notes, token)["apps"]).single()["permissions"], "its read of notes stays")
    val counted = list(json(get("${podBase(owned)}/_system/auth/grants", token))["contexts"]).map { it["context_iri"] }
    assertEquals(setOf(notes, diary), counted.toSet(), "the counts answer the registered contexts alone")
  }

  @Test
  fun `a person is given manage on every context at the namespace, and nothing else there`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val namespace = "${podBase(owned)}/_system/contexts"
    val token = didWeb.accessToken(owned.pod, managing(owned))
    val bob = person()
    val route = "${grantsOf(owned, namespace)}/people/${b64(bob)}"
    for (body in listOf("""{"permissions":["read"]}""", """{"permissions":["manage**","write**"]}""")) {
      assertEquals(400, put(route, token, body).statusCode, body)
    }

    val set = put(route, token, """{"permissions":["manage**"]}""")

    assertEquals(200, set.statusCode, set.responseBody)
    assertEquals(setOf("$namespace#manage**"), podGrantsFacade.resolveUserGrants(owned.hosted(), listOf(bob)).toSet())
    val onNotes = list(holders(owned, notes, token)["people"]).single()
    assertEquals(listOf(mapOf("permission" to "manage**", "inherited_from" to namespace)), onNotes["grants"])
  }

  @Test
  fun `withdrawing a service needs the grants version it was read at`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val other = owned.context("other")
    val note = sempodsTestFactory.seedEvent(pod = owned.pod.name, context = URI(notes))
    val token = didWeb.accessToken(owned.pod, managing(owned))
    val sync = services.register(owned.pod)
    services.confirm(owned.pod, sync.clientId, owned.cookie, setOf("$notes#read", "$other#read"))
    val syncToken = services.accessToken(owned.pod, sync)
    assertEquals(200, read(note, syncToken).statusCode, "reachable before")
    val version = (list(holders(owned, notes, token)["services"]).single()["grants_version"] as Number).toLong()
    val route = "${grantsOf(owned, notes)}/services/${b64(sync.clientId)}"

    assertEquals(428, delete(route, token).statusCode)
    assertEquals(400, delete(route, token, ifMatch = "*").statusCode)
    assertEquals(412, delete(route, token, ifMatch = "\"${version + 1}\"").statusCode)
    val withdrawn = delete(route, token, ifMatch = "\"$version\"")

    assertEquals(204, withdrawn.statusCode, withdrawn.responseBody)
    assertRefused(read(note, syncToken))
    assertEquals(listOf(other), services.contexts(owned.pod, syncToken), "its other grant stays")
    assertEquals(412, delete(route, token, ifMatch = "\"$version\"").statusCode, "the version moved")
  }

  @Test
  fun `a former owner's delegations are listed under them and withdrawn with them`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val formerApp = mintScopedToken(owned.pod.name, listOf("$notes#write"), webId = owned.webId)
    val note = sempodsTestFactory.seedEvent(pod = owned.pod.name, context = URI(notes))
    val newOwner = Owned(owned.pod, webIdUriDeriver.deriveFromEmail(sempodsTestFactory.newOwner().email))
    podDao.setOwner(checkNotNull(owned.pod.id), newOwner.webId)
    val token = didWeb.accessToken(owned.pod, managing(newOwner))

    // `seedEvent` writes through an app of its own, which is listed beside the former owner.
    val former = list(holders(newOwner, notes, token)["people"]).single { it["web_id"] == owned.webId }
    assertEquals(emptyList<Any?>(), former["grants"], "holding no grant of their own")
    assertEquals(MINTED_CLIENT_ID, list(former["delegations"]).single()["client_id"])

    assertEquals(204, delete("${grantsOf(newOwner, notes)}/people/${b64(owned.webId)}", token).statusCode)
    assertRefused(read(note, formerApp))
  }

  @Test
  fun `a holder that reaches nothing on the context is 404`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val token = didWeb.accessToken(owned.pod, managing(owned))

    assertEquals(404, delete("${grantsOf(owned, notes)}/people/${b64(person())}", token).statusCode)
    assertEquals(404, delete("${grantsOf(owned, notes)}/apps/${b64("dyn:nobody")}", token).statusCode)
    assertEquals(404, delete("${grantsOf(owned, notes)}/services/${b64("svc:nobody")}", token, ifMatch = "\"1\"").statusCode)
    val bob = person()
    podGrantsFacade.addWebIdGrants(owned.hosted(), bob, listOf("$notes#read"), grantedBy = owned.webId)
    mintScopedToken(owned.pod.name, listOf("$notes#read"), webId = owned.webId)
    fun delegation(webId: String) = delete("${grantsOf(owned, notes)}/people/${b64(webId)}/apps/${b64(MINTED_CLIENT_ID)}", token)
    assertEquals(404, delegation(bob).statusCode, "Bob delegated nothing to it")
    assertEquals(404, delegation(owned.webId).statusCode, "the owner's apps are withdrawn under apps")
  }

  @Test
  fun `the client reads what the pod answers and withdraws through it`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val work = owned.context("notes/work")
    val token = didWeb.accessToken(owned.pod, managing(owned))
    val bob = person()
    podGrantsFacade.addWebIdGrants(owned.hosted(), bob, listOf("$notes#write**", "$notes#manage**", "$work#read"), grantedBy = owned.webId)
    mintScopedToken(owned.pod.name, listOf("$work#read"), webId = bob)
    val grants = podAccess.sessionFor(owned.pod.name, SempodsRequestAuth.bearer(token)).let { SempodsPodGrants(it.session, it.calls) }

    val notesCounts = checkNotNull(grants.counts().body).single { it.contextIri == notes }
    assertEquals(1, notesCounts.people, "Bob, and nobody else on notes")
    assertEquals(0, notesCounts.managers.people, "Bob reaches the data, so he counts as a holder and not as a manager")
    val person = checkNotNull(grants.holders(work).body).people.single { it.webId == bob }
    assertEquals(SempodsPermission.entries.toSet(), person.permissions)
    assertTrue(person.reachesData)
    assertEquals(setOf(notes), person.grants.mapNotNullTo(mutableSetOf()) { it.inheritedFrom })
    assertEquals(MINTED_CLIENT_ID, person.delegations.single().clientId)

    assertTrue(grants.withdrawPerson(work, bob))
    assertEquals(409, assertThrows<SempodsStatusException> { grants.withdrawPerson(work, bob) }.status, "only the inherited one is left")
    assertTrue(grants.withdrawPerson(notes, bob))
    assertTrue(checkNotNull(grants.holders(work).body).people.none { it.webId == bob })
  }

  @Test
  fun `two WebIDs one consent named are one person, and withdrawing them withdraws both`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val note = sempodsTestFactory.seedEvent(pod = owned.pod.name, context = URI(notes))
    val token = didWeb.accessToken(owned.pod, managing(owned))
    val (first, second) = person() to person()
    podGrantsFacade.addWebIdGrants(owned.hosted(), first, listOf("$notes#read"), grantedBy = owned.webId)
    podGrantsFacade.addWebIdGrants(owned.hosted(), second, listOf("$notes#read"), grantedBy = owned.webId)
    val app = mintScopedToken(owned.pod.name, listOf("$notes#read"), webId = first)
    podGrantsFacade.recordConsentedSubjectUris(checkNotNull(owned.pod.id).toPodId(), MINTED_CLIENT_ID, first, listOf(second))

    val people = list(holders(owned, notes, token)["people"]).filter { it["web_id"] == first || it["web_id"] == second }
    assertEquals(1, people.size, "one person: $people")
    assertEquals(204, delete("${grantsOf(owned, notes)}/people/${b64(second)}", token).statusCode)

    assertRefused(read(note, app))
    assertTrue(list(holders(owned, notes, token)["people"]).none { it["web_id"] == first || it["web_id"] == second })
  }

  @Test
  fun `WebIDs linked in a chain are withdrawn together, and no delegation between them survives`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val note = sempodsTestFactory.seedEvent(pod = owned.pod.name, context = URI(notes))
    val token = didWeb.accessToken(owned.pod, managing(owned))
    val (a, b, c) = Triple(person(), person(), person())
    listOf(a, b, c).forEach { podGrantsFacade.addWebIdGrants(owned.hosted(), it, listOf("$notes#read"), grantedBy = owned.webId) }
    val podId = checkNotNull(owned.pod.id)
    // A delegation recorded under {A, B}, and one under {B, C}.
    val firstApp = mintScopedToken(owned.pod.name, listOf("$notes#read"), webId = a)
    podGrantsFacade.recordConsentedSubjectUris(podId.toPodId(), MINTED_CLIENT_ID, a, listOf(b))
    podGrantsDao.replaceGrants(podId, "did:web:second.example", c, setOf("$notes#read"), listOf(b, c), c)

    assertEquals(1, list(holders(owned, notes, token)["people"]).count { it["web_id"] in setOf(a, b, c) }, "one person")
    assertEquals(204, delete("${grantsOf(owned, notes)}/people/${b64(c)}", token).statusCode)

    assertRefused(read(note, firstApp))
    assertEquals(emptySet(), podGrantsDao.fetchGrantStrings(podId, MINTED_CLIENT_ID, listOf(a)))
    assertEquals(emptySet(), podGrantsDao.fetchGrantStrings(podId, "did:web:second.example", listOf(c)))
  }

  @Test
  fun `a former owner's delegation from an ancestor is refused with that ancestor, and a direct one is withdrawn there alone`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val work = owned.context("notes/work")
    val other = owned.context("other")
    val podId = checkNotNull(owned.pod.id)
    podGrantsDao.replaceGrants(podId, "did:web:inherited.example", owned.webId, setOf("$notes#manage**"), listOf(owned.webId), owned.webId)
    podGrantsDao.replaceGrants(podId, "did:web:direct.example", owned.webId, setOf("$work#read", "$other#read"), listOf(owned.webId), owned.webId)
    val newOwner = Owned(owned.pod, webIdUriDeriver.deriveFromEmail(sempodsTestFactory.newOwner().email))
    podDao.setOwner(podId, newOwner.webId)
    val token = didWeb.accessToken(owned.pod, managing(newOwner))
    val route = "${grantsOf(newOwner, work)}/people/${b64(owned.webId)}"

    assertEquals(204, delete(route, token).statusCode, "the direct one on notes/work")
    assertEquals(setOf("$other#read"), podGrantsDao.fetchGrantStrings(podId, "did:web:direct.example", listOf(owned.webId)), "its grant elsewhere stays")
    val refused = delete(route, token)
    assertEquals(409, refused.statusCode, refused.responseBody)
    assertEquals(listOf(notes), json(refused)["inherited_from"])
    assertEquals(setOf("$notes#manage**"), podGrantsDao.fetchGrantStrings(podId, "did:web:inherited.example", listOf(owned.webId)), "nothing withdrawn")
  }

  @Test
  fun `a WebID a later sign-in linked to the owner is the owner, with the apps it delegated to`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val podId = checkNotNull(owned.pod.id)
    val token = didWeb.accessToken(owned.pod, managing(owned))
    // An OIDC WebID holding a grant and an app of its own, before a sign-in linked it to the owner.
    val linked = person()
    podGrantsFacade.addWebIdGrants(owned.hosted(), linked, listOf("$notes#read"), grantedBy = owned.webId)
    podGrantsDao.replaceGrants(podId, "did:web:early.example", linked, setOf("$notes#read"), listOf(linked), linked)
    podGrantsDao.replaceGrants(podId, "did:web:late.example", owned.webId, setOf("$notes#read"), listOf(owned.webId, linked), owned.webId)

    val listed = holders(owned, notes, token)
    assertTrue(list(listed["people"]).none { it["web_id"] == linked }, "not another person: ${listed["people"]}")
    assertEquals(
      listOf("did:web:early.example", "did:web:late.example"),
      list(listed["apps"]).map { it["client_id"] },
    )
    assertEquals(204, delete("${grantsOf(owned, notes)}/apps/${b64("did:web:early.example")}", token).statusCode)
    assertEquals(emptySet(), podGrantsDao.fetchGrantStrings(podId, "did:web:early.example", listOf(linked)))
    assertEquals(setOf("$notes#read"), podGrantsDao.fetchGrantStrings(podId, "did:web:late.example", listOf(owned.webId)), "only that app")
  }

  @Test
  fun `withdrawing the owner's last grant for an app ends its refresh tokens, and a grant it keeps keeps them`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val other = owned.context("other")
    val token = didWeb.accessToken(owned.pod, managing(owned))
    mintScopedToken(owned.pod.name, listOf("$notes#write", "$other#read"), webId = owned.webId)
    val podId = checkNotNull(owned.pod.id).toPodId()
    refreshTokenStore.issueNewFamily(podId, owned.pod.name, MINTED_CLIENT_ID, owned.webId, emptySet(), PodRefreshTokenStore.Lifetime.SESSION)

    assertEquals(204, delete("${grantsOf(owned, notes)}/apps/${b64(MINTED_CLIENT_ID)}", token).statusCode)
    assertTrue(refreshTokenStore.liveTokens(podId, MINTED_CLIENT_ID, listOf(owned.webId)).isNotEmpty(), "it still holds other#read")
    assertEquals(204, delete("${grantsOf(owned, other)}/apps/${b64(MINTED_CLIENT_ID)}", token).statusCode)
    assertTrue(refreshTokenStore.liveTokens(podId, MINTED_CLIENT_ID, listOf(owned.webId)).isEmpty(), "nothing left, so its session ends")
  }

  @Test
  fun `a service holding the authority is listed with its grants but can do nothing with them`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val service = managing(owned)
    services.confirm(owned.pod, service.did, owned.cookie, setOf("$notes#read"))
    val token = didWeb.accessToken(owned.pod, service)

    val listed = list(holders(owned, notes, token)["services"]).single()
    assertEquals(listOf(mapOf("permission" to "read", "inherited_from" to null)), listed["grants"])
    assertEquals(emptyList<Any?>(), listed["permissions"], "its tokens reach no data")
    val counts = json(get("${podBase(owned)}/_system/auth/grants", token))
    assertEquals(0, list(counts["contexts"]).single { it["context_iri"] == notes }["services"])
  }

  @Test
  fun `a service's token from before the authority reaches nothing once the owner grants it`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val note = sempodsTestFactory.seedEvent(pod = owned.pod.name, context = URI(notes))
    val service = didWeb.registered(owned.pod, DidWebServiceFixture.newService())
    services.confirm(owned.pod, service.did, owned.cookie, setOf("$notes#read"))
    val earlier = didWeb.accessToken(owned.pod, service)
    assertEquals(200, read(note, earlier).statusCode, "reachable before")

    val confirmed = delegated.submit(services.page(openManagement(owned, service.did)), owned.cookie, scopes = emptySet(), approveManagement = true)
    assertEquals(200, confirmed.statusCode, confirmed.responseBody)

    assertRefused(read(note, earlier))
    val listed = list(holders(owned, notes, didWeb.accessToken(owned.pod, service))["services"]).single()
    assertEquals(emptyList<Any?>(), listed["permissions"], "the listing and the data agree")
  }

  @Test
  fun `an app is named by the name it registered with`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val token = didWeb.accessToken(owned.pod, managing(owned))
    val app = delegated.register(owned.pod)
    podGrantsDao.replaceGrants(checkNotNull(owned.pod.id), app.clientId, owned.webId, setOf("$notes#read"), listOf(owned.webId), owned.webId)

    assertEquals("Delegated App", list(holders(owned, notes, token)["apps"]).single { it["client_id"] == app.clientId }["client_name"])
  }

  // ── Helpers ─────────────────────────────────────────────────────────────────

  /** One request to every route, for the authorization cases. */
  // ── Setting a person's grants ──────────────────────────────────────────────

  @Test
  fun `setting a person's grants answers their entry, and they hold them`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val token = didWeb.accessToken(owned.pod, managing(owned))
    val bob = person()

    val set = put("${grantsOf(owned, notes)}/people/${b64(bob)}", token, """{"permissions":["write","read"]}""")

    assertEquals(200, set.statusCode, set.responseBody)
    assertEquals(bob, json(set)["web_id"])
    assertEquals(listOf("read", "write"), json(set)["permissions"])
    assertEquals(setOf("$notes#read", "$notes#write"), podGrantsFacade.resolveUserGrants(owned.hosted(), listOf(bob)).toSet())
    assertEquals(json(set), list(holders(owned, notes, token)["people"]).single(), "the entry the listing shows")
  }

  @Test
  fun `setting fewer grants narrows the person's apps, and setting more widens none`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val token = didWeb.accessToken(owned.pod, managing(owned))
    val bob = person()
    podGrantsFacade.addWebIdGrants(owned.hosted(), bob, listOf("$notes#read", "$notes#write"), grantedBy = owned.webId)
    mintScopedToken(owned.pod.name, listOf("$notes#read", "$notes#write"), webId = bob)
    fun delegated() = list(list(holders(owned, notes, token)["people"]).single()["delegations"]).single()["permissions"]

    assertEquals(200, put("${grantsOf(owned, notes)}/people/${b64(bob)}", token, """{"permissions":["read"]}""").statusCode)
    assertEquals(listOf("read"), delegated(), "write is gone from the app too")

    assertEquals(200, put("${grantsOf(owned, notes)}/people/${b64(bob)}", token, """{"permissions":["read","write"]}""").statusCode)
    assertEquals(listOf("read"), delegated(), "the app gains write only from Bob's own consent")
  }

  @Test
  fun `replacing write with read keeps a read delegation it still backs`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val token = didWeb.accessToken(owned.pod, managing(owned))
    val bob = person()
    podGrantsFacade.addWebIdGrants(owned.hosted(), bob, listOf("$notes#write"), grantedBy = owned.webId)
    val bobsApp = mintScopedToken(owned.pod.name, listOf("$notes#read"), webId = bob)
    val note = sempodsTestFactory.seedEvent(pod = owned.pod.name, context = URI(notes))

    assertEquals(200, put("${grantsOf(owned, notes)}/people/${b64(bob)}", token, """{"permissions":["read"]}""").statusCode)

    // The seeding above holds a grant of its own, so Bob is picked out by name.
    val bobListed = list(holders(owned, notes, token)["people"]).single { it["web_id"] == bob }
    assertEquals(listOf("read"), list(bobListed["delegations"]).single()["permissions"])
    assertEquals(200, read(note, bobsApp).statusCode, "the app still reads")
  }

  @Test
  fun `setting leaves a grant from an ancestor's manage as it is`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val work = owned.context("notes/work")
    val token = didWeb.accessToken(owned.pod, managing(owned))
    val bob = person()
    podGrantsFacade.addWebIdGrants(owned.hosted(), bob, listOf("$notes#manage**"), grantedBy = owned.webId)

    val set = put("${grantsOf(owned, work)}/people/${b64(bob)}", token, """{"permissions":["read"]}""")

    assertEquals(200, set.statusCode, set.responseBody)
    assertTrue(list(json(set)["grants"]).any { it["inherited_from"] == notes }, "${json(set)}")
    assertTrue("$notes#manage**" in podGrantsFacade.resolveUserGrants(owned.hosted(), listOf(bob)))
  }

  @Test
  fun `the owner, a WebID that is no http IRI, a body naming no permission and an unregistered context are refused`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val token = didWeb.accessToken(owned.pod, managing(owned))
    val bob = person()
    fun set(webId: String, body: String, context: String = notes) = put("${grantsOf(owned, context)}/people/${b64(webId)}", token, body)

    assertEquals(400, set(owned.webId, """{"permissions":["read"]}""").statusCode, "the owner")
    assertEquals(400, set("urn:example:bob", """{"permissions":["read"]}""").statusCode, "no http IRI")
    for (body in listOf("""{"permissions":[]}""", """{"permissions":["append"]}""", """["read"]""", """{"permissions":["read"],"x":1}""", "")) {
      assertEquals(400, set(bob, body).statusCode, body)
    }
    assertEquals(404, set(bob, """{"permissions":["read"]}""", context = owned.contextIri("nowhere")).statusCode)
    assertTrue(podGrantsFacade.resolveUserGrants(owned.hosted(), listOf(bob)).isEmpty(), "nothing was granted")
  }

  @Test
  fun `an authority approved before it could share lists and withdraws, and sets only once approved again`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val service = DidWebServiceFixture.newService()
    serviceClientStore.registerDidWeb(
      owned.hosted(), service.did, label = "Console", redirectUris = emptyList(), provisional = false,
      management = ServiceManagementAuthority(
        grantedBy = owned.webId,
        subjectUris = setOf(owned.webId),
        grantedAt = Instant.now(),
        scopes = setOf(GRANTS_MANAGE_SCOPE),
        consent = PrivilegedAuthorityRows.FIRST_CONSENT,
      ),
    )
    val bob = person()
    val token = didWeb.accessToken(owned.pod, service)

    assertEquals(200, get(grantsOf(owned, notes), token).statusCode, "listing stays")
    val refused = put("${grantsOf(owned, notes)}/people/${b64(bob)}", token, """{"permissions":["read"]}""")
    assertEquals(403, refused.statusCode, refused.responseBody)
    assertTrue("approved before it covered this" in refused.responseBody, refused.responseBody)

    val page = openManagement(owned, service.did)
    assertTrue("Allow again" in page.responseBody && "share your data with others" in page.responseBody, page.responseBody)
    val renewed = delegated.submit(services.page(page), owned.cookie, scopes = emptySet(), approveManagement = true)
    assertEquals(200, renewed.statusCode, renewed.responseBody)

    val set = put("${grantsOf(owned, notes)}/people/${b64(bob)}", didWeb.accessToken(owned.pod, service), """{"permissions":["read"]}""")
    assertEquals(200, set.statusCode, set.responseBody)
  }

  @Test
  fun `the audit log records each answer, and what a change changed`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val service = managing(owned)
    val token = didWeb.accessToken(owned.pod, service)
    val bob = person()

    assertEquals(200, put("${grantsOf(owned, notes)}/people/${b64(bob)}", token, """{"permissions":["read"]}""").statusCode)
    assertEquals(204, delete("${grantsOf(owned, notes)}/people/${b64(bob)}", token).statusCode)
    assertEquals(404, get(grantsOf(owned, owned.contextIri("nowhere")), token).statusCode)

    val rows = auditLog.findRecent(checkNotNull(owned.pod.id)).filter { it.clientId == service.did }.reversed()
    assertEquals(listOf(200, 204, 404), rows.map { it.statusCode })
    assertEquals(AuditedGrantChange(bob, notes, before = emptySet(), after = setOf("$notes#read")), rows[0].grantChange)
    assertEquals(AuditedGrantChange(bob, notes, before = setOf("$notes#read"), after = emptySet()), rows[1].grantChange)
    assertNull(rows[2].grantChange, "a read changes nothing")
  }

  @Test
  fun `revoking an app is recorded with every grant it held, and the owner and a malformed segment are refused`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val other = owned.context("other")
    val service = managing(owned)
    val token = didWeb.accessToken(owned.pod, service)
    mintScopedToken(owned.pod.name, listOf("$notes#write", "$other#read"), webId = owned.webId)
    val revoke = "${podBase(owned)}/_system/auth/grants"

    val owner = delete("$revoke/people/${b64(owned.webId)}/apps/${b64(MINTED_CLIENT_ID)}", token)
    assertEquals(404, owner.statusCode, "the owner is no person")
    assertEquals("this WebID names the owner, whose apps are revoked under apps, not people", json(owner)["error_description"])
    assertEquals(400, delete("$revoke/apps/not*base64", token).statusCode)
    assertEquals(204, delete("$revoke/apps/${b64(MINTED_CLIENT_ID)}", token).statusCode)
    val nothingLeft = delete("$revoke/apps/${b64(MINTED_CLIENT_ID)}", token)
    assertEquals(404, nothingLeft.statusCode, "nothing left")
    assertEquals("this app holds nothing for this holder within this caller's reach", json(nothingLeft)["error_description"])

    val podId = checkNotNull(owned.pod.id)
    assertEquals(emptySet(), podGrantsDao.fetchGrantStrings(podId, MINTED_CLIENT_ID, listOf(owned.webId)))
    val revoked = auditLog.findRecent(podId).filter { it.clientId == service.did && it.statusCode == 204 }.single()
    assertEquals(AuditedGrantChange(MINTED_CLIENT_ID, context = null, before = setOf("$notes#write", "$other#read"), after = emptySet()), revoked.grantChange)
  }

  @Test
  fun `setting and withdrawing on one context leave a person's delegations on another`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val photos = owned.context("photos")
    mintScopedToken(owned.pod.name, listOf("$notes#write", "$photos#read"), webId = owned.webId)
    val newOwner = Owned(owned.pod, webIdUriDeriver.deriveFromEmail(sempodsTestFactory.newOwner().email))
    podDao.setOwner(checkNotNull(owned.pod.id), newOwner.webId)
    val token = didWeb.accessToken(owned.pod, managing(newOwner))
    fun onPhotos() = list(holders(newOwner, photos, token)["people"]).single { it["web_id"] == owned.webId }["delegations"]

    // The former owner's delegation on photos is backed by nothing, and is not this change's to end.
    assertEquals(200, put("${grantsOf(newOwner, notes)}/people/${b64(owned.webId)}", token, """{"permissions":["read"]}""").statusCode)
    assertEquals(listOf("read"), list(onPhotos()).single()["permissions"])
    assertEquals(204, delete("${grantsOf(newOwner, notes)}/people/${b64(owned.webId)}", token).statusCode)
    assertEquals(listOf("read"), list(onPhotos()).single()["permissions"])
  }

  @Test
  fun `a person named by a WebID only a delegation linked is found again after narrowing`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val token = didWeb.accessToken(owned.pod, managing(owned))
    val (stored, linked) = person() to person()
    podGrantsFacade.addWebIdGrants(owned.hosted(), stored, listOf("$notes#write"), grantedBy = owned.webId)
    mintScopedToken(owned.pod.name, listOf("$notes#write"), webId = stored)
    podGrantsFacade.recordConsentedSubjectUris(checkNotNull(owned.pod.id).toPodId(), MINTED_CLIENT_ID, stored, listOf(linked))

    val set = put("${grantsOf(owned, notes)}/people/${b64(linked)}", token, """{"permissions":["read"]}""")

    assertEquals(200, set.statusCode, set.responseBody)
    assertEquals(stored, json(set)["web_id"])
    assertEquals(listOf("read"), json(set)["permissions"])
    val audited = auditLog.findRecent(checkNotNull(owned.pod.id)).first { it.grantChange != null }.grantChange
    assertEquals(AuditedGrantChange(linked, notes, before = setOf("$notes#write"), after = setOf("$notes#read")), audited)
  }

  @Test
  fun `the entry a set answers names the person's apps as the listing does`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val token = didWeb.accessToken(owned.pod, managing(owned))
    val bob = person()
    podGrantsFacade.addWebIdGrants(owned.hosted(), bob, listOf("$notes#read"), grantedBy = owned.webId)
    val app = delegated.register(owned.pod)
    podGrantsDao.replaceGrants(checkNotNull(owned.pod.id), app.clientId, bob, setOf("$notes#read"), listOf(bob), bob)

    val set = put("${grantsOf(owned, notes)}/people/${b64(bob)}", token, """{"permissions":["read","write"]}""")

    assertEquals(200, set.statusCode, set.responseBody)
    assertEquals("Delegated App", list(json(set)["delegations"]).single()["client_name"])
    assertEquals(json(set), list(holders(owned, notes, token)["people"]).single { it["web_id"] == bob })
  }

  @Test
  fun `a grant stored under the URN twin is listed by the https WebID, which a set takes`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val token = didWeb.accessToken(owned.pod, managing(owned))
    val bob = webIdUriDeriver.deriveFromEmail("bob-${UUID.randomUUID()}@example.org")
    val urn = webIdUriDeriver.derivableAliases(bob).single { it.startsWith("urn:") }
    podGrantsFacade.addWebIdGrants(owned.hosted(), urn, listOf("$notes#read"), grantedBy = owned.webId)

    val listed = list(holders(owned, notes, token)["people"]).single()["web_id"] as String
    assertEquals(bob, listed)
    val set = put("${grantsOf(owned, notes)}/people/${b64(listed)}", token, """{"permissions":["write"]}""")
    assertEquals(200, set.statusCode, set.responseBody)
    assertEquals(listOf("write"), list(json(set)["grants"]).map { it["permission"] }, "read is replaced, not kept beside it")
  }

  @Test
  fun `a WebID's scheme is read in any case`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val token = didWeb.accessToken(owned.pod, managing(owned))
    val bob = "HTTPS://id.test/person-${UUID.randomUUID()}"

    val set = put("${grantsOf(owned, notes)}/people/${b64(bob)}", token, """{"permissions":["read"]}""")

    assertEquals(200, set.statusCode, set.responseBody)
  }

  @Test
  fun `a management page an older build rendered is recorded under the first text`() {
    val owned = ownedPod()
    val service = didWeb.registered(owned.pod, DidWebServiceFixture.newService())
    val page = services.page(openManagement(owned, service.did))
    val shown = checkNotNull(consentTransactionStore.consume(page.hidden.getValue("csrf")))
    assertEquals(ServiceManagementAuthority.CURRENT_CONSENT, shown.consentText, "this build records the text it shows")
    // The same screen as a build that recorded no text left it.
    val older = consentTransactionStore.issue(
      shown.pod, shown.webId, shown.consentGeneration, shown.offeredFeatureScopes, shown.disconnects, checkNotNull(shown.binding),
    )

    val confirmed = http.preparePost(page.action)
      .addHeader("Content-Type", "application/x-www-form-urlencoded")
      .addHeader("Cookie", owned.cookie)
      .setBody((page.hidden + ("csrf" to older)).entries.joinToString("&") { (name, value) -> "$name=${URLEncoder.encode(value, Charsets.UTF_8)}" })
      .setFollowRedirect(false)
      .execute()

    assertEquals(200, confirmed.statusCode, confirmed.responseBody)
    val management = checkNotNull(serviceClientStore.find(checkNotNull(owned.pod.id).toPodId(), service.did)?.management)
    assertEquals(PrivilegedAuthorityRows.FIRST_CONSENT, management.consent)
  }

  private fun everyRoute(owned: Owned, context: String, bearer: String?): List<TestHttpResponse> {
    fun auth(request: org.sempods.commons.okhttp.TestHttpRequest) = request.apply { bearer?.let { addHeader("Authorization", "Bearer $it") } }
    val base = grantsOf(owned, context)
    return listOf(
      auth(http.prepareGet("${podBase(owned)}/_system/auth/grants")).execute(),
      auth(http.prepareGet(base)).execute(),
      auth(http.prepareDelete("$base/people/${b64(person())}")).execute(),
      auth(http.prepareDelete("$base/people/${b64(person())}/apps/${b64("dyn:x")}")).execute(),
      auth(http.preparePut("$base/people/${b64(person())}").setBody("""{"permissions":["read"]}""")).execute(),
      auth(http.prepareDelete("$base/apps/${b64("dyn:x")}")).execute(),
      auth(http.prepareDelete("${podBase(owned)}/_system/auth/grants/apps/${b64("dyn:x")}")).execute(),
      auth(http.prepareDelete("${podBase(owned)}/_system/auth/grants/people/${b64(person())}/apps/${b64("dyn:x")}")).execute(),
      auth(http.prepareDelete("$base/services/${b64("svc:x")}").addHeader("If-Match", "\"1\"")).execute(),
      // The precondition is asked about only once the authority stood.
      auth(http.prepareDelete("$base/services/${b64("svc:x")}")).execute(),
      auth(http.prepareDelete("$base/services/${b64("svc:x")}").addHeader("If-Match", "*")).execute(),
    )
  }

  /** A did:web service registered on [owned]'s pod, holding the authority its owner approved. */
  private fun managing(owned: Owned): DidWebService {
    val service = didWeb.registered(owned.pod, DidWebServiceFixture.newService())
    val page = openManagement(owned, service.did)
    assertTrue("withdraw them" in page.responseBody, "the page names the grants it may withdraw")
    assertTrue("share your data with others" in page.responseBody, "and that it may share the owner's data")
    val confirmed = delegated.submit(services.page(page), owned.cookie, scopes = emptySet(), approveManagement = true)
    assertEquals(200, confirmed.statusCode, confirmed.responseBody)
    return service
  }

  private fun openManagement(owned: Owned, clientId: String): TestHttpResponse =
    http.prepareGet(services.consentUrl(owned.pod))
      .addQueryParam("client_id", clientId)
      .addQueryParam("state", "manage-1")
      .addQueryParam("authority", "manage")
      .addHeader("Cookie", owned.cookie)
      .setFollowRedirect(false)
      .execute()

  private fun holders(owned: Owned, context: String, bearer: String): Map<String, Any?> {
    val response = get(grantsOf(owned, context), bearer)
    assertEquals(200, response.statusCode, response.responseBody)
    return json(response)
  }

  private fun get(url: String, bearer: String): TestHttpResponse =
    http.prepareGet(url).addHeader("Authorization", "Bearer $bearer").execute()

  private fun put(url: String, bearer: String, body: String): TestHttpResponse =
    http.preparePut(url).addHeader("Authorization", "Bearer $bearer").addHeader("Content-Type", "application/json").setBody(body).execute()

  private fun delete(url: String, bearer: String, ifMatch: String? = null): TestHttpResponse =
    http.prepareDelete(url).addHeader("Authorization", "Bearer $bearer").apply { ifMatch?.let { addHeader("If-Match", it) } }.execute()

  private fun read(resource: URI, bearer: String): TestHttpResponse =
    http.prepareGet(resource.toString()).addHeader("Authorization", "Bearer $bearer").addHeader("Accept", "application/n-quads").execute()

  private fun assertRefused(response: TestHttpResponse) =
    assertTrue(response.statusCode == 403 || response.statusCode == 404, "status=${response.statusCode} body=${response.responseBody}")

  private fun grantsOf(owned: Owned, context: String) = "${podBase(owned)}/_system/auth/grants/${b64(context)}"

  private fun b64(value: String) = UriEncodingUtil.encodeUriToUrlSafeBase64(URI(value))

  private fun person() = "https://id.test/person-${UUID.randomUUID()}"

  @Suppress("UNCHECKED_CAST")
  private fun json(response: TestHttpResponse): Map<String, Any?> =
    JsonMappers.default().readValue(response.responseBody, Map::class.java) as Map<String, Any?>

  @Suppress("UNCHECKED_CAST")
  private fun list(value: Any?): List<Map<String, Any?>> = value as List<Map<String, Any?>>

  private fun PodDbo.hosted() = toHostedPod(sempodsUriBuilder)

  private fun Owned.hosted() = pod.hosted()

  private fun podBase(owned: Owned) = "${SempodsModule.config.apiBaseUrl}${owned.pod.name}"

  private inner class Owned(val pod: PodDbo, val webId: String) {
    val cookie: String get() = signIn(pod.name, webId).cookie

    fun contextIri(path: String): String = sempodsUriBuilder.buildContext(pod.name, path).toString()

    /** Registers a private context at [path] and answers its IRI. */
    fun context(path: String): String {
      val uri = sempodsUriBuilder.buildContext(pod.name, path)
      podFacade.createContext(podName = pod.name, contextUri = uri, public = false, label = path, description = null)
      return uri.toString()
    }
  }

  private fun ownedPod(): Owned {
    val owner = sempodsTestFactory.newOwner()
    return Owned(sempodsTestFactory.newPod(ownerUser = owner, createPublicContext = false), webIdUriDeriver.deriveFromEmail(owner.email))
  }

  private companion object {
    /** The app `mintScopedToken` delegates to. */
    const val MINTED_CLIENT_ID = "did:web:test.example"
  }
}
