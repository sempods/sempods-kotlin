package org.sempods.api.pod.system.auth

import com.google.inject.Inject
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import org.junit.jupiter.api.Test
import org.sempods.SempodsIntegrationTest
import org.sempods.SempodsModule
import org.sempods.api.pod.system.auth.DelegatedAccessFlow.App
import org.sempods.api.pod.system.auth.DelegatedAccessFlow.Companion.detailsOf
import org.sempods.api.pod.system.auth.DelegatedAccessFlow.ConsentPage
import org.sempods.api.pod.system.auth.DelegatedAccessFlow.Tokens
import org.sempods.auth.core.RefreshTokenStore
import org.sempods.commons.identity.WebIdUriDeriver
import org.sempods.commons.json.JsonMappers
import org.sempods.commons.okhttp.TestHttpResponse
import org.sempods.pods.mongo.persist.PodDbo
import org.sempods.pods.oauth.PodRefreshTokenStore
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/**
 * A `did:web` app that authenticates with a client assertion (`private_key_jwt`, RFC 7523 §2.2) when
 * it exchanges its code and renews the connection. What an assertion has to say is
 * [DidWebServiceClientHttpTest]'s; this is what one decides about a code and a refresh token.
 */
class ClientAuthenticatedConnectionHttpTest : SempodsIntegrationTest() {

  @Inject
  private lateinit var flow: DelegatedAccessFlow

  @Inject
  private lateinit var refreshTokenStore: PodRefreshTokenStore

  @Inject
  private lateinit var webIdUriDeriver: WebIdUriDeriver

  // ── The code exchange ───────────────────────────────────────────────────────

  @Test
  fun `a client that authenticates at the code exchange has to at every refresh`() {
    val s = scenario()
    val first = s.connect()

    assertRefused("invalid_client", s.refresh(first, assertion = null), "no assertion")
    assertRefused("invalid_client", s.refresh(first, assertion = s.wrongKey()), "another key")
    val second = issued(s.refresh(first))

    assertRefused("invalid_client", s.refresh(second, assertion = null), "the successor is bound as well")
    issued(s.refresh(second))
  }

  @Test
  fun `a refused assertion leaves the code to the client`() {
    val s = scenario()
    val code = s.code()

    s.refusedAssertions().forEach { (case, assertion) -> assertRefused("invalid_client", s.exchange(code, assertion), case) }

    issued(s.exchange(code))
  }

  @Test
  fun `an assertion is spent across the grants`() {
    val s = scenario()
    val assertion = s.service.assertion(s.pod)
    val tokens = issued(s.exchange(s.code(), assertion))

    assertRefused("invalid_client", s.refresh(tokens, assertion))

    issued(s.refresh(tokens))
  }

  @Test
  fun `an app whose identifier carries a port authenticates`() {
    val s = scenario(DidWebServiceFixture.newService(port = 8443))

    issued(s.refresh(s.connect()))
  }

  // ── What a refusal leaves standing ──────────────────────────────────────────

  @Test
  fun `a refused assertion leaves the refresh token and its connection to the client`() {
    val s = scenario()
    val tokens = s.connect()

    s.refusedAssertions().forEach { (case, assertion) -> assertRefused("invalid_client", s.refresh(tokens, assertion), case) }

    val renewed = issued(s.refresh(tokens))
    issued(s.refresh(tokens), "the one retry is still to be had")
    assertNotEquals(tokens.refreshToken, renewed.refreshToken)
  }

  @Test
  fun `a spent token presented without the client's key ends nothing`() {
    val s = scenario()
    val spent = s.connect()
    val live = issued(s.refresh(spent))

    repeat(3) {
      assertRefused("invalid_client", s.refresh(spent, assertion = null))
      assertRefused("invalid_client", s.refresh(spent, assertion = s.wrongKey()))
    }

    issued(s.refresh(live))
  }

  @Test
  fun `a spent token presented with the client's key gets one retry, then ends the connection`() {
    val s = scenario()
    val spent = s.connect()
    issued(s.refresh(spent))
    val retried = issued(s.refresh(spent))
    assertRefused("invalid_client", s.refresh(retried, assertion = null), "the retry's successor is bound as well")

    assertRefused("invalid_grant", s.refresh(spent))

    assertRefused("invalid_grant", s.refresh(retried), "reuse ended the connection")
  }

