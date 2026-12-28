package org.sempods

import com.google.inject.Guice
import com.google.inject.Inject
import com.google.inject.Injector
import com.google.inject.util.Modules
import com.mongodb.client.MongoDatabase
import org.sempods.admin.AdminAuthorizerObserver
import org.sempods.ai.AiServiceObserver
import org.sempods.pods.media.PodMediaStoreObserver
import org.sempods.auth.ConsentTransactionStore
import org.sempods.auth.core.FakeOidcProvider
import org.sempods.pods.oauth.PodTokenIssuer
import org.sempods.pods.authentication.PodRequestAuthenticatorObserver
import org.sempods.pods.oauth.PodRequestVerifierObserver
import org.sempods.retrieval.FindAdapterObserver
import org.sempods.pods.store.PodGraphStoresObserver
import org.sempods.pods.ContextRemovalStepsObserver
import org.sempods.commons.lifecycle.AsyncWorkObserver
import org.sempods.pods.grants.GrantReach
import org.sempods.pods.grants.SERVICE_CLIENTS_MANAGE_SCOPE
import org.sempods.pods.oauth.PrivilegedAuthorityRows
import org.sempods.pods.oauth.PodConsentDecisionStore
import org.sempods.pods.oauth.PodManagementAuthorityStore
import org.sempods.pods.PodFacade
import org.sempods.pods.grants.persist.PodGrantsDao
import org.sempods.pods.grants.persist.PodWebIdGrantsDao
import org.sempods.pods.HostedPod
import org.sempods.pods.mongo.persist.PodDao
import org.sempods.pods.mongo.persist.PodDbo
import org.sempods.pods.mongo.persist.toHostedPod
import org.sempods.commons.net.UrlUtil
import org.sempods.commons.tests.TestUtil.randomId
import org.sempods.client.SempodsRequestAuth
import org.sempods.commons.okhttp.TestHttpClient
import org.sempods.commons.okhttp.TestHttpRequest
import org.sempods.commons.okhttp.TestHttpResponse
import org.sempods.commons.okhttp.getAll
import org.eclipse.jetty.server.Server
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import java.net.URI
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import java.time.Instant

open class SempodsIntegrationTest : SempodsTest(injector = sempodsInjector) {

  @Inject
  protected lateinit var sempodsUriBuilder: SempodsUriBuilder

  /** A seeded row as the pod a seam takes — the same conversion `PodBearerRoutes.ref` makes. */
  internal val PodDbo.hosted: HostedPod get() = toHostedPod(sempodsUriBuilder)

  /**
   * Pod coordinates for the suite's own reads — [SempodsTestPodAccess.podFor] is a session bound to
   * that pod and its seeding credential, and [SempodsTestPodAccess.rdfFor] reads and writes its RDF.
   * Seeding an event goes through [SempodsTestFactory.seedEvent], which is
   * [SempodsTestPodAccess.seed] with the model already built.
   */
  @Inject
  protected lateinit var podAccess: SempodsTestPodAccess

  /**
   * The store itself, for the tests whose subject *is* what the store does — see `docs/testing.md`
   * §"Seeding a pod" for where the line runs. Also the way to plant a raw resource model, which
   * the client surface does not carry.
   */
  @Inject
  protected lateinit var podFacade: PodFacade

  @Inject
  private lateinit var podTokenIssuer: PodTokenIssuer

  @Inject
  private lateinit var podDao: PodDao

  @Inject
  private lateinit var podGrantsDao: PodGrantsDao

  @Inject
  private lateinit var podWebIdGrantsDao: PodWebIdGrantsDao

  @Inject
  private lateinit var http: TestHttpClient

  @Inject
  private lateinit var db: MongoDatabase

  /**
   * An empty store for one test method, dropped when that method ends.
   *
   * For a subject with no scope to narrow by — `PodDao.fetchAll()` *is* "every pod". Anything that
   * can isolate on a pod id does that instead; `docs/testing.md` §"When a test is not safe" has the
   * order.
   *
   * [of] names what is kept there, for a reader looking at the database after a failed run. What
   * comes back is what a DAO's second constructor takes: this is the one place that knows a store
   * is a collection today.
   */
  protected fun ownStore(of: String): String =
    "test.$of.${randomId()}".also { ownStores += it }

