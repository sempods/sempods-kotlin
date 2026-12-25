package org.sempods.api.system.admin.pods

import com.google.inject.Inject
import org.sempods.commons.identity.WebIdUriDeriver
import org.sempods.SempodsIntegrationTest
import org.sempods.SempodsFacade
import org.sempods.SempodsModule
import org.sempods.SempodsTestSetup
import org.sempods.commons.logging.CapturedLog
import org.sempods.admin.AdminAuthorizerObserver
import org.sempods.client.SempodsStatusException
import org.sempods.pods.mongo.persist.PodDao
import org.sempods.pods.store.PodGraphStoresTestImpl
import org.sempods.pods.store.spi.PodGraphStores
import org.sempods.spec.PodRef
import org.sempods.commons.tests.TestUtil.randomId
import org.sempods.commons.okhttp.TestHttpClient
import org.sempods.commons.okhttp.TestHttpResponse
import org.sempods.controlplane.CreatePodResult
import org.sempods.controlplane.OwnedPod
import org.eclipse.rdf4j.repository.sail.SailRepository
import org.eclipse.rdf4j.sail.memory.MemoryStore
import org.junit.jupiter.api.Test
import tools.jackson.databind.ObjectMapper
import java.net.URI
import java.net.URLEncoder
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pod lifecycle over the host-level admin surface:
 * `PUT` / `GET` / `PATCH` / `DELETE /_system/admin/pods/{pod}`, and the listing by owner,
 * `GET /_system/admin/pods?owner=…`.
 *
 * Also the wire-level contract of the [org.sempods.admin.AdminAuthorizer] seam (A0) — 401 without
 * disclosure, 503 when the deployment configured no admin authority. This is the only root resource
 * under `_system/admin` since the maintenance route was retired, so the contract is pinned here.
 */
class AdminPodsEndpointHttpTest : SempodsIntegrationTest() {

  @Inject
  private lateinit var http: TestHttpClient

  @Inject
  private lateinit var podDao: PodDao

  @Inject
  private lateinit var webIdUriDeriver: WebIdUriDeriver

  private val objectMapper = ObjectMapper()

  private val adminBearer = "Bearer ${AdminAuthorizerObserver.TEST_ADMIN_SECRET}"

  private fun podUrl(pod: String) = "${SempodsModule.config.apiBaseUrl}_system/admin/pods/$pod"

  private fun newPodName() = "pod-${randomId()}"

  /** What the identity service's `id_token` names for a person who signed in with an email. */
  private fun newOwnerWebId() = webIdUriDeriver.deriveFromEmail("owner-${randomId()}@test.com")

  private fun put(pod: String, body: String, authorization: String? = adminBearer): TestHttpResponse =
    http.preparePut(podUrl(pod))
      .addHeader("Content-Type", "application/json")
      .apply { authorization?.let { addHeader("Authorization", it) } }
      .setBody(body)
      .execute()

  private fun get(pod: String, authorization: String? = adminBearer): TestHttpResponse =
    http.prepareGet(podUrl(pod))
      .apply { authorization?.let { addHeader("Authorization", it) } }
      .execute()

  private fun delete(pod: String, authorization: String? = adminBearer): TestHttpResponse =
    http.prepareDelete(podUrl(pod))
      .apply { authorization?.let { addHeader("Authorization", it) } }
      .execute()

  private fun deleteFor(pod: String, owners: List<String>): TestHttpResponse =
    http.prepareDelete(podUrl(pod))
      .apply { owners.forEach { addQueryParam("owner", it) } }
      .addHeader("Authorization", adminBearer)
      .execute()

  private fun patch(
    pod: String,
    body: String,
    owner: String? = null,
    authorization: String? = adminBearer,
    contentType: String = "application/merge-patch+json",
  ): TestHttpResponse =
    http.prepare("PATCH", podUrl(pod))
      .addHeader("Content-Type", contentType)
      .apply { owner?.let { addQueryParam("owner", it) } }
      .apply { authorization?.let { addHeader("Authorization", it) } }
      .setBody(body)
      .execute()