  @Test
  fun `two refreshes at once leave one usable token, which is bound`() {
    val s = scenario()
    val tokens = s.connect()
    val start = CyclicBarrier(2)

    val answers = Executors.newFixedThreadPool(2).use { pool ->
      List(2) { pool.submit(Callable { start.await(); s.refresh(tokens) }) }.map { it.get() }
    }

    // The retry retires the other's successor, whose request is refused where that comes first.
    val (answered, refused) = answers.partition { it.statusCode == 200 }
    refused.forEach { assertRefused("invalid_grant", it) }
    val live = answered.map { issued(it) }.single { refreshTokenStore.lookup(it.refreshToken).state == RefreshTokenStore.LookupState.ACTIVE }
    assertRefused("invalid_client", s.refresh(live, assertion = null))
    issued(s.refresh(live))
  }

  // ── Whose assertion it is ───────────────────────────────────────────────────

  @Test
  fun `the assertion has to come from the client the code or token belongs to`() {
    val s = scenario()
    val other = DidWebServiceFixture.newService()
    val code = s.code()
    fun strangers(send: (assertion: String, clientId: String?) -> TestHttpResponse) {
      assertRefused("invalid_grant", send(other.assertion(s.pod), null), "another client, naming no client_id")
      assertRefused("invalid_grant", send(other.assertion(s.pod), other.did), "another client, naming itself")
      assertRefused("invalid_client", send(other.assertion(s.pod), s.app.clientId), "another client, naming this one")
      assertRefused("invalid_grant", send(s.service.assertion(s.pod), other.did), "this client, naming another")
    }

    strangers { assertion, clientId -> s.exchange(code, assertion, clientId) }
    val tokens = issued(s.exchange(code, clientId = null), "the assertion's subject names the client")

    strangers { assertion, clientId -> s.refresh(tokens, assertion, clientId) }
    issued(s.refresh(tokens, clientId = null))
  }

  @Test
  fun `a code or token the pod does not hold costs no document read`() {
    val s = scenario()

    assertRefused("invalid_grant", s.exchange("unknown"))
    assertRefused("invalid_grant", s.refresh(Tokens(mapOf("refresh_token" to "unknown"))))

    assertEquals(0, s.service.reads())
  }

  // ── A document that cannot be read ──────────────────────────────────────────

  @Test
  fun `an unreadable document refuses the client and ends nothing`() {
    val unpublished = "did:web:did.test:svc-${UUID.randomUUID()}"
    val s = scenario(DidWebService(unpublished) { })
    val code = s.code()

    assertRefused("invalid_client", s.exchange(code))
    val tokens = issued(s.exchange(code, assertion = null), "the code was not spent")

    assertRefused("invalid_client", s.refresh(tokens))
    issued(s.refresh(tokens, assertion = null), "neither was the refresh token")
  }

  // ── Beside authorization_details ────────────────────────────────────────────

  @Test
  fun `a named request and the renewal of a bound connection work together`() {
    val s = scenario()
    val notes = "${s.context("notes")}#read"
    val family = "${s.context("family")}#write"
    val first = issued(s.exchange(s.codeNaming(notes), details = detailsOf(notes)))
    assertEquals(setOf(notes), first.grants)

    // The person adds an area; the connection that stands renews and reports it.
    s.codeNaming(family)
    assertRefused("invalid_client", s.refresh(first, assertion = null, details = detailsOf(notes, family)))
    val renewed = issued(s.refresh(first, details = detailsOf(notes, family)))

    assertEquals(setOf(notes, family), renewed.grants)
    issued(s.refresh(renewed))
  }

  // ── A connection made without an assertion ──────────────────────────────────

  @Test
  fun `the first refresh with a valid assertion binds a connection made without one`() {
    val s = scenario()
    val first = issued(s.exchange(s.code(), assertion = null))
    val second = issued(s.refresh(first, assertion = null))

    val third = issued(s.refresh(second))

    for ((case, tokens) in mapOf("before it was bound" to first, "spent when it was bound" to second, "the successor" to third)) {
      assertRefused("invalid_client", s.refresh(tokens, assertion = null), case)
    }
    issued(s.refresh(third), "and none of that ended it")
  }

