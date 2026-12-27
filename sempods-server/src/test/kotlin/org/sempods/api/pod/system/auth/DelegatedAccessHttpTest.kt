package org.sempods.api.pod.system.auth

import org.sempods.pods.ContextRemoval
import com.google.inject.Inject
import org.sempods.SempodsIntegrationTest
import org.sempods.SempodsModule
import org.sempods.api.pod.system.auth.DelegatedAccessFlow.ConsentPage
import org.sempods.api.pod.system.auth.DelegatedAccessFlow.Tokens
import org.sempods.client.SempodsPodServiceClients
import org.sempods.commons.identity.WebIdUriDeriver
import org.sempods.commons.json.JsonMappers
import org.sempods.commons.net.SempodsVocabulary
import org.sempods.commons.okhttp.TestHttpClient
import org.sempods.commons.okhttp.TestHttpResponse
import org.sempods.commons.tests.TestUtil.randomId
import org.sempods.pods.grants.CONTEXTS_MANAGE_SCOPE
import org.sempods.pods.grants.PUBLIC_READ_SCOPE
import org.sempods.pods.grants.PodGrantsFacade
import org.sempods.pods.grants.SERVICE_CLIENTS_MANAGE_SCOPE
import org.sempods.pods.grants.persist.PodGrantsDao
import org.sempods.pods.mongo.persist.PodDao
import org.sempods.pods.mongo.persist.PodDbo
import org.sempods.pods.mongo.persist.podId
import org.sempods.pods.mongo.persist.toHostedPod
import org.sempods.pods.oauth.PodRefreshTokenStore
import org.sempods.pods.oauth.PodTokenIssuer
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Delegated access end to end: an app acting for a person through Authorization Code + PKCE, from
 * registration to the pod's MCP endpoint.
 *
 * One test per case, each on a pod of its own. Every token comes from the dialog, never from
 * `mintScopedToken`, and every consent is the rendered form posted back. The finer points of each
 * step — store rows, error texts, edge cases — are pinned in `PodAuthEndpointHttpTest`; these tests
 * pin that the steps still add up to working access.
 */
class DelegatedAccessHttpTest : SempodsIntegrationTest() {

  @Inject
  private lateinit var contextRemoval: ContextRemoval

  @Inject
  private lateinit var http: TestHttpClient

  @Inject
  private lateinit var flow: DelegatedAccessFlow

  @Inject
  private lateinit var webIdUriDeriver: WebIdUriDeriver

  @Inject
  private lateinit var podGrantsFacade: PodGrantsFacade

  @Inject
  private lateinit var podDao: PodDao

  @Inject
  private lateinit var podGrantsDao: PodGrantsDao

  @Inject
  private lateinit var refreshTokenStore: PodRefreshTokenStore

  private val noteName = "Written through a delegated token"

  @Test
  fun `an app registers, is shown the dialog, and redeems its code only with the PKCE verifier`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val diary = owned.context("diary")
    val app = flow.register(owned.pod)
    assertTrue(app.clientId.startsWith("dyn:"), app.clientId)

    // The other hidden fields stay unpinned: how the page carries the authorization request is the
    // server's own choice. The client sees only the redirect and the exchange.
    val page = ConsentPage.of(flow.authorize(owned.pod, app, owned.cookie, state = "connect"))
    assertTrue(page.hidden["csrf"].orEmpty().isNotBlank(), "the form carries its token: ${page.hidden}")
    val public = sempodsTestFactory.publicContextUri(owned.pod.name).toString()
    assertEquals(setOf(PUBLIC_READ_SCOPE) + rows(notes) + rows(diary) + rows(public), page.offered)
    assertTrue(page.ticked.isEmpty(), "public-read requires an explicit selection too")
    assertTrue(page.has("durableToggle") && !page.durableTicked, "the lifetime is offered and left unticked")
    assertTrue(page.has("newContextInput"), "the owner may create a context here")
    assertFalse(page.has("disconnectBtn"), "there is nothing to remove yet")

    val submitted = flow.submit(page, owned.cookie, scopes = setOf("$notes#read", "$notes#write"))
    assertEquals(303, submitted.statusCode, submitted.responseBody)
    val location = checkNotNull(submitted.getHeader("Location"))
    assertTrue(location.startsWith(app.redirectUri), location)
    assertEquals("connect", flow.query(submitted)["state"])
    val withoutVerifier = flow.exchangeCode(owned.pod, app, flow.codeFrom(submitted), verifier = null)
    assertEquals(400, withoutVerifier.statusCode, "the code is bound to the challenge: ${withoutVerifier.responseBody}")
    assertEquals("invalid_request", json(withoutVerifier)["error"])