  /** The pod's protected-resource metadata, which needs no credential. */
  private fun metadataOf(pod: String): Map<String, Any?> {
    val answer = http.prepareGet("${SempodsModule.config.apiBaseUrl}$pod/.well-known/oauth-protected-resource").execute()
    assertEquals(200, answer.statusCode, "body=${answer.responseBody}")
    @Suppress("UNCHECKED_CAST")
    return objectMapper.readValue(answer.responseBody, Map::class.java) as Map<String, Any?>
  }

  private fun list(owners: List<String>, authorization: String? = adminBearer): TestHttpResponse =
    http.prepareGet("${SempodsModule.config.apiBaseUrl}_system/admin/pods")
      .apply { owners.forEach { addQueryParam("owner", it) } }
      .apply { authorization?.let { addHeader("Authorization", it) } }
      .execute()

  private fun TestHttpResponse.field(name: String): String =
    objectMapper.readTree(responseBody).path(name).asString()

  private fun newPodOwnedBy(webId: String): String =
    newPodName().also { podDao.insert(name = it, owner = webId) }

  private fun SempodsTestSetup.podsOwnedBy(vararg owners: String): List<String> =
    checkNotNull(adminAs().podsOwnedBy(owners.toList()).body).map { it.pod }

  @Test
  fun `the listing answers an owner's pods by name, and none for an owner without any`() = withSetup {
    val owner = newOwnerWebId()
    val other = newOwnerWebId()
    val pods = listOf(newPodOwnedBy(owner), newPodOwnedBy(owner), newPodOwnedBy(owner)).sorted()
    val othersPod = newPodOwnedBy(other)

    assertEquals(pods, podsOwnedBy(owner))
    assertEquals(listOf(othersPod), podsOwnedBy(other))
    assertEquals(emptyList(), podsOwnedBy(newOwnerWebId()))
  }

  @Test
  fun `the listing answers the pods of every owner it names, each once`() = withSetup {
    val first = newOwnerWebId()
    val second = newOwnerWebId()
    val firstPod = newPodOwnedBy(first)
    val secondPod = newPodOwnedBy(second)

    assertEquals(listOf(firstPod, secondPod).sorted(), podsOwnedBy(first, second))
    // The same owner twice, and once through its URN twin, still lists the pod once.
    val twin = WebIdUriDeriver.URN_EMAIL_PREFIX + first.substringAfterLast('/')
    assertEquals(listOf(firstPod), podsOwnedBy(first, first, twin))
  }

  @Test
  fun `a pod found through the URN twin names the WebID it is stored under`() = withSetup {
    val owner = newOwnerWebId()
    val pod = newPodOwnedBy(owner)
    podDao.setDisplayNameAndDescription(pod, displayName = "Notes")

    val listed = checkNotNull(adminAs().podsOwnedBy(listOf(WebIdUriDeriver.URN_EMAIL_PREFIX + owner.substringAfterLast('/'))).body)

    assertEquals(listOf(OwnedPod(pod = pod, displayName = "Notes", owner = owner)), listed)
  }

  @Test
  fun `the answer of the listing names each pod, its label and its owner`() {
    val owner = newOwnerWebId()
    val pod = newPodOwnedBy(owner)

    val answer = list(listOf(owner))

    assertEquals(200, answer.statusCode, "body=${answer.responseBody}")
    val listed = objectMapper.readTree(answer.responseBody).path("pods").single()
    assertEquals(pod, listed.path("pod").asString())
    assertEquals(owner, listed.path("owner").asString())
    assertFalse(listed.has("displayName"), "a pod without a label carries no displayName: $listed")
  }

  @Test
  fun `a listing without a usable owner set is a 400`() {
    val owner = newOwnerWebId()

    assertEquals(400, list(emptyList()).statusCode)
    assertEquals(400, list(listOf("")).statusCode)
    assertEquals(400, list(listOf(owner, "not an iri")).statusCode)
    assertEquals(400, list(listOf("relative/path")).statusCode)
    assertEquals(400, list(List(21) { newOwnerWebId() }).statusCode)
    assertEquals(200, list(List(20) { newOwnerWebId() }).statusCode)
  }

