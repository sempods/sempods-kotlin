package org.sempods.api.pod.system.auth

import com.google.inject.Inject
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.sempods.SempodsIntegrationTest
import org.sempods.SempodsModule
import org.sempods.api.assertPodBearerChallenge
import org.sempods.api.pod.system.auth.DelegatedAccessFlow.Companion.detailsOf
import org.sempods.api.pod.system.auth.DelegatedAccessFlow.ConsentPage
import org.sempods.api.pod.system.auth.DelegatedAccessFlow.Tokens
import org.sempods.commons.identity.WebIdUriDeriver
import org.sempods.commons.okhttp.TestHttpClient
import org.sempods.commons.okhttp.TestHttpResponse
import org.sempods.pods.ContextRemoval
import org.sempods.pods.grants.PUBLIC_READ_SCOPE
import org.sempods.pods.grants.PodGrantsFacade
import org.sempods.pods.grants.SERVICE_CLIENTS_MANAGE_SCOPE
import org.sempods.pods.grants.persist.PodGrantsDao
import org.sempods.pods.grants.persist.PodWebIdGrantsDao
import org.sempods.pods.mongo.persist.PodDbo
import org.sempods.pods.mongo.persist.toHostedPod
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * An app asks for access to an area with `authorization_details`, and the person decides on exactly
 * that (`SPS-AUTH-074` to `SPS-AUTH-085`).
 *
 * The three tables are the cases of sempods-spec `examples/grants/requests.yaml`, one row each and
 * run over HTTP. Grants are written as there: `family#read` is a grant on a context of the pod, and
 * `/#manage**` one on the namespace. `ConsentInterleavingTest` covers decisions that overlap.
 */
class NamedConsentHttpTest : SempodsIntegrationTest() {

  @Inject
  private lateinit var http: TestHttpClient

  @Inject
  private lateinit var flow: DelegatedAccessFlow

  @Inject
  private lateinit var contextRemoval: ContextRemoval

  @Inject
  private lateinit var webIdUriDeriver: WebIdUriDeriver

  @Inject
  private lateinit var podGrantsFacade: PodGrantsFacade

  @Inject
  private lateinit var podGrantsDao: PodGrantsDao

  @Inject
  private lateinit var podWebIdGrantsDao: PodWebIdGrantsDao

  // ── The parameter ───────────────────────────────────────────────────────────