  private val ownStores = mutableListOf<String>()

  @AfterEach
  fun dropOwnStores() {
    ownStores.forEach { db.getCollection(it).drop() }
  }

  @Inject
  private lateinit var requestVerifierObserver: PodRequestVerifierObserver

  @Inject
  private lateinit var requestAuthenticatorObserver: PodRequestAuthenticatorObserver

  @Inject
  private lateinit var idServerObserver: IdServerObserver

  @Inject
  private lateinit var findAdapterObserver: FindAdapterObserver

  @Inject
  private lateinit var graphStoresObserver: PodGraphStoresObserver

  @Inject
  private lateinit var asyncWorkObserver: AsyncWorkObserver

  @Inject
  private lateinit var removalStepsObserver: ContextRemovalStepsObserver

  @Inject
  private lateinit var adminAuthorizerObserver: AdminAuthorizerObserver

  @Inject
  private lateinit var mediaStoreObserver: PodMediaStoreObserver

  @Inject
  private lateinit var aiServiceObserver: AiServiceObserver

  /**
   * Runs [block] in a fresh [SempodsTestSetup]. Each seam's test implementation is observed for the
   * block's trace, so what a test changes there reaches its own requests and no other class's.
   *
   * Returns `Unit` whatever the block ends on, so a test written `= withSetup { … }` stays a `void`
   * method: JUnit does not run a `@Test` that returns a value, and says nothing about it.
   */
  protected fun withSetup(block: SempodsTestSetup.() -> Unit) {
    requestAuthenticatorObserver.observeWithTestImpl { requestAuthenticator ->
      requestVerifierObserver.observeWithTestImpl { requestVerifier ->
        idServerObserver.observeWithTestImpl { idServer ->
          findAdapterObserver.observeWithTestImpl { findAdapter ->
            graphStoresObserver.observeWithTestImpl { graphStores ->
              asyncWorkObserver.observeWithTestImpl { asyncWork ->
                adminAuthorizerObserver.observeWithTestImpl { adminAuthorizer ->
                  mediaStoreObserver.observeWithTestImpl { mediaStore ->
                    aiServiceObserver.observeWithTestImpl { aiService ->
                      removalStepsObserver.observeWithTestImpl { removalSteps ->
                        SempodsTestSetup(
                          requestAuthenticator = requestAuthenticator,
                          requestVerifier = requestVerifier,
                          idServer = idServer,
                          findAdapter = findAdapter,
                          graphStores = graphStores,
                          asyncWork = asyncWork,
                          adminAuthorizer = adminAuthorizer,
                          mediaStore = mediaStore,
                          aiService = aiService,
                          removalSteps = removalSteps,
                          podAccess = podAccess,
                        ).block()
                      }
                    }
                  }
                }
              }
            }
          }
        }
      }
    }
  }

  // test factories

  @Inject
  protected lateinit var sempodsTestFactory: SempodsTestFactory

  @Inject
  private lateinit var fakeIdServer: FakeOidcProvider

  /**
   * A pod access token an app holds for the pod's owner, carrying no grants at all.
   *
   * Ownership is not a grant, and it is not this token's either: an app holding it reaches what the
   * owner approved for that app — here nothing. What the owner may do in person reaches a program
   * through [mintServiceClientsManagerToken] instead.
   */
  protected fun mintOwnerPodToken(podName: String, ownerWebId: String): String =
    mintScopedToken(podName, scopes = emptyList(), webId = ownerWebId)

