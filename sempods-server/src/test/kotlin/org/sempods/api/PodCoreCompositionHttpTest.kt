package org.sempods.api

import com.google.inject.Inject
import org.junit.jupiter.api.Test
import org.sempods.SempodsCoreIntegrationTest
import org.sempods.SempodsModule
import org.sempods.admin.AdminAuthorizerObserver
import org.sempods.api.pod.system.auth.DelegatedAccessFlow
import org.sempods.api.pod.system.auth.DidWebAccessFlow
import org.sempods.api.pod.system.auth.DidWebServiceFixture
import org.sempods.api.pod.system.auth.ServiceAccessFlow
import org.sempods.commons.identity.WebIdUriDeriver
import org.sempods.commons.json.JsonMappers
import org.sempods.commons.net.SempodsVocabulary
import org.sempods.commons.net.UrlUtil
import org.sempods.commons.okhttp.TestHttpClient
import org.sempods.commons.okhttp.TestHttpResponse
import org.sempods.pods.grants.CONTEXTS_MANAGE_SCOPE
import org.sempods.pods.grants.GRANTS_MANAGE_SCOPE
import org.sempods.pods.grants.SERVICE_CLIENTS_MANAGE_SCOPE
import org.sempods.pods.mongo.persist.PodDao
import org.sempods.pods.mongo.persist.PodDbo
import org.sempods.pods.mongo.persist.toHostedPod
import org.sempods.pods.oauth.serviceclients.PodServiceClientStore
import org.sempods.pods.oauth.serviceclients.ServiceManagementAuthority
import java.net.URI
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A pod without `:sempods-context-management` and `:sempods-pod-management`, over HTTP: no route of
 * theirs, and no scope, metadata member or consent that offers what they serve. The same surface
 * with both modules is `PodContextsEndpointHttpTest`, `ServiceManagementAuthorityHttpTest` and
 * `PodGrantsEndpointHttpTest`.
 */
@Suppress("UNCHECKED_CAST")
class PodCoreCompositionHttpTest : SempodsCoreIntegrationTest() {

  @Inject
  private lateinit var http: TestHttpClient

  @Inject
  private lateinit var delegated: DelegatedAccessFlow

  @Inject
  private lateinit var didWeb: DidWebAccessFlow

  @Inject
  private lateinit var services: ServiceAccessFlow

  @Inject
  private lateinit var serviceClients: PodServiceClientStore

  @Inject
  private lateinit var podDao: PodDao

  @Inject
  private lateinit var webIdUriDeriver: WebIdUriDeriver

  private val managementScopes = listOf(CONTEXTS_MANAGE_SCOPE, SERVICE_CLIENTS_MANAGE_SCOPE, GRANTS_MANAGE_SCOPE)

  // ── Context lifecycle ──────────────────────────────────────────────────────

  @Test
  fun `creating and deleting a context answer 405, and the reads stay`() {
    val pod = sempodsTestFactory.newPod(ownerUser = sempodsTestFactory.newOwner())
    val token = mintNamespaceManagerToken(pod.name, pod.owner)
    val notes = "${podBase(pod)}/_system/contexts/notes"

    val created = http.preparePut(notes).bearer(token).addHeader("Content-Type", "application/json").setBody("{}").execute()
    val deleted = http.prepareDelete(notes).bearer(token).execute()

    assertEquals(405, created.statusCode, created.responseBody)
    assertEquals(405, deleted.statusCode, deleted.responseBody)
    assertEquals(200, http.prepareGet("${podBase(pod)}/_system/contexts").bearer(token).execute().statusCode)
  }