  @Test
  fun `PUT creates the pod and stores the owner as the WebID derived from the email`() = withSetup {
    val pod = newPodName()
    val ownerEmail = "owner-${randomId()}@test.com"

    val created = adminAs().createPod(pod, ownerEmail)

    assertEquals(201, created.status)
    assertEquals(CreatePodResult.created, created.body)
    val stored = assertNotNull(podDao.fetchByName(pod), "pod row missing")
    assertEquals(webIdUriDeriver.deriveFromEmail(ownerEmail), stored.owner)
  }

  @Test
  fun `PUT is idempotent and does not transfer ownership`() = withSetup {
    val pod = newPodName()
    val admin = adminAs()
    assertEquals(CreatePodResult.created, admin.createPod(pod, "owner-${randomId()}@test.com").body)
    val originalOwner = assertNotNull(podDao.fetchByName(pod)).owner

    // A second PUT — with a *different* owner — must not silently re-home the pod.
    val again = admin.createPod(pod, "someone-else-${randomId()}@test.com")

    assertEquals(200, again.status)
    assertEquals(CreatePodResult.alreadyExists, again.body)
    assertEquals(originalOwner, assertNotNull(podDao.fetchByName(pod)).owner, "owner must be untouched")
  }

  @Test
  fun `PUT refuses a name whose store an earlier pod left, until the name is deleted`() = withSetup {
    val pod = newPodName()
    val admin = adminAs()
    val repository = SailRepository(MemoryStore()).apply { init() }
    val kept = object : PodGraphStores {
      override fun forPod(pod: PodRef) = PodGraphStoresTestImpl.storeOver(pod, repository)
      override fun create(pod: PodRef) = Unit
      override fun drop(pod: PodRef) = forPod(pod).clearPod()
    }
    graphStores.answerWith(kept)
    val earlier = PodRef(uri = URI("${SempodsModule.config.apiBaseUrl}$pod"), name = pod, owner = newOwnerWebId())
    kept.forPod(earlier).apply(0, change = null)

    val refused = assertFailsWith<SempodsStatusException> { admin.createPod(pod, "owner-${randomId()}@test.com") }
    assertEquals(409, refused.status)
    assertNull(podDao.fetchByName(pod))
    assertEquals(0L, kept.forPod(earlier).applied(), "the refusal leaves the store")

    assertEquals(204, admin.deletePod(pod).status)
    assertNull(kept.forPod(earlier).applied())
    assertEquals(CreatePodResult.created, admin.createPod(pod, "owner-${randomId()}@test.com").body)
  }

  @Test
  fun `the answer to PUT spells its outcome and names the pod`() {
    val pod = newPodName()

    val created = put(pod, """{"ownerEmail":"owner-${randomId()}@test.com"}""")
    assertEquals(201, created.statusCode, "body=${created.responseBody}")
    assertEquals("created", created.field("result"))
    assertEquals(pod, created.field("pod"))

    val again = put(pod, """{"ownerEmail":"someone-else-${randomId()}@test.com"}""")
    assertEquals(200, again.statusCode, "body=${again.responseBody}")
    assertEquals("alreadyExists", again.field("result"))
  }

  @Test
  fun `PUT without a usable ownerEmail is a 400`() {
    val pod = newPodName()

    assertEquals(400, put(pod, """{"ownerEmail":"  "}""").statusCode)
    assertEquals(400, put(pod, "{}").statusCode)
    assertEquals(400, put(pod, "").statusCode)
    // unknown field — a typo'd payload must not be half-honored
    assertEquals(400, put(pod, """{"owner_email":"x@test.com"}""").statusCode)
    assertNull(podDao.fetchByName(pod), "no pod may be created by a rejected request")
  }

  @Test
  fun `PUT creates the pod for an owner WebID and stores that WebID`() = withSetup {
    val pod = newPodName()
    val ownerWebId = newOwnerWebId()

    val created = adminAs().createPod(pod, URI(ownerWebId))

    assertEquals(201, created.status)
    assertEquals(CreatePodResult.created, created.body)
    assertEquals(ownerWebId, assertNotNull(podDao.fetchByName(pod), "pod row missing").owner)
  }