  @TestFactory
  fun `what authorization_details may name`(): List<DynamicTest> {
    val s = scenario()
    val type = PodAuthorizationDetailsMessages.TYPE
    fun detail(path: String, vararg actions: String, extra: String = "") =
      """{"type":"$type","identifier":"${s.base}$path","actions":[${actions.joinToString { "\"$it\"" }}]$extra}"""
    val notes = "/_system/contexts/notes"
    val accepted = mapOf(
      "one context" to "[${detail(notes, "read")}]",
      "the whole pod" to "[${detail("/_system/contexts", "manage**")}]",
      "two objects for the same context" to "[${detail(notes, "read")},${detail(notes, "write")}]",
      "a context that does not exist" to "[${detail("/_system/contexts/diary", "read")}]",
      "a name outside ASCII" to "[${detail("/_system/contexts/grüße", "read")}]",
    )
    val refused = mapOf(
      "no object" to "[]",
      "no array" to detail(notes, "read"),
      "no JSON" to "notes#read",
      "a null beside an object" to "[null,${detail(notes, "read")}]",
      "encoded twice" to enc("[${detail(notes, "read")}]"),
      "unknown type" to "[${detail(notes, "read").replace(type, "https://example.com/other")}]",
      "no identifier" to """[{"type":"$type","actions":["read"]}]""",
      "no actions" to """[{"type":"$type","identifier":"${s.base}$notes"}]""",
      "empty actions" to "[${detail(notes)}]",
      "actions as a string" to """[{"type":"$type","identifier":"${s.base}$notes","actions":"read"}]""",
      "an action that is no permission" to "[${detail("/_system/contexts/family", "manage")}]",
      "the same action twice" to "[${detail(notes, "read", "read")}]",
      "two actions fields" to """[{"type":"$type","identifier":"${s.base}$notes","actions":["read"],"actions":["write"]}]""",
      "two identifier fields" to """[{"type":"$type","identifier":"${s.base}$notes","identifier":"${s.base}$notes","actions":["read"]}]""",
      "two type fields" to """[{"type":"$type","type":"$type","identifier":"${s.base}$notes","actions":["read"]}]""",
      "writing on the namespace" to "[${detail("/_system/contexts", "write**")}]",
      "a field the type does not have" to "[${detail(notes, "read", extra = ""","locations":["${s.base}"]""")}]",
      "a context of another pod" to "[${detail(notes, "read").replace(s.pod.name, "another")}]",
      "a grant instead of its anchor" to "[${detail("$notes#read", "read")}]",
      "a query" to "[${detail("$notes?version=1", "read")}]",
      "a percent-encoded name" to "[${detail("$notes%2Fwork", "read")}]",
      "an empty segment" to "[${detail("$notes//work", "read")}]",
      "a slash at the end" to "[${detail("$notes/", "read")}]",
      "a slash after the namespace" to "[${detail("/_system/contexts/", "read**")}]",
      "a relative segment" to "[${detail("$notes/../family", "read")}]",
      "the reserved segment" to "[${detail("$notes/_system/owner", "read")}]",
      "the pod itself" to "[${detail("", "manage**")}]",
      "one valid object beside an invalid one" to """[${detail(notes, "read")},{"type":"$type","actions":["read"]}]""",
    )
    return accepted.map { (name, details) ->
      dynamicTest("accepted: $name") { ConsentPage.of(s.authorize(DID_WEB, details)) }
    } + refused.map { (name, details) ->
      dynamicTest("refused: $name") {
        // Signed out as well: the request is wrong whoever sends it.
        for (cookie in listOf(s.cookie, "none=1")) {
          val answer = flow.query(flow.authorize(s.pod, DID_WEB, cookie, details = details, state = "s"))
          assertEquals("invalid_authorization_details", answer["error"], "$answer")
          assertEquals("s", answer["state"])
          assertTrue(answer.getValue("error_description").all { it in ' '..'~' && it != '"' && it != '\\' }, "$answer")
        }
      }
    }
  }

  @Test
  fun `a repeated parameter and one beside a privileged scope are refused`() {
    val s = scenario()
    val details = detailsOf(s.grant("notes#read"))
    val repeated = flow.authorizationRequest(s.pod, DID_WEB, "s")
      .addQueryParam("authorization_details", details).addQueryParam("authorization_details", details)
      .addHeader("Cookie", s.cookie).setFollowRedirect(false).execute()
    assertEquals("invalid_request", flow.query(repeated)["error"])
    assertEquals("invalid_scope", flow.query(s.authorize(DID_WEB, details, scope = "service-clients:manage"))["error"])
  }

  @Test
  fun `the request survives the sign-in, and a silent one from an unknown person asks for it`() {
    val s = scenario()
    val named = setOf(s.grant("family#read"), s.grant("/#manage**"))
    val signedIn = flow.authorizationRequest(s.pod, DID_WEB, "s").addQueryParam("authorization_details", detailsOf(named))
      .executeSignedInAs(s.webId)
    assertEquals(named, ConsentPage.of(signedIn).offered)

    for (scope in listOf(null, PUBLIC_READ_SCOPE)) {
      val silent = flow.authorize(s.pod, DID_WEB, "none=1", scope = scope, prompt = "none", details = detailsOf(named))
      assertEquals("login_required", flow.query(silent)["error"], "$scope")
    }
  }

  // ── The consents ────────────────────────────────────────────────────────────

  /**
   * @param person what the person holds, `null` for the owner. [holds] is what the app has before.
   * @param names what the app asks for, `null` for an ordinary consent. [offers] is what that shows.
   * @param selects what the person confirms, `null` where they cancel.
   * @param after what the app has then, and [endsEarlier] whether its earlier connections end.
   */
  private class Consent(
    val name: String,
    val person: Set<String>? = null,
    val holds: Set<String> = emptySet(),
    val names: Set<String>? = null,
    val offers: Set<String> = emptySet(),
    val selects: Set<String>?,
    val answer: String = "code",
    val after: Set<String>,
    val endsEarlier: Boolean = false,
    val registered: List<String> = REGISTERED,
  )

  private val consents = listOf(
    Consent(
      "the whole pod while it is empty", registered = emptyList(),
      names = setOf("/#manage**"), offers = setOf("/#manage**"), selects = setOf("/#manage**"),
      after = setOf("/#manage**"), endsEarlier = true,
    ),
    Consent(
      "the person administers only a part of the pod", person = setOf("family#manage**", "notes#read"), holds = setOf("notes#read"),
      names = setOf("/#manage**"), offers = setOf("family#manage**"), selects = setOf("family#manage**"),
      after = setOf("family#manage**", "notes#read"), endsEarlier = true,
    ),
    Consent(
      "two contexts, one declined", holds = setOf("notes#read"),
      names = setOf("family#read", "notes#read", "notes#write"), offers = setOf("family#read", "notes#read", "notes#write"),
      selects = setOf("notes#read", "notes#write"), after = setOf("notes#read", "notes#write"),
    ),
    Consent(
      "the person narrows the reach",
      names = setOf("family#read**"), offers = setOf("family#read**"), selects = setOf("family#read"), after = setOf("family#read"),
    ),
    Consent(
      "declining keeps a grant the app already holds", holds = setOf("notes#read"),
      names = setOf("notes#read", "family#read"), offers = setOf("notes#read", "family#read"), selects = setOf("family#read"),
      after = setOf("family#read", "notes#read"),
    ),
    Consent(
      "the person cancels", holds = setOf("notes#read"),
      names = setOf("family#read"), offers = setOf("family#read"), selects = null,
      answer = "access_denied", after = setOf("notes#read"),
    ),
    Consent(
      "a context that does not exist", holds = setOf("notes#read"),
      names = setOf("diary#read"), selects = emptySet(), answer = "consent_required", after = setOf("notes#read"),
    ),
    Consent(
      "a context the person cannot delegate", registered = listOf("diary", "notes"), person = setOf("notes#read"), holds = setOf("notes#read"),
      names = setOf("diary#read"), selects = emptySet(), answer = "consent_required", after = setOf("notes#read"),
    ),
    Consent(
      "administration of an area it already administers", holds = setOf("family#manage**"),
      names = setOf("family#manage**"), offers = setOf("family#manage**"), selects = setOf("family#manage**"),
      after = setOf("family#manage**"),
    ),
    Consent(
      "a child it already administers", holds = setOf("family#manage**"),
      names = setOf("family/kids#manage**"), offers = setOf("family/kids#manage**"), selects = setOf("family/kids#manage**"),
      after = setOf("family#manage**", "family/kids#manage**"),
    ),
    Consent(
      "a sibling with the same prefix", holds = setOf("family#manage**"),
      names = setOf("family-archive#manage**"), offers = setOf("family-archive#manage**"), selects = setOf("family-archive#manage**"),
      after = setOf("family#manage**", "family-archive#manage**"), endsEarlier = true,
    ),
    Consent(
      "the whole pod after every context it has", registered = listOf("family"), holds = setOf("family#manage**"),
      names = setOf("/#manage**"), offers = setOf("/#manage**"), selects = setOf("/#manage**"),
      after = setOf("/#manage**", "family#manage**"), endsEarlier = true,
    ),
    Consent(
      "an ordinary consent replaces what the app holds", holds = setOf("notes#read", "notes#write"),
      selects = setOf("family#read"), after = setOf("family#read"),
    ),
    Consent(
      "an ordinary consent adds administration", holds = setOf("notes#read"),
      selects = setOf("notes#read", "family#manage**"), after = setOf("family#manage**", "notes#read"), endsEarlier = true,
    ),
    Consent(
      "an ordinary consent moves administration to another area", holds = setOf("family#manage**"),
      selects = setOf("notes#manage**"), after = setOf("notes#manage**"), endsEarlier = true,
    ),
    Consent(
      "an ordinary consent takes administration away", holds = setOf("/#manage**"),
      selects = setOf("family#manage**"), after = setOf("family#manage**"),
    ),
    Consent(
      "an empty ordinary selection removes everything", holds = setOf("notes#read"),
      selects = emptySet(), answer = "consent_required", after = emptySet(),
    ),
    Consent(
      "cancelling an ordinary consent removes nothing", holds = setOf("notes#read"),
      selects = null, answer = "access_denied", after = setOf("notes#read"),
    ),
  )

  @TestFactory
  fun `a consent gives what was confirmed, reports it, and ends earlier connections where it widens administration`() =
    consents.map { case -> dynamicTest(case.name) { check(case) } }

  private fun check(case: Consent) {
    val s = scenario(case.registered, case.person)
    // The connection the app already has, on another device. Where it is to hold nothing, what it
    // was connected with is taken away again.
    val earlier = s.connect(DID_WEB, case.holds.ifEmpty { setOf("/#manage**") })
    if (case.holds.isEmpty()) s.withdrawAll(DID_WEB)
    assertEquals(s.grants(case.holds), s.held(DID_WEB))

    val page = ConsentPage.of(s.authorize(DID_WEB, case.names?.let { detailsOf(s.grants(it)) }, prompt = "consent"))
    if (case.names != null) {
      assertTrue(page.offered.containsAll(s.grants(case.offers)), "offers ${page.offered}")
      assertTrue(podGrantsFacade.covers(s.hosted, s.grants(case.offers), page.offered), "offers no more than that: ${page.offered}")
      assertFalse(page.has("disconnectBtn") || page.has("newContextInput"), "a named consent adds and creates nothing else")
    }
    val answered = when (val selects = case.selects) {
      null -> flow.submit(page, s.cookie, action = "cancel")
      else -> flow.submit(page, s.cookie, scopes = s.grants(selects))
    }
    val answer = flow.query(answered)
    assertEquals(case.answer, if ("code" in answer) "code" else answer["error"], "$answer")
    assertEquals(s.grants(case.after), s.held(DID_WEB))

    // Asked before the new code is exchanged: the approval ends the earlier connections, not the exchange.
    if (case.endsEarlier) {
      s.assertEnded(DID_WEB, earlier)
    } else {
      assertEquals(200, s.catalogue(earlier).statusCode)
      val refreshed = flow.refresh(s.pod, DID_WEB, earlier.refreshToken)
      if (case.after.isEmpty()) assertEquals("invalid_grant", s.error(refreshed))
      else assertEquals(s.grants(case.after), Tokens.of(refreshed).grants)
    }

    if (case.answer == "code") {
      val exchanged = flow.exchangeCode(s.pod, DID_WEB, flow.codeFrom(answered))
      assertEquals(200, exchanged.statusCode, exchanged.responseBody)
      val tokens = Tokens.of(exchanged)
      assertEquals(s.grants(case.after), tokens.grants)
      assertNull(tokens.json["scope"], "a grant is no scope")
      assertFalse("_system/contexts" in jwtPayload(tokens.accessToken), "nor does the token carry one")
      assertEquals(200, s.catalogue(tokens).statusCode)
      assertEquals(s.grants(case.after), Tokens.of(flow.refresh(s.pod, DID_WEB, tokens.refreshToken)).grants)
    }
  }

  // ── An app that returns ─────────────────────────────────────────────────────

  private class Return(
    val name: String,
    val holds: String,
    val names: Set<String>,
    val prompt: String?,
    val answer: String,
    val person: Set<String>? = null,
    val dynamic: Boolean = false,
  )

  private val returns = listOf(
    Return("covered", "family#manage**", setOf("family#manage**"), "none", "code"),
    Return("covered without a prompt", "family#manage**", setOf("family#manage**"), null, "code"),
    Return("less than it holds", "family#manage**", setOf("family/kids#manage**"), "none", "code"),
    Return(
      "the person has nothing more to give", "family#manage**", setOf("/#manage**"), "none", "consent_required",
      person = setOf("family#manage**"),
    ),
    Return("the same with a dialog", "family#manage**", setOf("/#manage**"), null, "dialog", person = setOf("family#manage**")),
    Return("more is possible", "family#manage**", setOf("/#manage**"), "none", "consent_required"),
    Return("more is possible with a dialog", "family#manage**", setOf("/#manage**"), null, "dialog"),
    Return("a context that does not exist beside a covered one", "notes#read", setOf("notes#read", "diary#read"), "none", "consent_required"),
    Return("that context with a dialog", "notes#read", setOf("notes#read", "diary#read"), null, "dialog"),
    Return(
      "a context the person cannot delegate beside a covered one", "notes#read", setOf("notes#read", "family#read"), "none",
      "consent_required", person = setOf("notes#read"),
    ),
    Return(
      "that context if the person can delegate it", "notes#read", setOf("notes#read", "family#read"), "none",
      "consent_required", person = setOf("notes#read", "family#read"),
    ),
    Return(
      "that context with a dialog and nothing to offer", "notes#read", setOf("notes#read", "family#read"), null, "dialog",
      person = setOf("notes#read"),
    ),
    Return("unrelated grants are not enough", "notes#read", setOf("family#read"), "none", "consent_required", person = setOf("notes#read")),
    Return("asked to show the dialog", "family#manage**", setOf("family#manage**"), "consent", "dialog"),
    Return("a dynamic client", "family#manage**", setOf("family#manage**"), null, "dialog", dynamic = true),
    Return("a silent dynamic client", "family#manage**", setOf("family#manage**"), "none", "consent_required", dynamic = true),
  )

  @TestFactory
  fun `a returning app is compared with its own grants, and no answer changes one`(): List<DynamicTest> {
    val silentRefusals = mutableSetOf<Map<String, String>>()
    return returns.map { case ->
      dynamicTest(case.name) {
        val s = scenario(person = case.person)
        val app = if (case.dynamic) flow.register(s.pod) else DID_WEB
        s.connect(app, setOf(case.holds))

        val response = s.authorize(app, detailsOf(s.grants(case.names)), prompt = case.prompt)

        val answer = if (response.statusCode == 200) "dialog" else flow.query(response).let { if ("code" in it) "code" else it["error"] }
        assertEquals(case.answer, answer)
        assertEquals(setOf(s.grant(case.holds)), s.held(app))
        if (answer == "code") {
          val tokens = Tokens.of(flow.exchangeCode(s.pod, app, flow.codeFrom(response)))
          assertEquals(setOf(s.grant(case.holds)), tokens.grants, "what it holds, not what it asked for")
        }
        // The app learns that it has to ask, and nothing about the person or the pod.
        if (answer == "consent_required") silentRefusals += flow.query(response) - "iss"
        assertTrue(silentRefusals.size <= 1, "$silentRefusals")
      }
    }
  }

  // ── Two devices ─────────────────────────────────────────────────────────────

  @TestFactory
  fun `administration approved on one device ends the app's connection on the other, whichever dialog each used`() =
    listOf(false, true).flatMap { firstNamed ->
      listOf(false, true).map { secondNamed ->
        dynamicTest("first ${kind(firstNamed)}, second ${kind(secondNamed)}") {
          val s = scenario()
          val borrowed = s.connect(DID_WEB, setOf("notes#read"), named = firstNamed, durable = true)
          val otherApp = flow.register(s.pod)
          val elsewhere = s.connect(otherApp, setOf("notes#read"))
          val bob = scenario(person = setOf("notes#read"), pod = s.pod)
          val bobs = bob.connect(DID_WEB, setOf("notes#read"))
          val otherPod = scenario().let { it to it.connect(DID_WEB, setOf("notes#read")) }

          // Alice on her phone, in another browser session.
          val phone = s.approve(DID_WEB, setOf("notes#read", "family#manage**"), named = secondNamed)

          s.assertEnded(DID_WEB, borrowed)
          val tokens = Tokens.of(flow.exchangeCode(s.pod, DID_WEB, phone))
          assertEquals(s.grants(setOf("notes#read", "family#manage**")), tokens.grants)
          assertEquals(200, s.catalogue(tokens).statusCode)

          for ((scenario, app, connection) in listOf(
            Triple(s, otherApp, elsewhere), Triple(bob, DID_WEB, bobs), Triple(otherPod.first, DID_WEB, otherPod.second),
          )) {
            assertEquals(200, scenario.catalogue(connection).statusCode)
            assertEquals(200, flow.refresh(scenario.pod, app, connection.refreshToken).statusCode)
          }

          // The borrowed computer still knows Alice, and what she approved is approved for it too.
          val again = s.authorize(DID_WEB, detailsOf(s.grant("notes#read")), prompt = "none")
          val back = Tokens.of(flow.exchangeCode(s.pod, DID_WEB, flow.codeFrom(again)))
          assertEquals(200, s.catalogue(back).statusCode)
          assertEquals(200, flow.refresh(s.pod, DID_WEB, tokens.refreshToken).statusCode, "and ends nothing itself")
        }
      }
    }

  @Test
  fun `a code from before the approval is refused, and an approval whose redirect is lost still stands`() {
    val s = scenario()
    val app = DID_WEB
    s.connect(app, setOf("notes#read"))
    val pending = flow.codeFrom(s.authorize(app, detailsOf(s.grant("notes#read")), prompt = "none"))

    s.approve(app, setOf("family#manage**"), named = true) // the browser never brings this code back

    assertEquals("invalid_grant", s.error(flow.exchangeCode(s.pod, app, pending)))
    val repeated = s.authorize(app, detailsOf(s.grant("family#manage**")), prompt = "none")
    val tokens = Tokens.of(flow.exchangeCode(s.pod, app, flow.codeFrom(repeated)))
    assertEquals(s.grants(setOf("notes#read", "family#manage**")), tokens.grants)
  }

  @Test
  fun `a person known by two URIs has one set of connections`() {
    // Alice first signed in under another URI of hers, which the identity service names beside her
    // address today. The app's connection from then stands under that URI.
    val pod = scenario().pod
    val before = "https://id.test/oidc/${pod.name}"
    val alias = scenario(pod = pod, webId = before, person = setOf("notes#read"))
    val borrowed = alias.connect(DID_WEB, setOf("notes#read"))

    val linked = scenario(pod = pod, alsoKnownAs = listOf(before), person = setOf("family#manage**"))
    linked.approve(DID_WEB, setOf("family#manage**"), named = true)

    alias.assertEnded(DID_WEB, borrowed)
  }

  @Test
  fun `an ordinary consent under one URI of a person decides what the app holds under the other`() {
    val pod = scenario().pod
    val (alice, linked) = linked(pod)
    val phone = linked.connect(DID_WEB, setOf("/#manage**", "notes#read"))
    val held = alice.grants(setOf("/#manage**", "notes#read"))
    assertEquals(held, alice.held(DID_WEB), "given under both")

    assertEquals(held, ConsentPage.of(alice.authorize(DID_WEB, details = null, prompt = "consent")).ticked)
    alice.approve(DID_WEB, setOf("notes#read"), named = false)

    assertEquals(alice.grants(setOf("notes#read")), alice.held(DID_WEB))
    assertEquals(alice.grants(setOf("notes#read")), linked.held(DID_WEB))
    assertEquals(alice.grants(setOf("notes#read")), Tokens.of(flow.refresh(pod, DID_WEB, phone.refreshToken)).grants)
  }

  @Test
  fun `a first consent after two URIs were linked joins what the app held under each`() {
    // The app was connected under each URI while nothing linked them, so it holds two sets.
    val pod = scenario().pod
    val phone = scenario(pod = pod, webId = pod.owner).connect(DID_WEB, setOf("notes#read"))
    val other = "https://id.test/oidc/${pod.name}"
    val laptop = scenario(pod = pod, webId = other, person = setOf("family#manage**")).connect(DID_WEB, setOf("family#manage**"))

    val (alice, linked) = linked(pod)
    val joined = alice.connect(DID_WEB, setOf("family-archive#read"))

    val all = alice.grants(setOf("notes#read", "family#manage**", "family-archive#read"))
    assertEquals(all, joined.grants)
    assertEquals(all, linked.held(DID_WEB))
    // The phone would now manage the family area, which it did not when it connected. The laptop did.
    alice.assertEnded(DID_WEB, phone)
    assertEquals(all, Tokens.of(flow.refresh(pod, DID_WEB, laptop.refreshToken)).grants)
  }

  @Test
  fun `a sign-in that no longer names the other URI takes away there and gives nothing`() {
    val pod = scenario().pod
    val (_, linked) = linked(pod)
    linked.connect(DID_WEB, setOf("notes#read", "family#read"))

    val alone = scenario(pod = pod, webId = pod.owner)
    alone.approve(DID_WEB, setOf("notes#read", "family-archive#read"), named = false)

    assertEquals(alone.grants(setOf("notes#read", "family-archive#read")), alone.held(DID_WEB))
    assertEquals(alone.grants(setOf("notes#read")), linked.held(DID_WEB))
  }

  @TestFactory
  fun `an answer refuses the code from before it under a URI the sign-in no longer names`(): List<DynamicTest> {
    // A management approval writes no grant, so until the exchange its code alone knows the link.
    val earlier = mapOf<String, (Scenario) -> String>(
      "data" to { it.approve(DID_WEB, setOf("notes#read", "family#read"), named = true) },
      "management" to { it.approveServiceClients(DID_WEB) },
    )
    val answers = mapOf<String, (Scenario) -> Unit>(
      "ordinary" to { it.approve(DID_WEB, setOf("notes#read"), named = false) },
      "named" to { it.approve(DID_WEB, setOf("family-archive#read"), named = true) },
      "named, managing more" to { it.approve(DID_WEB, setOf("family#manage**"), named = true) },
      "management" to { it.approveServiceClients(DID_WEB) },
    )
    return earlier.flatMap { (code, approve) ->
      answers.map { (answer, give) ->
        dynamicTest("$code, then $answer") {
          val pod = scenario().pod
          val (_, linked) = linked(pod)
          val pending = approve(linked)

          val alone = scenario(pod = pod, webId = pod.owner)
          give(alone)

          assertEquals("invalid_grant", alone.error(flow.exchangeCode(pod, DID_WEB, pending)))
        }
      }
    }
  }

  @Test
  fun `disconnecting the app refuses a management code approved under a URI the sign-in does not name`() {
    val pod = scenario().pod
    val alone = scenario(pod = pod, webId = pod.owner)
    alone.connect(DID_WEB, setOf("notes#read"))
    val (_, linked) = linked(pod)
    val pending = linked.approveServiceClients(DID_WEB)

    val page = ConsentPage.of(alone.authorize(DID_WEB, details = null, prompt = "consent"))
    val answer = flow.submit(page, alone.cookie, scopes = emptySet(), action = "disconnect")

    assertEquals("app disconnected", flow.query(answer)["error_description"])
    assertEquals("invalid_grant", alone.error(flow.exchangeCode(pod, DID_WEB, pending)))
  }

  @Test
  fun `another lifetime or more access to data leaves the other devices connected`() {
    val s = scenario()
    val earlier = s.connect(DID_WEB, setOf("notes#read", "family#manage**"))

    s.approve(DID_WEB, setOf("family#manage**"), named = true, durable = true)
    s.approve(DID_WEB, setOf("notes#read", "notes#write", "family#manage**"), named = false)

    assertEquals(200, s.catalogue(earlier).statusCode)
    assertEquals(s.grants(setOf("notes#read", "notes#write", "family#manage**")), Tokens.of(flow.refresh(s.pod, DID_WEB, earlier.refreshToken)).grants)
  }

  // ── The token endpoint ──────────────────────────────────────────────────────

  @Test
  fun `a refresh reports what the app holds now, and authorization_details there changes nothing`() {
    val s = scenario()
    val bobs = scenario(pod = s.pod, person = setOf("notes#read", "family#read"))
    val app = DID_WEB
    val first = bobs.connect(app, setOf("notes#read", "family#read"))

    podGrantsFacade.revokeWebIdGrants(s.hosted, bobs.webId, listOf(s.grant("family#read")))
    val fewer = Tokens.of(flow.refresh(s.pod, app, first.refreshToken))
    assertEquals(setOf(s.grant("notes#read")), fewer.grants)

    podGrantsFacade.addWebIdGrants(s.hosted, bobs.webId, listOf(s.grant("notes#write")), grantedBy = s.webId)
    bobs.approve(app, setOf("notes#write"), named = true)
    val current = s.grants(setOf("notes#read", "notes#write"))
    for (asked in listOf(setOf("notes#read"), setOf("notes#read", "notes#write", "family#read"), emptySet())) {
      val refused = flow.refresh(s.pod, app, fewer.refreshToken, details = detailsOf(s.grants(asked)))
      assertEquals("invalid_authorization_details", s.error(refused), "$asked")
    }
    assertEquals("invalid_authorization_details", s.error(flow.refresh(s.pod, app, fewer.refreshToken, details = "[{}]")))
    val more = Tokens.of(flow.refresh(s.pod, app, fewer.refreshToken, details = detailsOf(current)))
    assertEquals(current, more.grants, "the refusals did not use the token up")

    val code = flow.codeFrom(bobs.authorize(app, detailsOf(current), prompt = "none"))
    assertEquals("invalid_authorization_details", s.error(flow.exchangeCode(s.pod, app, code, details = detailsOf(s.grant("notes#read")))))
  }

  @Test
  fun `a token for managing service clients acts with no grant, while its answer reports the app's`() {
    val s = scenario()
    val held = s.grants(setOf("notes#read"))
    s.connect(DID_WEB, setOf("notes#read"))
    fun exchange(details: String): TestHttpResponse {
      val code = s.approveServiceClients(DID_WEB)
      return flow.exchangeCode(s.pod, DID_WEB, code, details = details)
    }

    assertEquals("invalid_authorization_details", s.error(exchange(detailsOf(held))))
    val answered = exchange("[]")
    assertEquals(200, answered.statusCode, answered.responseBody)
    assertEquals(held, Tokens.of(answered).grants)
  }

  @Test
  fun `an app that holds no grant is told so with an empty array`() {
    val s = scenario(publicContext = true)
    val page = ConsentPage.of(s.authorize(DID_WEB, details = null, scope = PUBLIC_READ_SCOPE))
    val tokens = Tokens.of(flow.exchangeCode(s.pod, DID_WEB, flow.codeFrom(flow.submit(page, s.cookie, setOf(PUBLIC_READ_SCOPE)))))
    assertEquals(emptyList<Any>(), tokens.json["authorization_details"])
    assertEquals(PUBLIC_READ_SCOPE, tokens.json["scope"])
    assertEquals(emptySet(), Tokens.of(flow.refresh(s.pod, DID_WEB, tokens.refreshToken)).grants)

    val anonymous = flow.authorize(s.pod, DID_WEB, "none=1", scope = PUBLIC_READ_SCOPE, prompt = "none")
    assertEquals(emptySet(), Tokens.of(flow.exchangeCode(s.pod, DID_WEB, flow.codeFrom(anonymous))).grants)
  }

  // ── The submission ──────────────────────────────────────────────────────────

  @Test
  fun `a form that answers another request or selects something else is refused, and nothing changes`() {
    val s = scenario()
    val earlier = s.connect(DID_WEB, setOf("notes#read"))
    val asked = detailsOf(s.grant("family#read"))
    val forms = mapOf<String, (ConsentPage) -> TestHttpResponse>(
      "other details" to { flow.submit(it, s.cookie, s.grants(setOf("family#read")), extra = listOf("authorization_details" to detailsOf(s.grant("notes#read")))) },
      "a grant the request did not name" to { flow.submit(it, s.cookie, extra = listOf("scope" to s.grant("notes#write"))) },
      "more reach than it named" to { flow.submit(it, s.cookie, extra = listOf("scope" to s.grant("family#read**"))) },
      "the namespace" to { flow.submit(it, s.cookie, extra = listOf("scope" to s.grant("/#read**"))) },
      "a feature scope" to { flow.submit(it, s.cookie, s.grants(setOf("family#read")), extra = listOf("scope" to PUBLIC_READ_SCOPE)) },
      "a new context" to { flow.submit(it, s.cookie, s.grants(setOf("family#read")), extra = listOf("new_context" to "trip", "new_context_scope" to "trip#read")) },
      "a disconnect" to { flow.submit(it, s.cookie, extra = listOf("action" to "disconnect")) },
    )
    for ((name, post) in forms) {
      val refused = post(ConsentPage.of(s.authorize(DID_WEB, asked)))
      assertEquals(400, refused.statusCode, "$name: ${refused.getHeader("Location")} ${refused.responseBody}")
      assertNull(refused.getHeader("Location"), name)
      assertEquals(setOf(s.grant("notes#read")), s.held(DID_WEB), name)
    }
    assertEquals(200, flow.refresh(s.pod, DID_WEB, earlier.refreshToken).statusCode)

    val same = flow.submit(
      ConsentPage.of(s.authorize(DID_WEB, asked)), s.cookie, s.grants(setOf("family#read")), extra = listOf("authorization_details" to asked),
    )
    assertEquals(200, flow.exchangeCode(s.pod, DID_WEB, flow.codeFrom(same)).statusCode, "naming the same request changes nothing")
  }

  @Test
  fun `what the person can no longer give when they confirm is left out, and the rest is saved`() {
    val s = scenario()
    val bobs = scenario(pod = s.pod, person = setOf("notes#read", "family#manage**"))
    val named = bobs.grants(setOf("notes#read", "family#manage**"))
    val page = ConsentPage.of(bobs.authorize(DID_WEB, detailsOf(named)))
    podGrantsFacade.revokeWebIdGrants(s.hosted, bobs.webId, listOf(s.grant("family#manage**")))

    val code = flow.codeFrom(flow.submit(page, bobs.cookie, named))

    assertEquals(setOf(s.grant("notes#read")), Tokens.of(flow.exchangeCode(s.pod, DID_WEB, code)).grants)

    val last = ConsentPage.of(bobs.authorize(DID_WEB, detailsOf(named), prompt = "consent"))
    podGrantsFacade.revokeWebIdGrants(s.hosted, bobs.webId, listOf(s.grant("notes#read")))
    assertEquals("consent_required", flow.query(flow.submit(last, bobs.cookie, setOf(s.grant("notes#read"))))["error"])
  }

  @Test
  fun `a context deleted while the dialog is open is not granted, and one created at its IRI later is not either`() {
    val s = scenario()
    val page = ConsentPage.of(s.authorize(DID_WEB, detailsOf(s.grant("notes#read"), s.grant("family#read"))))
    contextRemoval.remove(s.pod.name, URI(s.context("notes")))

    val code = flow.codeFrom(flow.submit(page, s.cookie, s.grants(setOf("notes#read", "family#read"))))
    s.register("notes")

    assertEquals(setOf(s.grant("family#read")), Tokens.of(flow.exchangeCode(s.pod, DID_WEB, code)).grants)
  }

  @Test
  fun `clearing a grant takes effect although the area selected beside it is gone by then`() {
    val s = scenario()
    fun answerAfterRemoving(area: String, submit: () -> TestHttpResponse): Map<String, String> {
      contextRemoval.remove(s.pod.name, URI(s.context(area)))
      return flow.query(submit())
    }
    val earlier = s.connect(DID_WEB, setOf("/#manage**"))
    val named = ConsentPage.of(s.authorize(DID_WEB, detailsOf(s.grant("notes#read"))))
    val ordinary = ConsentPage.of(s.authorize(DID_WEB, details = null, prompt = "consent"))

    val kept = answerAfterRemoving("notes") { flow.submit(named, s.cookie, setOf(s.grant("notes#read"))) }
    assertEquals("consent_required", kept["error"])
    assertEquals(setOf(s.grant("/#manage**")), s.held(DID_WEB), "a named consent takes nothing away")

    val cleared = answerAfterRemoving("family-archive") { flow.submit(ordinary, s.cookie, setOf(s.grant("family-archive#read"))) }
    assertEquals("consent_required", cleared["error"])
    assertEquals(emptySet(), s.held(DID_WEB))
    assertEquals("invalid_grant", s.error(flow.refresh(s.pod, DID_WEB, earlier.refreshToken)))
  }

  // ── What the page says ──────────────────────────────────────────────────────

  @Test
  fun `the dialog shows what the app has, what it asks for and what managing means, in both languages`() {
    val s = scenario()
    s.connect(DID_WEB, setOf("notes#read"))
    val asked = detailsOf(s.grants(setOf("family#write", "family#manage**", "/#manage**")))
    fun page(language: String) = s.authorize(DID_WEB, asked, scope = "offline_access", language = language)
    val english = page("en")
    val form = ConsentPage.of(english)

    assertTrue(form.has("held") && form.has("requested") && form.has("connection") && form.has("manageNotice"))
    assertEquals(emptySet(), form.ticked, "the person decides on each addition")
    assertEquals(s.grants(setOf("family#write", "family#manage**", "/#manage**")), form.offered)
    val held = english.responseBody.substringAfter("""id="held"""").substringBefore("</section>")
    assertTrue(">notes<" in held && "family" !in held, held)
    for ((language, sentences) in mapOf(
      "en" to listOf(
        "Share what the app asks for?", "The app asks for", "This stays, whatever you choose below.",
        "Can add, replace and delete content, but read none of it, not even its own.", "Manage all areas", "Includes every area you add later.",
        "its earlier connections end", "What you allow applies to this app on all your devices.",
        "This duration applies to this sign-in only.", "You only see what you can share here.",
      ),
      "de" to listOf(
        "Freigeben, worum die App bittet?", "Darum bittet die App", "Das bleibt bestehen, egal was du unten wählst.",
        "Alle Bereiche verwalten", "Gilt auch für jeden Bereich, den du später anlegst.",
        "enden ihre früheren Verbindungen", "Was du erlaubst, gilt für diese App auf allen deinen Geräten.",
        "Du siehst nur, was du hier freigeben kannst.",
      ),
    )) {
      val text = page(language).responseBody.replace(Regex("\\s+"), " ")
      sentences.forEach { assertTrue(it in text, "$language: '$it'") }
    }
  }

  @Test
  fun `the ordinary dialog says too that more management ends earlier connections`() {
    val s = scenario()
    for ((language, sentence) in mapOf("en" to "its earlier connections end", "de" to "enden ihre früheren Verbindungen")) {
      assertTrue(sentence in s.authorize(DID_WEB, details = null, language = language).responseBody, language)
    }
  }

  @TestFactory
  fun `either dialog says that joining what the app holds under two URIs ends connections`(): List<DynamicTest> =
    listOf(true, false).flatMap { named -> listOf("data", "management").map { named to it } }.map { (named, phoneHolds) ->
      dynamicTest("${kind(named)}, $phoneHolds on the phone") {
        val pod = scenario().pod
        val other = "https://id.test/oidc/${pod.name}"
        scenario(pod = pod, webId = other, person = setOf("family#manage**")).connect(DID_WEB, setOf("family#manage**"))
        val alone = scenario(pod = pod, webId = pod.owner)
        val phone = if (phoneHolds == "data") {
          alone.connect(DID_WEB, setOf("notes#read"))
        } else {
          Tokens.of(flow.exchangeCode(pod, DID_WEB, alone.approveServiceClients(DID_WEB)))
        }
        fun works() = if (phoneHolds == "data") alone.catalogue(phone).statusCode else alone.serviceClients(phone).statusCode
        val held = if (phoneHolds == "data") setOf("notes#read", "family#manage**") else setOf("family#manage**")

        val (alice, _) = linked(pod)
        val details = if (named) detailsOf(alice.grant("family-archive#read")) else null
        fun page(language: String) = alice.authorize(DID_WEB, details, prompt = "consent", language = language)
        for ((language, sentence) in mapOf(
          "en" to "Where it may then manage more than before, its earlier connections end",
          "de" to "Wo sie dadurch mehr verwalten darf als bisher, enden ihre früheren Verbindungen",
        )) {
          assertTrue(sentence in page(language).responseBody.substringAfter("id=\"joinsLinked\"", ""), language)
        }
        assertEquals(200, works(), "opening the dialog ends nothing")

        // The ordinary dialog confirmed as it opens posts what it shows as held.
        alice.approve(DID_WEB, if (named) setOf("family-archive#read") else held, named = named)

        assertEquals(401, works())
        assertFalse(ConsentPage.of(page("en")).has("joinsLinked"), "the app holds the same under both now")
      }
    }

  @Test
  fun `the page looks the same whether a context is missing or out of the person's reach`() {
    val missing = scenario(person = setOf("notes#read"))
    val outOfReach = scenario(person = setOf("notes#read"), registered = REGISTERED + "diary")
    val pages = listOf(missing, outOfReach).map { s ->
      val response = s.authorize(DID_WEB, detailsOf(s.grants(setOf("diary#read", "notes#read"))))
      assertEquals(setOf(s.grant("notes#read")), ConsentPage.of(response).offered)
      response.responseBody.replace(s.pod.name, "POD").replace(s.webId, "PERSON")
        .replace(Regex("""name="csrf" value="[^"]+""""), "CSRF")
    }
    assertEquals(pages[0], pages[1])
    assertFalse("diary" in pages[0])
  }

  @Test
  fun `public reading is offered beside named areas where the request asks for it`() {
    val s = scenario(publicContext = true)
    val details = detailsOf(s.grant("notes#read"))
    assertFalse(PUBLIC_READ_SCOPE in ConsentPage.of(s.authorize(DID_WEB, details)).offered)

    val page = ConsentPage.of(s.authorize(DID_WEB, details, scope = PUBLIC_READ_SCOPE))
    val code = flow.codeFrom(flow.submit(page, s.cookie, setOf(PUBLIC_READ_SCOPE, s.grant("notes#read"))))
    val tokens = Tokens.of(flow.exchangeCode(s.pod, DID_WEB, code))
    assertEquals(PUBLIC_READ_SCOPE, tokens.json["scope"])
    assertEquals(setOf(s.grant("notes#read")), tokens.grants)

    s.approve(DID_WEB, setOf("family#read"), named = true)
    assertTrue(PUBLIC_READ_SCOPE in s.held(DID_WEB), "a named consent keeps it")
  }

  // ── Fixture ─────────────────────────────────────────────────────────────────

  /** One person at one pod. */
  private inner class Scenario(val pod: PodDbo, val webId: String, alsoKnownAs: List<String>) {
    val hosted = pod.toHostedPod(sempodsUriBuilder)
    val base = "${SempodsModule.config.apiBaseUrl}${pod.name}"
    val cookie = signIn(pod.name, webId, alsoKnownAs).cookie

    fun context(path: String) = sempodsUriBuilder.buildContext(pod.name, path).toString()

    fun register(path: String) =
      podFacade.createContext(podName = pod.name, contextUri = URI(context(path)), public = false, label = path, description = null)

    /** `family#read` as the grant it is short for. */
    fun grant(short: String): String {
      val (path, permission) = short.split('#')
      return if (path == "/") "$base/_system/contexts#$permission" else "${context(path)}#$permission"
    }

    fun grants(short: Set<String>): Set<String> = short.mapTo(mutableSetOf(), ::grant)

    fun held(app: DelegatedAccessFlow.App): Set<String> = podGrantsFacade.appGrants(hosted.id, app.clientId, listOf(webId))

    fun withdrawAll(app: DelegatedAccessFlow.App) = podGrantsDao.replaceGrants(
      podId = checkNotNull(pod.id), appId = app.clientId, webId = webId, grants = emptySet(), subjectUris = listOf(webId), grantedBy = webId,
    )

    fun authorize(
      app: DelegatedAccessFlow.App,
      details: String?,
      scope: String? = null,
      prompt: String? = null,
      language: String? = null,
    ): TestHttpResponse = flow.authorize(pod, app, cookie, scope = scope, prompt = prompt, details = details, language = language)

    /** Confirms [grants] in the dialog and answers the code. */
    fun approve(app: DelegatedAccessFlow.App, grants: Set<String>, named: Boolean, durable: Boolean = false): String {
      val details = if (named) detailsOf(grants(grants)) else null
      val page = ConsentPage.of(authorize(app, details, prompt = "consent"))
      return flow.codeFrom(flow.submit(page, cookie, grants(grants), durable = durable))
    }

    /** Confirms managing the pod's service clients and answers the code. */
    fun approveServiceClients(app: DelegatedAccessFlow.App): String {
      val page = ConsentPage.of(authorize(app, details = null, scope = SERVICE_CLIENTS_MANAGE_SCOPE))
      return flow.codeFrom(flow.submit(page, cookie, setOf(SERVICE_CLIENTS_MANAGE_SCOPE)))
    }

    /** [approve], then the exchange. */
    fun connect(app: DelegatedAccessFlow.App, grants: Set<String>, named: Boolean = true, durable: Boolean = false): Tokens {
      val exchanged = flow.exchangeCode(pod, app, approve(app, grants, named, durable))
      assertEquals(200, exchanged.statusCode, exchanged.responseBody)
      return Tokens.of(exchanged)
    }

    fun catalogue(tokens: Tokens): TestHttpResponse =
      http.prepareGet("$base/_system/contexts").addHeader("Authorization", "Bearer ${tokens.accessToken}").execute()

    fun serviceClients(tokens: Tokens): TestHttpResponse =
      http.prepareGet("$base/_system/auth/service-clients").addHeader("Authorization", "Bearer ${tokens.accessToken}").execute()

    fun error(response: TestHttpResponse): String? {
      assertNotEquals(200, response.statusCode, response.responseBody)
      return Tokens.of(response).json["error"] as String?
    }

    /** `401 invalid_token` for the bearer and `invalid_grant` for the refresh token (`SPS-AUTH-082`). */
    fun assertEnded(app: DelegatedAccessFlow.App, connection: Tokens) {
      assertPodBearerChallenge(catalogue(connection), pod.name)
      assertEquals("invalid_grant", error(flow.refresh(pod, app, connection.refreshToken)))
    }
  }

  /**
   * @param person what the person holds, `null` for the pod's owner.
   * @param pod an existing pod, for a second person or another sign-in there.
   */
  private fun scenario(
    registered: List<String> = REGISTERED,
    person: Set<String>? = null,
    pod: PodDbo? = null,
    webId: String? = null,
    alsoKnownAs: List<String> = emptyList(),
    publicContext: Boolean = false,
  ): Scenario {
    val owner = sempodsTestFactory.newOwner()
    val somebody = webIdUriDeriver.deriveFromEmail(owner.email)
    val at = pod ?: sempodsTestFactory.newPod(
      ownerUser = if (person == null) owner else sempodsTestFactory.newOwner(), createPublicContext = publicContext,
    )
    val scenario = Scenario(at, webId ?: somebody, alsoKnownAs)
    if (pod == null) registered.forEach(scenario::register)
    person?.let { podWebIdGrantsDao.addGrants(checkNotNull(at.id), scenario.webId, scenario.grants(it).toList(), grantedBy = at.owner) }
    return scenario
  }

  /** The owner of [pod], signed in under the owner's URI and under another one linked to it. */
  private fun linked(pod: PodDbo): Pair<Scenario, Scenario> {
    val other = "https://id.test/oidc/${pod.name}"
    return scenario(pod = pod, webId = pod.owner, alsoKnownAs = listOf(other)) to
        scenario(pod = pod, webId = other, alsoKnownAs = listOf(pod.owner))
  }

  private fun kind(named: Boolean) = if (named) "named" else "ordinary"

  private fun jwtPayload(token: String): String = String(java.util.Base64.getUrlDecoder().decode(token.split('.')[1]))

  private companion object {
    val REGISTERED = listOf("family", "family/kids", "family-archive", "notes")

    /** A client that needs no registration, so one instance serves every pod. */
    val DID_WEB = DelegatedAccessFlow.App("did:web:localhost%3A5173", "http://localhost:5173/callback")
  }
}
