package org.sempods.ai

import org.sempods.commons.json.JsonMappers

/**
 * The [AiService] one `withSetup { }` block's requests reach: [real], which refuses every call,
 * until a test says otherwise through [answerWith].
 */
class AiServiceTestImpl(private val real: AiService) : AiService {

  @Volatile
  private var answer: AiService = real

  /** Lets [service] answer every call from now on. */
  fun answerWith(service: AiService) {
    answer = service
  }

  /** Answers every call with [json] as the provider's structured output, from the model [model]. */
  fun answerWith(json: String, model: String = "test-model") {
    val response = AiStructuredOutputResponse(model = model, content = json, json = JsonMappers.default().readTree(json))
    answerWith(
      object : AiService {
        override fun generateStructuredOutput(request: AiStructuredOutputRequest) = response
      },
    )
  }

  override fun generateStructuredOutput(request: AiStructuredOutputRequest): AiStructuredOutputResponse =
    answer.generateStructuredOutput(request)
}
