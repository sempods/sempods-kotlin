package org.sempods.api.pod

import com.google.inject.Inject
import org.eclipse.rdf4j.model.impl.LinkedHashModel
import org.eclipse.rdf4j.model.impl.SimpleValueFactory
import org.eclipse.rdf4j.model.util.Values
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.sempods.SempodsIntegrationTest
import org.sempods.SempodsModule
import org.sempods.commons.json.JsonMappers
import org.sempods.commons.okhttp.TestHttpClient
import org.sempods.commons.okhttp.TestHttpRequest
import org.sempods.commons.okhttp.TestHttpResponse
import org.sempods.commons.tests.TestUtil.randomId
import org.sempods.commons.utils.UriEncodingUtil.encodeUriToUrlSafeBase64
import org.sempods.pods.mongo.persist.PodDbo
import org.sempods.pods.seedResource
import org.sempods.pods.store.spi.GraphChange
import org.sempods.pods.write
import org.sempods.rdf.toIri
import java.net.URI
import java.net.URLEncoder
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * `read`, `write` and `manage**` each give their own right and no other (`SPS-GRANT-006`), on every
 * surface that answers for a context.
 *
 * [WRITE_ONLY] is the table of sempods-spec `examples/grants/cases.yaml`, section `write_only`.
 */
class IndependentGrantsHttpTest : SempodsIntegrationTest() {

  @Inject
  private lateinit var http: TestHttpClient

  private val objectMapper = JsonMappers.default()
  private val name = "https://schema.org/name"
  private val hasMember = "https://example.org/vocab/hasMember"

  @TestFactory
  fun `every combination of the three rights allows exactly what it names`(): List<DynamicTest> =
    listOf(
      setOf(),
      setOf("read"),
      setOf("write"),
      setOf("manage"),
      setOf("read", "write"),
      setOf("read", "manage"),
      setOf("write", "manage"),
      setOf("read", "write", "manage"),
    ).map { rights -> dynamicTest(if (rights.isEmpty()) "a hidden context" else rights.joinToString(" and ")) { allowsExactly(rights) } }

  private fun allowsExactly(rights: Set<String>) {
    val pod = sempodsTestFactory.newPod()
    val inbox = context(pod, "inbox")
    // Read access elsewhere, so that a bearer without a right on `inbox` still is one.
    val elsewhere = context(pod, "elsewhere")
    val secret = "secret${randomId()}"
    val resource = seed(pod, secret, inbox)
    val grants = rights.map { "$inbox#${if (it == "manage") "manage**" else it}" } + "$elsewhere#read"
    val token = mintDelegatedToken(pod.name, grants, webId = person())
    val reads = "read" in rights
    val writes = "write" in rights
    val manages = "manage" in rights

    val got = lod("GET", resource, token)
    assertEquals(if (reads) 200 else 404, got.statusCode, "GET: ${got.responseBody}")
    assertEquals(reads, secret in construct(pod, token), "SPARQL")
    assertEquals(reads, resource in find(pod, secret, token), "Find")

    val put = write(pod, inbox, token)
    assertEquals(if (writes) 201 else 403, put.statusCode, "PUT: ${put.responseBody}")
    val uploaded = upload(pod, inbox, token)
    assertEquals(if (writes) 201 else 403, uploaded.statusCode, "media upload: ${uploaded.responseBody}")
    val someonesMedia = upload(pod, inbox, mintScopedToken(pod.name, listOf("$inbox#write"), webId = person()))
    for (media in listOfNotNull(someonesMedia, uploaded.takeIf { writes })) {
      val content = "${base(pod)}/_system/media/${objectMapper.readTree(media.responseBody).path("id").asString()}/content"
      val answer = http.followingRedirects.prepareGet(content).bearer(token).execute()
      assertEquals(if (reads) 200 else 404, answer.statusCode, "media content, the caller's own upload included (`SPS-MEDIA-009`)")
    }

    val child = http.preparePut("$inbox/child").bearer(token).addHeader("Content-Type", "application/json").setBody("{}").execute()
    assertEquals(if (manages) 201 else 403, child.statusCode, "creating a context below: ${child.responseBody}")

    // `SPS-CTX-024`, `SPS-CTX-034`: any right shows the context, with that right alone.
    assertEquals(rights.takeIf { it.isNotEmpty() }, permissions(pod, token)[inbox])
    val description = http.prepareGet(inbox).addHeader("Accept", "application/ld+json").bearer(token).execute()
    assertEquals(if (rights.isEmpty()) 404 else 200, description.statusCode, description.responseBody)
    assertFalse(secret in description.responseBody, "a description holds none of the context's statements")
  }

  /** One row of the spec's table: where `R` is [stored], and what a holder of `inbox#write` alone is answered. */
  private class Row(
    val request: String,
    val stored: String?,
    val status: Set<Int>,
    val location: Boolean = false,
    val outcome: String? = null,
  )

