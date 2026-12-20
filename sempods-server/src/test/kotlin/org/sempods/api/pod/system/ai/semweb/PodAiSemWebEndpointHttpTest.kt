package org.sempods.api.pod.system.ai.semweb

import com.google.inject.Inject
import org.junit.jupiter.api.Test
import org.sempods.SempodsIntegrationTest
import org.sempods.SempodsModule
import org.sempods.ai.AiService
import org.sempods.ai.AiStructuredOutputRequest
import org.sempods.ai.AiStructuredOutputResponse
import org.sempods.api.assertPodBearerChallenge
import org.sempods.commons.json.JsonMappers
import org.sempods.commons.okhttp.TestHttpClient
import org.sempods.commons.okhttp.TestHttpResponse
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Who reaches the AI routes, `{pod}/_system/ai/semweb/{text2model,model2model}`, and what they answer
 * with the provider's output. They take an app token of this pod and nothing else. The suite's
 * provider refuses every call; a test answers for its own requests through `aiService`.
 */
class PodAiSemWebEndpointHttpTest : SempodsIntegrationTest() {

  @Inject
  private lateinit var http: TestHttpClient

  private val routes = listOf("text2model", "model2model")

  private fun post(pod: String, route: String, authorization: String?, body: String = "{}"): TestHttpResponse =
    http.preparePost("${SempodsModule.config.apiBaseUrl}$pod/_system/ai/semweb/$route")
      .addHeader("Content-Type", "application/json")
      .apply { authorization?.let { addHeader("Authorization", it) } }
      .setBody(body)
      .execute()

  private val text2model = """
    {"content":{"text":"Morgen Auto zur Reparatur bringen","language":"de"},
     "target":{"shacl":{"syntax":"text/turtle","data":"@prefix sh: <http://www.w3.org/ns/shacl#> ."}}}
  """.trimIndent()

  private fun appToken(pod: String): String =
    mintScopedToken(pod, listOf("${sempodsTestFactory.publicContextUri(pod)}#read"))

  @Test
  fun `text2model answers the graph the provider returns`() = withSetup {
    val pod = sempodsTestFactory.newPod()
    val output = """{"@type":"https://schema.org/Action","https://schema.org/name":"Auto zur Reparatur bringen"}"""
    aiService.answerWith(
      object : AiService {
        override fun generateStructuredOutput(request: AiStructuredOutputRequest) =
          AiStructuredOutputResponse(model = "test-model", content = output, json = JsonMappers.default().readTree(output))
      },
    )

    val answer = post(pod.name, "text2model", "Bearer ${appToken(pod.name)}", text2model)

    assertEquals(200, answer.statusCode, answer.responseBody)
    val json = JsonMappers.default().readTree(answer.responseBody)
    assertEquals("ok", json["status"].asText())
    assertEquals("Auto zur Reparatur bringen", json["graph"]["@graph"][0]["https://schema.org/name"].asText())
  }

  @Test
  fun `a provider that fails is answered with ai_provider_error, without its message`() {
    val pod = sempodsTestFactory.newPod()

    val answer = post(pod.name, "text2model", "Bearer ${appToken(pod.name)}", text2model)

    assertEquals(500, answer.statusCode, answer.responseBody)
    assertTrue("ai_provider_error" in answer.responseBody, answer.responseBody)
    assertFalse("configures no AI provider" in answer.responseBody, answer.responseBody)
  }

  @Test
  fun `an app token of the pod gets through, and the request is judged on its body`() {
    val pod = sempodsTestFactory.newPod()
    val token = mintScopedToken(pod.name, listOf("${sempodsTestFactory.publicContextUri(pod.name)}#read"))

    for (route in routes) {
      val answer = post(pod.name, route, "Bearer $token")
      assertEquals(400, answer.statusCode, "$route: ${answer.responseBody}")
      assertTrue("missing_" in answer.responseBody, "$route: ${answer.responseBody}")
    }
  }

  @Test
  fun `no bearer or a rejected one is answered with the pod's bearer challenge`() {
    val pod = sempodsTestFactory.newPod()

    for (route in routes) {
      for (authorization in listOf(null, "Bearer not-a-real-jwt")) {
        assertPodBearerChallenge(post(pod.name, route, authorization), pod.name)
      }
    }
  }

  @Test
  fun `a token another pod issued is forbidden`() {
    val pod = sempodsTestFactory.newPod()
    val other = sempodsTestFactory.newPod()
    val foreign = mintScopedToken(other.name, listOf("${sempodsTestFactory.publicContextUri(other.name)}#read"))

    for (route in routes) {
      val answer = post(pod.name, route, "Bearer $foreign")
      assertEquals(403, answer.statusCode, "$route: ${answer.responseBody}")
      assertTrue(pod.name in answer.responseBody, "$route: ${answer.responseBody}")
    }
  }

  @Test
  fun `an authority for one named operation does not reach the routes`() {
    val pod = sempodsTestFactory.newPod()
    val manager = mintContextsManagerToken(pod.name, webId = pod.owner)

    for (route in routes) {
      val answer = post(pod.name, route, "Bearer $manager")
      assertEquals(403, answer.statusCode, "$route: ${answer.responseBody}")
      assertTrue("does not authorize this route" in answer.responseBody, "$route: ${answer.responseBody}")
    }
  }
}
