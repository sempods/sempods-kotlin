package org.sempods.api.pod.system.auth

import com.google.inject.Inject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.sempods.SempodsIntegrationTest
import org.sempods.SempodsModule
import org.sempods.api.pod.system.auth.DelegatedAccessFlow.ConsentPage
import org.sempods.client.SempodsRequestAuth
import org.sempods.client.SempodsStatusException
import org.sempods.commons.identity.WebIdUriDeriver
import org.sempods.commons.json.JsonMappers
import org.sempods.commons.okhttp.TestHttpClient
import org.sempods.commons.okhttp.TestHttpResponse
import org.sempods.management.SempodsPodGrants
import org.sempods.pods.grants.PodGrantsFacade
import org.sempods.pods.mongo.persist.PodDao
import org.sempods.pods.mongo.persist.PodDbo
import org.sempods.pods.mongo.persist.toHostedPod
import java.net.URI
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * An owner console administering a pod through a delegation of `manage`, as an application: the
 * routes under `{pod}/_system/auth/grants`, called through [SempodsPodGrants] with the token the
 * owner's consent gave it. It lists and withdraws the grants anchored within its `manage`, sets
 * none, reaches no data, and administers nothing once the person behind the delegation no longer
 * holds that `manage`.
 *
 * Every console token comes from the consent dialog. The people and services it administers are
 * set up through the store, as `PodGrantsEndpointHttpTest` sets them up.
 */
class ManageDelegationGrantsHttpTest : SempodsIntegrationTest() {

  @Inject
  private lateinit var http: TestHttpClient

  @Inject
  private lateinit var flow: DelegatedAccessFlow

  @Inject
  private lateinit var services: ServiceAccessFlow

  @Inject
  private lateinit var webIdUriDeriver: WebIdUriDeriver

  @Inject
  private lateinit var podGrantsFacade: PodGrantsFacade

  @Inject
  private lateinit var podDao: PodDao

  @Test
  fun `a console the owner delegated manage on every context to lists and withdraws grants`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val note = sempodsTestFactory.seedEvent(pod = owned.pod.name, context = URI(notes))
    val bob = person()
    podGrantsFacade.addWebIdGrants(owned.hosted(), bob, listOf("$notes#read"), grantedBy = owned.webId)
    val bobsApp = mintScopedToken(owned.pod.name, listOf("$notes#read"), webId = bob)
    val sync = services.register(owned.pod)
    services.confirm(owned.pod, sync.clientId, owned.cookie, setOf("$notes#read"))
    val syncToken = services.accessToken(owned.pod, sync)
    val console = connect(owned, owned.webId, setOf(owned.everyContext))
    val grants = grants(owned, console.token)

    val holders = checkNotNull(grants.holders(notes).body)
    val counts = checkNotNull(grants.counts().body).single { it.contextIri == notes }
    // `seedEvent` writes through a person of its own, who is listed beside Bob.
    assertTrue(bob in holders.people.map { it.webId }, "${holders.people.map { it.webId }}")
    assertEquals(holders.people.size, counts.people)
    assertEquals(listOf(sync.clientId), holders.services.map { it.clientId })
    assertEquals(1, counts.services)
    assertTrue(console.clientId in holders.apps.map { it.clientId }, "the console is listed, managing every context")

    assertTrue(grants.withdrawPerson(notes, bob))
    assertTrue(grants.withdrawService(notes, sync.clientId, holders.services.single().grantsVersion))

