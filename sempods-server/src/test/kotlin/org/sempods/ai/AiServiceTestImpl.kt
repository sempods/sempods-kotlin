package org.sempods.ai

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

  override fun generateStructuredOutput(request: AiStructuredOutputRequest): AiStructuredOutputResponse =
    answer.generateStructuredOutput(request)
}
