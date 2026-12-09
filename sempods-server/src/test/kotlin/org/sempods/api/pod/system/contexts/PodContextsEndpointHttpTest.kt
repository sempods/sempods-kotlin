package org.sempods.api.pod.system.contexts

import com.google.inject.Inject
import org.sempods.pods.mongo.persist.PodDbo
import org.sempods.commons.json.JsonMappers
import org.sempods.commons.json.JsonUtil
import org.sempods.commons.identity.WebIdUriDeriver
import org.sempods.commons.net.SempodsVocabulary
import org.sempods.commons.utils.UriEncodingUtil
import org.sempods.SempodsIntegrationTest
import org.sempods.SempodsModule
import org.sempods.SempodsUriBuilder
import org.sempods.api.assertPodBearerChallenge
import org.sempods.pods.oauth.PodConsentDecisionStore
import org.sempods.pods.oauth.PodTokenIssuer
import org.sempods.client.SempodsContextCreate
import org.sempods.client.SempodsGraphFormat
import org.eclipse.rdf4j.model.util.Values
import org.eclipse.rdf4j.repository.RepositoryConnection
import org.eclipse.rdf4j.repository.sail.SailRepository
import org.eclipse.rdf4j.sail.memory.MemoryStore
import org.eclipse.rdf4j.model.vocabulary.RDF
import org.sempods.pods.contexts.persist.PodContextsDao
import org.sempods.pods.oauth.serviceclients.PodServiceClientStore
import org.sempods.pods.oauth.serviceclients.persist.PodServiceClientDao
import org.sempods.query.impls.connections.PodConnectionsGraphStores
import org.sempods.query.spi.PodConnections
import org.sempods.spec.PodRef
import org.sempods.commons.okhttp.TestHttpClient
import org.sempods.commons.okhttp.TestHttpResponse
import org.sempods.commons.tests.TestUtil
import org.bson.types.ObjectId
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.URI
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PodContextsEndpointHttpTest : SempodsIntegrationTest() {

  @Inject
  private lateinit var http: TestHttpClient

  @Inject
  private lateinit var podContextsDao: PodContextsDao

  @Inject
  private lateinit var webIdUriDeriver: WebIdUriDeriver

  @Inject
  private lateinit var podServiceClientDao: PodServiceClientDao

  @Inject
  private lateinit var podServiceClientStore: PodServiceClientStore

  @Inject
  private lateinit var podTokenIssuer: PodTokenIssuer

  @Inject
  private lateinit var consentDecisionStore: PodConsentDecisionStore

  private val jsonUtil = JsonUtil(JsonMappers.default())

  private val objectMapper = ObjectMapper()

  private fun tokenUrl(podName: String): String =
    "${SempodsModule.config.apiBaseUrl}${podName}/_system/auth/token"

  /**
   * Register a service client with the given scopes and mint a `client_credentials`
   * access token via `{pod}/_system/auth/token` — the real client_credentials token path.
   */
  private fun mintServiceToken(pod: PodDbo, scopes: Set<String>): String {
    val registered = podServiceClientStore.register(
      pod = pod.hosted,
      clientId = "notes-app",
      scopes = scopes,
      label = "notes-app",
    )
    val response = http.preparePost(tokenUrl(pod.name))
      .addHeader("Content-Type", "application/x-www-form-urlencoded")
      .addHeader("Authorization", basicHeader(registered.registration.clientId, registered.secret))
      .setBody("grant_type=client_credentials")
      .execute()
    assertEquals(200, response.statusCode, "token mint failed; body=${response.responseBody}")
    val body = objectMapper.readValue(response.responseBody, Map::class.java).mapKeys { it.key.toString() }
    return checkNotNull(body["access_token"] as? String) { "access_token missing in $body" }
  }

  private fun contextsBaseUrl(podName: String): String =
    "${SempodsModule.config.apiBaseUrl}${podName}/_system/contexts"

  private fun contextManageUrl(podName: String, contextPath: String): String =
    "${contextsBaseUrl(podName)}/${contextPath.trimStart('/')}"

  // Identity and management route are the same string since contexts moved into the reserved
  // area — this mirrors `contextManageUrl` on purpose rather than deriving a second shape.
  private fun contextUri(podName: String, contextPath: String): String =
    "${SempodsModule.config.apiBaseUrl}${podName}/${SempodsUriBuilder.CONTEXT_PATH_PREFIX}${contextPath.trimStart('/')}"

  private fun createContextViaDao(podId: ObjectId, podName: String, contextPath: String) {
    podContextsDao.create(
      podId = podId,
      contextUri = contextUri(podName, contextPath),
      label = null,
      description = null,
      createdBy = "test",
    )
  }

  /**
   * Mint a properly-signed user token whose `sub` is blank. `PodTokenAuthenticator` treats a
   * blank subject as missing (`getStringClaim("sub")?.takeIf { it.isNotBlank() }`), so this
   * exercises the same missing-subject rejection (401 + WWW-Authenticate) as a token with no
   * `sub` claim — via the normal issuer API, without reflection or hand-rolled signing.
   */
  private fun mintUserTokenMissingSub(podName: String): String =
    podTokenIssuer.issue(
      pod = podName,
      webId = "",
      clientId = "did:web:test.example",
      scopes = emptySet(),
    )

  @Test
  fun `put and delete without a bearer or with a rejected one are challenged`() {
    val pod = sempodsTestFactory.newPod()
    createContextViaDao(checkNotNull(pod.id), pod.name, "apps/example/tasks")
    val url = contextManageUrl(pod.name, "apps/example/tasks")

    for (authorization in listOf(null, "Bearer not-a-real-jwt")) {
      val put = http.preparePut(url).addHeader("Content-Type", "application/json").setBody("{}")
      val delete = http.prepareDelete(url)
      authorization?.let {
        put.addHeader("Authorization", it)
        delete.addHeader("Authorization", it)
      }
      assertPodBearerChallenge(put.execute(), pod.name)
      assertPodBearerChallenge(delete.execute(), pod.name)
    }
  }

  @Test
  fun `get returns the context at its own IRI, and only the registry's view of it`() {
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val ownerToken = mintContextsManagerToken(pod.name, webIdUriDeriver.deriveFromEmail(checkNotNull(ownerUser.email)))
    http.preparePut(contextManageUrl(pod.name, "apps/example/tasks"))
      .addHeader("Content-Type", "application/json")
      .addHeader("Authorization", "Bearer $ownerToken")
      .setBody("""{"label":"Tasks"}""")
      .execute()

    // Someone attaches a triple to the context's IRI — a claim, living in that same context.
    val contextIri = contextUri(pod.name, "apps/example/tasks")
    val oauthToken = mintScopedToken(pod.name, listOf("$contextIri#read", "$contextIri#write"))
    val b64 = UriEncodingUtil.encodeUriToUrlSafeBase64(URI.create(contextIri))
    http.preparePut("${SempodsModule.config.apiBaseUrl}${pod.name}/_system/resources/$b64?context=$contextIri")
      .addHeader("Content-Type", "application/ld+json")
      .addHeader("Authorization", "Bearer $oauthToken")
      .setBody("""{"@id":"$contextIri","https://schema.org/name":[{"@value":"someone's claim"}]}""")
      .execute()

    val response = http.prepareGet(contextManageUrl(pod.name, "apps/example/tasks"))
      .addHeader("Accept", "application/json")
      .addHeader("Authorization", "Bearer $oauthToken")
      .execute()

    assertEquals(200, response.statusCode, "body=${response.responseBody}")
    assertEquals("true", response.headers.get("Deprecation"), "the envelope is the transitional shape")
    assertTrue(response.responseBody.contains(contextIri), response.responseBody)
    assertTrue(response.responseBody.contains("\"label\":\"Tasks\""), response.responseBody)
    // The registry answers for what the context *is*; third-party statements about the IRI are
    // read through `_system/resources/{b64}` and must not leak in here.
    assertFalse(response.responseBody.contains("someone's claim"), response.responseBody)
  }

  @Test
  fun `get returns 404 for an unknown context`() {
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val podId = checkNotNull(pod.id)
    createContextViaDao(podId = podId, podName = pod.name, contextPath = "apps/example/tasks")
    val token = mintScopedToken(pod.name, listOf("${contextUri(pod.name, "apps/example/tasks")}#read"))

    val response = http.prepareGet(contextManageUrl(pod.name, "apps/example/nope"))
      .addHeader("Authorization", "Bearer $token")
      .execute()

    assertEquals(404, response.statusCode, "body=${response.responseBody}")
  }

  @Test
  fun `put allows free names but reserves type names and the operation segment`() {
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val ownerToken = mintContextsManagerToken(pod.name, webIdUriDeriver.deriveFromEmail(checkNotNull(ownerUser.email)))

    fun put(path: String) = http.preparePut(contextManageUrl(pod.name, path))
      .addHeader("Content-Type", "application/json")
      .addHeader("Authorization", "Bearer $ownerToken")
      .setBody("{}")
      .execute()

    // The pod's own working areas carry no type — nothing is delegated, the pod is already the
    // owner's. Free naming is the normal case, not an exception.
    assertEquals(201, put("privat").statusCode)
    assertEquals(201, put("projects/alpha").statusCode)

    // Type names belong to the control plane: a root is created by provisioning, not here.
    assertEquals(400, put("apps/example").statusCode)
    // Below a root is the app's own business, which its `#manage` scope covers anyway.
    assertEquals(201, put("apps/example/tasks").statusCode)
    // `users` is reserved for the guest case and has no producer yet.
    val reserved = put("users/alice/notes")
    assertEquals(400, reserved.statusCode)
    assertTrue(reserved.responseBody.contains("reserved for a future"), reserved.responseBody)
    // `_system` stays free as the separator for future per-context operations.
    assertEquals(400, put("apps/example/_system/shape").statusCode)
    // A private-use code point arrives decoded and makes no context IRI a write could use.
    val privateUse = put("projects/a%EE%80%80")
    assertEquals(400, privateUse.statusCode, privateUse.responseBody)
    assertNull(podContextsDao.fetchByContextUri(podId = checkNotNull(pod.id), contextUri = contextUri(pod.name, "projects/a\uE000")))
  }

  @Test
  fun `put context should create context under the reserved contexts namespace and return 201`() {
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val ownerWebId = webIdUriDeriver.deriveFromEmail(checkNotNull(ownerUser.email))
    val ownerToken = mintContextsManagerToken(pod.name, ownerWebId)

    val response = http.preparePut(contextManageUrl(pod.name, "apps/example/tasks"))
      .addHeader("Content-Type", "application/json")
      .addHeader("Accept", "application/json")
      .addHeader("Authorization", "Bearer $ownerToken")
      .setBody("""{"label":"Tasks"}""")
      .execute()

    assertEquals(201, response.statusCode)
    assertTrue(response.responseBody.contains("\"label\":\"Tasks\""))
    assertTrue(response.responseBody.contains("${pod.name}/_system/contexts/apps/example/tasks"))
  }

  @Test
  fun `a context is created once, read back under its tag, and replaced under it`() = withSetup {
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val ownerToken = mintContextsManagerToken(pod.name, webIdUriDeriver.deriveFromEmail(checkNotNull(ownerUser.email)))
    val tasks = contextUri(pod.name, "apps/example/tasks")
    val label = "Tâches \"öffentlich\" \\ ✓"
    val contexts = podAs(pod.name, bearer = ownerToken).contexts()

    val created = contexts.create(tasks, SempodsContextCreate.fields().withLabel(label).withPublic(true))
    assertEquals(201, created.status)
    val description = objectMapper.readTree(created.body)
    assertEquals(tasks, description.path("@id").asString())
    assertEquals(listOf("${SD_NS}NamedGraph"), description.path("@type").values().map { it.asString() })
    assertEquals(label, description.path(RDFS_LABEL).single().path("@value").asString())
    assertTrue(description.path(SempodsVocabulary.PUBLIC).single().path("@value").asBoolean())

    // A creation is sent with `If-None-Match: *`, so a second one changes nothing.
    val again = contexts.create(tasks, SempodsContextCreate.fields().withPublic(false), SempodsGraphFormat.N_QUADS)
    assertEquals(412, again.status)
    assertNull(again.body)

    // Read back through a grant, not through ownership: an owner holds none, so the registry shows
    // them nothing (#185).
    val reader = podAs(pod.name, bearer = mintScopedToken(pod.name, listOf("$tasks#read"))).contexts()
    val read = reader.getText(tasks)
    assertEquals(200, read.status)
    assertEquals(tasks, objectMapper.readTree(read.body).path("@id").asString())
    val tag = checkNotNull(read.headers["ETag"])
    val unchanged = reader.getText(tasks, SempodsGraphFormat.JSON_LD, tag)
    assertEquals(304, unchanged.status)
    assertNull(unchanged.body)
    assertTrue(objectMapper.readTree(read.body).path(SempodsVocabulary.PUBLIC).single().path("@value").asBoolean(), read.body)
    // The tag belongs to the representation it was read from (SPS-CTX-035).
    assertEquals(200, reader.getBytes(tasks, SempodsGraphFormat.N_QUADS, tag).status)

    // The tag does not depend on the caller, so another caller's read validates the owner's
    // replacement, and only once.
    val replaced = contexts.replace(tasks, SempodsContextCreate.fields().withLabel(label), tag)
    assertEquals(200, replaced.status)
    assertFalse(objectMapper.readTree(replaced.body).path(SempodsVocabulary.PUBLIC).single().path("@value").asBoolean())
    assertNull(replaced.headers["ETag"], "a write carries no validator")
    assertEquals(412, contexts.replace(tasks, SempodsContextCreate.fields().withPublic(true), tag).status)
    assertEquals(200, reader.getText(tasks, SempodsGraphFormat.JSON_LD, tag).status, "the description moved")
  }

  /**
   * `SPS-CTX-027` / `SPS-CTX-030`: a context is private unless somebody chose otherwise, and the
   * body carrying that choice is optional — so both quiet paths, an empty JSON object and no body
   * at all, have to land private.
   *
   * Asserted through the anonymous listing and not only on the `public` field, because a server
   * reporting `false` while storing something else would satisfy the field check. An anonymous
   * caller resolves to `public-read` and nothing further, so what that listing returns *is* the set
   * of contexts the flag opened up. The explicit `public: true` is the contrast: without a context
   * that did ask for it, the two assertions above would hold just as well on a server that ignored
   * the flag entirely.
   */
  @Test
  fun `put creates a private context wherever the public flag is absent`() {
    val ownerUser = sempodsTestFactory.newOwner()
    // No fixture context, so the anonymous listing below reports what this test created and
    // nothing else.
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser, createPublicContext = false)
    val ownerWebId = webIdUriDeriver.deriveFromEmail(checkNotNull(ownerUser.email))
    val ownerToken = mintContextsManagerToken(pod.name, ownerWebId)

    // `null` is the request that carries no body at all — `TestHttpRequest` then sends
    // `Content-Length: 0`, which is the case `SPS-CTX-027` names explicitly.
    fun put(contextPath: String, body: String?): TestHttpResponse {
      val request = http.preparePut(contextManageUrl(pod.name, contextPath))
        .addHeader("Content-Type", "application/json")
        .addHeader("Accept", "application/json")
        .addHeader("Authorization", "Bearer $ownerToken")
      body?.let { request.setBody(it) }
      return request.execute()
    }

    fun assertCreated(response: TestHttpResponse, public: Boolean, what: String) {
      assertEquals(201, response.statusCode, "$what; body=${response.responseBody}")
      assertEquals(
        public,
        jsonUtil.read(response.responseBody, PutPodContextResponse::class.java).public,
        "$what; body=${response.responseBody}",
      )
    }

    assertCreated(put("defaults/empty-body", "{}"), public = false, what = "empty JSON body")
    assertCreated(put("defaults/no-body", null), public = false, what = "no body at all")
    assertCreated(put("defaults/asked-for", """{"public":true}"""), public = true, what = "explicit public:true")

    val anonymous = http.prepareGet(contextsBaseUrl(pod.name)).addHeader("Accept", "application/json").execute()
    assertEquals(200, anonymous.statusCode, "body=${anonymous.responseBody}")
    assertEquals(
      listOf(contextUri(pod.name, "defaults/asked-for")),
      jsonUtil.read(anonymous.responseBody, PodContextsListResponse::class.java).contexts.map { it.contextIri },
      "only the context whose creation asked for `public` may be anonymously visible",
    )
  }

  @Test
  fun `delete context should return 204 and remove the registry row`() = withSetup {
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val ownerWebId = webIdUriDeriver.deriveFromEmail(checkNotNull(ownerUser.email))
    val ownerToken = mintContextsManagerToken(pod.name, ownerWebId)
    val tasks = contextUri(pod.name, "apps/example/tasks")
    val contexts = podAs(pod.name, bearer = ownerToken).contexts()
    assertEquals(201, contexts.create(tasks).status)

    assertEquals(204, contexts.delete(tasks).status)
    assertNull(podContextsDao.fetchByContextUri(podId = checkNotNull(pod.id), contextUri = tasks))
    assertEquals(404, contexts.delete(tasks).status, "a second removal finds nothing to remove")
  }

  @Suppress("DEPRECATION")
  @Test
  fun `delete on a deployment that reads through PodConnections removes the context and leaves the deployment's store alone`() = withSetup {
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val ownerToken = mintContextsManagerToken(pod.name, webIdUriDeriver.deriveFromEmail(checkNotNull(ownerUser.email)))
    val tasks = contextUri(pod.name, "apps/example/tasks")
    val contexts = podAs(pod.name, bearer = ownerToken).contexts()
    assertEquals(201, contexts.create(tasks).status)
    val deployment = SailRepository(MemoryStore()).apply { init() }
    try {
      val task = Values.iri("${SempodsModule.config.apiBaseUrl}${pod.name}/tasks/t1")
      deployment.connection.use { it.add(task, RDF.TYPE, Values.iri("https://schema.org/Action"), Values.iri(tasks)) }
      graphStores.answerWith(PodConnectionsGraphStores(object : PodConnections {
        override fun <T> withConnection(pod: PodRef, block: (RepositoryConnection) -> T): T = deployment.connection.use(block)
      }))

      assertEquals(204, contexts.delete(tasks).status)

      assertNull(podContextsDao.fetchByContextUri(podId = checkNotNull(pod.id), contextUri = tasks))
      deployment.connection.use { assertTrue(it.hasStatement(task, null, null, false), "the deployment's store is the deployment's") }
    } finally {
      deployment.shutDown()
    }
  }

  @Test
  fun `delete of a manage root revokes what the service client held on it`() = withSetup {
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val podId = checkNotNull(pod.id)
    val ownerToken = mintContextsManagerToken(pod.name, webIdUriDeriver.deriveFromEmail(checkNotNull(ownerUser.email)))
    createContextViaDao(podId = podId, podName = pod.name, contextPath = "apps/notes")
    val registered = podServiceClientStore.register(
      pod = pod.hosted,
      clientId = "notes-app",
      scopes = setOf("${contextUri(pod.name, "apps/notes")}#manage"),
      label = "notes-app",
    )

    assertEquals(204, podAs(pod.name, bearer = ownerToken).contexts().delete(contextUri(pod.name, "apps/notes")).status)

    // The authority is revoked with its anchor — the secret must not mint new tokens for the
    // deleted root (manage surviving descendants, recreate the root). The registration itself
    // stays, holding a credential and nothing else.
    assertEquals(
      emptySet(),
      assertNotNull(
        podServiceClientDao.findByClientId(podId, "notes-app"),
        "the registration outlives the context it was anchored at",
      ).scopes,
    )
    val tokenResponse = http.preparePost(tokenUrl(pod.name))
      .addHeader("Content-Type", "application/x-www-form-urlencoded")
      .addHeader("Authorization", basicHeader(registered.registration.clientId, registered.secret))
      .setBody("grant_type=client_credentials")
      .execute()
    assertEquals(400, tokenResponse.statusCode, "a client with no scopes mints nothing; body=${tokenResponse.responseBody}")
    assertTrue("invalid_scope" in tokenResponse.responseBody, tokenResponse.responseBody)
  }

  @Test
  fun `delete of one anchor only strips that scope from a multi-scope service client`() = withSetup {
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val podId = checkNotNull(pod.id)
    val ownerToken = mintContextsManagerToken(pod.name, webIdUriDeriver.deriveFromEmail(checkNotNull(ownerUser.email)))
    createContextViaDao(podId = podId, podName = pod.name, contextPath = "apps/notes")
    createContextViaDao(podId = podId, podName = pod.name, contextPath = "apps/other")
    val survivingScope = "${contextUri(pod.name, "apps/other")}#read"
    podServiceClientStore.register(
      pod = pod.hosted,
      clientId = "notes-app",
      scopes = setOf("${contextUri(pod.name, "apps/notes")}#manage", survivingScope),
      label = "notes-app",
    )

    assertEquals(204, podAs(pod.name, bearer = ownerToken).contexts().delete(contextUri(pod.name, "apps/notes")).status)

    val survivor = assertNotNull(
      podServiceClientDao.findByClientId(podId, "notes-app"),
      "registration with scopes on other anchors must survive",
    )
    assertEquals(setOf(survivingScope), survivor.scopes, "only the deleted anchor's scope must be stripped")
  }

  @Test
  fun `delete context should return 404 when context does not exist`() {
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val ownerWebId = webIdUriDeriver.deriveFromEmail(checkNotNull(ownerUser.email))
    val ownerToken = mintContextsManagerToken(pod.name, ownerWebId)

    val response = http.prepareDelete(contextManageUrl(pod.name, "apps/missing/tasks"))
      .addHeader("Authorization", "Bearer $ownerToken")
      .execute()
    assertEquals(404, response.statusCode)
  }

  @Test
  fun `the owner deletes the last context, reads an empty catalogue and creates again`() = withSetup {
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser, createPublicContext = false)
    val ownerToken = mintContextsManagerToken(pod.name, webIdUriDeriver.deriveFromEmail(ownerUser.email))
    val first = contextUri(pod.name, "first")
    val contexts = podAs(pod.name, bearer = ownerToken).contexts()

    assertEquals(201, contexts.create(first).status)
    assertEquals(204, contexts.delete(first).status)
    assertTrue(podContextsDao.fetchByPod(checkNotNull(pod.id)).isEmpty(), "the pod holds no context now")

    val catalogue = contexts.listText()
    assertEquals(200, catalogue.status, catalogue.body)
    assertFalse(catalogue.body.orEmpty().contains(first), catalogue.body)

    assertEquals(201, contexts.create(first).status, "an empty pod takes a context again")
  }

  @Test
  fun `a manager deletes its only visible context alike whether hidden contexts exist, and recreation restores nothing`() {
    // Two pods that differ only in a context the manager cannot see.
    val ownerUser = sempodsTestFactory.newOwner()
    val alone = sempodsTestFactory.newPod(ownerUser = ownerUser, createPublicContext = false)
    val withHidden = sempodsTestFactory.newPod(ownerUser = ownerUser, createPublicContext = false)
    createContextViaDao(checkNotNull(withHidden.id), withHidden.name, "private")

    val answers = listOf(alone, withHidden).map { pod ->
      createContextViaDao(checkNotNull(pod.id), pod.name, "apps/notes")
      val manager = mintDelegatedToken(pod.name, listOf("${contextUri(pod.name, "apps/notes")}#manage"), webId = "https://id.test/${TestUtil.randomId()}")
      val deleted = http.prepareDelete(contextManageUrl(pod.name, "apps/notes"))
        .addHeader("Authorization", "Bearer $manager")
        .execute()

      // The control plane registers the root again; the grant the deletion removed stays removed.
      createContextViaDao(checkNotNull(pod.id), pod.name, "apps/notes")
      val afterwards = http.prepareDelete(contextManageUrl(pod.name, "apps/notes"))
        .addHeader("Authorization", "Bearer $manager")
        .execute()
      assertEquals(403, afterwards.statusCode, "recreating the IRI must not restore the manager's grant")
      deleted
    }

    assertEquals(listOf(204, 204), answers.map { it.statusCode })
    assertEquals(answers[0].responseBody, answers[1].responseBody)
    assertTrue(podContextsDao.exists(checkNotNull(withHidden.id), contextUri(withHidden.name, "private")), "the hidden context stays")
  }

  @Test
  fun `put context with service-client manage scope creates descendant and returns 201`() = withSetup {
    val pod = sempodsTestFactory.newPod()
    val podId = checkNotNull(pod.id)
    val appRoot = contextUri(pod.name, "apps/notes")
    // Root registered; service client creates a slash-delimited descendant under it.
    createContextViaDao(podId = podId, podName = pod.name, contextPath = "apps/notes")
    val serviceToken = mintServiceToken(pod, setOf("$appRoot#manage"))
    val events = contextUri(pod.name, "apps/notes/events")

    val created = podAs(pod.name, bearer = serviceToken).contexts().create(events, SempodsContextCreate.fields().withLabel("Events"))

    assertEquals(201, created.status)
    val description = String(checkNotNull(created.body))
    assertTrue(description.contains(events), description)
  }

  @Test
  fun `put context outside the manage root returns 403 for a service client`() {
    val pod = sempodsTestFactory.newPod()
    val podId = checkNotNull(pod.id)
    val appRoot = contextUri(pod.name, "apps/notes")
    val serviceToken = mintServiceToken(pod, setOf("$appRoot#manage"))

    val response = http.preparePut(contextManageUrl(pod.name, "apps/other/tasks"))
      .addHeader("Content-Type", "application/json")
      .addHeader("Authorization", "Bearer $serviceToken")
      .setBody("{}")
      .execute()

    assertEquals(403, response.statusCode, "sibling-outside-root must be forbidden; body=${response.responseBody}")
  }

  @Test
  fun `delete context with service-client manage scope returns 204 and removes the row`() = withSetup {
    val pod = sempodsTestFactory.newPod()
    val podId = checkNotNull(pod.id)
    val appRoot = contextUri(pod.name, "apps/notes")
    createContextViaDao(podId = podId, podName = pod.name, contextPath = "apps/notes")
    createContextViaDao(podId = podId, podName = pod.name, contextPath = "apps/notes/events")
    val serviceToken = mintServiceToken(pod, setOf("$appRoot#manage"))

    val deleted = podAs(pod.name, bearer = serviceToken).contexts().delete(contextUri(pod.name, "apps/notes/events"))

    assertEquals(204, deleted.status)
    assertFalse(
      podContextsDao.exists(podId = podId, contextUri = contextUri(pod.name, "apps/notes/events")),
      "registry row must be gone after delete",
    )
  }

  @Test
  fun `delete context outside the manage root returns 403 without leaking existence`() {
    val pod = sempodsTestFactory.newPod()
    val podId = checkNotNull(pod.id)
    val appRoot = contextUri(pod.name, "apps/notes")
    val serviceToken = mintServiceToken(pod, setOf("$appRoot#manage"))

    // Context does not exist; an out-of-sandbox caller must see 403, not 404.
    val response = http.prepareDelete(contextManageUrl(pod.name, "apps/other/tasks"))
      .addHeader("Authorization", "Bearer $serviceToken")
      .execute()

    assertEquals(403, response.statusCode)
  }

  @Test
  fun `the owner's contexts authority creates a context outside any service-client sandbox`() = withSetup {
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val ownerWebId = webIdUriDeriver.deriveFromEmail(checkNotNull(ownerUser.email))
    val ownerToken = mintContextsManagerToken(pod.name, ownerWebId)

    val created = podAs(pod.name, bearer = ownerToken).contexts().create(contextUri(pod.name, "apps/other/owner-only"))

    assertEquals(201, created.status, "contexts:manage reaches every context")
  }

  @Test
  fun `the owner's contexts authority makes the first context, with nothing granted and no contexts yet`() = withSetup {
    // Ownership is not a grant — the authority follows from `podDbo.owner`, compared against the
    // URIs the dialog recognised the person by. So an owner with an empty grant set, on a pod that
    // has no contexts at all, can still make the first one from a program.
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser, createPublicContext = false)
    val ownerWebId = webIdUriDeriver.deriveFromEmail(checkNotNull(ownerUser.email))

    val created = podAs(pod.name, bearer = mintContextsManagerToken(pod.name, ownerWebId)).contexts().create(contextUri(pod.name, "first"))

    assertEquals(201, created.status)
  }

  @Test
  fun `an app holding the owner's token creates and deletes nothing it was not granted`() {
    // The gap #131 closes: the token's `sub` owns the pod, and the app holding it was approved for
    // nothing. Ownership lets the person grant everything; it does not make every token naming
    // them carry everything.
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val ownerWebId = webIdUriDeriver.deriveFromEmail(checkNotNull(ownerUser.email))
    createContextViaDao(checkNotNull(pod.id), pod.name, "contacts")
    val appToken = mintOwnerPodToken(pod.name, ownerWebId)

    val put = http.preparePut(contextManageUrl(pod.name, "projects"))
      .addHeader("Content-Type", "application/json")
      .addHeader("Authorization", "Bearer $appToken")
      .setBody("{}")
      .execute()
    val delete = http.prepareDelete(contextManageUrl(pod.name, "contacts"))
      .addHeader("Authorization", "Bearer $appToken")
      .execute()

    assertEquals(403, put.statusCode, "body=${put.responseBody}")
    assertEquals(403, delete.statusCode, "body=${delete.responseBody}")
    assertNull(podContextsDao.fetchByContextUri(checkNotNull(pod.id), contextUri(pod.name, "projects")))
    assertNotNull(podContextsDao.fetchByContextUri(checkNotNull(pod.id), contextUri(pod.name, "contacts")))
  }

  @Test
  fun `an app the owner delegated a manage root reaches that root and nothing beside it`() {
    // A delegated app, both sides of the line: approved `apps/notely#manage` by the owner, it
    // manages below that root and nowhere else, although its token names the owner.
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val ownerWebId = webIdUriDeriver.deriveFromEmail(checkNotNull(ownerUser.email))
    createContextViaDao(checkNotNull(pod.id), pod.name, "apps/notely")
    createContextViaDao(checkNotNull(pod.id), pod.name, "contacts")
    val appToken = mintScopedToken(pod.name, listOf("${contextUri(pod.name, "apps/notely")}#manage"), webId = ownerWebId)

    fun put(path: String) = http.preparePut(contextManageUrl(pod.name, path))
      .addHeader("Content-Type", "application/json")
      .addHeader("Authorization", "Bearer $appToken")
      .setBody("{}")
      .execute()

    fun delete(path: String) = http.prepareDelete(contextManageUrl(pod.name, path))
      .addHeader("Authorization", "Bearer $appToken")
      .execute()

    assertEquals(201, put("apps/notely/drafts").statusCode)
    assertEquals(204, delete("apps/notely/drafts").statusCode)
    assertEquals(403, put("projects").statusCode)
    assertEquals(403, delete("contacts").statusCode)
    assertNotNull(podContextsDao.fetchByContextUri(checkNotNull(pod.id), contextUri(pod.name, "contacts")))
  }

  @Test
  fun `a contexts authority for somebody who is not the owner reaches nothing`() {
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val strangerWebId = webIdUriDeriver.deriveFromEmail(checkNotNull(sempodsTestFactory.newOwner().email))

    // A valid pod token carrying the scope, correct pod, just a different person.
    val response = http.preparePut(contextManageUrl(pod.name, "apps/other/not-yours"))
      .addHeader("Content-Type", "application/json")
      .addHeader("Authorization", "Bearer ${mintContextsManagerToken(pod.name, strangerWebId)}")
      .setBody("{}")
      .execute()

    assertEquals(403, response.statusCode, "body=${response.responseBody}")
  }

  @Test
  fun `a contexts authority recognised through a linked alias is the owner's`() = withSetup {
    // The bearer carries the URI the person signed in under; the dialog recognised the owner's
    // address beside it, and that set is what the check reads.
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val ownerWebId = webIdUriDeriver.deriveFromEmail(checkNotNull(ownerUser.email))
    val alias = "https://accounts.example/alice#me"
    val token = mintContextsManagerToken(pod.name, alias, subjectUris = setOf(alias, ownerWebId))

    val created = podAs(pod.name, bearer = token).contexts().create(contextUri(pod.name, "projects"))

    assertEquals(201, created.status)
  }

  @Test
  fun `a contexts authority ends when the app is disconnected`() {
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val ownerWebId = webIdUriDeriver.deriveFromEmail(checkNotNull(ownerUser.email))
    val token = mintContextsManagerToken(pod.name, ownerWebId)
    consentDecisionStore.recordDisconnect(pod.hosted.id, CONTEXTS_MANAGER_CLIENT_ID, ownerWebId)

    val response = http.preparePut(contextManageUrl(pod.name, "projects"))
      .addHeader("Content-Type", "application/json")
      .addHeader("Authorization", "Bearer $token")
      .setBody("{}")
      .execute()

    assertPodBearerChallenge(response, pod.name)
  }

  @Test
  fun `a contexts authority lists the registry and reaches no data`() {
    // What it may create and delete is every registered context, and nothing in them. The catalogue
    // says `manage` alone, which SPS-CTX-034 would widen to read and write: sempods-spec#114.
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val ownerWebId = webIdUriDeriver.deriveFromEmail(checkNotNull(ownerUser.email))
    createContextViaDao(checkNotNull(pod.id), pod.name, "contacts")
    val contacts = contextUri(pod.name, "contacts")
    val entry = sempodsTestFactory.seedEvent(pod = pod.name, context = URI(contacts))
    val token = mintContextsManagerToken(pod.name, ownerWebId)

    val listed = registryGet(contextsBaseUrl(pod.name), token, "application/json")
    assertEquals(200, listed.statusCode, listed.responseBody)
    val payload = jsonUtil.read(listed.responseBody, PodContextsListResponse::class.java)
    assertTrue(payload.contexts.any { it.contextIri == contacts }, listed.responseBody)
    payload.contexts.forEach {
      assertEquals(listOf("manage"), it.permissions, it.contextIri)
      assertEquals("owner", it.source, it.contextIri)
    }
    assertEquals(emptyList(), payload.writableContexts)

    val catalogue = objectMapper.readTree(registryGet(contextsBaseUrl(pod.name), token, "application/ld+json").responseBody)
    assertTrue(contacts in ids(catalogue, "${SD_NS}namedGraph"), catalogue.toString())
    assertTrue(contacts in ids(catalogue, SempodsVocabulary.MANAGEABLE_CONTEXT), catalogue.toString())
    assertTrue(catalogue.path(SempodsVocabulary.READABLE_CONTEXT).isMissingNode, catalogue.toString())
    assertTrue(catalogue.path(SempodsVocabulary.WRITABLE_CONTEXT).isMissingNode, catalogue.toString())

    assertEquals(200, registryGet(contextManageUrl(pod.name, "contacts"), token, "application/ld+json").statusCode)

    val read = http.prepareGet(entry.toString())
      .addHeader("Accept", "application/ld+json")
      .addHeader("Authorization", "Bearer $token")
      .execute()
    assertEquals(404, read.statusCode, read.responseBody)
    val queried = http.preparePost("${SempodsModule.config.apiBaseUrl}${pod.name}/_system/sparql/query")
      .addHeader("Content-Type", "application/sparql-query")
      .addHeader("Accept", "application/n-quads")
      .addHeader("Authorization", "Bearer $token")
      .setBody("CONSTRUCT { <$entry> ?p ?o } WHERE { <$entry> ?p ?o }")
      .execute()
    assertEquals(200, queried.statusCode, queried.responseBody)
    assertFalse(entry.toString() in queried.responseBody, queried.responseBody)
  }

  @Test
  fun `a contexts authority withdrawn by a disconnect is told so, whether a context exists or not`() {
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val ownerWebId = webIdUriDeriver.deriveFromEmail(checkNotNull(ownerUser.email))
    val token = mintContextsManagerToken(pod.name, ownerWebId)
    consentDecisionStore.recordDisconnect(pod.hosted.id, CONTEXTS_MANAGER_CLIENT_ID, ownerWebId)

    createContextViaDao(checkNotNull(pod.id), pod.name, "contacts")

    // The catalogue, a context that exists and one that does not: one answer, so nothing is enumerated.
    for (url in listOf(contextsBaseUrl(pod.name), contextManageUrl(pod.name, "contacts"), contextManageUrl(pod.name, "nowhere"))) {
      assertPodBearerChallenge(registryGet(url, token, "application/json"), pod.name)
    }
  }

  @Test
  fun `a contexts authority for somebody who is not the owner lists nothing`() {
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    createContextViaDao(checkNotNull(pod.id), pod.name, "contacts")
    val strangerWebId = webIdUriDeriver.deriveFromEmail(checkNotNull(sempodsTestFactory.newOwner().email))

    val listed = registryGet(contextsBaseUrl(pod.name), mintContextsManagerToken(pod.name, strangerWebId), "application/json")

    assertEquals(200, listed.statusCode, listed.responseBody)
    assertFalse(listed.responseBody.contains(contextUri(pod.name, "contacts")), listed.responseBody)
  }

  @Test
  fun `an app holding the owner's token lists only what it was granted`() {
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val ownerWebId = webIdUriDeriver.deriveFromEmail(checkNotNull(ownerUser.email))
    createContextViaDao(checkNotNull(pod.id), pod.name, "contacts")

    val listed = registryGet(contextsBaseUrl(pod.name), mintOwnerPodToken(pod.name, ownerWebId), "application/json")

    assertEquals(200, listed.statusCode, listed.responseBody)
    assertFalse(listed.responseBody.contains(contextUri(pod.name, "contacts")), listed.responseBody)
  }

  /** The transitional JSON envelope of the catalogue, as [token] sees it. */
  private fun listedByJson(podName: String, token: String): PodContextsListResponse {
    val response = registryGet(contextsBaseUrl(podName), token, "application/json")
    assertEquals(200, response.statusCode, response.responseBody)
    return jsonUtil.read(response.responseBody, PodContextsListResponse::class.java)
  }

  private fun registeredContexts(pod: PodDbo): Set<String> =
    podContextsDao.fetchByPod(checkNotNull(pod.id)).map { it.contextUri }.toSet()

  @Test
  fun `a contexts authority's catalogue in N-Quads states manage alone`() = withSetup {
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val ownerWebId = webIdUriDeriver.deriveFromEmail(checkNotNull(ownerUser.email))
    createContextViaDao(checkNotNull(pod.id), pod.name, "contacts")
    val registered = registeredContexts(pod)

    val catalogue = podAs(pod.name, bearer = mintContextsManagerToken(pod.name, ownerWebId)).contexts().listText(SempodsGraphFormat.N_QUADS)
    assertEquals(200, catalogue.status)
    val quads = catalogue.body.orEmpty().lines()

    assertEquals(registered.size, quads.count { SempodsVocabulary.MANAGEABLE_CONTEXT in it }, quads.joinToString("\n"))
    assertTrue(quads.none { SempodsVocabulary.READABLE_CONTEXT in it || SempodsVocabulary.WRITABLE_CONTEXT in it })
  }

  @Test
  fun `a contexts authority reads and writes no data`() {
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val ownerWebId = webIdUriDeriver.deriveFromEmail(checkNotNull(ownerUser.email))
    createContextViaDao(checkNotNull(pod.id), pod.name, "contacts")
    val contacts = URI(contextUri(pod.name, "contacts"))
    val name = "contact-${TestUtil.randomId()}"
    val privateEvent = sempodsTestFactory.seedEvent(pod = pod.name, context = contacts, name = name)
    val publicEvent = sempodsTestFactory.seedEvent(pod = pod.name, context = sempodsTestFactory.publicContextUri(pod.name), name = name)
    val writer = mintScopedToken(pod.name, listOf("$contacts#write"), webId = ownerWebId)
    val uploaded = uploadMedia(pod.name, contacts, writer)
    val mediaId = checkNotNull(objectMapper.readTree(uploaded.responseBody).path("id").stringValue()) { uploaded.responseBody }
    val token = mintContextsManagerToken(pod.name, ownerWebId)

    // The same reads succeed for an app the owner granted `contacts`, so the refusals below are the
    // bearer's and not an unreadable fixture.
    assertEquals(200, lodGet(privateEvent, writer).statusCode)
    assertTrue(name in constructAll(pod.name, writer).responseBody)
    assertEquals(200, http.followingRedirects.prepareGet(mediaContentUrl(pod.name, mediaId)).addHeader("Authorization", "Bearer $writer").execute().statusCode)

    assertEquals(404, lodGet(privateEvent, token).statusCode, "LOD read, private context")
    assertEquals(404, lodGet(publicEvent, token).statusCode, "LOD read, public context")
    val put = http.preparePut("$privateEvent?context=${enc(contacts.toString())}")
      .addHeader("Content-Type", "application/n-quads")
      .addHeader("Authorization", "Bearer $token")
      .setBody("<$privateEvent> <https://schema.org/name> \"overwritten\" <$contacts> .")
      .execute()
    assertEquals(403, put.statusCode, "LOD write: ${put.responseBody}")

    val sparql = constructAll(pod.name, token)
    assertEquals(200, sparql.statusCode, sparql.responseBody)
    assertFalse(name in sparql.responseBody, "SPARQL: ${sparql.responseBody}")

    val find = http.prepareGet("${SempodsModule.config.apiBaseUrl}${pod.name}/_system/find")
      .addQueryParam("text", name)
      .addHeader("Authorization", "Bearer $token")
      .execute()
    assertEquals(200, find.statusCode, find.responseBody)
    assertFalse(privateEvent.toString() in find.responseBody || publicEvent.toString() in find.responseBody, "find: ${find.responseBody}")

    assertEquals(403, uploadMedia(pod.name, contacts, token).statusCode, "media upload")
    assertEquals(
      404,
      http.followingRedirects.prepareGet(mediaContentUrl(pod.name, mediaId)).addHeader("Authorization", "Bearer $token").execute().statusCode,
      "media read",
    )
  }

  @Test
  fun `a contexts authority over MCP lists every context as manageable and reaches no data`() {
    // MCP `list_contexts` is this route's catalogue, read over the wire, so it reports what the
    // catalogue reports. The data tools stay where they were: nothing.
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val ownerWebId = webIdUriDeriver.deriveFromEmail(checkNotNull(ownerUser.email))
    createContextViaDao(checkNotNull(pod.id), pod.name, "contacts")
    val contacts = contextUri(pod.name, "contacts")
    val name = "contact-${TestUtil.randomId()}"
    val event = sempodsTestFactory.seedEvent(pod = pod.name, context = URI(contacts), name = name)
    val token = mintContextsManagerToken(pod.name, ownerWebId)

    val listed = objectMapper.readTree(mcpToolText(pod.name, token, "list_contexts", emptyMap()))
    assertEquals(registeredContexts(pod), listed.path("contexts").values().map { it.path("context_iri").asString() }.toSet())
    listed.path("contexts").forEach { entry ->
      assertEquals(listOf("manage"), entry.path("permissions").values().map { it.asString() }, entry.toString())
    }
    assertEquals(0, listed.path("writable_contexts").size())

    val graph = mcpToolCall(pod.name, token, "sparql_graph", mapOf("query" to "CONSTRUCT { ?s ?p ?o } WHERE { ?s ?p ?o }"))
    assertFalse(name in graph, "sparql_graph: $graph")
    val found = mcpToolCall(pod.name, token, "find", mapOf("text" to name))
    assertFalse(event.toString() in found, "find: $found")
    val read = mcpToolCall(pod.name, token, "get_resource", mapOf("resource_iri" to event.toString()))
    assertTrue("\"isError\":true" in read, "get_resource: $read")
    val created = mcpToolCall(pod.name, token, "create_resource", mapOf(
      "context_iri" to contacts,
      "resource_iri" to "$event-2",
      "jsonld" to mapOf("@id" to "$event-2", "https://schema.org/name" to "Written"),
    ))
    assertTrue("\"isError\":true" in created && "403" in created, "create_resource: $created")
  }

  @Test
  fun `a delegated app's catalogue and reads end at its subtree root, though its token names the owner`() {
    // Both sides of the line a delegated subtree root rests on: approved `apps/notely#write**` and
    // `apps/notely#manage`, the app sees and reads that root and its descendants with every right,
    // and nothing beside them. The owner's own authority, beside it, manages everything and reads
    // nothing.
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val ownerWebId = webIdUriDeriver.deriveFromEmail(checkNotNull(ownerUser.email))
    createContextViaDao(checkNotNull(pod.id), pod.name, "apps/notely")
    createContextViaDao(checkNotNull(pod.id), pod.name, "apps/notely/drafts")
    createContextViaDao(checkNotNull(pod.id), pod.name, "contacts")
    val root = contextUri(pod.name, "apps/notely")
    val drafts = contextUri(pod.name, "apps/notely/drafts")
    val draft = sempodsTestFactory.seedEvent(pod = pod.name, context = URI(drafts), name = "draft-${TestUtil.randomId()}")
    val contact = sempodsTestFactory.seedEvent(pod = pod.name, context = URI(contextUri(pod.name, "contacts")), name = "contact-${TestUtil.randomId()}")
    val app = mintScopedToken(pod.name, listOf("$root#write**", "$root#manage"), webId = ownerWebId)

    val json = listedByJson(pod.name, app)
    assertEquals(setOf(root, drafts), json.contexts.map { it.contextIri }.toSet())
    json.contexts.forEach { entry ->
      assertEquals(listOf("manage", "read", "write"), entry.permissions.sorted(), entry.contextIri)
      assertEquals("grant", entry.source, entry.contextIri)
    }
    assertEquals(200, lodGet(draft, app).statusCode, "inside the root")
    assertEquals(404, lodGet(contact, app).statusCode, "beside the root")

    val owner = mintContextsManagerToken(pod.name, ownerWebId)
    assertEquals(registeredContexts(pod), listedByJson(pod.name, owner).contexts.map { it.contextIri }.toSet())
    assertEquals(404, lodGet(draft, owner).statusCode, "the owner's authority reads no data")
  }

  private fun lodGet(resource: URI, token: String): TestHttpResponse =
    http.followingRedirects.prepareGet(resource.toString())
      .addHeader("Accept", "application/ld+json")
      .addHeader("Authorization", "Bearer $token")
      .execute()

  private fun constructAll(podName: String, token: String): TestHttpResponse =
    http.preparePost("${SempodsModule.config.apiBaseUrl}$podName/_system/sparql/query")
      .addHeader("Content-Type", "application/sparql-query")
      .addHeader("Accept", "application/n-quads")
      .addHeader("Authorization", "Bearer $token")
      .setBody("CONSTRUCT { ?s ?p ?o } WHERE { ?s ?p ?o }")
      .execute()

  private fun mediaContentUrl(podName: String, mediaId: String): String =
    "${SempodsModule.config.apiBaseUrl}$podName/_system/media/$mediaId/content"

  private fun uploadMedia(podName: String, context: URI, token: String): TestHttpResponse =
    http.preparePost("${SempodsModule.config.apiBaseUrl}$podName/_system/media?context=${enc(context.toString())}")
      .addHeader("Content-Type", "image/png")
      .addHeader("Authorization", "Bearer $token")
      .setBody("bytes-${TestUtil.randomId()}")
      .execute()

  /** One MCP `tools/call` on this pod's endpoint, as the JSON-RPC answer's text. */
  private fun mcpToolCall(podName: String, token: String, tool: String, arguments: Map<String, Any>): String {
    val request = mapOf(
      "jsonrpc" to "2.0",
      "id" to 1,
      "method" to "tools/call",
      "params" to mapOf("name" to tool, "arguments" to arguments),
    )
    val response = http.preparePost("${SempodsModule.config.apiBaseUrl}$podName/_system/mcp")
      .addHeader("Content-Type", "application/json")
      .addHeader("Authorization", "Bearer $token")
      .setBody(objectMapper.writeValueAsString(request))
      .execute()
    assertEquals(200, response.statusCode, response.responseBody)
    return response.responseBody
  }

  /** The text a successful MCP tool call answers with. */
  private fun mcpToolText(podName: String, token: String, tool: String, arguments: Map<String, Any>): String {
    val result = objectMapper.readTree(mcpToolCall(podName, token, tool, arguments)).path("result")
    assertFalse(result.path("isError").asBoolean(), result.toString())
    return result.path("content").first().path("text").asString()
  }

  @Test
  fun `list contexts should return contexts accessible by oauth token`() {
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val podId = checkNotNull(pod.id)
    val publicContext = "public/tasks"
    val appContext = "apps/example/notes"

    createContextViaDao(podId = podId, podName = pod.name, contextPath = publicContext)
    createContextViaDao(podId = podId, podName = pod.name, contextPath = appContext)

    // OAuth token with read access to the public context only
    val readScope = "${contextUri(pod.name, publicContext)}#read"
    val oauthToken = mintScopedToken(pod.name, listOf(readScope))

    val listResponse = http.prepareGet(contextsBaseUrl(pod.name))
      .addHeader("Accept", "application/json")
      .addHeader("Authorization", "Bearer $oauthToken")
      .execute()

    assertEquals(200, listResponse.statusCode)
    val payload = jsonUtil.read(listResponse.responseBody, PodContextsListResponse::class.java)
    // Only the context matching the token scopes is visible
    assertTrue(payload.contexts.any { it.contextIri.endsWith(publicContext) })
    assertTrue(payload.contexts.none { it.contextIri.endsWith(appContext) })
  }

  @Test
  fun `list contexts should report grants from oauth token scopes`() {
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val podId = checkNotNull(pod.id)
    val contextPath = "test/scope-debug"
    createContextViaDao(podId = podId, podName = pod.name, contextPath = contextPath)

    val readScope = "${contextUri(pod.name, contextPath)}#read"
    val writeScope = "${contextUri(pod.name, contextPath)}#write"
    val oauthToken = mintScopedToken(pod.name, listOf(readScope, writeScope))

    val response = http.prepareGet(contextsBaseUrl(pod.name))
      .addHeader("Accept", "application/json")
      .addHeader("Authorization", "Bearer $oauthToken")
      .execute()

    assertEquals(200, response.statusCode)
    val payload = jsonUtil.read(response.responseBody, PodContextsListResponse::class.java)
    val item = payload.contexts.firstOrNull { it.contextIri.endsWith(contextPath) }
    assertNotNull(item, "Expected context '$contextPath' in response, got: ${payload.contexts}")
    assertEquals(listOf("read", "write"), item.permissions, "permissions must mirror token scopes")
    assertEquals("grant", item.source, "direct read/write grant should be sourced as 'grant'")
    assertTrue(payload.writableContexts.any { it.endsWith(contextPath) }, "writable_contexts must include the write-granted context")
  }

  @Test
  fun `a subtree grant lists every registered descendant, and manage alone lists them as manageable only`() {
    // `<R>#write**` reaches every registered `<R>/...` with read and write; `<R>#manage` reaches the
    // same contexts and administers them without their data (`SPS-GRANT-009`, `SPS-CTX-034`).
    // Sibling-prefix contexts (`<R>-private`) stay out of both.
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val podId = checkNotNull(pod.id)
    val rootPath = "apps/notes"
    val childPath = "apps/notes/events"
    val grandchildPath = "apps/notes/views"
    val siblingPath = "apps/notes-private"

    createContextViaDao(podId = podId, podName = pod.name, contextPath = rootPath)
    createContextViaDao(podId = podId, podName = pod.name, contextPath = childPath)
    createContextViaDao(podId = podId, podName = pod.name, contextPath = grandchildPath)
    createContextViaDao(podId = podId, podName = pod.name, contextPath = siblingPath)
    val rootContextUri = contextUri(pod.name, rootPath)
    val reached = listOf(rootPath, childPath, grandchildPath).map { contextUri(pod.name, it) }.toSet()

    fun listed(permission: String): PodContextsListResponse {
      val token = mintDelegatedToken(pod.name, listOf("$rootContextUri#$permission"), webId = "https://id.test/${TestUtil.randomId()}")
      val response = http.prepareGet(contextsBaseUrl(pod.name))
        .addHeader("Accept", "application/json")
        .addHeader("Authorization", "Bearer $token")
        .execute()
      assertEquals(200, response.statusCode, response.responseBody)
      return jsonUtil.read(response.responseBody, PodContextsListResponse::class.java)
    }

    val writes = listed("write**")
    assertEquals(reached, writes.contexts.map { it.contextIri }.toSet(), "a sibling-prefix context stays out")
    writes.contexts.forEach { entry ->
      assertEquals(listOf("read", "write"), entry.permissions.sorted(), entry.contextIri)
      assertEquals("grant", entry.source, entry.contextIri)
    }
    assertEquals(reached, writes.writableContexts.toSet())

    val manages = listed("manage")
    assertEquals(reached, manages.contexts.map { it.contextIri }.toSet(), "a sibling-prefix context stays out")
    manages.contexts.forEach { entry ->
      assertEquals(listOf("manage"), entry.permissions, entry.contextIri)
      assertEquals("manage", entry.source, entry.contextIri)
    }
    assertTrue(manages.writableContexts.isEmpty(), "${manages.writableContexts}")
  }

  @Test
  fun `list contexts without auth should return only public contexts`() = withSetup {
    val pod = sempodsTestFactory.newPod()
    createContextViaDao(podId = checkNotNull(pod.id), podName = pod.name, contextPath = "test/hidden")
    val contexts = podAs(pod.name).contexts()

    // Anonymous caller → implicit public-read only.
    val catalogue = contexts.listText()
    assertEquals(200, catalogue.status)
    val public = sempodsTestFactory.publicContextUri(pod.name).toString()
    assertEquals(listOf(public), ids(objectMapper.readTree(catalogue.body), "${SD_NS}namedGraph"))

    // A context this session cannot see answers as one that was never registered (SPS-CTX-036).
    val hidden = contexts.getText(contextUri(pod.name, "test/hidden"))
    assertEquals(404, hidden.status)
    assertNull(hidden.body)
    assertNull(hidden.headers["ETag"])
    assertEquals(404, contexts.getText(contextUri(pod.name, "never/registered")).status)
  }

  @Test
  fun `list contexts with invalid bearer should return 401 with WWW-Authenticate`() {
    val pod = sempodsTestFactory.newPod()

    val response = http.prepareGet(contextsBaseUrl(pod.name))
      .addHeader("Authorization", "Bearer not-a-real-jwt")
      .execute()

    assertPodBearerChallenge(response, pod.name)
  }

  @Test
  fun `list contexts with non-service bearer missing sub should return 401 with WWW-Authenticate`() {
    val pod = sempodsTestFactory.newPod()
    val malformedToken = mintUserTokenMissingSub(pod.name)

    val response = http.prepareGet(contextsBaseUrl(pod.name))
      .addHeader("Authorization", "Bearer " + malformedToken)
      .execute()

    assertPodBearerChallenge(response, pod.name)
  }

  // ── The registry as RDF (`SPS-CTX-031` … `SPS-CTX-037`) ─────────────────────────

  @Test
  fun `a context named in a caller's own language is created, read and removed`() = withSetup {
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val ownerToken = mintContextsManagerToken(pod.name, webIdUriDeriver.deriveFromEmail(checkNotNull(ownerUser.email)))
    // `SPS-CTX-009`: a freely chosen name that breaks no structural rule. The path carries it
    // percent-encoded and the endpoint takes it back decoded, so the IRI is the one the pod stored.
    val iri = contextUri(pod.name, "grüße/例")
    val owner = podAs(pod.name, bearer = ownerToken).contexts()

    assertEquals(201, owner.create(iri).status)
    assertNotNull(podContextsDao.fetchByContextUri(podId = checkNotNull(pod.id), contextUri = iri))

    val reader = podAs(pod.name, bearer = mintScopedToken(pod.name, listOf("$iri#read"))).contexts()
    val read = reader.getText(iri)
    assertEquals(200, read.status, read.body)
    assertEquals(iri, objectMapper.readTree(read.body).path("@id").asString())
    assertTrue(ids(objectMapper.readTree(reader.listText().body), "${SD_NS}namedGraph").contains(iri))

    assertEquals(204, owner.delete(iri).status)
    assertNull(podContextsDao.fetchByContextUri(podId = checkNotNull(pod.id), contextUri = iri))
  }

  @Test
  fun `a semicolon in a context path names the context with it, on every verb and for a row the dialog wrote`() = withSetup {
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val podId = checkNotNull(pod.id)
    val ownerToken = mintContextsManagerToken(pod.name, webIdUriDeriver.deriveFromEmail(checkNotNull(ownerUser.email)))
    val plain = contextUri(pod.name, "notes/a")
    val semicolon = contextUri(pod.name, "notes/a;b")
    // The consent dialog registers what `ContextPathRules.resolve` gives it, `;` included.
    val fromDialog = contextUri(pod.name, "notes/c;d")
    createContextViaDao(podId, pod.name, "notes/a")
    createContextViaDao(podId, pod.name, "notes/c;d")
    val owner = podAs(pod.name, bearer = ownerToken).contexts()

    assertEquals(201, owner.create(semicolon).status)
    assertNotNull(podContextsDao.fetchByContextUri(podId = podId, contextUri = semicolon))

    val reader = podAs(pod.name, bearer = mintScopedToken(pod.name, listOf("$semicolon#read", "$fromDialog#read"))).contexts()
    listOf(semicolon, fromDialog).forEach { iri ->
      val read = reader.getText(iri)
      assertEquals(200, read.status, read.body)
      assertEquals(iri, objectMapper.readTree(read.body).path("@id").asString())
    }

    // A `;` stays in its segment, so these name no context — least of all `notes/a`, checked below.
    listOf("_system;x/contexts/notes/a", "_system/contexts;x/notes/a").forEach { path ->
      val refused = http.prepareDelete("${SempodsModule.config.apiBaseUrl}${pod.name}/$path")
        .addHeader("Authorization", "Bearer $ownerToken")
        .execute()
      assertTrue(refused.statusCode >= 400, "$path: ${refused.statusCode}")
    }

    assertEquals(204, owner.delete(semicolon).status)
    assertEquals(204, owner.delete(fromDialog).status)
    assertNotNull(podContextsDao.fetchByContextUri(podId = podId, contextUri = plain), "no verb on 'a;b' reached 'a'")
    assertNull(podContextsDao.fetchByContextUri(podId = podId, contextUri = semicolon))
    assertNull(podContextsDao.fetchByContextUri(podId = podId, contextUri = fromDialog))
  }

  private fun registryGet(url: String, token: String?, accept: String): TestHttpResponse {
    val request = http.prepareGet(url).addHeader("Accept", accept)
    token?.let { request.addHeader("Authorization", "Bearer $it") }
    return request.execute()
  }

  private fun ids(body: JsonNode, predicate: String): List<String> = body.path(predicate).values().map { it.path("@id").asString() }

  @Test
  fun `the catalogue and a description answer canonical JSON-LD, and the same RDF as N-Quads`() = withSetup {
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val podId = checkNotNull(pod.id)
    val path = "apps/example/tasks"
    createContextViaDao(podId = podId, podName = pod.name, contextPath = path)
    val iri = contextUri(pod.name, path)
    val token = mintScopedToken(pod.name, listOf("$iri#read", "$iri#write"))
    val contexts = podAs(pod.name, bearer = token).contexts()

    val catalogue = contexts.listText()
    assertEquals(200, catalogue.status, catalogue.body)
    val catalogueType = catalogue.headers["Content-Type"].orEmpty()
    assertTrue(catalogueType.startsWith("application/ld+json"), catalogueType)
    val listing = objectMapper.readTree(catalogue.body)
    assertEquals(contextsBaseUrl(pod.name), listing.path("@id").asString())
    assertEquals(listOf("${SD_NS}GraphCollection"), listing.path("@type").values().map { it.asString() })
    assertEquals(listOf(iri), ids(listing, "${SD_NS}namedGraph"))
    assertEquals(listOf(iri), ids(listing, SempodsVocabulary.READABLE_CONTEXT))
    assertEquals(listOf(iri), ids(listing, SempodsVocabulary.WRITABLE_CONTEXT))
    assertTrue(listing.path(SempodsVocabulary.MANAGEABLE_CONTEXT).isMissingNode, catalogue.body)

    val description = contexts.getText(iri)
    assertEquals(200, description.status, description.body)
    val context = objectMapper.readTree(description.body)
    assertEquals(iri, context.path("@id").asString())
    assertEquals(listOf("${SD_NS}NamedGraph"), context.path("@type").values().map { it.asString() })
    assertEquals(listOf(iri), ids(context, "${SD_NS}name"))
    val public = context.path(SempodsVocabulary.PUBLIC).single().path("@value")
    assertTrue(public.isBoolean, "the registry's flag is a JSON boolean: ${description.body}")
    assertFalse(public.asBoolean())
    assertEquals(
      "${SempodsModule.config.apiBaseUrl}${pod.name}/_system/resources/" +
        UriEncodingUtil.encodeUriToUrlSafeBase64(URI.create(iri)),
      ids(context, "http://www.w3.org/2000/01/rdf-schema#seeAlso").single(),
    )
    assertTrue(context.path(SempodsVocabulary.READABLE_CONTEXT).isMissingNode, "a description states no caller right")

    val quads = contexts.getText(iri, SempodsGraphFormat.N_QUADS)
    assertEquals(200, quads.status, quads.body)
    val quadsType = quads.headers["Content-Type"].orEmpty()
    assertTrue(quadsType.startsWith("application/n-quads"), quadsType)
    val lines = quads.body.orEmpty().lines().filter { it.isNotBlank() }
    assertTrue(lines.any { it.contains("${SD_NS}NamedGraph") }, quads.body)
    lines.forEach { line ->
      assertTrue(Regex("<[^>]*>").findAll(line).count() <= 3, "the registry's RDF is the default graph: $line")
    }
  }

  @Test
  fun `a request that names no type gets JSON-LD, and application slash json still gets the deprecated envelope`() {
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val podId = checkNotNull(pod.id)
    createContextViaDao(podId = podId, podName = pod.name, contextPath = "apps/example/tasks")
    val token = mintScopedToken(pod.name, listOf("${contextUri(pod.name, "apps/example/tasks")}#read"))

    val bare = http.prepareGet(contextsBaseUrl(pod.name)).addHeader("Authorization", "Bearer $token").execute()
    assertEquals(200, bare.statusCode, bare.responseBody)
    assertTrue(bare.contentType.orEmpty().startsWith("application/ld+json"), bare.contentType)
    assertNull(bare.headers.get("Deprecation"))
    assertEquals("Accept, Authorization", bare.headers.get("Vary"))
    assertEquals("no-store", bare.headers.get("Cache-Control"))

    val legacy = registryGet(contextsBaseUrl(pod.name), token, "application/json")
    assertEquals(200, legacy.statusCode, legacy.responseBody)
    assertEquals("true", legacy.headers.get("Deprecation"))
    assertTrue(legacy.headers.get("Link").orEmpty().contains("issues/184"), legacy.headers.get("Link"))
    assertTrue(objectMapper.readTree(legacy.responseBody).path("contexts").isArray, legacy.responseBody)
  }

  @Test
  fun `an unsatisfiable Accept is refused, and a create refused for one leaves no context behind`() {
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val podId = checkNotNull(pod.id)
    val ownerWebId = webIdUriDeriver.deriveFromEmail(checkNotNull(ownerUser.email))
    val ownerToken = mintContextsManagerToken(pod.name, ownerWebId)
    val path = "apps/example/turtle"

    val refused = http.preparePut(contextManageUrl(pod.name, path))
      .addHeader("Content-Type", "application/json")
      .addHeader("Accept", "text/turtle")
      .addHeader("Authorization", "Bearer $ownerToken")
      .setBody("{}")
      .execute()

    assertEquals(406, refused.statusCode, refused.responseBody)
    assertNull(
      podContextsDao.fetchByContextUri(podId = podId, contextUri = contextUri(pod.name, path)),
      "a create the pod could not answer must not have written",
    )
    assertEquals(406, registryGet(contextsBaseUrl(pod.name), ownerToken, "text/turtle").statusCode)
  }

  @Test
  fun `a registry read carries a strong validator per representation, and never answers 304 without the authorization behind it`() {
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val podId = checkNotNull(pod.id)
    val path = "apps/example/tasks"
    createContextViaDao(podId = podId, podName = pod.name, contextPath = path)
    val iri = contextUri(pod.name, path)
    val token = mintScopedToken(pod.name, listOf("$iri#read"))

    val first = registryGet(contextManageUrl(pod.name, path), token, "application/ld+json")
    val tag = assertNotNull(first.headers.get("ETag"), "a registry read carries its validator")
    assertFalse(tag.startsWith("W/"), tag)
    assertNotEquals(
      tag,
      registryGet(contextManageUrl(pod.name, path), token, "application/n-quads").headers.get("ETag"),
      "two representations never share a tag",
    )

    val unchanged = http.prepareGet(contextManageUrl(pod.name, path))
      .addHeader("Accept", "application/ld+json")
      .addHeader("If-None-Match", tag)
      .addHeader("Authorization", "Bearer $token")
      .execute()
    assertEquals(304, unchanged.statusCode, unchanged.responseBody)
    assertEquals("no-store", unchanged.headers.get("Cache-Control"))

    // The same context and the same tag, held by a caller who may not read it: the pod establishes
    // its authorization before it evaluates the condition, so the answer is the absence.
    val stranger = mintScopedToken(pod.name, listOf("${contextUri(pod.name, "apps/example/other")}#read"))
    val revoked = http.prepareGet(contextManageUrl(pod.name, path))
      .addHeader("Accept", "application/ld+json")
      .addHeader("If-None-Match", tag)
      .addHeader("Authorization", "Bearer $stranger")
      .execute()
    assertEquals(404, revoked.statusCode, revoked.responseBody)
    assertNull(revoked.headers.get("ETag"))
  }

  @Test
  fun `a context the caller cannot see answers exactly as one that was never registered`() {
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val podId = checkNotNull(pod.id)
    createContextViaDao(podId = podId, podName = pod.name, contextPath = "apps/example/private")
    createContextViaDao(podId = podId, podName = pod.name, contextPath = "apps/example/mine")
    val token = mintScopedToken(pod.name, listOf("${contextUri(pod.name, "apps/example/mine")}#read"))

    val hidden = registryGet(contextManageUrl(pod.name, "apps/example/private"), token, "application/ld+json")
    val absent = registryGet(contextManageUrl(pod.name, "apps/example/never"), token, "application/ld+json")

    listOf(hidden, absent).forEach { response ->
      assertEquals(404, response.statusCode, response.responseBody)
      assertEquals("unknown context", response.responseBody)
      assertNull(response.headers.get("ETag"))
      assertEquals("no-store", response.headers.get("Cache-Control"))
    }
    assertEquals(hidden.contentType, absent.contentType)
  }

  @Test
  fun `a caller who sees no context still gets the collection`() = withSetup {
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    createContextViaDao(podId = checkNotNull(pod.id), podName = pod.name, contextPath = "apps/example/private")
    // A token whose only scope names a context that was never registered: nothing is visible to it,
    // where an anonymous caller would still see the pod's public context.
    val stranger = mintScopedToken(pod.name, listOf("${contextUri(pod.name, "apps/example/never")}#read"))

    val response = podAs(pod.name, bearer = stranger).contexts().listText()

    assertEquals(200, response.status, response.body)
    val body = objectMapper.readTree(response.body)
    assertEquals(contextsBaseUrl(pod.name), body.path("@id").asString())
    assertEquals(listOf("${SD_NS}GraphCollection"), body.path("@type").values().map { it.asString() })
    assertEquals(2, body.size(), "an empty catalogue is its identity and its type: ${response.body}")
  }

  @Test
  fun `a create answers the registry description, and a repeat replaces it`() {
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val ownerWebId = webIdUriDeriver.deriveFromEmail(checkNotNull(ownerUser.email))
    val ownerToken = mintContextsManagerToken(pod.name, ownerWebId)
    val path = "apps/example/tasks"
    fun put(label: String) = http.preparePut(contextManageUrl(pod.name, path))
      .addHeader("Content-Type", "application/json")
      .addHeader("Accept", "application/ld+json")
      .addHeader("Authorization", "Bearer $ownerToken")
      .setBody("""{"label":"$label"}""")
      .execute()

    val reader = mintScopedToken(pod.name, listOf("${contextUri(pod.name, path)}#read"))
    fun read() = registryGet(contextManageUrl(pod.name, path), reader, "application/ld+json")
      .also { assertEquals(200, it.statusCode, it.responseBody) }

    val created = put("Tasks")
    assertEquals(201, created.statusCode, created.responseBody)
    val body = objectMapper.readTree(created.responseBody)
    assertEquals(contextUri(pod.name, path), body.path("@id").asString())
    assertEquals("Tasks", body.path(RDFS_LABEL).single().path("@value").asString())
    assertNull(created.headers.get("ETag"), "a write carries no validator of its own")
    // `SPS-CTX-037` asks the create to answer the description a read would give, down to
    // `dcterms:created` — which a row handed back before it was stored would get wrong.
    assertEquals(created.responseBody, read().responseBody)

    val again = put("Renamed")
    assertEquals(200, again.statusCode, again.responseBody)
    assertEquals("Renamed", objectMapper.readTree(again.responseBody).path(RDFS_LABEL).single().path("@value").asString())
    assertNull(again.headers.get("ETag"), "the stored state is not the request body, so there is no validator")
    assertEquals(again.responseBody, read().responseBody, "the description after the request, created when it was")
  }

  @Test
  fun `statements about a context IRI are refused, and stored ones change neither the registry's answer nor its validator`() {
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val podId = checkNotNull(pod.id)
    val path = "apps/example/tasks"
    createContextViaDao(podId = podId, podName = pod.name, contextPath = path)
    val iri = contextUri(pod.name, path)
    val token = mintScopedToken(pod.name, listOf("$iri#read", "$iri#write"))
    val before = registryGet(contextManageUrl(pod.name, path), token, "application/ld+json")

    val b64 = UriEncodingUtil.encodeUriToUrlSafeBase64(URI.create(iri))
    val claim = http.preparePut("${SempodsModule.config.apiBaseUrl}${pod.name}/_system/resources/$b64?context=$iri")
      .addHeader("Content-Type", "application/ld+json")
      .addHeader("Authorization", "Bearer $token")
      .setBody("""{"@id":"$iri","${SempodsVocabulary.PUBLIC}":[{"@value":true}]}""")
      .execute()
    assertEquals(400, claim.statusCode, "the context namespace is reserved; body=${claim.responseBody}")

    // Such statements were accepted before, so a store may still hold them.
    podFacade.addSlotValue(
      pod = sempodsTestFactory.ref(pod),
      subjectUri = URI(iri),
      predicateUri = URI(SempodsVocabulary.PUBLIC),
      contextUri = URI(iri),
      value = Values.literal(true),
    )

    val after = registryGet(contextManageUrl(pod.name, path), token, "application/ld+json")
    assertEquals(before.responseBody, after.responseBody, "the registry answers for what it holds")
    assertEquals(before.headers.get("ETag"), after.headers.get("ETag"))
  }

  @Test
  fun `the transitional envelope carries no validator, so a condition on it changes nothing`() {
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val podId = checkNotNull(pod.id)
    val path = "apps/example/tasks"
    createContextViaDao(podId = podId, podName = pod.name, contextPath = path)
    val token = mintScopedToken(pod.name, listOf("${contextUri(pod.name, path)}#read"))

    val legacy = registryGet(contextManageUrl(pod.name, path), token, "application/json")
    assertEquals(200, legacy.statusCode, legacy.responseBody)
    // The envelope states the caller's own permissions, which the registry's RDF does not: a tag
    // hashed from that model would stay put while this body moved.
    assertNull(legacy.headers.get("ETag"))

    val conditional = http.prepareGet(contextManageUrl(pod.name, path))
      .addHeader("Accept", "application/json")
      .addHeader("If-None-Match", "\"any-tag-a-caller-kept\"")
      .addHeader("Authorization", "Bearer $token")
      .execute()

    assertEquals(200, conditional.statusCode, "the transitional shape offers no conditional read")
  }

  @Test
  fun `negotiation follows the quality values, and a representation excluded at zero is not sent`() {
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val podId = checkNotNull(pod.id)
    val path = "apps/example/tasks"
    createContextViaDao(podId = podId, podName = pod.name, contextPath = path)
    val token = mintScopedToken(pod.name, listOf("${contextUri(pod.name, path)}#read"))

    val preferred = registryGet(contextsBaseUrl(pod.name), token, "application/n-quads;q=0.5, application/ld+json")
    assertEquals(200, preferred.statusCode, preferred.responseBody)
    assertTrue(preferred.contentType.orEmpty().startsWith("application/ld+json"), preferred.contentType)

    // A wildcard beside an exclusion: the wildcard would match JSON-LD, and `q=0` says it is
    // unacceptable.
    val excluded = registryGet(contextsBaseUrl(pod.name), token, "*/*, application/ld+json;q=0")
    assertEquals(200, excluded.statusCode, excluded.responseBody)
    assertFalse(excluded.contentType.orEmpty().startsWith("application/ld+json"), excluded.contentType)

    // A profile this route does not produce names something else, so what is left excludes
    // everything and the honest answer is a refusal.
    val profiled = registryGet(
      contextsBaseUrl(pod.name),
      token,
      "application/ld+json;profile=\"https://example.org/profile\", application/ld+json;q=0, application/n-quads;q=0, application/json;q=0",
    )
    assertEquals(406, profiled.statusCode, profiled.responseBody)

    // A parameter written after the weight is an accept extension, and names no representation.
    val extended = registryGet(contextsBaseUrl(pod.name), token, "application/ld+json;q=1;foo=bar")
    assertEquals(200, extended.statusCode, extended.responseBody)
    assertTrue(extended.contentType.orEmpty().startsWith("application/ld+json"), extended.contentType)

    // A parameter the representations do carry keeps matching.
    val charset = registryGet(contextsBaseUrl(pod.name), token, "application/json;charset=utf-8")
    assertEquals(200, charset.statusCode, charset.responseBody)
    assertEquals("true", charset.headers.get("Deprecation"))
  }

  @Test
  fun `every refusal of the registry carries its cache isolation`() {
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)

    val unknownPod = registryGet(
      "${SempodsModule.config.apiBaseUrl}pod-that-never-existed/_system/contexts",
      null,
      "application/ld+json",
    )
    val unsatisfiable = registryGet(contextsBaseUrl(pod.name), null, "text/turtle")
    val refusedBearer = http.prepareGet(contextsBaseUrl(pod.name))
      .addHeader("Accept", "application/ld+json")
      .addHeader("Authorization", "Bearer not-a-token")
      .execute()

    assertEquals(406, unsatisfiable.statusCode, unsatisfiable.responseBody)
    assertEquals(401, refusedBearer.statusCode, refusedBearer.responseBody)
    listOf(unknownPod, unsatisfiable, refusedBearer).forEach { response ->
      assertTrue(response.statusCode >= 400, "a refusal, not a ${response.statusCode}")
      // `SPS-CTX-036` covers errors, and these three are built where no registry method runs.
      assertEquals("no-store", response.headers.get("Cache-Control"), "status ${response.statusCode}")
      assertEquals("Accept, Authorization", response.headers.get("Vary"), "status ${response.statusCode}")
    }
  }

  // ── The RDF4J adapter against these routes ───────────────────────────────────

  @Test
  fun `the RDF4J adapter creates a context, reads the registry as models and replaces under its tag`() = withSetup {
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val ownerToken = mintContextsManagerToken(pod.name, webIdUriDeriver.deriveFromEmail(checkNotNull(ownerUser.email)))
    val tasks = contextUri(pod.name, "apps/example/tasks")
    val tasksIri = Values.iri(tasks)

    val created = assertNotNull(rdfAs(pod.name, bearer = ownerToken).contexts().create(tasks, SempodsContextCreate.fields().withLabel("Tasks")).body)
    assertTrue(created.contains(tasksIri, RDF.TYPE, Values.iri("${SD_NS}NamedGraph")), "created: $created")
    assertTrue(created.contains(tasksIri, Values.iri(RDFS_LABEL), Values.literal("Tasks")), "created: $created")

    val contexts = rdfAs(pod.name, bearer = mintScopedToken(pod.name, listOf("$tasks#read"))).contexts()
    val read = contexts.getModel(tasks)
    assertTrue(assertNotNull(read.body).contains(tasksIri, Values.iri(RDFS_LABEL), Values.literal("Tasks")))
    assertEquals(304, contexts.getModel(tasks, checkNotNull(read.headers["ETag"])).status)
    assertTrue(assertNotNull(contexts.listModel().body).contains(null, null, tasksIri), "the catalogue names the context")

    // `getModel` and `replace` both ask for N-Quads, so the tag one reads is the one the other names.
    val owner = rdfAs(pod.name, bearer = ownerToken).contexts()
    assertEquals(412, owner.create(tasks).status)
    val replaced = owner.replace(tasks, SempodsContextCreate.fields().withLabel("Done"), checkNotNull(read.headers["ETag"]))
    assertEquals(200, replaced.status)
    assertTrue(assertNotNull(replaced.body).contains(tasksIri, Values.iri(RDFS_LABEL), Values.literal("Done")), "replaced: ${replaced.body}")
  }

  private companion object {

    const val SD_NS = "http://www.w3.org/ns/sparql-service-description#"

    const val RDFS_LABEL = "http://www.w3.org/2000/01/rdf-schema#label"
  }
}
