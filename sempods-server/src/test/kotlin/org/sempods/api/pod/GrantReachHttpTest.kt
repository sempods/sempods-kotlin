package org.sempods.api.pod

import com.google.inject.Inject
import org.junit.jupiter.api.Test
import org.sempods.SempodsIntegrationTest
import org.sempods.SempodsModule
import org.sempods.commons.okhttp.TestHttpClient
import org.sempods.commons.okhttp.TestHttpResponse
import org.sempods.commons.tests.TestUtil.randomId
import org.sempods.pods.mongo.persist.PodDbo
import java.net.URI
import java.net.URLEncoder
import kotlin.test.assertEquals

/**
 * How far each of the five permissions reaches, over HTTP (`SPS-GRANT-007`): `read` and `write` their
 * one context, `read**`, `write**` and `manage**` its subtree, contexts registered later included.
 * What each allows there is [IndependentGrantsHttpTest].
 */
class GrantReachHttpTest : SempodsIntegrationTest() {

  @Inject
  private lateinit var http: TestHttpClient

  @Test
  fun `a manage grant creates and deletes below its anchor, and reads and writes nothing there`() {
    val pod = sempodsTestFactory.newPod()
    val root = context(pod, "apps/notes")
    val child = context(pod, "apps/notes/events")
    val event = sempodsTestFactory.seedEvent(pod = pod.name, context = URI(child), name = "event-${randomId()}")
    val manager = mintDelegatedToken(pod.name, listOf("$root#manage**"), webId = person())

    assertEquals(404, read(event, manager).statusCode, "a manager does not learn the event exists")
    assertEquals(403, write(pod, child, manager).statusCode)
    assertEquals(403, write(pod, root, manager).statusCode)
    assertEquals(200, description(pod, "apps/notes/events", manager).statusCode, "the context it manages is visible to it")

    assertEquals(201, contextChange(pod, "apps/notes/events/2026", manager, create = true).statusCode)
    assertEquals(204, contextChange(pod, "apps/notes/events/2026", manager, create = false).statusCode)
    assertEquals(403, contextChange(pod, "apps/other", manager, create = true).statusCode, "beside its anchor it manages nothing")
  }

  @Test
  fun `write** reaches a context registered after the grant, and write reaches no child`() {
    val pod = sempodsTestFactory.newPod()
    val root = context(pod, "notes")
    val subtree = mintScopedToken(pod.name, listOf("$root#write**"), webId = person())
    val single = mintScopedToken(pod.name, listOf("$root#write"), webId = person())
    val later = context(pod, "notes/2026")

    val written = write(pod, later, subtree)
    assertEquals(201, written.statusCode, written.responseBody)
    assertEquals(403, write(pod, later, single).statusCode, "a plain write reaches its own context alone")
    assertEquals(201, write(pod, root, single).statusCode)

    val event = sempodsTestFactory.seedEvent(pod = pod.name, context = URI(later), name = "event-${randomId()}")
    assertEquals(404, read(event, subtree).statusCode, "write** reads nothing")
  }

  @Test
  fun `read** reads the subtree and writes none of it, and read reaches no child`() {
    val pod = sempodsTestFactory.newPod()
    val root = context(pod, "diary")
    val child = context(pod, "diary/2026")
    val event = sempodsTestFactory.seedEvent(pod = pod.name, context = URI(child), name = "event-${randomId()}")
    val subtree = mintScopedToken(pod.name, listOf("$root#read**"), webId = person())
    val single = mintScopedToken(pod.name, listOf("$root#read"), webId = person())

    assertEquals(200, read(event, subtree).statusCode)
    assertEquals(403, write(pod, child, subtree).statusCode)
    assertEquals(403, write(pod, root, subtree).statusCode)
    assertEquals(404, read(event, single).statusCode, "a plain read reaches its own context alone")
  }

  @Test
  fun `a subtree grant stops at a sibling whose path begins alike`() {
    val pod = sempodsTestFactory.newPod()
    val family = context(pod, "family")
    val archive = context(pod, "family-archive")
    val event = sempodsTestFactory.seedEvent(pod = pod.name, context = URI(archive), name = "event-${randomId()}")
    val token = mintDelegatedToken(pod.name, listOf("$family#read**", "$family#write**", "$family#manage**"), webId = person())

    assertEquals(404, read(event, token).statusCode)
    assertEquals(403, write(pod, archive, token).statusCode)
    assertEquals(403, contextChange(pod, "family-archive/2026", token, create = true).statusCode)
  }

  @Test
  fun `read** on the namespace reads every context, one registered later included, and does nothing else`() {
    val pod = sempodsTestFactory.newPod()
    val notes = context(pod, "notes")
    val token = mintScopedToken(pod.name, listOf("${notes.removeSuffix("/notes")}#read**"), webId = person())
    val recipes = context(pod, "recipes")

    for (context in listOf(notes, recipes)) {
      val event = sempodsTestFactory.seedEvent(pod = pod.name, context = URI(context), name = "event-${randomId()}")
      assertEquals(200, read(event, token).statusCode, context)
      assertEquals(403, write(pod, context, token).statusCode, context)
    }
    assertEquals(403, contextChange(pod, "recipes/2026", token, create = true).statusCode)
  }

  private fun context(pod: PodDbo, path: String): String {
    val uri = sempodsUriBuilder.buildContext(pod.name, path)
    podFacade.createContext(podName = pod.name, contextUri = uri, public = false, label = null, description = null)
    return uri.toString()
  }

  private fun person() = "https://id.test/${randomId()}"

  private fun read(resource: URI, token: String): TestHttpResponse =
    http.followingRedirects.prepareGet(resource.toString())
      .addHeader("Accept", "application/n-quads")
      .addHeader("Authorization", "Bearer $token")
      .execute()

  private fun write(pod: PodDbo, context: String, token: String): TestHttpResponse {
    val event = sempodsTestFactory.eventUri(pod.name)
    return http.preparePut("$event?context=${URLEncoder.encode(context, Charsets.UTF_8)}")
      .addHeader("Content-Type", "application/n-quads")
      .addHeader("Authorization", "Bearer $token")
      .setBody("<$event> <http://www.w3.org/1999/02/22-rdf-syntax-ns#type> <https://schema.org/Event> <$context> .")
      .execute()
  }

  private fun description(pod: PodDbo, path: String, token: String): TestHttpResponse =
    http.prepareGet("${SempodsModule.config.apiBaseUrl}${pod.name}/_system/contexts/$path")
      .addHeader("Accept", "application/ld+json")
      .addHeader("Authorization", "Bearer $token")
      .execute()

  private fun contextChange(pod: PodDbo, path: String, token: String, create: Boolean): TestHttpResponse {
    val url = "${SempodsModule.config.apiBaseUrl}${pod.name}/_system/contexts/$path"
    val request = if (create) {
      http.preparePut(url).addHeader("Content-Type", "application/json").setBody("{}")
    } else {
      http.prepareDelete(url)
    }
    return request.addHeader("Authorization", "Bearer $token").execute()
  }
}
