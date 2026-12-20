package org.sempods.ai

import com.google.inject.Binder
import org.sempods.commons.guice.GuiceAppTestProxy

/**
 * The [AiService] the suite binds: a provider that refuses every call, with an [AiServiceTestImpl]
 * in front of it for the trace that asks for one.
 *
 * `SempodsModule` binds the AI routes only for a configured `AI_PROVIDER`, and the suite configures
 * none. So nothing in the suite reaches a model: a test that needs an answer gives one through
 * [AiServiceTestImpl.answerWith].
 */
class AiServiceObserver private constructor(
  real: AiService,
) : GuiceAppTestProxy<AiService>(
  type = AiService::class,
  globalDefaultBehavior = real,
) {

  /** Runs [block] with a fresh [AiServiceTestImpl] answering this trace's requests. */
  fun <R> observeWithTestImpl(block: (delegate: AiServiceTestImpl) -> R): R = observe(
    delegate = AiServiceTestImpl(real = globalDefaultBehavior),
    useDelegateResult = true,
    block = block,
  )

  companion object {

    @JvmStatic
    fun bindTestProxy(binder: Binder) {
      val observer = AiServiceObserver(
        real = object : AiService {
          override fun generateStructuredOutput(request: AiStructuredOutputRequest): AiStructuredOutputResponse =
            throw AiServiceException("the test suite configures no AI provider")
        },
      )
      binder.bind(AiService::class.java).toInstance(observer.injectableProxy)
      binder.bind(AiServiceObserver::class.java).toInstance(observer)
    }
  }
}