  @TestFactory
  fun `a caller holding write alone is answered for its own context, and learns no statement`(): List<DynamicTest> =
    WRITE_ONLY.map { row -> dynamicTest("${row.request}, stored in ${row.stored ?: "no context"}") { answersFor(row) } }

  private fun answersFor(row: Row) {
    val pod = sempodsTestFactory.newPod()
    val inbox = context(pod, "inbox")
    val notes = context(pod, "notes")
    val secret = "secret${randomId()}"
    val value = "${base(pod)}/users/v"
    val resource = when (row.stored) {
      null -> "${base(pod)}/things/${randomId()}"
      else -> seed(pod, secret, if (row.stored == "inbox") inbox else notes, member = value)
    }
    val token = mintScopedToken(pod.name, listOf("$inbox#write"), webId = person())
    val slot = "${base(pod)}/_system/resources/${b64(resource)}/${b64(hasMember)}"
    val at = "?context=${enc(inbox)}"
    fun putResource(vararg condition: Pair<String, String>) = lod("PUT", resource + at, token, """{"@id":"$resource","$name":"written"}""", *condition)

    val answer = when (row.request) {
      "PUT R" -> putResource()
      "PUT R with If-None-Match: *" -> putResource("If-None-Match" to "*")
      "PUT R with If-Match: *" -> putResource("If-Match" to "*")
      "DELETE R" -> lod("DELETE", resource + at, token)
      "POST V to its slot" -> lod("POST", slot + at, token, """{"@id":"$value"}""")
      "DELETE the slot of V" -> lod("DELETE", slot + at, token)
      "DELETE the edge V" -> lod("DELETE", "$slot/${b64(value)}$at", token)
      "GET R" -> lod("GET", resource, token)
      "GET the slot of V" -> lod("GET", slot, token)
      "GET the description of inbox" -> lod("GET", inbox, token)
      else -> error("no request for '${row.request}'")
    }

    assertTrue(answer.statusCode in row.status, "${answer.statusCode}: ${answer.responseBody}")
    if (row.location) assertNotNull(answer.getHeader("Location"), "a creation names what it created")
    row.outcome?.let {
      assertEquals(it, objectMapper.readTree(answer.responseBody).path("outcome").asString())
      assertNotNull(answer.getHeader("ETag"), "a slot write answers the slot's tag in its context")
    }
    // `SPS-GRANT-024`: neither the answer nor any read holds a statement of either context.
    assertFalse(secret in answer.responseBody || secret in answer.headers.toString(), answer.responseBody)
    assertFalse(row.stored == "notes" && notes in answer.responseBody, "nor is the hidden context named: ${answer.responseBody}")
    assertEquals(404, lod("GET", resource, token).statusCode)
    assertTrue(construct(pod, token).isBlank(), "a query succeeds, and finds nothing")
    assertFalse(resource in find(pod, secret, token))
  }

  @Test
  fun `a merge patch that fails on what is stored names the stored statement to a reader alone`() = withSetup {
    val pod = sempodsTestFactory.newPod()
    val inbox = context(pod, "inbox")
    val resource = "${base(pod)}/things/${randomId()}"
    // A language tag this server no longer writes: a merge patch reads it back, and is refused over it.
    val values = SimpleValueFactory.getInstance()
    val stored = values.createStatement(values.createIRI(resource), values.createIRI(name), values.createLiteral("old", "abcdefghi"))
    checkNotNull(graphStores.real.forPod(sempodsTestFactory.ref(pod))).write(GraphChange.Delta(Values.iri(inbox), listOf(stored), emptyList()))
    val writer = mintScopedToken(pod.name, listOf("$inbox#write"), webId = person())
    val editor = mintScopedToken(pod.name, listOf("$inbox#read", "$inbox#write"), webId = person())
    fun patch(token: String, body: String) =
      http.prepare("PATCH", "$resource?context=${enc(inbox)}").bearer(token)
        .addHeader("Content-Type", "application/merge-patch+json").setBody(body).execute()

    val described = """{"https://schema.org/description":"changed"}"""
    val toEditor = patch(editor, described)
    assertEquals(400, toEditor.statusCode, toEditor.responseBody)
    assertTrue("abcdefghi" in toEditor.responseBody, toEditor.responseBody)
    val toWriter = patch(writer, described)
    assertEquals(400, toWriter.statusCode, toWriter.responseBody)
    assertFalse("abcdefghi" in toWriter.responseBody, "`SPS-GRANT-024`: ${toWriter.responseBody}")

    // Wrong in itself: the caller hears what, since the text is theirs.
    val malformed = patch(writer, """{"$name":{"@value":"x","@language":"not_a_tag"}}""")
    assertEquals(400, malformed.statusCode)
    assertTrue("not_a_tag" in malformed.responseBody, malformed.responseBody)

    // A patch that merges needs no read right.
    assertEquals(204, patch(writer, """{"$name":"replaced"}""").statusCode)
    assertTrue("replaced" in lod("GET", resource, editor).responseBody)
  }