  @Test
  fun `a refresh of another connection of the app binds only its own`() {
    val s = scenario()
    val desktop = issued(s.exchange(s.code(), assertion = null))
    val phone = issued(s.exchange(s.code(), assertion = null))

    issued(s.refresh(desktop))

    issued(s.refresh(phone, assertion = null))
  }

  // ── Without an assertion ────────────────────────────────────────────────────

  @Test
  fun `a did-web app that sends no assertion stays a public client`() {
    val s = scenario()

    val tokens = issued(s.exchange(s.code(), assertion = null))
    issued(s.refresh(tokens, assertion = null))

    assertEquals(0, s.service.reads(), "nothing was read about it")
  }

  @Test
  fun `a refused assertion neither ends nor binds a public client's connection`() {
    val s = scenario()
    val tokens = issued(s.exchange(s.code(), assertion = null))

    s.refusedAssertions().forEach { (case, assertion) -> assertRefused("invalid_client", s.refresh(tokens, assertion), case) }

    issued(s.refresh(tokens, assertion = null))
  }

  private fun issued(response: TestHttpResponse, message: String = ""): Tokens {
    assertEquals(200, response.statusCode, "$message ${response.responseBody}")
    return Tokens.of(response)
  }

  private fun assertRefused(error: String, response: TestHttpResponse, message: String = "") {
    assertEquals(400, response.statusCode, "$message ${response.responseBody}")
    assertEquals(error, JsonMappers.default().readValue(response.responseBody, Map::class.java)["error"], "$message ${response.responseBody}")
  }

  /** An owner at their pod, and an app whose keys are [service]'s. */
  private inner class Scenario(val pod: PodDbo, val webId: String, val service: DidWebService) {
    val app = App(service.did, "https://${service.did.removePrefix("did:web:").split(':').joinToString("/").replace("%3A", ":")}/cb")
    private val cookie = signIn(pod.name, webId).cookie

    /** Registers a private context at [path] and answers its IRI. */
    fun context(path: String): String {
      val uri = sempodsUriBuilder.buildContext(pod.name, path)
      podFacade.createContext(podName = pod.name, contextUri = uri, public = false, label = path, description = null)
      return uri.toString()
    }

    fun code(): String = flow.codeFrom(flow.consent(pod, webId, app, cookie, state = "s"))

    /** The code from a dialog that asked for [grants] by name and had them confirmed. */
    fun codeNaming(vararg grants: String): String {
      val page = ConsentPage.of(flow.authorize(pod, app, cookie, prompt = "consent", details = detailsOf(*grants)))
      return flow.codeFrom(flow.submit(page, cookie, grants.toSet()))
    }

    fun exchange(
      code: String,
      assertion: String? = service.assertion(pod),
      clientId: String? = app.clientId,
      details: String? = null,
    ): TestHttpResponse = flow.exchangeCode(pod, app, code, details = details, assertion = assertion, clientId = clientId)

    fun refresh(
      tokens: Tokens,
      assertion: String? = service.assertion(pod),
      clientId: String? = app.clientId,
      details: String? = null,
    ): TestHttpResponse = flow.refresh(pod, app, tokens.refreshToken, details = details, assertion = assertion, clientId = clientId)

    /** Connected with an assertion, so the connection is bound. */
    fun connect(): Tokens = issued(exchange(code()))

    fun wrongKey(): String =
      service.assertion(pod, key = ECKeyGenerator(Curve.P_256).keyID(service.ecKey.keyID).generate())

    fun refusedAssertions(): Map<String, String> = mapOf(
      "another key" to wrongKey(),
      "another pod's token endpoint" to service.sign("${SempodsModule.config.apiBaseUrl}another-pod/_system/auth/token"),
      "the registration endpoint" to service.statement(pod),
      "expired" to service.assertion(pod, lifetimeSeconds = -600),
      "valid for too long" to service.assertion(pod, lifetimeSeconds = 3_600),
      "no JWT" to "not-a-jwt",
    )
  }

  private fun scenario(service: DidWebService = DidWebServiceFixture.newService()): Scenario {
    val owner = sempodsTestFactory.newOwner()
    return Scenario(sempodsTestFactory.newPod(ownerUser = owner), webIdUriDeriver.deriveFromEmail(owner.email), service)
  }
}