  @Test
  fun `a manage grant is reported as manageable without the module, and reads and writes nothing`() {
    val pod = sempodsTestFactory.newPod(ownerUser = sempodsTestFactory.newOwner())
    val notes = sempodsUriBuilder.buildContext(pod.name, "notes")
    podFacade.createContext(podName = pod.name, contextUri = notes, public = false, label = "notes", description = null)
    fun catalogue(token: String, accept: String) =
      http.prepareGet("${podBase(pod)}/_system/contexts").bearer(token).addHeader("Accept", accept).execute()
    fun listed(token: String): Map<String, Any?> {
      val json = catalogue(token, "application/json")
      assertEquals(200, json.statusCode, json.responseBody)
      return (parse(json)["contexts"] as List<Map<String, Any?>>).single { it["context_iri"] == notes.toString() }
    }

    // `SPS-CTX-034`: a `manage**` grant is reported with or without the module.
    val manages = mintDelegatedToken(pod.name, listOf("$notes#manage**"), webId = "https://id.test/user")
    assertEquals(listOf("manage"), listed(manages)["permissions"])
    val managed = catalogue(manages, "application/n-quads").responseBody
    assertTrue(SempodsVocabulary.MANAGEABLE_CONTEXT in managed, managed)
    assertFalse(SempodsVocabulary.READABLE_CONTEXT in managed || SempodsVocabulary.WRITABLE_CONTEXT in managed, managed)

    val writes = mintScopedToken(pod.name, listOf("$notes#read**", "$notes#write**"))
    assertEquals(listOf("read", "write"), listed(writes)["permissions"])
    val written = catalogue(writes, "application/n-quads").responseBody
    assertTrue(SempodsVocabulary.WRITABLE_CONTEXT in written, written)
    assertFalse(SempodsVocabulary.MANAGEABLE_CONTEXT in written, written)
  }

  // ── What a client is offered ───────────────────────────────────────────────

  @Test
  fun `the authorization request refuses each management scope as not served`() {
    val pod = sempodsTestFactory.newPod(ownerUser = sempodsTestFactory.newOwner())

    for (scope in managementScopes) {
      val response = http.prepareGet("${podBase(pod)}/_system/auth/authorize")
        .addQueryParam("response_type", "code")
        .addQueryParam("client_id", "did:web:localhost%3A5173")
        .addQueryParam("redirect_uri", "http://localhost:5173/callback")
        .addQueryParam("state", "s-1")
        .addQueryParam("scope", scope)
        .addQueryParam("code_challenge", "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM")
        .addQueryParam("code_challenge_method", "S256")
        .setFollowRedirect(false)
        .execute()

      assertEquals(303, response.statusCode, "$scope: ${response.responseBody}")
      val answer = UrlUtil.queryParams(URI(checkNotNull(response.getHeader("Location"))).rawQuery)
      assertEquals("invalid_scope", answer["error"], scope)
      assertEquals("'$scope' is not served by this pod", answer["error_description"], scope)
    }
  }

  @Test
  fun `neither metadata document names a management scope or the service management member`() {
    val pod = sempodsTestFactory.newPod(ownerUser = sempodsTestFactory.newOwner())

    val authorizationServer = parse(http.prepareGet("${podBase(pod)}/.well-known/oauth-authorization-server").execute())
    val protectedResource = parse(http.prepareGet("${podBase(pod)}/.well-known/oauth-protected-resource").execute())

    for (document in listOf(authorizationServer, protectedResource)) {
      val supported = document["scopes_supported"] as List<String>
      assertTrue(managementScopes.none(supported::contains), "$supported")
    }
    assertNull(authorizationServer["sempods_service_management_scopes"], "$authorizationServer")
  }

  // ── The owner's administration ─────────────────────────────────────────────

  @Test
  fun `the grant and service-client administration are not served`() {
    val pod = sempodsTestFactory.newPod(ownerUser = sempodsTestFactory.newOwner())
    val token = mintServiceClientsManagerToken(pod.name, pod.owner)

    for (path in listOf("_system/auth/grants", "_system/auth/service-clients")) {
      val response = http.prepareGet("${podBase(pod)}/$path").bearer(token).execute()
      assertEquals(404, response.statusCode, "$path: ${response.responseBody}")
    }
  }