  @Test
  fun `PUT with an owner WebID is idempotent and does not transfer ownership`() = withSetup {
    val pod = newPodName()
    val admin = adminAs()
    val ownerWebId = newOwnerWebId()
    assertEquals(CreatePodResult.created, admin.createPod(pod, URI(ownerWebId)).body)

    val again = admin.createPod(pod, URI(newOwnerWebId()))

    assertEquals(200, again.status)
    assertEquals(CreatePodResult.alreadyExists, again.body)
    assertEquals(ownerWebId, assertNotNull(podDao.fetchByName(pod)).owner, "owner must be untouched")
  }

  @Test
  fun `PUT names its owner exactly once`() {
    val pod = newPodName()
    val email = "owner-${randomId()}@test.com"
    val webId = newOwnerWebId()

    val both = put(pod, """{"ownerEmail":"$email","ownerWebId":"$webId"}""")
    assertEquals(400, both.statusCode, "body=${both.responseBody}")
    assertTrue("exactly one" in both.responseBody, both.responseBody)
    assertEquals(400, put(pod, """{"ownerEmail":" ","ownerWebId":" "}""").statusCode)
    assertEquals(400, put(pod, """{"ownerWebId":"  "}""").statusCode)
    assertNull(podDao.fetchByName(pod), "no pod may be created by a rejected request")
  }

  @Test
  fun `PUT refuses an owner WebID no pod can have, whether or not the pod exists`() {
    val hash = newOwnerWebId().substringAfterLast('/')
    val oidcWebId = newOwnerWebId().replace("/e/", "/oidc/")
    val refused = listOf(
      oidcWebId,
      "urn:sempods:e:$hash",
      "https://elsewhere.example/e/$hash",
      "not a uri",
    )
    val fresh = newPodName()
    val existing = sempodsTestFactory.newPod()

    refused.forEach { webId ->
      val body = """{"ownerWebId":"$webId"}"""
      assertEquals(400, put(fresh, body).statusCode, "fresh pod, ownerWebId=$webId")
      assertEquals(400, put(existing.name, body).statusCode, "existing pod, ownerWebId=$webId")
    }
    assertNull(podDao.fetchByName(fresh), "no pod may be created by a rejected request")
  }

  @Test
  fun `a pod name the server cannot accept is a 400, not a 500`() {
    val validBody = """{"ownerEmail":"owner-${randomId()}@test.com"}"""

    // rejected by SempodsUriBuilder.checkPodName: too short, and illegal characters
    assertEquals(400, put("ab", validBody).statusCode)
    assertEquals(400, put("Pod_Upper", validBody).statusCode)
    assertNull(podDao.fetchByName("Pod_Upper"))
  }

  @Test
  fun `GET reports existence and 404 for an unknown pod`() = withSetup {
    val pod = sempodsTestFactory.newPod()
    val admin = adminAs()

    val found = admin.podExists(pod.name)
    assertEquals(200, found.status)
    assertTrue(objectMapper.readTree(checkNotNull(found.body)).path("exists").asBoolean())

    assertEquals(404, admin.podExists("pod-${randomId()}").status)
  }

  @Test
  fun `GET reports the stored owner and the label as the owner listing does`() = withSetup {
    val pod = newPodName()
    val ownerEmail = "owner-${randomId()}@test.com"
    val admin = adminAs()
    assertEquals(CreatePodResult.created, admin.createPod(pod, ownerEmail).body)
    val owner = webIdUriDeriver.deriveFromEmail(ownerEmail)

    val raw = get(pod)
    assertEquals(200, raw.statusCode, "body=${raw.responseBody}")
    assertEquals(owner, raw.field("owner"))
    assertEquals(pod, raw.field("pod"))
    assertFalse(objectMapper.readTree(raw.responseBody).has("displayName"), "no label, no displayName: ${raw.responseBody}")
    assertEquals(OwnedPod(pod = pod, displayName = null, owner = owner), admin.pod(pod).body)

    podDao.setDisplayNameAndDescription(pod, displayName = "Notes")
    val labelled = assertNotNull(admin.pod(pod).body)
    assertEquals(OwnedPod(pod = pod, displayName = "Notes", owner = owner), labelled)
    assertEquals(listOf(labelled), admin.podsOwnedBy(listOf(owner)).body)

    val unknown = admin.pod("pod-${randomId()}")
    assertEquals(404, unknown.status)
    assertNull(unknown.body)
  }

