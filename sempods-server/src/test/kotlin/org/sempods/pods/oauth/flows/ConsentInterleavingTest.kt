package org.sempods.pods.oauth.flows

import com.google.inject.Inject
import com.mongodb.client.MongoDatabase
import io.mockk.every
import io.mockk.spyk
import org.junit.jupiter.api.Test
import org.sempods.SempodsCollections
import org.sempods.auth.ConsentBinding
import org.sempods.auth.core.AuthorizationCodeStore
import org.sempods.auth.core.OAuthErrorCode
import org.sempods.auth.core.OAuthErrorDelivery
import org.sempods.auth.core.RefreshTokenStore
import org.sempods.pods.oauth.PodConsentLeases
import org.sempods.pods.oauth.PodRefreshTokenStore
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Decisions that overlap: two submissions for one app, and an approval that widens administration
 * while a token request for an earlier connection runs (`SPS-AUTH-062`, `SPS-AUTH-063`,
 * `SPS-AUTH-082`).
 *
 * Each order is forced. The submissions wait for a [PodConsentLeases] lease the test holds, and the
 * approval runs inside the store call it has to interrupt.
 */
internal class ConsentInterleavingTest : PodBrowserFlowTest() {

  @Inject
  private lateinit var flow: PodConsentFlow

  @Inject
  private lateinit var exchange: PodTokenExchange

  @Inject
  private lateinit var leases: PodConsentLeases

  @Inject
  private lateinit var refreshTokenStore: PodRefreshTokenStore

  @Inject
  private lateinit var authorizationCodes: AuthorizationCodeStore

  @Inject
  private lateinit var db: MongoDatabase

  // ── Two submissions ─────────────────────────────────────────────────────────

  @Test
  fun `overlapping ordinary submissions leave exactly one of the selections`() {
    val owned = Owned()
    val first = setOf("${owned.context("notes")}#read", "${owned.context("notes/work")}#write")
    val second = setOf("${owned.context("diary")}#read")

    val results = overlapping(owned, { submit(owned, first) }, { submit(owned, second) })

    results.forEach { assertIs<PodConsentResult.Code>(it) }
    assertTrue(owned.held() in listOf(first, second), "${owned.held()}")
    // One code answers the decision that stands. The other was superseded.
    assertEquals(1, results.count { redeem(owned, it) is PodTokenResult.Issued })
  }

  @Test
  fun `overlapping named submissions add up, and keep what the app held`() {
    val owned = Owned()
    owned.grant(owned.readScope)
    val notes = "${owned.context("notes")}#read"
    val diary = "${owned.context("diary")}#manage**"

    overlapping(owned, { submit(owned, setOf(notes), named = true) }, { submit(owned, setOf(diary), named = true) })

    assertEquals(setOf(owned.readScope, notes, diary), owned.held())
  }

  @Test
  fun `a named submission beside an ordinary one is applied before or after it, never in between`() {
    val owned = Owned()
    owned.grant(owned.readScope)
    val added = "${owned.context("notes")}#read"
    val replacement = "${owned.context("diary")}#read"

    overlapping(owned, { submit(owned, setOf(added), named = true) }, { submit(owned, setOf(replacement)) })

    assertTrue(owned.held() in listOf(setOf(replacement), setOf(replacement, added)), "${owned.held()}")
  }

  @Test
  fun `a submission that waits too long changes nothing and can be repeated`() {
    val owned = Owned()
    owned.grant(owned.readScope)
    val impatient = PodConsentFlow(
      codes = instance(),
      dynamicClientStore = instance(),
      podGrantsFacade = podGrantsFacade,
      consentDecisionStore = consentDecisionStore,
      consentTransactionStore = consentTransactionStore,
      podSignOut = instance(),
      appHoldings = instance(),
      holders = instance(),
      consentSelection = instance(),
      disconnection = instance(),
      refreshTokenStore = refreshTokenStore,
      consentLeases = PodConsentLeases(db, SempodsCollections.OAUTH_CONSENT_LEASES, ttl = Duration.ofSeconds(30), wait = Duration.ZERO),
    )
    val asked = setOf("${owned.context("notes")}#read")

    val result = assertNotNull(leases.holding(owned.pod.id, clientId) { submit(owned, asked, named = true, through = impatient) })

    val delivery = assertIs<OAuthErrorDelivery.Redirect>(assertIs<PodConsentResult.Error>(result).delivery)
    assertEquals(OAuthErrorCode.TEMPORARILY_UNAVAILABLE, delivery.code)
    assertEquals(setOf(owned.readScope), owned.held())
  }

  /** Both submissions at once: each has reached the lease the test holds, and neither has decided. */
  private fun overlapping(owned: Owned, vararg submissions: () -> PodConsentResult): List<PodConsentResult> {
    val before = owned.held()
    val pool = Executors.newFixedThreadPool(submissions.size)
    try {
      val running: List<Future<PodConsentResult>> = assertNotNull(
        leases.holding(owned.pod.id, clientId) {
          submissions.map { pool.submit(Callable(it)) }.also {
            Thread.sleep(300)
            assertTrue(it.none { submission -> submission.isDone }, "a submission waits for the one before it")
            assertEquals(before, owned.held())
          }
        },
      )
      return running.map { it.get(30, TimeUnit.SECONDS) }
    } finally {
      pool.shutdownNow()
    }
  }

  // ── An approval during a token request ──────────────────────────────────────