  /**
   * The token of an app that holds `manage**` on every context and nothing else, as the owner's named
   * consent gives it. `NamedConsentHttpTest` walks that round trip.
   *
   * @param webId the person who gave it. It manages while they do, so for anybody but the owner it
   *   manages nothing.
   * @param subjectUris every URI the dialog recognised the person by; [webId] among them.
   */
  protected fun mintNamespaceManagerToken(
    podName: String,
    webId: String,
    subjectUris: Set<String> = setOf(webId),
  ): String {
    val pod = checkNotNull(podDao.fetchByName(podName)) { "no pod named '$podName'" }
    podGrantsDao.replaceGrants(
      podId = checkNotNull(pod.id),
      appId = NAMESPACE_MANAGER_CLIENT_ID,
      webId = webId,
      grants = setOf(GrantReach(pod.toHostedPod(sempodsUriBuilder).baseUrl).manageAll),
      subjectUris = subjectUris.toList(),
      grantedBy = webId,
    )
    return podTokenIssuer.issue(pod = podName, webId = webId, clientId = NAMESPACE_MANAGER_CLIENT_ID, scopes = emptySet())
  }

  /**
   * A bearer carrying [SERVICE_CLIENTS_MANAGE_SCOPE], with the authority the owner's dialog would have
   * recorded behind it — what the exchange writes, without the browser round trip.
   * `PodServiceClientsEndpointHttpTest` walks that round trip once, which keeps this shortcut honest.
   *
   * @param consent the consent text the owner approved; an earlier one stands for an authority from
   *   before that text.
   */
  protected fun mintServiceClientsManagerToken(
    podName: String,
    webId: String,
    consent: Int = PrivilegedAuthorityRows.SERVICE_CLIENTS_CONSENT,
  ): String {
    val clientId = SERVICE_CLIENTS_MANAGER_CLIENT_ID
    val podId = checkNotNull(podDao.fetchByName(podName)) { "no pod named '$podName'" }.toHostedPod(sempodsUriBuilder).id
    val disconnects = consentDecisionStore.recordWithoutLifetime(podId, clientId, webId).disconnects
    val issued = podTokenIssuer.issueWithId(
      pod = podName,
      webId = webId,
      clientId = clientId,
      scopes = setOf(SERVICE_CLIENTS_MANAGE_SCOPE),
      ttlSeconds = PodTokenIssuer.USER_TOKEN_TTL_SECONDS,
    )
    managementAuthorities.record(podId, issued.jti, clientId, webId, disconnects, setOf(webId), consent)
    return issued.token
  }

  @Inject
  private lateinit var consentDecisionStore: PodConsentDecisionStore

  @Inject
  private lateinit var managementAuthorities: PodManagementAuthorityStore

  /**
   * Runs this `/authorize` request as someone who is signed in — through the sign-in, not around
   * it.
   *
   * There is no way to hand `/authorize` an identity any more, and that is the point: the request
   * is parked, the browser goes to the id-server, and only the callback carries an identity,
   * established over a back channel. So this drives exactly that — first request, fake id-server
   * armed with the nonce *that* flow minted, then the callback — and answers with what
   * `/authorize` says afterwards. It replaces appending `&token=` to the URL.
   *
   * A request that does not end in a login redirect (an error, or something already answerable)
   * is handed back untouched, so a test can use this without first knowing which it will be.
   *
   * @param signAs `null` means the id-server refuses. Use it where a test needs the login itself
   *   to fail rather than the request that started it.
   * @param claims further claims of the id-server's token ([FakeOidcProvider.expect]).
   */
  protected fun TestHttpRequest.executeSignedInAs(
    signAs: String?,
    claims: Map<String, Any?> = emptyMap(),
    nonce: String? = null,
  ): TestHttpResponse {
    val started = setFollowRedirect(false).execute()
    val authorizationRequest = started.getHeader("Location")?.takeIf { it.startsWith(IdServerObserver.ISSUER) }
      ?: return started
    // The login redirect sets the browser pin; the same browser has to present it back, so the
    // helper carries it the way a browser would.
    val pin = checkNotNull(started.headers.getAll("Set-Cookie").firstOrNull { it.startsWith("sempods_pod_login_") }) {
      "the login redirect must set a browser pin: ${started.headers.getAll("Set-Cookie")}"
    }.substringBefore(';')
    val query = UrlUtil.queryParams(URI(authorizationRequest).rawQuery, decodeParams = true)
    // The callback address comes out of the request the server just built, so this helper needs to
    // know nothing about where the endpoint lives.
    val callback = checkNotNull(query["redirect_uri"]) { "authorization request carries no redirect_uri" }
    val code = fakeIdServer.expect(
      webId = signAs,
      nonce = nonce ?: checkNotNull(query["nonce"]) { "authorization request carries no nonce" },
      claims = claims,
    )
    return http.prepareGet("$callback?state=${enc(checkNotNull(query["state"]))}&iss=${enc(IdServerObserver.ISSUER)}&code=$code")
      .addHeader("Cookie", pin)
      .setFollowRedirect(false).execute()
  }