    val again = ConsentPage.of(flow.authorize(owned.pod, app, owned.cookie))
    assertEquals(setOf("$notes#read", "$notes#write"), again.ticked, "the next dialog selects what was granted")
    assertTrue(again.has("disconnectBtn"), "and offers to remove it")
    val exchanged = flow.exchangeCode(owned.pod, app, flow.codeFrom(flow.submit(again, owned.cookie)))
    assertEquals(200, exchanged.statusCode, exchanged.responseBody)
    val tokens = Tokens.of(exchanged)
    assertTrue("bearer".equals(tokens.json["token_type"] as String?, ignoreCase = true), tokens.json.toString())
    assertTrue(tokens.accessToken.isNotBlank() && tokens.refreshToken.isNotBlank())
  }

  @Test
  fun `a public-read request on a private pod reaches login and grants only the selected context`() {
    val owned = ownedPod(createPublicContext = false)
    val notes = owned.context("notes")
    val blog = owned.context("blog")
    val app = flow.register(owned.pod)

    val response = flow.authorizationRequest(owned.pod, app, state = "private")
      .addQueryParam("scope", PUBLIC_READ_SCOPE)
      .executeSignedInAs(owned.webId)
    val page = ConsentPage.of(response)
    assertTrue(PUBLIC_READ_SCOPE in page.offered && PUBLIC_READ_SCOPE !in page.ticked)
    val submitted = flow.submit(page, checkNotNull(response.sessionCookie()), scopes = setOf("$notes#read"))
    assertEquals("private", flow.query(submitted)["state"])
    val exchanged = flow.exchangeCode(owned.pod, app, flow.codeFrom(submitted))
    assertEquals(200, exchanged.statusCode, exchanged.responseBody)
    val token = Tokens.of(exchanged).accessToken
    val access = catalogue(owned.pod, token)
    assertEquals(setOf(notes), access.readable)
    assertTrue(access.writable.isEmpty() && access.manageable.isEmpty())

    // The request alone gives the app no access to later publications (SPS-GRANT-020).
    assertTrue(podFacade.setContextPublic(owned.pod.name, URI(blog), public = true))
    assertEquals(setOf(notes), catalogue(owned.pod, token).readable)
  }

  @Test
  fun `public-read before publication needs another grant and a refusal leaves the old grants intact`() {
    val owned = ownedPod(createPublicContext = false)
    val app = flow.register(owned.pod)
    val notes = owned.context("notes")
    val blog = owned.context("blog")
    val read = setOf("$notes#read")
    val previous = connect(owned, app, read)
    fun page() = ConsentPage.of(flow.authorize(owned.pod, app, owned.cookie, scope = PUBLIC_READ_SCOPE))
    val before = page()
    assertTrue(before.has("needsArea"))
    val refused = flow.query(flow.submit(before, owned.cookie, setOf(PUBLIC_READ_SCOPE)))
    assertEquals("consent_required", refused["error"])
    assertNull(refused["code"])
    assertEquals(read, page().ticked)
    assertEquals(setOf(notes), catalogue(owned.pod, previous.accessToken).readable)

    val approved = flow.submit(page(), owned.cookie, read + PUBLIC_READ_SCOPE)
    val exchange = flow.exchangeCode(owned.pod, app, flow.codeFrom(approved))
    assertEquals(200, exchange.statusCode, exchange.responseBody)
    val token = Tokens.of(exchange).accessToken
    assertEquals(setOf(notes), catalogue(owned.pod, token).readable)
    assertEquals(read + PUBLIC_READ_SCOPE, page().ticked)
    assertTrue(podFacade.setContextPublic(owned.pod.name, URI(blog), public = true))
    assertEquals(setOf(notes, blog), catalogue(owned.pod, token).readable)
  }

  @Test
  fun `a retained management grant lets an app add public reading before publication`() {
    val owned = ownedPod(createPublicContext = false)
    val notes = owned.context("notes")
    val app = flow.register(owned.pod)
    val all = "${podBase(owned.pod)}/_system/contexts#manage**"
    val manage = ConsentPage.of(flow.authorize(owned.pod, app, owned.cookie, authority = "manage-areas"))
    flow.codeFrom(flow.submit(manage, owned.cookie, setOf(all)))
    val data = ConsentPage.of(flow.authorize(owned.pod, app, owned.cookie, scope = PUBLIC_READ_SCOPE))
    assertTrue(data.has("prior") && !data.has("needsArea"))
    val approved = flow.submit(data, owned.cookie, setOf(PUBLIC_READ_SCOPE))
    val tokens = Tokens.of(flow.exchangeCode(owned.pod, app, flow.codeFrom(approved)))
    assertEquals(PUBLIC_READ_SCOPE, tokens.json["scope"])
    val access = catalogue(owned.pod, tokens.accessToken)
    assertTrue(notes in access.manageable && notes !in access.readable)
  }

  @Test
  fun `a bound public-only consent checks publication again at submission`() {
    val owned = ownedPod()
    val app = flow.register(owned.pod)
    val page = ConsentPage.of(flow.authorize(owned.pod, app, owned.cookie))
    assertFalse(page.has("needsArea"))
    val public = sempodsTestFactory.publicContextUri(owned.pod.name)
    assertTrue(podFacade.setContextPublic(owned.pod.name, public, public = false))
    val answer = flow.query(flow.submit(page, owned.cookie, setOf(PUBLIC_READ_SCOPE)))
    assertEquals("consent_required", answer["error"])
    assertNull(answer["code"])
    assertTrue(ConsentPage.of(flow.authorize(owned.pod, app, owned.cookie)).ticked.isEmpty())
  }

  @Test
  fun `the owner delegates manage on every context, and the app administers the pod and reads none of it`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val note = sempodsTestFactory.seedEvent(pod = owned.pod.name, context = URI(notes), name = "Note ${randomId()}")
    val app = flow.register(owned.pod)
    val everyContext = "${podBase(owned.pod)}/_system/contexts#manage**"

    val request = flow.authorize(owned.pod, app, owned.cookie, authority = "manage-areas")
    val page = ConsentPage.of(request)
    assertEquals(setOf(everyContext), page.offered)
    assertTrue(page.ticked.isEmpty() && page.has("durableToggle") && !page.durableTicked)
    assertFalse(page.has("newContextInput"))
    val approved = flow.submit(page, owned.cookie, scopes = setOf(everyContext))
    val token = Tokens.of(flow.exchangeCode(owned.pod, app, flow.codeFrom(approved))).accessToken

    val catalogue = catalogue(owned.pod, token)
    assertEquals(emptySet(), catalogue.readable)
    assertTrue(notes in catalogue.manageable, "${catalogue.manageable}")
    assertFalse(note.toString() in selectIn(owned.pod, token, notes), "managing reads no data")
    val created = http.preparePut("${podBase(owned.pod)}/_system/contexts/projects")
      .addHeader("Content-Type", "application/json")
      .addHeader("Authorization", "Bearer $token")
      .setBody("{}")
      .execute()
    assertEquals(201, created.statusCode, created.responseBody)
    val ordinary = ConsentPage.of(flow.authorize(owned.pod, app, owned.cookie))
    assertTrue(ordinary.has("prior"))
    assertFalse(everyContext in ordinary.offered)
    assertTrue(ordinary.ticked.isEmpty())
    flow.codeFrom(flow.submit(ordinary, owned.cookie))
    assertTrue(notes in catalogue(owned.pod, token).manageable)
  }

  @Test
  fun `management of all areas has a separate consent but applies to existing connections of the same app`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val app = flow.register(owned.pod)
    val all = "${podBase(owned.pod)}/_system/contexts#manage**"
    val read = setOf("$notes#read")
    val token = connect(owned, app, read, durable = true).accessToken
    fun ordinary() = ConsentPage.of(flow.authorize(owned.pod, app, owned.cookie))
    fun management() = ConsentPage.of(flow.authorize(owned.pod, app, owned.cookie, authority = "manage-areas"))
    fun error(response: TestHttpResponse) = flow.query(response)["error"]

    assertEquals("invalid_scope", error(flow.submit(ordinary(), owned.cookie, extra = listOf("scope" to all))))
    assertEquals("invalid_scope", error(flow.authorize(owned.pod, app, owned.cookie, authority = "manage-areas", scope = PUBLIC_READ_SCOPE)))
    assertEquals("consent_required", error(flow.authorize(owned.pod, app, owned.cookie, authority = "manage-areas", prompt = "none")))
    assertEquals("invalid_scope", error(flow.submit(management(), owned.cookie)))
    assertEquals("invalid_scope", error(flow.submit(management(), owned.cookie, setOf(all), extra = listOf("scope" to "$notes#read"))))
    assertTrue(catalogue(owned.pod, token).manageable.isEmpty())

    val anotherBrowser = flow.authorizationRequest(owned.pod, app, "manage")
      .addQueryParam("authority", "manage-areas")
      .executeSignedInAs(owned.webId)
    val page = ConsentPage.of(anotherBrowser)
    assertTrue(page.has("areasToggle") && !page.has("areas") && page.has("connection"))
    assertTrue(page.durableTicked && !page.has("suggested"))
    flow.codeFrom(flow.submit(page, checkNotNull(anotherBrowser.sessionCookie()), setOf(all)))
    val after = catalogue(owned.pod, token)
    assertTrue(notes in after.manageable && notes in after.readable)
    val data = ordinary()
    assertEquals(read, data.ticked)
    assertTrue(data.has("prior") && data.durableTicked)
    flow.codeFrom(flow.submit(data, owned.cookie, emptySet()))
    val cleared = catalogue(owned.pod, token)
    assertTrue(notes in cleared.manageable && notes !in cleared.readable)
    assertEquals("access_denied", error(flow.submit(ordinary(), owned.cookie, action = "disconnect")))
    assertFalse(ordinary().has("prior"))
  }

  @Test
  fun `management consent carries prior public reading through exchange and refresh`() {
    val owned = ownedPod()
    val app = flow.register(owned.pod)
    val public = sempodsTestFactory.publicContextUri(owned.pod.name).toString()
    connect(owned, app, setOf(PUBLIC_READ_SCOPE))
    val page = ConsentPage.of(flow.authorize(owned.pod, app, owned.cookie, authority = "manage-areas"))
    val all = "${podBase(owned.pod)}/_system/contexts#manage**"
    assertEquals(setOf(all), page.offered)
    val approved = flow.submit(page, owned.cookie, setOf(all))
    val tokens = Tokens.of(flow.exchangeCode(owned.pod, app, flow.codeFrom(approved)))
    val refreshed = Tokens.of(flow.refresh(owned.pod, app, tokens.refreshToken))
    for (answer in listOf(tokens, refreshed)) {
      assertEquals(PUBLIC_READ_SCOPE, answer.json["scope"])
      val access = catalogue(owned.pod, answer.accessToken)
      assertEquals(setOf(public), access.readable)
      assertTrue(public in access.manageable)
    }
  }

  @Test
  fun `an app can choose its connection lifetime while approving only management`() {
    val owned = ownedPod(createPublicContext = false)
    val app = flow.register(owned.pod)
    val all = "${podBase(owned.pod)}/_system/contexts#manage**"
    fun page(scope: String? = "offline_access") =
      ConsentPage.of(flow.authorize(owned.pod, app, owned.cookie, authority = "manage-areas", scope = scope))
    fun approve(screen: ConsentPage, durable: Boolean): String? {
      val approved = flow.submit(screen, owned.cookie, setOf(all), durable = durable)
      val tokens = Tokens.of(flow.exchangeCode(owned.pod, app, flow.codeFrom(approved)))
      return checkNotNull(refreshTokenStore.lookup(tokens.refreshToken).token).kind
    }

    val first = page()
    assertTrue(first.has("connection") && first.durableTicked && first.has("suggested"))
    assertEquals(setOf(all), first.offered)
    assertTrue(first.ticked.isEmpty() && !first.has("areas") && !first.has("disconnectBtn"))
    assertEquals("durable", approve(first, durable = true))
    val again = page(scope = null)
    assertTrue(again.durableTicked && !again.has("suggested"))
    assertEquals("session", approve(again, durable = false))
    val last = page()
    assertFalse(last.durableTicked || last.has("suggested"))
    for (scope in listOf("offline_access public-read", "contexts:manage", "unknown", all)) {
      val denied = flow.authorize(owned.pod, app, owned.cookie, authority = "manage-areas", scope = scope)
      assertEquals("invalid_scope", flow.query(denied)["error"], scope)
    }
  }

  @Test
  fun `the browser chooses the language and previous choices take precedence over a request`() {
    val owned = ownedPod()
    val app = flow.register(owned.pod)
    fun open(language: String?) = flow.authorize(owned.pod, app, owned.cookie, scope = "public-read offline_access", language = language)
    val german = open("fr, en;q=0.4, de-AT;q=0.9")
    assertEquals("de", german.getHeader("Content-Language"))
    assertTrue("""<html lang="de">""" in german.responseBody)
    assertTrue("Bereich hinzufügen" in german.responseBody)
    val page = ConsentPage.of(german)
    assertTrue(page.ticked.isEmpty())
    assertTrue(page.durableTicked && page.has("suggested"))
    flow.codeFrom(flow.submit(page, owned.cookie, scopes = setOf(PUBLIC_READ_SCOPE), durable = false))
    for (language in listOf(null, "de;q=0, fr", "en-US, de;q=0.8", "invalid header")) {
      val english = open(language)
      assertEquals("en", english.getHeader("Content-Language"))
      val again = ConsentPage.of(english)
      assertEquals(setOf(PUBLIC_READ_SCOPE), again.ticked)
      assertFalse(again.durableTicked || again.has("suggested"))
    }
    assertEquals(
      (ConsentLanguage.EN.model()["msg"] as Map<*, *>).keys,
      (ConsentLanguage.DE.model()["msg"] as Map<*, *>).keys,
    )
  }

  @Test
  fun `a person is offered no more than they hold, per permission and reach`() {
    // `SPS-GRANT-013`: Bob reads `notes` and below it, and manages nothing. His dialog offers
    // reading `notes`, with or without its sub-contexts, and no write, no manage and no row for the
    // whole pod.
    val owned = ownedPod()
    val notes = owned.context("notes")
    owned.context("diary")
    val bob = webIdUriDeriver.deriveFromEmail(sempodsTestFactory.newOwner().email)
    podGrantsFacade.addWebIdGrants(owned.pod.toHostedPod(sempodsUriBuilder), bob, listOf("$notes#read**"), grantedBy = owned.webId)
    val app = flow.register(owned.pod)

    val page = ConsentPage.of(flow.authorize(owned.pod, app, signIn(owned.pod.name, bob).cookie))

    val refused = flow.authorize(owned.pod, app, signIn(owned.pod.name, bob).cookie, authority = "manage-areas")
    assertEquals("invalid_scope", flow.query(refused)["error"])
    assertEquals(setOf(PUBLIC_READ_SCOPE, "$notes#read", "$notes#read**"), page.offered)
    val submitted = flow.submit(page, signIn(owned.pod.name, bob).cookie, scopes = setOf("$notes#read**"))
    assertEquals(303, submitted.statusCode, submitted.responseBody)
  }

  @Test
  fun `a person who writes without reading is offered that, explained in both languages`() {
    // `SPS-GRANT-006`: the dialog names what `write` alone lets the app do, replacing and deleting included.
    val owned = ownedPod(createPublicContext = false)
    val inbox = owned.context("inbox")
    val bob = webIdUriDeriver.deriveFromEmail(sempodsTestFactory.newOwner().email)
    podGrantsFacade.addWebIdGrants(owned.pod.toHostedPod(sempodsUriBuilder), bob, listOf("$inbox#write"), grantedBy = owned.webId)
    val app = flow.register(owned.pod)
    val cookie = signIn(owned.pod.name, bob).cookie
    fun open(language: String) = flow.authorize(owned.pod, app, cookie, language = language)
    fun words(response: TestHttpResponse) = response.responseBody.replace(Regex("\\s+"), " ")

    val english = open("en")
    assertEquals(setOf("$inbox#write"), ConsentPage.of(english).offered)
    assertTrue(">Edit without reading</option>" in words(english))
    assertTrue("Can add, replace and delete content, but read none of it, not even its own." in words(english))
    val german = words(open("de"))
    assertTrue(">Ändern, ohne zu lesen</option>" in german)
    assertTrue("Kann Inhalte hinzufügen, ersetzen und löschen, aber nichts davon lesen, auch nichts Eigenes." in german)

    val submitted = flow.submit(ConsentPage.of(english), cookie, scopes = setOf("$inbox#write"))
    val token = Tokens.of(flow.exchangeCode(owned.pod, app, flow.codeFrom(submitted))).accessToken
    val note = "${podBase(owned.pod)}/notes/${randomId()}"
    assertEquals(201, payload(createResource(owned.pod, token, inbox, note))["status"])
    assertFalse(note in selectIn(owned.pod, token, inbox), "and reads nothing back")
    val catalogue = catalogue(owned.pod, token)
    assertEquals(emptySet(), catalogue.readable)
    assertEquals(setOf(inbox), catalogue.writable)
  }

  @Test
  fun `a person who reads an area and writes it and below shares the writing together with the reading`() {
    val owned = ownedPod(createPublicContext = false)
    val notes = owned.context("notes")
    val bob = webIdUriDeriver.deriveFromEmail(sempodsTestFactory.newOwner().email)
    podGrantsFacade.addWebIdGrants(owned.pod.toHostedPod(sempodsUriBuilder), bob, listOf("$notes#read", "$notes#write**"), grantedBy = owned.webId)

    val response = flow.authorize(owned.pod, flow.register(owned.pod), signIn(owned.pod.name, bob).cookie)

    val choices = Regex("""data-choice="(\w+)"""").findAll(response.responseBody).map { it.groupValues[1] }.toSet()
    assertEquals(setOf("none", "READ", "WRITE", "WRITE_BLIND_SUBTREE"), choices)
  }

  @Test
  fun `reading every context is shown apart from the rows, and an ordinary confirmation keeps it`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val app = flow.register(owned.pod)
    val all = "${podBase(owned.pod)}/_system/contexts#read**"
    connect(owned, app, setOf("$notes#read", "$notes#write"))
    podGrantsDao.addGrants(checkNotNull(owned.pod.id), app.clientId, owned.webId, listOf(all), grantedBy = owned.webId)

    val english = flow.authorize(owned.pod, app, owned.cookie, language = "en")
    val german = flow.authorize(owned.pod, app, owned.cookie, language = "de")
    val page = ConsentPage.of(english)

    assertTrue(page.has("prior") && all !in page.offered)
    assertTrue("This app already reads all areas" in english.responseBody)
    assertTrue("Die App liest bereits alle Bereiche" in german.responseBody)
    assertEquals(setOf("$notes#read", "$notes#write"), page.ticked)
    assertEquals("invalid_scope", flow.query(flow.submit(ConsentPage.of(german), owned.cookie, extra = listOf("scope" to all)))["error"])

    val exchanged = flow.exchangeCode(owned.pod, app, flow.codeFrom(flow.submit(page, owned.cookie, scopes = emptySet())))
    val later = owned.context("later")
    val access = catalogue(owned.pod, Tokens.of(exchanged).accessToken)
    assertTrue(notes in access.readable && later in access.readable, "${access.readable}")
    assertEquals(emptySet(), access.writable, "the rows were cleared")
  }

  @Test
  fun `a grant on a context that is not registered gets no row`() {
    // A delegation anchored at an unregistered context is dropped when it is stored, so the dialog
    // does not offer one.
    val owned = ownedPod()
    val notes = owned.context("notes")
    val unregistered = "${podBase(owned.pod)}/_system/contexts/unregistered-${randomId()}"
    val bob = webIdUriDeriver.deriveFromEmail(sempodsTestFactory.newOwner().email)
    podGrantsFacade.addWebIdGrants(owned.pod.toHostedPod(sempodsUriBuilder), bob, listOf("$notes#read", "$unregistered#write"), grantedBy = owned.webId)
    val app = flow.register(owned.pod)

    val page = ConsentPage.of(flow.authorize(owned.pod, app, signIn(owned.pod.name, bob).cookie))

    assertEquals(setOf(PUBLIC_READ_SCOPE, "$notes#read"), page.offered)
  }

  @Test
  fun `a child row ticked beside its parent's subtree outlives the deletion of the parent`() {
    // `SPS-GRANT-017`: the owner ticks `projects` with everything below it, and reading
    // `projects/alpha` on its own row. Deleting `projects` takes the first, and leaves the second.
    val owned = ownedPod()
    val projects = owned.context("projects")
    val alpha = owned.context("projects/alpha")
    val app = flow.register(owned.pod)
    val token = connect(owned, app, setOf("$projects#write**", "$alpha#read")).accessToken

    contextRemoval.remove(owned.pod.name, URI(projects))

    assertEquals(setOf(alpha), catalogue(owned.pod, token).readable)
  }

  @Test
  fun `a row whose context was deleted while the dialog was open grants nothing at a context created there later`() {
    // The owner's `write**` on `projects` still reaches the IRI of the deleted `projects/alpha`.
    val owned = ownedPod()
    val projects = owned.context("projects")
    val alpha = owned.context("projects/alpha")
    val app = flow.register(owned.pod)
    val page = ConsentPage.of(flow.authorize(owned.pod, app, owned.cookie))
    contextRemoval.remove(owned.pod.name, URI(alpha))

    val submitted = flow.submit(page, owned.cookie, scopes = setOf("$projects#read", "$alpha#write"))
    assertEquals(303, submitted.statusCode, submitted.responseBody)
    val exchanged = flow.exchangeCode(owned.pod, app, flow.codeFrom(submitted))
    assertEquals(200, exchanged.statusCode, exchanged.responseBody)
    val token = Tokens.of(exchanged).accessToken
    owned.context("projects/alpha")

    val catalogue = catalogue(owned.pod, token)
    assertEquals(setOf(projects), catalogue.readable)
    assertEquals(emptySet(), catalogue.writable)
  }

  @Test
  fun `a subtree row whose context was deleted while the dialog was open gives nothing on what survived below it`() {
    // Intersected with what the owner holds after the deletion, `projects#write**` would narrow to
    // `projects/alpha#write**`. A delegation anchored at `projects` would not have outlived it either.
    val owned = ownedPod()
    val projects = owned.context("projects")
    val alpha = owned.context("projects/alpha")
    val app = flow.register(owned.pod)
    val page = ConsentPage.of(flow.authorize(owned.pod, app, owned.cookie))
    contextRemoval.remove(owned.pod.name, URI(projects))

    val submitted = flow.submit(page, owned.cookie, scopes = setOf("$projects#write**", "$alpha#read"))
    assertEquals(303, submitted.statusCode, submitted.responseBody)
    val exchanged = flow.exchangeCode(owned.pod, app, flow.codeFrom(submitted))
    assertEquals(200, exchanged.statusCode, exchanged.responseBody)

    val catalogue = catalogue(owned.pod, Tokens.of(exchanged).accessToken)
    assertEquals(setOf(alpha), catalogue.readable, "the child's own row stands")
    assertEquals(emptySet(), catalogue.writable)
  }

  @Test
  fun `a connected app lists its tools, reads and writes where granted, and is refused elsewhere`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val diary = owned.context("diary")
    val app = flow.register(owned.pod)
    val token = connect(owned, app, setOf("$notes#read", "$notes#write")).accessToken

    val listed = mcp(owned.pod, token, "tools/list", emptyMap())
    assertEquals(200, listed.statusCode, listed.responseBody)
    @Suppress("UNCHECKED_CAST")
    val tools = ((json(listed)["result"] as Map<String, Any?>)["tools"] as List<Map<String, Any?>>).map { it["name"] }
    assertTrue(tools.containsAll(listOf("create_resource", "get_resource")), tools.toString())

    val note = "${podBase(owned.pod)}/notes/${randomId()}"
    assertEquals(201, payload(createResource(owned.pod, token, notes, note))["status"])
    val read = payload(tool(owned.pod, token, "get_resource", mapOf("resource_iri" to note, "context_iri" to listOf(notes))))
    assertTrue(JsonMappers.default().writeValueAsString(read["jsonld"]).contains(noteName), read.toString())

    val refused = createResource(owned.pod, token, diary, "${podBase(owned.pod)}/diary/${randomId()}")
    assertEquals(true, refused["isError"], refused.toString())
    assertTrue("403" in text(refused), text(refused))

    val catalogue = catalogue(owned.pod, token)
    assertEquals(setOf(notes), catalogue.readable)
    assertEquals(setOf(notes), catalogue.writable)
  }

  @Test
  fun `a narrowed selection takes the removed context from an access token already issued`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val diary = owned.context("diary")
    val entry = sempodsTestFactory.seedEvent(pod = owned.pod.name, context = URI(diary), name = "Diary ${randomId()}")
    val app = flow.register(owned.pod)
    val token = connect(owned, app, setOf("$notes#read", "$notes#write", "$diary#read")).accessToken
    assertTrue(entry.toString() in selectIn(owned.pod, token, diary), "the token reads the diary beforehand")

    val page = ConsentPage.of(flow.authorize(owned.pod, app, owned.cookie))
    assertEquals(setOf("$notes#read", "$notes#write", "$diary#read"), page.ticked)
    val narrowed = flow.submit(page, owned.cookie, scopes = page.ticked - "$diary#read")
    assertEquals(303, narrowed.statusCode, narrowed.responseBody)

    assertEquals(setOf(notes), catalogue(owned.pod, token).readable)
    assertFalse(entry.toString() in selectIn(owned.pod, token, diary), "the same token no longer reads the diary")
    assertEquals(201, payload(createResource(owned.pod, token, notes, "${podBase(owned.pod)}/notes/${randomId()}"))["status"])
  }

  @Test
  fun `a refresh tolerates one lost answer and a second replay ends the family`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val app = flow.register(owned.pod)
    val first = connect(owned, app, setOf("$notes#read"))

    val rotated = flow.refresh(owned.pod, app, first.refreshToken)
    assertEquals(200, rotated.statusCode, rotated.responseBody)
    val second = Tokens.of(rotated)
    assertNotEquals(first.refreshToken, second.refreshToken, "a rotation hands out a new refresh token")
    assertEquals(setOf(notes), catalogue(owned.pod, second.accessToken).readable)

    val retried = flow.refresh(owned.pod, app, first.refreshToken)
    assertEquals(200, retried.statusCode, retried.responseBody)
    val recovered = Tokens.of(retried)
    assertNotEquals(second.refreshToken, recovered.refreshToken)
    assertEquals(setOf(notes), catalogue(owned.pod, recovered.accessToken).readable)

    val replayed = flow.refresh(owned.pod, app, first.refreshToken)
    assertEquals(400, replayed.statusCode, replayed.responseBody)
    assertEquals("invalid_grant", json(replayed)["error"])
    for (token in listOf(second.refreshToken, recovered.refreshToken)) {
      val successor = flow.refresh(owned.pod, app, token)
      assertEquals(400, successor.statusCode, "the replay ended the whole family: ${successor.responseBody}")
      assertEquals("invalid_grant", json(successor)["error"])
    }
  }

  @Test
  fun `an empty selection ends the authorization, and the next refresh fails`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val app = flow.register(owned.pod)
    val tokens = connect(owned, app, setOf("$notes#read"), durable = true)

    val page = ConsentPage.of(flow.authorize(owned.pod, app, owned.cookie, state = "empty"))
    assertTrue(page.durableTicked, "the durable connection is on record")
    val ended = flow.submit(page, owned.cookie, scopes = emptySet())

    assertEquals(303, ended.statusCode, ended.responseBody)
    assertEquals("access_denied", flow.query(ended)["error"])
    assertEquals("app disconnected", flow.query(ended)["error_description"])
    assertEquals("empty", flow.query(ended)["state"])
    val refreshed = flow.refresh(owned.pod, app, tokens.refreshToken)
    assertEquals(400, refreshed.statusCode, refreshed.responseBody)
    assertEquals("invalid_grant", json(refreshed)["error"])
    assertEquals(emptySet(), catalogue(owned.pod, tokens.accessToken).readable)
    assertFalse(ConsentPage.of(flow.authorize(owned.pod, app, owned.cookie)).has("disconnectBtn"), "nothing is left to remove")
  }

  @Test
  fun `a former owner's consent to one app leaves their delegation to another`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val (consented, other) = newApp(owned) to newApp(owned)
    connect(owned, consented, setOf("$notes#read"))
    val others = connect(owned, other, setOf("$notes#read"))
    podDao.setOwner(checkNotNull(owned.pod.id), webIdUriDeriver.deriveFromEmail(sempodsTestFactory.newOwner().email))

    // Nothing backs either delegation now. The consent re-checks the app it is given to alone.
    val page = ConsentPage.of(flow.authorize(owned.pod, consented, owned.cookie))
    val again = flow.submit(page, owned.cookie, scopes = setOf(PUBLIC_READ_SCOPE))
    assertEquals(303, again.statusCode, again.responseBody)
    assertEquals(200, flow.exchangeCode(owned.pod, consented, flow.codeFrom(again)).statusCode)

    val podId = owned.pod.podId()
    assertEquals(setOf(PUBLIC_READ_SCOPE), podGrantsFacade.appGrants(podId, consented.clientId, listOf(owned.webId)))
    assertEquals(setOf("$notes#read"), podGrantsFacade.appGrants(podId, other.clientId, listOf(owned.webId)))
    assertEquals(200, flow.refresh(owned.pod, other, others.refreshToken).statusCode, "the other app keeps its refresh tokens")
  }

  @Test
  fun `a did-web app is authorized silently after its consent, and a dyn app is not`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val didWeb = DelegatedAccessFlow.App("did:web:localhost%3A5173", "http://localhost:5173/callback")
    val dyn = flow.register(owned.pod)
    connect(owned, didWeb, setOf("$notes#read"))
    connect(owned, dyn, setOf("$notes#read"))

    val silent = flow.authorize(owned.pod, didWeb, owned.cookie, prompt = "none", state = "silent")
    assertEquals(303, silent.statusCode, silent.responseBody)
    assertEquals("silent", flow.query(silent)["state"])
    val exchanged = flow.exchangeCode(owned.pod, didWeb, flow.codeFrom(silent))
    assertEquals(200, exchanged.statusCode, exchanged.responseBody)
    assertEquals(setOf(notes), catalogue(owned.pod, Tokens.of(exchanged).accessToken).readable)

    val refused = flow.authorize(owned.pod, dyn, owned.cookie, prompt = "none")
    assertEquals(303, refused.statusCode, refused.responseBody)
    assertEquals("consent_required", flow.query(refused)["error"])
    assertNull(flow.query(refused)["code"], "a dyn client is never authorized silently")
  }

  @Test
  fun `a context created in the dialog is private and owner-only, and the app gets only the ticked rows`() {
    val owned = ownedPod()
    val app = flow.register(owned.pod)
    val page = ConsentPage.of(flow.authorize(owned.pod, app, owned.cookie))

    val submitted = flow.submit(page, owned.cookie, scopes = emptySet(), newContexts = mapOf("projects/plan" to setOf("read")))
    assertEquals(303, submitted.statusCode, submitted.responseBody)
    val exchanged = flow.exchangeCode(owned.pod, app, flow.codeFrom(submitted))
    assertEquals(200, exchanged.statusCode, exchanged.responseBody)
    val token = Tokens.of(exchanged).accessToken
    val plan = sempodsUriBuilder.buildContext(owned.pod.name, "projects/plan").toString()

    val catalogue = catalogue(owned.pod, token)
    assertEquals(setOf(plan), catalogue.readable)
    assertEquals(emptySet(), catalogue.writable)
    assertEquals(emptySet(), catalogue.manageable)
    assertEquals(false, isPublic(owned.pod, token, "projects/plan"), "a context created in the dialog is private")
    val write = createResource(owned.pod, token, plan, "${podBase(owned.pod)}/plan/${randomId()}")
    assertEquals(true, write["isError"], write.toString())
    assertTrue("403" in text(write), text(write))
    val another = http.preparePut("${podBase(owned.pod)}/_system/contexts/projects/other")
      .addHeader("Content-Type", "application/json")
      .addHeader("Authorization", "Bearer $token")
      .setBody("{}")
      .execute()
    assertEquals(403, another.statusCode, "creating one context grants no management of the pod: ${another.responseBody}")

    val somebodyElse = webIdUriDeriver.deriveFromEmail(sempodsTestFactory.newOwner().email)
    val theirs = ConsentPage.of(flow.authorize(owned.pod, app, signIn(owned.pod.name, somebodyElse).cookie))
    assertTrue(theirs.offered.none { it.startsWith(plan) }, "nobody but the owner holds the new context: ${theirs.offered}")
  }

  @Test
  fun `two open dialogs submitted in turn both complete and the later stands, and a page from before a disconnect is refused`() {
    // Submitted one after the other. Overlapping submissions can leave the union of both selections,
    // because the replacement deletes and then inserts (#338); no test pins which one wins then.
    val owned = ownedPod()
    val notes = owned.context("notes")
    val diary = owned.context("diary")
    val app = flow.register(owned.pod)

    val first = ConsentPage.of(flow.authorize(owned.pod, app, owned.cookie))
    val second = ConsentPage.of(flow.authorize(owned.pod, app, owned.cookie))
    val earlier = flow.submit(first, owned.cookie, scopes = setOf("$notes#read"))
    val later = flow.submit(second, owned.cookie, scopes = setOf("$diary#read"))
    assertEquals(303, earlier.statusCode, earlier.responseBody)
    assertEquals(303, later.statusCode, later.responseBody)
    assertTrue(flow.query(earlier).containsKey("code"), earlier.getHeader("Location"))
    val exchanged = flow.exchangeCode(owned.pod, app, flow.codeFrom(later))
    assertEquals(200, exchanged.statusCode, exchanged.responseBody)
    assertEquals(setOf(diary), catalogue(owned.pod, Tokens.of(exchanged).accessToken).readable)

    val renderedBefore = ConsentPage.of(flow.authorize(owned.pod, app, owned.cookie))
    val ending = ConsentPage.of(flow.authorize(owned.pod, app, owned.cookie))
    assertEquals("access_denied", flow.query(flow.submit(ending, owned.cookie, action = "disconnect"))["error"])

    val stale = flow.submit(renderedBefore, owned.cookie, scopes = setOf("$notes#read"))
    assertEquals(403, stale.statusCode, stale.responseBody)
    val after = ConsentPage.of(flow.authorize(owned.pod, app, owned.cookie))
    assertTrue(after.ticked.none { it.startsWith(notes) || it.startsWith(diary) }, "nothing was written back: ${after.ticked}")
  }

  @Test
  fun `the privileged dialogs offer their authority alone and unticked, and grant it for an hour`() = withSetup {
    val owned = ownedPod()
    val app = flow.register(owned.pod)

    val bearers = listOf(CONTEXTS_MANAGE_SCOPE, SERVICE_CLIENTS_MANAGE_SCOPE).associateWith { scope ->
      val page = ConsentPage.of(flow.authorize(owned.pod, app, owned.cookie, scope = scope))
      assertEquals(setOf(scope), page.offered, "the dialog asks this one question")
      assertEquals(emptySet(), page.ticked, "and does not answer it: $scope")
      assertFalse(page.has("durableToggle"), "no lifetime: $scope")
      assertFalse(page.has("newContextInput"), "no context creation: $scope")
      assertFalse(page.has("disconnectBtn"), "no disconnect: $scope")

      val submitted = flow.submit(page, owned.cookie, scopes = setOf(scope))
      assertEquals(303, submitted.statusCode, submitted.responseBody)
      val exchanged = flow.exchangeCode(owned.pod, app, flow.codeFrom(submitted))
      assertEquals(200, exchanged.statusCode, exchanged.responseBody)
      val tokens = Tokens.of(exchanged)
      assertEquals(scope, tokens.json["scope"])
      assertEquals(PodTokenIssuer.USER_TOKEN_TTL_SECONDS, (tokens.json["expires_in"] as Number).toLong())
      assertNull(tokens.json["refresh_token"], "the authority is an hour and no more: $scope")
      tokens.accessToken
    }

    val projects = sempodsUriBuilder.buildContext(owned.pod.name, "projects").toString()
    val created = podAs(owned.pod.name, bearer = bearers.getValue(CONTEXTS_MANAGE_SCOPE)).contexts().create(projects)
    assertEquals(201, created.status)
    val serviceManager = podAs(owned.pod.name, bearer = bearers.getValue(SERVICE_CLIENTS_MANAGE_SCOPE))
    assertEquals(200, SempodsPodServiceClients(serviceManager.session, serviceManager.calls).list().status)
  }

  // ── Fixture ─────────────────────────────────────────────────────────────────

  private inner class Owned(val pod: PodDbo, val webId: String) {
    val cookie: String get() = signIn(pod.name, webId).cookie

    /** Registers a private context at [path] and answers its IRI. */
    fun context(path: String): String {
      val uri = sempodsUriBuilder.buildContext(pod.name, path)
      podFacade.createContext(podName = pod.name, contextUri = uri, public = false, label = path, description = null)
      return uri.toString()
    }
  }

  private fun ownedPod(createPublicContext: Boolean = true): Owned {
    val owner = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = owner, createPublicContext = createPublicContext)
    return Owned(pod, webIdUriDeriver.deriveFromEmail(owner.email))
  }

  private fun podBase(pod: PodDbo) = "${SempodsModule.config.apiBaseUrl}${pod.name}"

  private fun rows(context: String) = listOf("read", "read**", "write", "write**", "manage**").mapTo(mutableSetOf()) { "$context#$it" }

  /** An app of its own: the pod answers a registration it holds already with the same client. */
  private fun newApp(owned: Owned): DelegatedAccessFlow.App =
    flow.register(owned.pod, redirectUri = "http://localhost:5173/callback/${randomId()}")

  /** Renders the dialog, ticks [scopes], submits and redeems the code. */
  private fun connect(owned: Owned, app: DelegatedAccessFlow.App, scopes: Set<String>, durable: Boolean = false): Tokens {
    val page = ConsentPage.of(flow.authorize(owned.pod, app, owned.cookie))
    val submitted = flow.submit(page, owned.cookie, scopes = scopes, durable = durable)
    assertEquals(303, submitted.statusCode, submitted.responseBody)
    val exchanged = flow.exchangeCode(owned.pod, app, flow.codeFrom(submitted))
    assertEquals(200, exchanged.statusCode, exchanged.responseBody)
    return Tokens.of(exchanged)
  }

  private fun mcp(pod: PodDbo, token: String, method: String, params: Map<String, Any>): TestHttpResponse =
    http.preparePost("${podBase(pod)}/_system/mcp")
      .addHeader("Content-Type", "application/json")
      .addHeader("Authorization", "Bearer $token")
      .setBody(JsonMappers.default().writeValueAsString(mapOf("jsonrpc" to "2.0", "id" to 1, "method" to method, "params" to params)))
      .execute()

  /** A `tools/call`, answered with its JSON-RPC `result`. */
  @Suppress("UNCHECKED_CAST")
  private fun tool(pod: PodDbo, token: String, name: String, arguments: Map<String, Any>): Map<String, Any?> {
    val response = mcp(pod, token, "tools/call", mapOf("name" to name, "arguments" to arguments))
    assertEquals(200, response.statusCode, response.responseBody)
    return json(response)["result"] as Map<String, Any?>
  }

  private fun createResource(pod: PodDbo, token: String, context: String, iri: String): Map<String, Any?> =
    tool(pod, token, "create_resource", mapOf(
      "context_iri" to context,
      "resource_iri" to iri,
      "jsonld" to mapOf("@id" to iri, "https://schema.org/name" to noteName),
    ))

  /** The subjects a `sparql_select` narrowed to [context] finds, as the tool's text. */
  private fun selectIn(pod: PodDbo, token: String, context: String): String {
    val result = tool(pod, token, "sparql_select", mapOf(
      "query" to "SELECT ?s WHERE { ?s ?p ?o }",
      "context_iri" to listOf(context),
    ))
    assertNotEquals(true, result["isError"], result.toString())
    return text(result)
  }

  private fun text(result: Map<String, Any?>): String = ((result["content"] as List<*>).first() as Map<*, *>)["text"] as String

  /** The JSON a successful tool call answers. */
  @Suppress("UNCHECKED_CAST")
  private fun payload(result: Map<String, Any?>): Map<String, Any?> {
    assertNotEquals(true, result["isError"], result.toString())
    return JsonMappers.default().readValue(text(result), Map::class.java) as Map<String, Any?>
  }

  private class Catalogue(val readable: Set<String>, val writable: Set<String>, val manageable: Set<String>)

  /** `GET {pod}/_system/contexts` as JSON-LD: the contexts [token] may read, write and manage. */
  private fun catalogue(pod: PodDbo, token: String): Catalogue {
    val response = http.prepareGet("${podBase(pod)}/_system/contexts")
      .addHeader("Accept", "application/ld+json")
      .addHeader("Authorization", "Bearer $token")
      .execute()
    assertEquals(200, response.statusCode, response.responseBody)
    val body = json(response)
    return Catalogue(
      ids(body[SempodsVocabulary.READABLE_CONTEXT]),
      ids(body[SempodsVocabulary.WRITABLE_CONTEXT]),
      ids(body[SempodsVocabulary.MANAGEABLE_CONTEXT]),
    )
  }

  /** The registry's `public` flag of the context at [path], as [token] reads its description. */
  private fun isPublic(pod: PodDbo, token: String, path: String): Boolean? {
    val response = http.prepareGet("${podBase(pod)}/_system/contexts/$path")
      .addHeader("Accept", "application/ld+json")
      .addHeader("Authorization", "Bearer $token")
      .execute()
    assertEquals(200, response.statusCode, response.responseBody)
    return values(json(response)[SempodsVocabulary.PUBLIC]).singleOrNull()?.get("@value") as Boolean?
  }

  private fun ids(value: Any?): Set<String> = values(value).map { it["@id"] as String }.toSet()

  private fun values(value: Any?): List<Map<*, *>> = when (value) {
    null -> emptyList()
    is List<*> -> value.map { it as Map<*, *> }
    else -> listOf(value as Map<*, *>)
  }

  @Suppress("UNCHECKED_CAST")
  private fun json(response: TestHttpResponse): Map<String, Any?> =
    JsonMappers.default().readValue(response.responseBody, Map::class.java) as Map<String, Any?>
}