  @Test
  fun `DELETE removes the pod and is idempotent`() = withSetup {
    val pod = sempodsTestFactory.newPod()
    val admin = adminAs()

    assertEquals(204, admin.deletePod(pod.name).status)
    assertFalse(podAccess.exists(pod.name), "pod must be gone")
    assertEquals(404, admin.podExists(pod.name).status)

    // deleting again — and deleting a pod that never existed — stays a no-op
    assertEquals(204, admin.deletePod(pod.name).status)
    assertEquals(204, admin.deletePod("pod-${randomId()}").status)
  }

  @Test
  fun `DELETE with the owner it expects removes the pod`() = withSetup {
    val owner = newOwnerWebId()
    val pod = newPodOwnedBy(owner)
    val admin = adminAs()

    assertEquals(204, admin.deletePod(pod, owner).status)
    assertFalse(podAccess.exists(pod), "pod must be gone")
    assertEquals(404, admin.podExists(pod).status)
  }

  @Test
  fun `DELETE takes the expected owner as its URN twin too`() = withSetup {
    val owner = newOwnerWebId()
    val pod = newPodOwnedBy(owner)

    assertEquals(204, adminAs().deletePod(pod, WebIdUriDeriver.URN_EMAIL_PREFIX + owner.substringAfterLast('/')).status)
    assertNull(podDao.fetchByName(pod))
  }

  @Test
  fun `a pod created again for another owner survives a DELETE that names the first owner`() = withSetup {
    // The race an owner console runs into: it checks the owner, and before its delete arrives the
    // pod is deleted and its name taken by someone else.
    val first = newOwnerWebId()
    val second = newOwnerWebId()
    val pod = newPodOwnedBy(first)
    val admin = adminAs()
    assertEquals(listOf(pod), podsOwnedBy(first), "the owner check the caller makes first")

    assertEquals(204, admin.deletePod(pod).status)
    assertEquals(CreatePodResult.created, admin.createPod(pod, URI(second)).body)

    val refused = admin.deletePod(pod, first)

    assertEquals(412, refused.status)
    assertEquals(second, podDao.fetchByName(pod)?.owner, "the second owner's pod is still there")
    assertEquals(listOf(pod), podsOwnedBy(second))
  }

  @Test
  fun `DELETE naming another owner answers 412 with a reason and deletes nothing`() {
    val pod = newPodOwnedBy(newOwnerWebId())

    val refused = deleteFor(pod, listOf(newOwnerWebId()))

    assertEquals(412, refused.statusCode, "body=${refused.responseBody}")
    assertTrue(refused.field("error").isNotBlank(), refused.responseBody)
    assertNotNull(podDao.fetchByName(pod))
  }

  @Test
  fun `DELETE with an expected owner answers 404 for a name with no pod`() = withSetup {
    val owner = newOwnerWebId()
    val pod = newPodOwnedBy(owner)
    val admin = adminAs()

    assertEquals(404, admin.deletePod(newPodName(), owner).status)
    assertEquals(204, admin.deletePod(pod, owner).status)
    assertEquals(404, admin.deletePod(pod, owner).status, "deleted once, the precondition no longer holds")
  }

  @Test
  fun `DELETE refuses a second owner, a blank one and one that is no IRI, and deletes nothing`() {
    val owner = newOwnerWebId()
    val pod = newPodOwnedBy(owner)

    listOf(listOf(owner, owner), listOf(""), listOf("  "), listOf("not an iri")).forEach { owners ->
      val refused = deleteFor(pod, owners)
      assertEquals(400, refused.statusCode, "owners=$owners body=${refused.responseBody}")
    }
    assertNotNull(podDao.fetchByName(pod), "a malformed precondition never falls back to deleting unconditionally")
  }

  @Test
  fun `a pod name on DELETE cannot forge a log line`() {
    // Unlike create, delete never resolves the name — deleting an unknown pod is a no-op that
    // still answers 204 — so nothing has vouched for it by the time two layers log it.
    // `docs/logging.md` §"Three rules".
    val forged = "no-such-pod-${randomId()}\u2028ERROR forged"

    val endpointLines = CapturedLog.linesFrom(AdminPodsEndpoint::class.java) {
      assertEquals(204, delete(URLEncoder.encode(forged, Charsets.UTF_8)).statusCode)
    }

    val line = endpointLines.single { forged.substringBefore('\u2028') in it }
    assertFalse('\u2028' in line, "the line carries a raw U+2028: $line")
    assertTrue("\\u2028" in line, line)
  }

