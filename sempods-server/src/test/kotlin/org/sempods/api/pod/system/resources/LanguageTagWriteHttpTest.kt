package org.sempods.api.pod.system.resources

import com.google.inject.Inject
import org.junit.jupiter.api.Test
import org.sempods.SempodsIntegrationTest
import org.sempods.SempodsModule
import org.sempods.commons.okhttp.TestHttpClient
import org.sempods.commons.okhttp.TestHttpResponse
import org.eclipse.rdf4j.model.impl.SimpleValueFactory
import org.sempods.pods.write
import org.sempods.pods.contexts.persist.PodContextsDao
import org.sempods.pods.store.spi.GraphChange
import org.sempods.pods.mongo.persist.PodDbo
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A literal whose language tag a pod does not store answers `400` naming the tag, in every
 * write that adds statements: resource `PUT` and `PATCH`, slot `PUT` and `POST`. The rule is
 * [org.sempods.pods.ResourceBoundary.languageTagRejectionReason]. In a JSON-LD body the JSON-LD
 * processor applies the same rule and names it in its own words.
 */
class LanguageTagWriteHttpTest : SempodsIntegrationTest() {

  @Inject
  private lateinit var http: TestHttpClient

  @Inject
  private lateinit var podContextsDao: PodContextsDao

  private val api get() = SempodsModule.config.apiBaseUrl

  private val schemaName = "https://schema.org/name"

  private fun registerContext(pod: PodDbo, path: String): URI {
    val uri = sempodsUriBuilder.buildContext(pod.name, path)
    podContextsDao.create(
      podId = checkNotNull(pod.id),
      contextUri = uri.toString(),
      label = null,
      description = null,
      createdBy = "test",
    )
    return uri
  }