  private fun context(pod: PodDbo, path: String): String {
    val uri = sempodsUriBuilder.buildContext(pod.name, path)
    podFacade.createContext(podName = pod.name, contextUri = uri, public = false, label = null, description = null)
    return uri.toString()
  }

  /** A resource named [secret] in [context], with [member] in its `hasMember` slot. */
  private fun seed(pod: PodDbo, secret: String, context: String, member: String = "${base(pod)}/users/$secret"): String {
    val resource = URI("${base(pod)}/things/${randomId()}")
    val model = LinkedHashModel()
    model.add(resource.toIri(), Values.iri(name), Values.literal(secret), Values.iri(context))
    model.add(resource.toIri(), Values.iri(hasMember), Values.iri(member), Values.iri(context))
    podFacade.seedResource(pod = sempodsTestFactory.ref(pod), resourceUri = resource, model = model)
    return resource.toString()
  }

  private fun person() = "https://id.test/${randomId()}"

  private fun base(pod: PodDbo) = "${SempodsModule.config.apiBaseUrl}${pod.name}"

  private fun b64(iri: String) = encodeUriToUrlSafeBase64(URI(iri))

  private fun TestHttpRequest.bearer(token: String) = addHeader("Authorization", "Bearer $token")

  private fun lod(method: String, url: String, token: String, body: String? = null, vararg headers: Pair<String, String>): TestHttpResponse =
    http.prepare(method, url)
      .bearer(token)
      .apply { if (method == "GET") addHeader("Accept", "application/ld+json") }
      .apply { headers.forEach { (header, value) -> addHeader(header, value) } }
      .apply { body?.let { addHeader("Content-Type", "application/ld+json").setBody(it) } }
      .execute()

  private fun write(pod: PodDbo, context: String, token: String): TestHttpResponse {
    val resource = "${base(pod)}/things/${randomId()}"
    return lod("PUT", "$resource?context=${enc(context)}", token, """{"@id":"$resource","$name":"written"}""")
  }

  private fun upload(pod: PodDbo, context: String, token: String): TestHttpResponse =
    http.preparePost("${base(pod)}/_system/media?context=${enc(context)}")
      .addHeader("Content-Type", "image/png").bearer(token).setBody("bytes-${randomId()}").execute()

  private fun construct(pod: PodDbo, token: String): String {
    val answer = http.preparePost("${base(pod)}/_system/sparql/query")
      .addHeader("Content-Type", "application/sparql-query")
      .addHeader("Accept", "application/n-quads")
      .bearer(token)
      .setBody("CONSTRUCT { ?s ?p ?o } WHERE { ?s ?p ?o }")
      .execute()
    assertEquals(200, answer.statusCode, answer.responseBody)
    return answer.responseBody
  }

  private fun find(pod: PodDbo, text: String, token: String): String {
    val answer = http.prepareGet("${base(pod)}/_system/find").addQueryParam("text", text).bearer(token).execute()
    assertEquals(200, answer.statusCode, answer.responseBody)
    return answer.responseBody
  }

  /** The catalogue's rights per context. */
  private fun permissions(pod: PodDbo, token: String): Map<String, Set<String>> {
    val answer = http.prepareGet("${base(pod)}/_system/contexts").addHeader("Accept", "application/json").bearer(token).execute()
    assertEquals(200, answer.statusCode, answer.responseBody)
    return objectMapper.readTree(answer.responseBody).path("contexts").associate { entry ->
      entry.path("context_iri").asString() to entry.path("permissions").mapTo(mutableSetOf()) { it.asString() }
    }
  }

  private companion object {
    val WRITE_ONLY = listOf(
      Row("PUT R", null, setOf(201), location = true),
      Row("PUT R", "inbox", setOf(200, 204)),
      Row("PUT R", "notes", setOf(201), location = true),
      Row("PUT R with If-None-Match: *", "inbox", setOf(412)),
      Row("PUT R with If-None-Match: *", "notes", setOf(201), location = true),
      Row("PUT R with If-Match: *", "inbox", setOf(200, 204)),
      Row("PUT R with If-Match: *", "notes", setOf(412)),
      Row("DELETE R", "inbox", setOf(204)),
      Row("DELETE R", "notes", setOf(404)),
      Row("POST V to its slot", null, setOf(201), location = true, outcome = "created"),
      Row("POST V to its slot", "inbox", setOf(200), outcome = "already_present"),
      Row("DELETE the slot of V", "inbox", setOf(200), outcome = "cleared"),
      Row("DELETE the slot of V", "notes", setOf(200), outcome = "already_empty"),
      Row("DELETE the edge V", "inbox", setOf(200), outcome = "removed"),
      Row("DELETE the edge V", "notes", setOf(200), outcome = "already_absent"),
      Row("GET R", "inbox", setOf(404)),
      Row("GET the slot of V", "inbox", setOf(404)),
      Row("GET the description of inbox", "inbox", setOf(200)),
    )
  }
}