  @Test
  fun `an approval during a code exchange refuses the code, before the family is written or after`() {
    for (approvalFirst in listOf(true, false)) {
      val owned = Owned()
      val code = codeOf(submit(owned, setOf(owned.readScope)))
      val observed = spyk(refreshTokenStore)
      every { observed.issueNewFamily(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
        if (approvalFirst) approveAdministration(owned)
        callOriginal().also { if (!approvalFirst) approveAdministration(owned) }
      }

      val result = exchangeUsing(observed).redeemCode(owned.pod, code, redirectUri, clientId, VERIFIER)

      assertEquals(OAuthErrorCode.INVALID_GRANT, assertIs<PodTokenResult.Refused>(result).code, "approvalFirst=$approvalFirst")
      assertEquals(emptyList(), refreshTokenStore.liveFamilies(owned.pod.id, clientId, listOf(owned.webId)).toList())
    }
  }

  @Test
  fun `an approval during a refresh ends the successor too, on a first rotation and on a retry`() {
    for (retry in listOf(false, true)) for (approvalFirst in listOf(true, false)) {
      val owned = Owned()
      val connected = assertIs<PodTokenResult.Issued>(redeem(owned, submit(owned, setOf(owned.readScope))))
      val token = assertNotNull(connected.refreshToken)
      // The answer to this one is lost, so the app presents the same token again.
      if (retry) assertIs<PodTokenResult.Issued>(exchange.refresh(owned.pod, token, clientId, null))
      val observed = spyk(refreshTokenStore)
      every { observed.issueInFamily(any(), any(), any()) } answers {
        if (approvalFirst) approveAdministration(owned)
        callOriginal().also { if (!approvalFirst) approveAdministration(owned) }
      }

      val result = exchangeUsing(observed).refresh(owned.pod, token, clientId, null)

      val case = "retry=$retry approvalFirst=$approvalFirst"
      assertEquals(OAuthErrorCode.INVALID_GRANT, assertIs<PodTokenResult.Refused>(result, case).code, case)
      assertEquals(emptyList(), refreshTokenStore.liveFamilies(owned.pod.id, clientId, listOf(owned.webId)).toList(), case)
      val again = exchange.refresh(owned.pod, token, clientId, null)
      assertEquals(OAuthErrorCode.INVALID_GRANT, assertIs<PodTokenResult.Refused>(again, case).code, case)
    }
  }

  @Test
  fun `a family the approval did not find is refused by its generation`() {
    // Written after the approval's sweep, by an exchange that stopped before its own check.
    val owned = Owned()
    val generation = assertNotNull(owned.run { submit(this, setOf(readScope)); standing() })
    approveAdministration(owned)
    val stray = refreshTokenStore.issueNewFamily(
      pod = owned.pod.id, podName = owned.pod.name, clientId = clientId, webId = owned.webId, scopes = emptySet(),
      lifetime = PodRefreshTokenStore.Lifetime.SESSION, consentGeneration = generation,
    )

    val result = exchange.refresh(owned.pod, stray.plaintext, clientId, null)

    assertEquals(OAuthErrorCode.INVALID_GRANT, assertIs<PodTokenResult.Refused>(result).code)
    assertEquals(RefreshTokenStore.LookupState.REVOKED, refreshTokenStore.lookup(stray.plaintext).state)
  }

  // ── Fixture ─────────────────────────────────────────────────────────────────

  /** The dialog for [grants], rendered and confirmed: a named one, or an ordinary one. */
  private fun submit(
    owned: Owned,
    grants: Set<String>,
    named: Boolean = false,
    through: PodConsentFlow = flow,
  ): PodConsentResult {
    val ticket = consentTransactionStore.issue(
      owned.pod.name, owned.webId, owned.standing(), emptySet(), owned.disconnects(),
      ConsentBinding(
        clientId = clientId, redirectUri = redirectUri, state = null, codeChallenge = challenge, codeChallengeMethod = "S256",
        offeredGrants = grants, publicReadOffered = false, contextCreationOffered = false,
        requestedGrants = grants.takeIf { named },
      ),
      manageExplained = true,
    )
    return through.submit(
      owned.pod,
      PodConsentForm(
        clientId = clientId, redirectUri = redirectUri, state = null, codeChallenge = challenge, codeChallengeMethod = "S256",
        csrf = ticket, scopes = grants.toList(), newContexts = null, newContextScopes = null, durable = false, action = null,
      ),
      owned.session,
    )
  }

  /** Another device's named consent, which lets the app manage an area it did not manage. */
  private fun approveAdministration(owned: Owned) {
    assertIs<PodConsentResult.Code>(submit(owned, setOf("${owned.contextUri}#manage**"), named = true))
  }

  private fun codeOf(result: PodConsentResult): String = assertIs<PodConsentResult.Code>(result, "$result").code

  private fun redeem(owned: Owned, result: PodConsentResult): PodTokenResult =
    exchange.redeemCode(owned.pod, codeOf(result), redirectUri, clientId, VERIFIER)

  private fun exchangeUsing(store: PodRefreshTokenStore) = PodTokenExchange(
    authorizationCodeStore = authorizationCodes,
    refreshTokenStore = store,
    consentDecisionStore = consentDecisionStore,
    podGrantsFacade = podGrantsFacade,
    dynamicClientStore = instance(),
    podTokenIssuer = instance(),
    serviceClients = instance(),
    managementAuthorities = managementAuthorities,
    webIdUriDeriver = instance(),
    didWebAuthentication = instance(),
    served = instance(),
  )

  private inline fun <reified T : Any> instance(): T = injector.getInstance(T::class.java)

  private companion object {
    /** What [challenge] was made from (RFC 7636 appendix B). */
    const val VERIFIER = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
  }
}