  /** The session cookie a completed sign-in established, as `name=value` for a `Cookie` header. */
  protected fun TestHttpResponse.sessionCookie(): String? =
    headers.getAll("Set-Cookie").firstOrNull { it.startsWith("sempods_pod_session=") }?.substringBefore(';')

  /**
   * Arms the in-process id-server for a callback a test drives itself, and hands back the
   * authorization code that callback has to carry. Two sign-ins get two codes, which is what keeps
   * them apart when methods run concurrently.
   */
  protected fun fakeIdServerExpect(webId: String?, nonce: String, claims: Map<String, Any?> = emptyMap()): String =
    fakeIdServer.expect(webId = webId, nonce = nonce, claims = claims)

  /**
   * Signs [webId] in on [pod] and hands back the session cookie plus its CSRF token — what a
   * browser holds after a completed sign-in.
   *
   * The consent form is protected by the pair, so a test posting it needs both.
   * `PodAuthEndpointHttpTest` also walks the whole flow once and scrapes the token out of the
   * rendered page, which is what keeps this shortcut honest.
   */
  protected fun signIn(pod: String, webId: String, alsoKnownAs: List<String> = emptyList()): SignedInBrowser =
    browsers.getOrPut(Triple(pod, webId, alsoKnownAs)) {
      SignedInBrowser(
        cookie = "sempods_pod_session=${podTokenIssuer.issueSession(pod, webId, alsoKnownAs)}",
        webId = webId,
        pod = pod,
      )
    }