  @Test
  fun `the facade names the same value, and escapes it too`() {
    // `SempodsFacade.deletePod` logs ahead of its own lookup, so it sees the path parameter exactly
    // as the route was called with it.
    val forged = "no-such-pod-${randomId()}\u2028ERROR forged"

    val facadeLines = CapturedLog.linesFrom(SempodsFacade::class.java) {
      assertEquals(204, delete(URLEncoder.encode(forged, Charsets.UTF_8)).statusCode)
    }

    val line = facadeLines.single { forged.substringBefore('\u2028') in it }
    assertFalse('\u2028' in line, "the line carries a raw U+2028: $line")
    assertTrue("\\u2028" in line, line)
  }

  @Test
  fun `PATCH names and describes a pod, and GET, the listing and the metadata answer both`() = withSetup {
    val owner = newOwnerWebId()
    val pod = newPodOwnedBy(owner)
    val admin = adminAs()

    val changed = admin.updatePod(pod, expectedOwner = owner, displayName = "  Notes  ", description = "Where I keep notes.")

    assertEquals(200, changed.status)
    val expected = OwnedPod(pod = pod, displayName = "Notes", owner = owner, description = "Where I keep notes.")
    assertEquals(expected, changed.body, "the answer is the pod afterwards, its values trimmed")
    assertEquals(expected, admin.pod(pod).body)
    assertEquals(listOf(expected), admin.podsOwnedBy(listOf(owner)).body)
    val metadata = metadataOf(pod)
    assertEquals("Notes", metadata["name"])
    assertEquals("Where I keep notes.", metadata["description"])
  }

  @Test
  fun `PATCH changes the value it names and leaves the other`() = withSetup {
    val owner = newOwnerWebId()
    val pod = newPodOwnedBy(owner)
    val admin = adminAs()
    admin.updatePod(pod, expectedOwner = owner, displayName = "Notes", description = "Where I keep notes.")

    assertEquals(
      OwnedPod(pod = pod, displayName = "Journal", owner = owner, description = "Where I keep notes."),
      admin.updatePod(pod, expectedOwner = owner, displayName = "Journal", description = null).body,
    )
    assertEquals(
      OwnedPod(pod = pod, displayName = "Journal", owner = owner, description = "Day by day."),
      admin.updatePod(pod, expectedOwner = owner, displayName = null, description = "Day by day.").body,
    )
  }

  @Test
  fun `null and a blank string clear a value, and the metadata drops it`() {
    val owner = newOwnerWebId()
    val pod = newPodOwnedBy(owner)
    assertEquals(200, patch(pod, """{"displayName":"Notes","description":"Where I keep notes."}""").statusCode)

    val cleared = patch(pod, """{"displayName":null}""")
    assertEquals(200, cleared.statusCode, "body=${cleared.responseBody}")
    assertFalse(objectMapper.readTree(cleared.responseBody).has("displayName"), "cleared: ${cleared.responseBody}")
    assertEquals("Where I keep notes.", cleared.field("description"))
    assertNull(metadataOf(pod)["name"])

    val blank = patch(pod, """{"description":"   "}""")
    assertEquals(200, blank.statusCode, "body=${blank.responseBody}")
    assertFalse(objectMapper.readTree(blank.responseBody).has("description"), "cleared: ${blank.responseBody}")
    assertNull(metadataOf(pod)["description"])

    // A cleared value is stored as an empty string, as a cleared name always was.
    val stored = assertNotNull(podDao.fetchByName(pod))
    assertEquals("", stored.displayName)
    assertEquals("", stored.description)
  }

  @Test
  fun `PATCH takes a body sent as plain JSON too`() {
    val pod = newPodOwnedBy(newOwnerWebId())

    val changed = patch(pod, """{"displayName":"Notes"}""", contentType = "application/json")

    assertEquals(200, changed.statusCode, "body=${changed.responseBody}")
    assertEquals("Notes", changed.field("displayName"))
  }

