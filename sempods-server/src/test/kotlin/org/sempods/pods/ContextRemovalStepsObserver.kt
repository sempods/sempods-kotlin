package org.sempods.pods

import com.google.inject.Binder
import com.google.inject.Provider
import org.sempods.commons.guice.GuiceAppTestProxy
import org.sempods.pods.contexts.persist.PodContextDbo

/**
 * The [ContextRemovalSteps] the suite binds: the real [DefaultContextRemovalSteps], with a
 * [ContextRemovalStepsTestImpl] in front of it for the trace that asks for one.
 */
internal class ContextRemovalStepsObserver private constructor(
  real: ContextRemovalSteps,
) : GuiceAppTestProxy<ContextRemovalSteps>(
  type = ContextRemovalSteps::class,
  globalDefaultBehavior = real,
) {

  /** Runs [block] with a fresh [ContextRemovalStepsTestImpl] running this trace's removals. */
  fun <R> observeWithTestImpl(block: (delegate: ContextRemovalStepsTestImpl) -> R): R = observe(
    delegate = ContextRemovalStepsTestImpl(real = globalDefaultBehavior),
    useDelegateResult = true,
    block = block,
  )

  companion object {

    @JvmStatic
    fun bindTestProxy(binder: Binder) {
      val steps: Provider<DefaultContextRemovalSteps> = binder.getProvider(DefaultContextRemovalSteps::class.java)
      val observer = ContextRemovalStepsObserver(
        real = object : ContextRemovalSteps {
          override fun revokeGrants(pod: HostedPod, row: PodContextDbo) = steps.get().revokeGrants(pod, row)
          override fun unassignMedia(pod: HostedPod, row: PodContextDbo) = steps.get().unassignMedia(pod, row)
          override fun dropStatements(pod: HostedPod, row: PodContextDbo) = steps.get().dropStatements(pod, row)
          override fun revokeLateGrants(pod: HostedPod, row: PodContextDbo) = steps.get().revokeLateGrants(pod, row)
          override fun deleteRow(row: PodContextDbo) = steps.get().deleteRow(row)
        },
      )
      binder.bind(ContextRemovalSteps::class.java).toInstance(observer.injectableProxy)
      binder.bind(ContextRemovalStepsObserver::class.java).toInstance(observer)
    }
  }
}