  /**
   * A cookie for somebody whose sign-in happened at [authTime] rather than just now — the input the
   * absolute limit on renewals is measured against.
   *
   * Not cached, unlike [signIn]: two calls describe two different sign-ins, which is the point.
   */
  protected fun sessionCookieSignedInAt(pod: String, webId: String, authTime: Instant): String =
    "sempods_pod_session=${
      podTokenIssuer.issueSession(pod, webId, emptyList(), authTime, PodTokenIssuer.SESSION_TTL_SECONDS)
    }"

  /**
   * One session per person, linked WebIDs and pod, for the length of a test.
   *
   * Remembered rather than minted per call so that `signIn(...).cookie` and `signIn(...).csrf` at
   * two places in the same request describe the *same* browser — which is the whole point of the
   * pair. Minting twice would produce a cookie and a token from different sessions, and the
   * request would be refused for a reason that has nothing to do with what the test is about.
   */
  private val browsers = mutableMapOf<Triple<String, String, List<String>>, SignedInBrowser>()

  @Inject
  private lateinit var consentTransactionStore: ConsentTransactionStore

  /**
   * @property csrf a **fresh** consent token each time it is read — one screen, one token. A test
   *   that reads it twice is describing two screens, which is what the endpoint will see.
   */
  protected inner class SignedInBrowser(val cookie: String, private val webId: String, private val pod: String) {
    val csrf: String get() = consentTransactionStore.issue(pod, webId)
  }

  protected fun enc(value: String): String = java.net.URLEncoder.encode(value, "UTF-8")

  /** An attribute value from a rendered page, with `escapeHtml`'s five entities undone — what a browser submits. */
  protected fun unescapeHtml(value: String): String =
    value.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'").replace("&amp;", "&")

  /** [clientSecretBasicHeader]. */
  protected fun basicHeader(clientId: String, secret: String): String = clientSecretBasicHeader(clientId, secret)

  /**
   * Deletes a pod the way anything deletes a pod: `DELETE /_system/admin/pods/{pod}` with the host
   * admin credential.
   */
  protected fun deletePodViaAdminApi(pod: String) {
    val admin = podAccess.hostSessionFor(SempodsRequestAuth.bearer(AdminAuthorizerObserver.TEST_ADMIN_SECRET))
    assertEquals(204, admin.deletePod(pod).status)
  }

  /**
   * [mintScopedToken] for a person who holds [grants] themselves, as a consent requires before it
   * delegates them (`SPS-GRANT-013`). A `manage**` delegation needs that: administration asks on
   * every call whether the person still holds what they delegated (`PodManageReach`). Reads and
   * writes do not ask, so [mintScopedToken] serves them.
   */
  protected fun mintDelegatedToken(podName: String, grants: List<String>, webId: String): String {
    val podId = checkNotNull(podDao.fetchByName(podName)?.id) { "no pod named '$podName'" }
    podWebIdGrantsDao.addGrants(podId, webId, grants, grantedBy = webId)
    return mintScopedToken(podName, grants, webId)
  }

  /**
   * Mints a pod-scoped OAuth access token for the given [podName] and [scopes] AND persists
   * the matching grant rows, since context permissions are now resolved server-side from
   * `PodGrantsDao` (token-slimming). The token itself still carries [scopes] for test
   * convenience; `GrantStorePodAuthorizer` ignores token-carried context scopes and reads the
   * persisted grants — so a minted token only grants what the grant rows authorize.
   */
  protected fun mintScopedToken(podName: String, scopes: List<String>, webId: String = "https://id.test/user"): String {
    val clientId = "did:web:test.example"
    val podId = checkNotNull(podDao.fetchByName(podName)?.id) { "no pod named '$podName'" }
    // Mirrors real consent (replace = authoritative selection) for this (client, webId).
    // Context permissions are resolved per (client, webId), so a test that mints several
    // tokens with DIFFERENT scope sets for the same pod must give each a distinct [webId];
    // otherwise the later mint replaces the earlier grant. Union access = one mint listing all
    // scopes.
    podGrantsDao.replaceGrants(
      podId = podId,
      appId = clientId,
      webId = webId,
      grants = scopes.toSet(),
      subjectUris = listOf(webId),
      grantedBy = webId,
    )
    return podTokenIssuer.issue(
      pod = podName,
      webId = webId,
      clientId = clientId,
      scopes = scopes.toSet(),
    )
  }

  companion object {

    /** The app [mintNamespaceManagerToken] issues its bearer to. */
    const val NAMESPACE_MANAGER_CLIENT_ID = "did:web:contexts-manager.example"

    /** The app [mintServiceClientsManagerToken] issues its bearer to. */
    const val SERVICE_CLIENTS_MANAGER_CLIENT_ID = "did:web:service-clients-manager.example"

    @BeforeAll
    @JvmStatic
    fun beforeAll() {
      // Ensure that the server is started
      assertNotNull(sempodsInjector.getInstance(Server::class.java))
    }
  }
}

/**
 * One lazily built injector for the whole module's suite — `docs/testing.md` §"Composition" says
 * what that shares and what it costs.
 *
 * At file scope rather than inside [SempodsIntegrationTest], so that a test needing the singletons
 * without the server can have them: a `protected` companion member is reachable from subclasses
 * only, and subclassing the HTTP base is exactly what such a test is avoiding.
 */
internal val sempodsInjector: Injector by lazy {
  Guice.createInjector(
    Modules.override(SempodsModule())
      .with(SempodsTestModule())
  )
}

/**
 * `client_secret_basic`, encoded the way [org.sempods.client.SempodsRequestAuth] encodes it.
 *
 * One copy, because a registered service's `client_id` carries a `:` of its own: a test that joins
 * the raw strings sends a username of `svc` and gets a credential failure that looks like a bug in
 * the store.
 */
internal fun clientSecretBasicHeader(clientId: String, secret: String): String {
  fun enc(value: String) = java.net.URLEncoder.encode(value, "UTF-8")
  return "Basic " + Base64.getEncoder().encodeToString("${enc(clientId)}:${enc(secret)}".toByteArray(Charsets.UTF_8))
}