  @Test
  fun `PATCH answers 404 for an unknown pod and 412 for an owner that does not own it`() = withSetup {
    val owner = newOwnerWebId()
    val pod = newPodOwnedBy(owner)
    val admin = adminAs()

    val unknown = admin.updatePod("pod-${randomId()}", expectedOwner = owner, displayName = "Notes", description = null)
    assertEquals(404, unknown.status)
    assertNull(unknown.body)
    assertEquals(404, patch("pod-${randomId()}", """{"displayName":"Notes"}""").statusCode, "without an owner as well")

    val notTheirs = admin.updatePod(pod, expectedOwner = newOwnerWebId(), displayName = "Notes", description = null)
    assertEquals(412, notTheirs.status)
    assertNull(notTheirs.body)
    assertNull(assertNotNull(podDao.fetchByName(pod)).displayName, "a refused PATCH changes nothing")

    // The URN twin names the same owner, as on DELETE.
    val twin = WebIdUriDeriver.URN_EMAIL_PREFIX + owner.substringAfterLast('/')
    assertEquals(200, admin.updatePod(pod, expectedOwner = twin, displayName = "Notes", description = null).status)
    assertEquals(400, patch(pod, """{"displayName":"Notes"}""", owner = "not an iri").statusCode)
  }

  @Test
  fun `a pod created again for another owner is left alone by a PATCH that names the first owner`() = withSetup {
    val first = newOwnerWebId()
    val second = newOwnerWebId()
    val pod = newPodOwnedBy(first)
    val admin = adminAs()
    assertEquals(204, admin.deletePod(pod).status)
    assertEquals(CreatePodResult.created, admin.createPod(pod, URI(second)).body)

    val refused = admin.updatePod(pod, expectedOwner = first, displayName = "Notes", description = null)

    assertEquals(412, refused.status)
    assertNull(assertNotNull(podDao.fetchByName(pod)).displayName, "the second owner's pod is unchanged")
  }

  @Test
  fun `an empty body, a member it does not take and a value over its limit are a 400`() {
    val pod = newPodOwnedBy(newOwnerWebId())

    assertEquals(400, patch(pod, "").statusCode)
    assertEquals(400, patch(pod, "{}").statusCode)
    assertEquals(400, patch(pod, "[]").statusCode)
    assertEquals(400, patch(pod, "not json").statusCode)
    assertEquals(400, patch(pod, """{"name":"Notes"}""").statusCode)
    assertEquals(400, patch(pod, """{"displayName":"Notes","owner":"https://id.example/e/1"}""").statusCode)
    assertEquals(400, patch(pod, """{"displayName":5}""").statusCode)
    assertEquals(400, patch(pod, """{"displayName":"${"n".repeat(101)}"}""").statusCode)
    assertEquals(400, patch(pod, """{"description":"${"d".repeat(1001)}"}""").statusCode)
    val stored = assertNotNull(podDao.fetchByName(pod))
    assertNull(stored.displayName, "no refused PATCH may have written: $stored")
    assertNull(stored.description, "no refused PATCH may have written: $stored")

    // The limit counts characters after trimming, a character outside the BMP as one.
    assertEquals(200, patch(pod, """{"displayName":"  ${"\uD83D\uDCD3".repeat(100)}  "}""").statusCode)
    assertEquals(200, patch(pod, """{"description":"${"d".repeat(1000)}"}""").statusCode)
  }

  @Test
  fun `a creating PUT stores a name and a description, and one that finds the pod leaves them`() = withSetup {
    val pod = newPodName()
    val ownerWebId = URI(newOwnerWebId())
    val admin = adminAs()

    val created = admin.createPod(
      pod,
      ownerWebId,
      managementClient = null,
      managementClientName = null,
      displayName = " Notes ",
      description = "Where I keep notes.",
    )
    assertEquals(CreatePodResult.created, created.body)
    val expected = OwnedPod(pod = pod, displayName = "Notes", owner = ownerWebId.toString(), description = "Where I keep notes.")
    assertEquals(expected, admin.pod(pod).body)

    val again = admin.createPod(pod, ownerWebId, managementClient = null, managementClientName = null, displayName = "Other", description = "  ")
    assertEquals(CreatePodResult.alreadyExists, again.body)
    assertEquals(expected, admin.pod(pod).body, "an existing pod keeps its name and description")

    val byEmail = newPodName()
    assertEquals(CreatePodResult.created, admin.createPod(byEmail, "owner-${randomId()}@test.com", "Journal", "  ").body)
    val stored = assertNotNull(podDao.fetchByName(byEmail))
    assertEquals("Journal", stored.displayName)
    assertNull(stored.description, "a blank description at creation is none, not a cleared one")
  }

