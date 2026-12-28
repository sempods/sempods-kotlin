package org.sempods.api.pod.system.contexts

import com.google.inject.Inject
import org.junit.jupiter.api.Test
import org.sempods.SempodsIntegrationTest
import org.sempods.SempodsModule
import org.sempods.SempodsUriBuilder
import org.sempods.commons.identity.WebIdUriDeriver
import org.sempods.commons.net.SempodsVocabulary
import org.sempods.commons.okhttp.TestHttpClient
import org.sempods.commons.okhttp.TestHttpResponse
import org.sempods.commons.tests.TestUtil
import org.sempods.pods.contexts.persist.PodContextDbo
import org.sempods.pods.contexts.persist.PodContextsDao
import org.sempods.pods.grants.PUBLIC_READ_SCOPE
import org.sempods.pods.mongo.persist.PodDbo
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A context `PUT` on a context that exists: it replaces the label, the description and the
 * visibility (`SPS-CTX-015`, `SPS-CTX-016`, `SPS-CTX-027`), under `If-Match` and `If-None-Match`
 * as RFC 9110 §13 evaluates them (sempods-spec#181), and only for a caller whose `manage**` reaches
 * the context (`SPS-CTX-019`). Creating one is `PodContextsEndpointHttpTest`'s.
 *
 * Every case starts where the module's table of cases does: `notes` exists, is private and is
 * labelled `Notes`. It holds a statement, Bob holds `notes#read`, and the caller holds
 * `notes#manage**`.
 */
class PodContextReplaceHttpTest : SempodsIntegrationTest() {

  @Inject
  private lateinit var http: TestHttpClient

  @Inject
  private lateinit var webIdUriDeriver: WebIdUriDeriver

  @Inject
  private lateinit var podContextsDao: PodContextsDao

  private val objectMapper = ObjectMapper()

  @Test
  fun `a context made public is read without a credential, and a PUT without the flag makes it private again`() {
    val notes = notesContext()
    val visitor = mintScopedToken(notes.pod.name, listOf(PUBLIC_READ_SCOPE), webId = "https://id.test/visitor")
    assertEquals(NOWHERE, notes.readsAs(token = null), "the fixture starts private")
    assertEquals(NOWHERE, notes.readsAs(visitor))

    val opened = notes.put("""{"label":"Notes","public":true}""")
    assertEquals(200, opened.statusCode, opened.responseBody)
    assertTrue(isPublic(json(opened)), "the answer describes the context after the request")
    assertNull(opened.headers.get("ETag"), "a write carries no validator")
    assertTrue(isPublic(notes.description()))
    assertEquals(EVERYWHERE, notes.readsAs(token = null))
    assertEquals(EVERYWHERE, notes.readsAs(visitor))

    val closed = notes.put("""{"label":"Notes"}""")
    assertEquals(200, closed.statusCode, closed.responseBody)
    assertFalse(isPublic(notes.description()))
    assertEquals(NOWHERE, notes.readsAs(token = null), "from the next request on")
    assertEquals(NOWHERE, notes.readsAs(visitor))
  }

  @Test
  fun `a replacement clears what it leaves out, and keeps the statements and the grants`() {
    val notes = notesContext()
    val before = notes.row()
    assertEquals(EVERYWHERE, notes.readsAs(notes.bob), "Bob reads through his grant")

    val unlabelled = notes.put("""{"public":false}""")
    assertEquals(200, unlabelled.statusCode, unlabelled.responseBody)
    assertTrue(json(unlabelled).path(RDFS_LABEL).isMissingNode, unlabelled.responseBody)
    assertTrue(notes.description().path(RDFS_LABEL).isMissingNode)

    assertEquals(200, notes.put("""{"label":"Notes","description":"Shared notes"}""").statusCode)
    val bodyless = notes.put(body = null)
    assertEquals(200, bodyless.statusCode, bodyless.responseBody)
    assertTrue(json(bodyless).path(RDFS_LABEL).isMissingNode, bodyless.responseBody)
    assertTrue(json(bodyless).path(DESCRIPTION).isMissingNode, bodyless.responseBody)
    assertFalse(isPublic(json(bodyless)))

    assertEquals(before.copy(label = null), notes.row(), "the same row, created when it was and by whom")
    assertEquals(EVERYWHERE, notes.readsAs(notes.bob), "the statement and Bob's grant stay")
  }

  @Test
  fun `If-None-Match star creates only`() {
    val notes = notesContext()
    val before = notes.row()

    val existing = notes.put("""{"public":true}""", conditions = mapOf("If-None-Match" to "*"))
    assertEquals(412, existing.statusCode, existing.responseBody)
    assertEquals(before, notes.row(), "nothing changes")

    val archive = notes.put("""{"label":"Archive"}""", path = "notes/archive", conditions = mapOf("If-None-Match" to "*"))
    assertEquals(201, archive.statusCode, archive.responseBody)
    assertEquals("Archive", notes.row("notes/archive").label)
  }

  @Test
  fun `If-Match names the representation it was read from, and holds only while that is current`() {
    val notes = notesContext()
    val read = notes.descriptionResponse()
    val tag = checkNotNull(read.headers.get("ETag")) { "a registry read carries a validator" }

    val renamed = notes.put("""{"label":"Renamed"}""", conditions = mapOf("If-Match" to tag))
    assertEquals(200, renamed.statusCode, renamed.responseBody)

    val stale = notes.put("""{"label":"Stale"}""", conditions = mapOf("If-Match" to tag))
    assertEquals(412, stale.statusCode, "the label changed after the read: ${stale.responseBody}")
    assertEquals("Renamed", notes.row().label)

    val current = checkNotNull(notes.descriptionResponse().headers.get("ETag"))
    assertNotEquals(tag, current)
    val otherRepresentation = notes.put("""{"label":"Quads"}""", accept = N_QUADS, conditions = mapOf("If-Match" to current))
    assertEquals(412, otherRepresentation.statusCode, "the tag belongs to the JSON-LD representation")
    val weak = notes.put("""{"label":"Weak"}""", conditions = mapOf("If-Match" to "W/$current"))
    assertEquals(412, weak.statusCode, "If-Match compares strongly")
    val transitional = notes.put("""{"label":"Envelope"}""", accept = "application/json", conditions = mapOf("If-Match" to current))
    assertEquals(412, transitional.statusCode, "the transitional envelope has no validator for a tag to match")
    assertEquals("Renamed", notes.row().label)

    val listed = notes.put("""{"label":"Listed"}""", conditions = mapOf("If-Match" to "\"gone\", $current"))
    assertEquals(200, listed.statusCode, "one tag of the list matches: ${listed.responseBody}")
    // Jetty's `GzipHandler` serves a compressed read under the tag with `--gzip` appended.
    val compressed = checkNotNull(notes.descriptionResponse().headers.get("ETag")).replace(Regex("\"$"), "--gzip\"")
    val fromCompressedRead = notes.put("""{"label":"Compressed"}""", conditions = mapOf("If-Match" to compressed))
    assertEquals(200, fromCompressedRead.statusCode, "$compressed: ${fromCompressedRead.responseBody}")
    val quadsTag = checkNotNull(notes.descriptionResponse(N_QUADS).headers.get("ETag"))
    val quads = notes.put("""{"label":"Quads"}""", accept = N_QUADS, conditions = mapOf("If-Match" to quadsTag))
    assertEquals(200, quads.statusCode, quads.responseBody)
    assertEquals("Quads", notes.row().label)
  }

  @Test
  fun `If-Match star replaces only`() {
    val notes = notesContext()

    val existing = notes.put("""{"label":"Notes","public":true}""", conditions = mapOf("If-Match" to "*"))
    assertEquals(200, existing.statusCode, existing.responseBody)
    assertTrue(notes.row().isPublic)

    val absent = notes.put("""{"label":"Archive"}""", path = "notes/archive", conditions = mapOf("If-Match" to "*"))
    assertEquals(412, absent.statusCode, absent.responseBody)
    assertNull(notes.rowOrNull("notes/archive"), "nothing is created")

    val tagged = notes.put("""{"label":"Archive"}""", path = "notes/archive", conditions = mapOf("If-Match" to "\"any\""))
    assertEquals(412, tagged.statusCode, tagged.responseBody)
    assertNull(notes.rowOrNull("notes/archive"))
  }

  @Test
  fun `a caller whose manage does not reach the context is refused alike, whether it exists and whatever it conditions`() {
    val notes = notesContext()
    val before = notes.row()

    for (path in listOf("notes", "notes/archive")) {
      for (conditions in listOf(emptyMap(), mapOf("If-Match" to "*"), mapOf("If-None-Match" to "*"), mapOf("If-Match" to "not a tag"))) {
        val refused = notes.put("""{"public":true}""", path = path, token = notes.bob, conditions = conditions)
        assertEquals(403, refused.statusCode, "$path $conditions: ${refused.responseBody}")
      }
    }
    assertEquals(before, notes.row())
    assertNull(notes.rowOrNull("notes/archive"))

    // The condition is read once the caller may manage the context, so only then is a malformed one
    // an error of its own.
    val malformed = notes.put("""{"public":true}""", conditions = mapOf("If-Match" to "not a tag"))
    assertEquals(400, malformed.statusCode, malformed.responseBody)
    assertEquals(before, notes.row())
  }

  @Test
  fun `a context whose name the creation rules refuse is still replaced`() {
    // `SPS-CTX-014`: a type root is provisioned, never created on this route, and a rule about
    // names applies to creation only.
    val notes = notesContext()
    val root = contextUri(notes.pod.name, "apps/example")
    podContextsDao.create(podId = checkNotNull(notes.pod.id), contextUri = root, label = null, description = null, createdBy = "test")
    val owner = mintNamespaceManagerToken(notes.pod.name, notes.ownerWebId)

    val replaced = notes.put("""{"label":"Example"}""", path = "apps/example", token = owner)
    assertEquals(200, replaced.statusCode, replaced.responseBody)
    assertEquals("Example", notes.row("apps/example").label)
    assertEquals(400, notes.put("{}", path = "apps/other", token = owner).statusCode, "creating one is still refused")
  }

  // ── Fixture ─────────────────────────────────────────────────────────────────

  private inner class Notes(
    val pod: PodDbo,
    val ownerWebId: String,
    val event: URI,
    val name: String,
    /** `notes#manage**`, delegated by the owner. */
    val manager: String,
    /** `notes#read`, and nothing else. */
    val bob: String,
  ) {

    fun put(
      body: String?,
      path: String = "notes",
      accept: String = JSON_LD,
      token: String = manager,
      conditions: Map<String, String> = emptyMap(),
    ): TestHttpResponse {
      val request = http.preparePut(contextUri(pod.name, path))
        .addHeader("Content-Type", "application/json")
        .addHeader("Accept", accept)
        .addHeader("Authorization", "Bearer $token")
      conditions.forEach { (name, value) -> request.addHeader(name, value) }
      body?.let { request.setBody(it) }
      return request.execute()
    }

    fun descriptionResponse(accept: String = JSON_LD): TestHttpResponse {
      val response = http.prepareGet(contextUri(pod.name, "notes"))
        .addHeader("Accept", accept)
        .addHeader("Authorization", "Bearer $manager")
        .execute()
      assertEquals(200, response.statusCode, response.responseBody)
      return response
    }

    fun description(): JsonNode = json(descriptionResponse())

    fun rowOrNull(path: String = "notes"): PodContextDbo? =
      podContextsDao.fetchByContextUri(podId = checkNotNull(pod.id), contextUri = contextUri(pod.name, path))

    fun row(path: String = "notes"): PodContextDbo = assertNotNull(rowOrNull(path), path)

    /** Whether [token], or no credential at all, reads the statement in `notes` on each read path. */
    fun readsAs(token: String?): Map<String, Boolean> = mapOf(
      "data route" to (dataRead(token).statusCode == 200),
      "SPARQL" to (name in sparql(token).responseBody),
      "MCP" to (name in mcp(token)),
    )

    private fun dataRead(token: String?): TestHttpResponse =
      http.followingRedirects.prepareGet(event.toString())
        .addHeader("Accept", JSON_LD)
        .apply { token?.let { addHeader("Authorization", "Bearer $it") } }
        .execute()

    private fun sparql(token: String?): TestHttpResponse =
      http.preparePost("${podBase(pod.name)}/_system/sparql/query")
        .addHeader("Content-Type", "application/sparql-query")
        .addHeader("Accept", N_QUADS)
        .apply { token?.let { addHeader("Authorization", "Bearer $it") } }
        .setBody("CONSTRUCT { ?s ?p ?o } WHERE { ?s ?p ?o }")
        .execute()

    private fun mcp(token: String?): String {
      val call = mapOf(
        "jsonrpc" to "2.0",
        "id" to 1,
        "method" to "tools/call",
        "params" to mapOf("name" to "get_resource", "arguments" to mapOf("resource_iri" to event.toString())),
      )
      return http.preparePost("${podBase(pod.name)}/_system/mcp")
        .addHeader("Content-Type", "application/json")
        .apply { token?.let { addHeader("Authorization", "Bearer $it") } }
        .setBody(objectMapper.writeValueAsString(call))
        .execute()
        .responseBody
    }
  }

  private fun notesContext(): Notes {
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val ownerWebId = webIdUriDeriver.deriveFromEmail(checkNotNull(ownerUser.email))
    val notes = contextUri(pod.name, "notes")
    val manager = mintScopedToken(pod.name, listOf("$notes#manage**"), webId = ownerWebId)
    val fixture = Notes(
      pod = pod,
      ownerWebId = ownerWebId,
      event = sempodsTestFactory.eventUri(pod.name),
      name = "note-${TestUtil.randomId()}",
      manager = manager,
      bob = mintScopedToken(pod.name, listOf("$notes#read"), webId = "https://id.test/bob"),
    )
    assertEquals(201, fixture.put("""{"label":"Notes"}""").statusCode)
    sempodsTestFactory.seedEvent(pod = pod.name, eventUri = fixture.event, context = URI(notes), name = fixture.name)
    return fixture
  }

  private fun podBase(podName: String) = "${SempodsModule.config.apiBaseUrl}$podName"

  /** The context IRI, which is also the route that manages it (`SPS-CTX-005`). */
  private fun contextUri(podName: String, path: String) = "${podBase(podName)}/${SempodsUriBuilder.CONTEXT_PATH_PREFIX}$path"

  private fun json(response: TestHttpResponse): JsonNode = objectMapper.readTree(response.responseBody)

  private fun isPublic(description: JsonNode): Boolean = description.path(SempodsVocabulary.PUBLIC).single().path("@value").asBoolean()

  private companion object {
    const val JSON_LD = "application/ld+json"
    const val N_QUADS = "application/n-quads"
    const val RDFS_LABEL = "http://www.w3.org/2000/01/rdf-schema#label"
    const val DESCRIPTION = "http://purl.org/dc/terms/description"

    val EVERYWHERE = mapOf("data route" to true, "SPARQL" to true, "MCP" to true)
    val NOWHERE = mapOf("data route" to false, "SPARQL" to false, "MCP" to false)
  }
}