    assertRefused(read(note, bobsApp))
    assertRefused(read(note, syncToken))
    assertRefused(read(note, console.token))
    assertTrue(checkNotNull(grants.holders(notes).body).let { after -> after.people.none { it.webId == bob } && after.services.isEmpty() })
  }

  @Test
  fun `a console withdraws another app of the owner's, and its own delegation last`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val note = sempodsTestFactory.seedEvent(pod = owned.pod.name, context = URI(notes))
    val reader = connect(owned, owned.webId, setOf("$notes#read"))
    val console = connect(owned, owned.webId, setOf(owned.everyContext))
    val grants = grants(owned, console.token)
    assertEquals(200, read(note, reader.token).statusCode)

    assertTrue(grants.withdrawApp(notes, reader.clientId))
    assertRefused(read(note, reader.token))
    // A manager withdraws a delegation anchored within its reach, its own included.
    assertTrue(grants.withdrawApp(owned.namespace, console.clientId))

    assertEquals(403, assertThrows<SempodsStatusException> { grants.counts() }.status)
  }

  @Test
  fun `a console withdraws one person's delegation, and another person's delegation to the same app stays`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val note = sempodsTestFactory.seedEvent(pod = owned.pod.name, context = URI(notes))
    val (bob, carol) = person() to person()
    listOf(bob, carol).forEach { podGrantsFacade.addWebIdGrants(owned.hosted(), it, listOf("$notes#read"), grantedBy = owned.webId) }
    val bobsApp = mintScopedToken(owned.pod.name, listOf("$notes#read"), webId = bob)
    val carolsApp = mintScopedToken(owned.pod.name, listOf("$notes#read"), webId = carol)
    val grants = grants(owned, connect(owned, owned.webId, setOf(owned.everyContext)).token)
    val app = checkNotNull(grants.holders(notes).body).people.single { it.webId == bob }.delegations.single().clientId

    assertTrue(grants.withdrawDelegation(notes, bob, app))

    assertRefused(read(note, bobsApp))
    assertEquals(200, read(note, carolsApp).statusCode, "Carol signed in to the same app")
    assertEquals(setOf("$notes#read"), podGrantsFacade.resolveUserGrants(owned.hosted(), listOf(bob)), "Bob's own grant stays")
    val people = checkNotNull(grants.holders(notes).body).people.associateBy { it.webId }
    assertTrue(people.getValue(bob).delegations.isEmpty())
    assertEquals(listOf(app), people.getValue(carol).delegations.map { it.clientId })
    assertFalse(grants.withdrawDelegation(notes, bob, app), "nothing left to withdraw")
  }

  @Test
  fun `a subtree console withdraws a delegation anchored within its reach, and is refused one inherited there or outside it`() {
    val owned = ownedPod()
    val family = owned.context("family")
    val kids = owned.context("family/kids")
    val notes = owned.context("notes")
    val inFamily = sempodsTestFactory.seedEvent(pod = owned.pod.name, context = URI(family))
    val inNotes = sempodsTestFactory.seedEvent(pod = owned.pod.name, context = URI(notes))
    val (bob, dan) = person() to person()
    podGrantsFacade.addWebIdGrants(owned.hosted(), bob, listOf("$family#manage"), grantedBy = owned.webId)
    podGrantsFacade.addWebIdGrants(owned.hosted(), dan, listOf("$family#read**", "$notes#read"), grantedBy = owned.webId)
    val dansApp = mintScopedToken(owned.pod.name, listOf("$family#read**", "$notes#read"), webId = dan)
    val console = connect(owned, bob, setOf("$family#manage"))
    val grants = grants(owned, console.token)
    val app = checkNotNull(grants.holders(family).body).people.single { it.webId == dan }.delegations.single().clientId

    assertEquals(403, assertThrows<SempodsStatusException> { grants.withdrawDelegation(notes, dan, app) }.status, "notes is outside its reach")
    val inherited = assertThrows<SempodsStatusException> { grants.withdrawDelegation(kids, dan, app) }
    assertEquals(409, inherited.status)
    assertTrue(family in inherited.bodyExcerpt, "the error document names the ancestor: ${inherited.bodyExcerpt}")

    assertTrue(grants.withdrawDelegation(family, dan, app))
    assertRefused(read(inFamily, dansApp))
    assertEquals(200, read(inNotes, dansApp).statusCode, "its grant outside the console's reach stays")
    // Bob's console withdraws its own delegation last, under Bob.
    assertTrue(grants.withdrawDelegation(family, bob, console.clientId))
    assertEquals(403, assertThrows<SempodsStatusException> { grants.counts() }.status)
    assertEquals(setOf("$family#manage"), podGrantsFacade.resolveUserGrants(owned.hosted(), listOf(bob)), "Bob keeps his manage")
  }

  @Test
  fun `a subtree console sees and changes only what is anchored within its reach`() {
    val owned = ownedPod()
    val family = owned.context("family")
    val kids = owned.context("family/kids")
    val notes = owned.context("notes")
    val (bob, carol, dan) = Triple(person(), person(), person())
    podGrantsFacade.addWebIdGrants(owned.hosted(), bob, listOf("$kids#manage"), grantedBy = owned.webId)
    podGrantsFacade.addWebIdGrants(owned.hosted(), carol, listOf("$family#write**"), grantedBy = owned.webId)
    podGrantsFacade.addWebIdGrants(owned.hosted(), dan, listOf("$kids#read"), grantedBy = owned.webId)
    val console = connect(owned, bob, setOf("$kids#manage"))
    val grants = grants(owned, console.token)

    assertEquals(listOf(kids), checkNotNull(grants.counts().body).map { it.contextIri })
    // Carol's `family#write**` reaches `family/kids`, and is anchored above the reach.
    assertEquals(setOf(bob, dan), checkNotNull(grants.holders(kids).body).people.mapTo(mutableSetOf()) { it.webId })
    for (outside in listOf(family, notes, owned.namespace, owned.contextIri("nowhere"))) {
      assertEquals(403, assertThrows<SempodsStatusException> { grants.holders(outside) }.status, outside)
    }
    assertEquals(403, assertThrows<SempodsStatusException> { grants.withdrawPerson(family, carol) }.status)
    assertFalse(grants.withdrawPerson(kids, carol), "Carol holds nothing within its reach there")
    assertEquals(setOf("$family#write**"), podGrantsFacade.resolveUserGrants(owned.hosted(), listOf(carol)))

    assertTrue(grants.withdrawPerson(kids, dan))
    assertEquals(emptySet(), podGrantsFacade.resolveUserGrants(owned.hosted(), listOf(dan)))
  }

  @Test
  fun `a subtree console learns nothing about a service it does not see`() {
    val owned = ownedPod()
    val kids = owned.context("family/kids")
    val notes = owned.context("notes")
    val bob = person()
    podGrantsFacade.addWebIdGrants(owned.hosted(), bob, listOf("$kids#manage"), grantedBy = owned.webId)
    val hidden = services.register(owned.pod, name = "Hidden Sync")
    services.confirm(owned.pod, hidden.clientId, owned.cookie, setOf("$notes#read"))
    val seen = services.register(owned.pod, name = "Kids Sync")
    services.confirm(owned.pod, seen.clientId, owned.cookie, setOf("$kids#read", "$notes#read"))
    val console = connect(owned, bob, setOf("$kids#manage"))

    // No grants version, stale or not, tells the console that a service outside its reach exists.
    assertEquals(404, withdrawService(owned, kids, hidden.clientId, console.token, ifMatch = "\"999\"").statusCode)
    assertEquals(412, withdrawService(owned, kids, seen.clientId, console.token, ifMatch = "\"999\"").statusCode)
  }

  @Test
  fun `a console sets no person's grants`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val bob = person()
    podGrantsFacade.addWebIdGrants(owned.hosted(), bob, listOf("$notes#read"), grantedBy = owned.webId)
    val console = connect(owned, owned.webId, setOf(owned.everyContext))

    val set = http.preparePut("${grantsOf(owned, notes)}/people/${b64(bob)}")
      .addHeader("Authorization", "Bearer ${console.token}")
      .addHeader("Content-Type", "application/json")
      .setBody("""{"permissions":["write"]}""")
      .execute()

    assertEquals(403, set.statusCode, set.responseBody)
    assertEquals("insufficient_scope", json(set)["error"])
    assertEquals(setOf("$notes#read"), podGrantsFacade.resolveUserGrants(owned.hosted(), listOf(bob)))
  }

  @Test
  fun `a console loses its access when the owner changes`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    owned.context("photos")
    val console = connect(owned, owned.webId, setOf(owned.everyContext))
    val grants = grants(owned, console.token)
    assertEquals(200, grants.holders(notes).status)
    assertEquals(listOf("manage"), catalogue(owned, console.token)[notes])

    val newOwner = webIdUriDeriver.deriveFromEmail(sempodsTestFactory.newOwner().email)
    podDao.setOwner(checkNotNull(owned.pod.id), newOwner)

    assertEquals(emptyMap(), catalogue(owned, console.token), "the catalogue reports no manage that no longer stands")
    assertEquals(404, http.prepareGet(notes).addHeader("Authorization", "Bearer ${console.token}").addHeader("Accept", "application/json").execute().statusCode)
    assertEquals(403, assertThrows<SempodsStatusException> { grants.counts() }.status)
    assertEquals(403, assertThrows<SempodsStatusException> { grants.holders(notes) }.status)
    assertEquals(403, assertThrows<SempodsStatusException> { grants.withdrawApp(owned.namespace, console.clientId) }.status)
    assertEquals(403, contextChange(owned, "notes/2026", console.token, create = true).statusCode)
    assertEquals(403, contextChange(owned, "photos", console.token, create = false).statusCode)
  }

  @Test
  fun `a console loses its access when the person's manage grant ends`() {
    val owned = ownedPod()
    val family = owned.context("family")
    val bob = person()
    podGrantsFacade.addWebIdGrants(owned.hosted(), bob, listOf("$family#manage"), grantedBy = owned.webId)
    val bobsConsole = grants(owned, connect(owned, bob, setOf("$family#manage")).token)
    val ownersConsole = grants(owned, connect(owned, owned.webId, setOf(owned.everyContext)).token)
    assertEquals(200, bobsConsole.holders(family).status)

    assertTrue(ownersConsole.withdrawPerson(family, bob))

    assertEquals(403, assertThrows<SempodsStatusException> { bobsConsole.holders(family) }.status)
    assertEquals(403, assertThrows<SempodsStatusException> { bobsConsole.counts() }.status)
  }

  @Test
  fun `a console the owner delegated under a linked WebID still manages`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val linked = person()
    val console = connect(owned, linked, setOf(owned.everyContext), alsoKnownAs = listOf(owned.webId))

    assertEquals(200, grants(owned, console.token).holders(notes).status)
  }

  /**
   * A token from the consent dialog for an app of its own, as [webId] signed in, with [scopes]
   * ticked. Each app registers its own redirect URI: the pod answers a registration it holds already
   * with the same client.
   */
  private fun connect(owned: Owned, webId: String, scopes: Set<String>, alsoKnownAs: List<String> = emptyList()): Console {
    val app = flow.register(owned.pod, redirectUri = "http://localhost:5173/callback/${UUID.randomUUID()}")
    val cookie = signIn(owned.pod.name, webId, alsoKnownAs).cookie
    val page = ConsentPage.of(flow.authorize(owned.pod, app, cookie))
    val submitted = flow.submit(page, cookie, scopes = scopes)
    assertEquals(303, submitted.statusCode, submitted.responseBody)
    val exchanged = flow.exchangeCode(owned.pod, app, flow.codeFrom(submitted))
    assertEquals(200, exchanged.statusCode, exchanged.responseBody)
    return Console(app.clientId, DelegatedAccessFlow.Tokens.of(exchanged).accessToken)
  }

  private class Console(val clientId: String, val token: String)

  private fun grants(owned: Owned, token: String): SempodsPodGrants =
    podAccess.sessionFor(owned.pod.name, SempodsRequestAuth.bearer(token)).let { SempodsPodGrants(it.session, it.calls) }

  private fun contextChange(owned: Owned, path: String, token: String, create: Boolean): TestHttpResponse {
    val url = "${podBase(owned)}/_system/contexts/$path"
    val request = if (create) http.preparePut(url).addHeader("Content-Type", "application/json").setBody("{}") else http.prepareDelete(url)
    return request.addHeader("Authorization", "Bearer $token").execute()
  }

  private fun withdrawService(owned: Owned, context: String, clientId: String, token: String, ifMatch: String): TestHttpResponse =
    http.prepareDelete("${grantsOf(owned, context)}/services/${b64(clientId)}")
      .addHeader("Authorization", "Bearer $token")
      .addHeader("If-Match", ifMatch)
      .execute()

  /** The context catalogue as [token] sees it: each context's IRI and what the caller may do there. */
  @Suppress("UNCHECKED_CAST")
  private fun catalogue(owned: Owned, token: String): Map<String, List<String>> {
    val response = http.prepareGet("${podBase(owned)}/_system/contexts")
      .addHeader("Authorization", "Bearer $token")
      .addHeader("Accept", "application/json")
      .execute()
    assertEquals(200, response.statusCode, response.responseBody)
    return (json(response)["contexts"] as List<Map<String, Any?>>)
      .associate { it["context_iri"] as String to it["permissions"] as List<String> }
  }

  private fun read(resource: URI, bearer: String): TestHttpResponse =
    http.prepareGet(resource.toString()).addHeader("Authorization", "Bearer $bearer").addHeader("Accept", "application/n-quads").execute()

  private fun assertRefused(response: TestHttpResponse) =
    assertTrue(response.statusCode == 403 || response.statusCode == 404, "status=${response.statusCode} body=${response.responseBody}")

  private fun grantsOf(owned: Owned, context: String) = "${podBase(owned)}/_system/auth/grants/${b64(context)}"

  private fun b64(value: String) = org.sempods.commons.utils.UriEncodingUtil.encodeUriToUrlSafeBase64(URI(value))

  private fun person() = webIdUriDeriver.deriveFromEmail(sempodsTestFactory.newOwner().email)

  @Suppress("UNCHECKED_CAST")
  private fun json(response: TestHttpResponse): Map<String, Any?> =
    JsonMappers.default().readValue(response.responseBody, Map::class.java) as Map<String, Any?>

  private fun podBase(owned: Owned) = "${SempodsModule.config.apiBaseUrl}${owned.pod.name}"

  private inner class Owned(val pod: PodDbo, val webId: String) {
    val cookie: String get() = signIn(pod.name, webId).cookie

    /** `{pod}/_system/contexts`, the anchor of a `manage` reaching every context. */
    val namespace: String get() = "${podBase(this)}/_system/contexts"

    /** The grant the owner's dialog offers as "every context". */
    val everyContext: String get() = "$namespace#manage"

    /** The pod as it is stored now, its current owner included. */
    fun hosted() = checkNotNull(podDao.fetchByName(pod.name)).toHostedPod(sempodsUriBuilder)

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
}