  @Test
  fun `a creating PUT with a name or a description it cannot take is a 400 and creates nothing`() {
    val pod = newPodName()
    val owner = "owner-${randomId()}@test.com"

    assertEquals(400, put(pod, """{"ownerEmail":"$owner","displayName":"${"n".repeat(101)}"}""").statusCode)
    assertEquals(400, put(pod, """{"ownerEmail":"$owner","description":"${"d".repeat(1001)}"}""").statusCode)
    // Not read as "42" and "false": a pod created so would keep them, and a corrected PUT finds it.
    assertEquals(400, put(pod, """{"ownerEmail":"$owner","displayName":42}""").statusCode)
    assertEquals(400, put(pod, """{"ownerEmail":"$owner","description":false}""").statusCode)
    assertEquals(400, put(pod, """{"ownerEmail":"$owner","displayName":{"text":"Notes"}}""").statusCode)
    assertNull(podDao.fetchByName(pod), "no pod may be created by a rejected request")

    assertEquals(201, put(pod, """{"ownerEmail":"$owner","displayName":"Notes","description":null}""").statusCode)
  }

  @Test
  fun `every lifecycle route requires an admin credential`() {
    val pod = sempodsTestFactory.newPod()
    val body = """{"ownerEmail":"x-${randomId()}@test.com"}"""

    assertEquals(401, put(pod.name, body, authorization = null).statusCode)
    assertEquals(401, put(pod.name, body, authorization = "Bearer sc_wrong").statusCode)
    assertEquals(401, get(pod.name, authorization = null).statusCode)
    assertEquals(401, get(pod.name, authorization = "Bearer sc_wrong").statusCode)
    assertEquals(401, list(listOf(pod.owner), authorization = null).statusCode)
    assertEquals(401, list(listOf(pod.owner), authorization = "Bearer sc_wrong").statusCode)
    assertEquals(401, patch(pod.name, """{"displayName":"Notes"}""", authorization = null).statusCode)
    assertEquals(401, patch(pod.name, """{"displayName":"Notes"}""", authorization = "Bearer sc_wrong").statusCode)
    assertEquals(401, delete(pod.name, authorization = null).statusCode)
    val wrong = delete(pod.name, authorization = "Bearer sc_wrong")
    assertEquals(401, wrong.statusCode)
    assertFalse(
      wrong.responseBody.contains(AdminAuthorizerObserver.TEST_ADMIN_CLIENT_ID),
      "the error must not disclose which admin clients exist: ${wrong.responseBody}",
    )

    assertTrue(podAccess.exists(pod.name), "an unauthorized DELETE must not have run")
    assertNull(assertNotNull(podDao.fetchByName(pod.name)).displayName, "an unauthorized PATCH must not have run")
  }

  @Test
  fun `an unconfigured admin authority fails closed with 503, not with a pass-through`() {
    val pod = sempodsTestFactory.newPod()
    val body = """{"ownerEmail":"x-${randomId()}@test.com"}"""

    withSetup {
      adminAuthorizer.unconfigured()
      // With and without a credential alike: while the authority is unset, nothing gets through —
      // and the distinct status says the *server* is misconfigured, not that the caller is wrong.
      assertEquals(503, put(pod.name, body, authorization = null).statusCode)
      assertEquals(503, put(pod.name, body).statusCode)
      assertEquals(503, get(pod.name).statusCode)
      assertEquals(503, list(listOf(pod.owner)).statusCode)
      assertEquals(503, patch(pod.name, """{"displayName":"Notes"}""").statusCode)
      assertEquals(503, delete(pod.name).statusCode)
    }

    assertTrue(podAccess.exists(pod.name), "no route may run while the admin authority is unset")
  }
}