  private fun b64(iri: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(iri.toByteArray(StandardCharsets.UTF_8))

  private fun inContext(url: String, context: URI) = "$url?context=${URLEncoder.encode(context.toString(), StandardCharsets.UTF_8)}"

  private fun resourceUrl(pod: PodDbo, iri: String, context: URI) = inContext("$api${pod.name}/_system/resources/${b64(iri)}", context)

  private fun slotUrl(pod: PodDbo, subject: String, context: URI) =
    inContext("$api${pod.name}/_system/resources/${b64(subject)}/${b64(schemaName)}", context)

  private fun send(method: String, url: String, token: String, body: String, contentType: String = "application/ld+json") =
    http.prepare(method, url)
      .addHeader("Authorization", "Bearer $token")
      .addHeader("Content-Type", contentType)
      .setBody(body)
      .execute()

  private fun get(url: String, token: String) =
    http.prepareGet(url).addHeader("Accept", "application/ld+json").addHeader("Authorization", "Bearer $token").execute()

  private val schemaDescription = "https://schema.org/description"

  /**
   * The four writes that add a literal in [tag] to [subject], which holds a note. The resource body
   * also carries a description in a well-formed tag, which the JSON-LD processor would keep.
   */
  private fun additions(pod: PodDbo, subject: String, context: URI, token: String, tag: String): Map<String, TestHttpResponse> {
    val value = """{"@value":"a note","@language":"$tag"}"""
    val described = """"$schemaDescription":{"@value":"kept","@language":"en"}"""
    return mapOf(
      "PUT resource" to send("PUT", resourceUrl(pod, subject, context), token, """{"@id":"$subject","$schemaName":$value,$described}"""),
      "PUT resource, tag in @context" to send(
        "PUT", resourceUrl(pod, subject, context), token,
        """{"@context":{"@language":"$tag"},"@id":"$subject","$schemaName":"a note",$described}""",
      ),
      "PATCH resource" to send("PATCH", resourceUrl(pod, subject, context), token, """{"$schemaName":[$value]}""", "application/merge-patch+json"),
      "PUT slot" to send("PUT", slotUrl(pod, subject, context), token, "[$value]"),
      "POST slot" to send("POST", slotUrl(pod, subject, context), token, value),
    )
  }

  private fun putNote(pod: PodDbo, subject: String, context: URI, token: String, tag: String) =
    send("PUT", resourceUrl(pod, subject, context), token, """{"@id":"$subject","$schemaName":{"@value":"the note","@language":"$tag"}}""")

  @Test
  fun `every write with a language tag a pod does not store answers 400, and the resource stays as it was`() {
    val pod = sempodsTestFactory.newPod()
    val tasks = registerContext(pod, "tasks")
    val token = mintScopedToken(pod.name, listOf("$tasks#read", "$tasks#write"))
    val subject = "$api${pod.name}/notes/a"
    assertEquals(201, putNote(pod, subject, tasks, token, "en").statusCode)
    val before = get(resourceUrl(pod, subject, tasks), token).responseBody

    // `en-GB-oed` is one of the irregular tags BCP 47 keeps for compatibility, and Unicode folds `İ`
    // to an ASCII `i`. The last would end its term in SPARQL text, which a SPARQL 1.1 Protocol store
    // is written with.
    listOf("en_US", "abcdefghi", "en-", "en-GB-oed", "İt", "en) (0 <$subject> <$schemaName> <urn:held>").forEach { tag ->
      additions(pod, subject, tasks, token, tag).forEach { (label, response) ->
        assertEquals(400, response.statusCode, "$label @$tag: ${response.responseBody}")
        assertTrue(response.responseBody.contains("'$tag'"), "$label names the tag: ${response.responseBody}")
      }
    }
    // The N-Quads parser takes any tag of letters, digits and hyphens.
    // `en-ſx` too: after its first letter, the parser takes any Unicode letter.
    listOf("abcdefghi", "en-GB-oed", "en-ſx").forEach { tag ->
      val nquads = send("PUT", resourceUrl(pod, subject, tasks), token, "<$subject> <$schemaName> \"a note\"@$tag .\n", "application/n-quads")
      assertEquals(400, nquads.statusCode, "N-Quads @$tag: ${nquads.responseBody}")
      assertTrue(nquads.responseBody.contains("'$tag' is not a language tag a pod stores"), "N-Quads names the tag: ${nquads.responseBody}")
    }
    assertEquals(before, get(resourceUrl(pod, subject, tasks), token).responseBody)
  }

  @Test
  fun `a well-formed language tag still writes`() {
    val pod = sempodsTestFactory.newPod()
    val tasks = registerContext(pod, "tasks")
    val token = mintScopedToken(pod.name, listOf("$tasks#read", "$tasks#write"))

    // `en-0-abc` has an extension under a digit, which Java's `Locale` refuses and BCP 47 allows.
    listOf("de-CH-1996", "zh-min-nan", "x-private", "en-0-abc").forEachIndexed { i, tag ->
      val subject = "$api${pod.name}/notes/n$i"
      assertEquals(201, putNote(pod, subject, tasks, token, "en").statusCode)
      additions(pod, subject, tasks, token, tag).forEach { (label, response) ->
        assertTrue(response.statusCode in 200..299, "$label @$tag: ${response.statusCode} ${response.responseBody}")
      }
      // A merge patch of another property reads the tag back through JSON-LD.
      val patched = send("PATCH", resourceUrl(pod, subject, tasks), token, """{"$schemaDescription":"changed"}""", "application/merge-patch+json")
      assertTrue(patched.statusCode in 200..299, "PATCH beside @$tag: ${patched.statusCode} ${patched.responseBody}")
      assertTrue(get(resourceUrl(pod, subject, tasks), token).responseBody.contains(tag), "@$tag was stored and kept")

      val nquadsSubject = "$api${pod.name}/notes/q$i"
      val nquads = send("PUT", resourceUrl(pod, nquadsSubject, tasks), token, "<$nquadsSubject> <$schemaName> \"a note\"@$tag .\n", "application/n-quads")
      assertEquals(201, nquads.statusCode, "N-Quads @$tag: ${nquads.responseBody}")
    }
  }

  @Test
  fun `a slot value that names a blank language tag answers 400, and one that sets it to null writes a plain literal`() {
    val pod = sempodsTestFactory.newPod()
    val tasks = registerContext(pod, "tasks")
    val token = mintScopedToken(pod.name, listOf("$tasks#read", "$tasks#write"))
    val subject = "$api${pod.name}/notes/a"
    assertEquals(201, putNote(pod, subject, tasks, token, "en").statusCode)

    listOf("", " ").forEach { tag ->
      val value = """{"@value":"a note","@language":"$tag"}"""
      listOf("PUT" to "[$value]", "POST" to value).forEach { (method, body) ->
        val response = send(method, slotUrl(pod, subject, tasks), token, body)
        assertEquals(400, response.statusCode, "$method slot @'$tag': ${response.responseBody}")
        assertTrue(response.responseBody.contains("'$tag'"), "$method slot names the tag: ${response.responseBody}")
      }
    }
    val plain = send("PUT", slotUrl(pod, subject, tasks), token, """[{"@value":"plain","@language":null}]""")
    assertEquals(204, plain.statusCode, plain.responseBody)
    val read = get(slotUrl(pod, subject, tasks), token).responseBody
    assertTrue(read.contains("plain") && !read.contains("@language"), read)
  }

  @Test
  fun `a tag stored before the boundary answers a merge patch 400 naming it, and a PUT replaces it`() = withSetup {
    val pod = sempodsTestFactory.newPod()
    val tasks = registerContext(pod, "tasks")
    val token = mintScopedToken(pod.name, listOf("$tasks#read", "$tasks#write"))
    val subject = "$api${pod.name}/notes/a"
    // As 0.3 stored it from an N-Quads body, past what the server now checks.
    val values = SimpleValueFactory.getInstance()
    val legacy = values.createStatement(values.createIRI(subject), values.createIRI(schemaName), values.createLiteral("old", "abcdefghi"))
    checkNotNull(graphStores.real.forPod(sempodsTestFactory.ref(pod))).write(GraphChange.Delta(values.createIRI(tasks.toString()), listOf(legacy), emptyList()))

    val patched = send("PATCH", resourceUrl(pod, subject, tasks), token, """{"$schemaDescription":"changed"}""", "application/merge-patch+json")
    assertEquals(400, patched.statusCode, patched.responseBody)
    assertTrue(patched.responseBody.contains("'abcdefghi'"), "PATCH names the stored tag: ${patched.responseBody}")

    assertEquals(200, putNote(pod, subject, tasks, token, "en").statusCode)
    assertTrue(!get(resourceUrl(pod, subject, tasks), token).responseBody.contains("abcdefghi"), "the PUT replaced the stored tag")
  }
}