  @Test
  fun `the service consent offers no management authority`() {
    val pod = sempodsTestFactory.newPod(ownerUser = sempodsTestFactory.newOwner())
    val service = didWeb.registered(pod, DidWebServiceFixture.newService())

    val response = http.prepareGet(services.consentUrl(pod))
      .addQueryParam("client_id", service.did)
      .addQueryParam("state", "manage-1")
      .addQueryParam("authority", "manage")
      .addHeader("Cookie", signIn(pod.name, pod.owner).cookie)
      .setFollowRedirect(false)
      .execute()

    assertEquals(400, response.statusCode, response.responseBody)
    assertTrue("an authority this pod does not offer" in response.responseBody, response.responseBody)
  }

  @Test
  fun `the consent for manage says nothing about others' access`() {
    val pod = sempodsTestFactory.newPod(ownerUser = sempodsTestFactory.newOwner())
    val cookie = signIn(pod.name, pod.owner).cookie
    val app = delegated.register(pod)
    val sync = services.register(pod)

    val appDialog = words(delegated.authorize(pod, app, cookie).responseBody)
    val serviceDialog = words(services.open(pod, sync.clientId, cookie).responseBody)

    for (dialog in listOf(appDialog, serviceDialog)) {
      assertTrue("Manage this area" in dialog, dialog)
      assertFalse("give others access" in dialog || "withdraw others" in dialog, dialog)
      assertFalse("does not ask you each time" in dialog, dialog)
    }
  }

  @Test
  fun `a service holding an authority from before gets no token`() {
    val pod = sempodsTestFactory.newPod(ownerUser = sempodsTestFactory.newOwner())
    val service = DidWebServiceFixture.newService()
    serviceClients.registerDidWeb(
      pod.toHostedPod(sempodsUriBuilder), service.did, label = "console", redirectUris = emptyList(), provisional = false,
      management = ServiceManagementAuthority(
        grantedBy = pod.owner,
        subjectUris = setOf(pod.owner),
        grantedAt = Instant.now(),
        scopes = setOf(CONTEXTS_MANAGE_SCOPE, GRANTS_MANAGE_SCOPE),
        consent = ServiceManagementAuthority.CURRENT_CONSENT,
      ),
    )

    val response = didWeb.token(pod, service.assertion(pod))

    assertEquals(400, response.statusCode, response.responseBody)
    assertEquals("invalid_scope", parse(response)["error"])
    assertEquals("this pod no longer serves the authority to manage it that this client holds", parse(response)["error_description"])
  }

  @Test
  fun `the host cannot provision a management client, and no pod is created`() {
    val name = "pod-${UUID.randomUUID().toString().take(8)}"
    val owner = webIdUriDeriver.deriveFromEmail("$name@test.com")

    val response = http.preparePut("${SempodsModule.config.apiBaseUrl}_system/admin/pods/$name")
      .addHeader("Authorization", "Bearer ${AdminAuthorizerObserver.TEST_ADMIN_SECRET}")
      .addHeader("Content-Type", "application/json")
      .setBody("""{"ownerWebId":"$owner","managementClient":"did:web:console.example"}""")
      .execute()

    assertEquals(400, response.statusCode, response.responseBody)
    assertNull(podDao.fetchByName(name))
  }

  // ── Helpers ────────────────────────────────────────────────────────────────

  private fun podBase(pod: PodDbo) = "${SempodsModule.config.apiBaseUrl}${pod.name}"

  private fun org.sempods.commons.okhttp.TestHttpRequest.bearer(token: String) = addHeader("Authorization", "Bearer $token")

  private fun words(html: String): String = html.replace(Regex("\\s+"), " ")

  private fun parse(response: TestHttpResponse): Map<String, Any?> =
    JsonMappers.default().readValue(response.responseBody, Map::class.java) as Map<String, Any?>
}
