package org.sempods.pods.store

import com.google.inject.Binder
import com.google.inject.Provider
import org.sempods.commons.guice.GuiceAppTestProxy
import org.sempods.pods.store.impls.memory.InMemoryPodGraphStores
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.pods.store.spi.PodGraphStores
import org.sempods.spec.PodRef

/**
 * The [PodGraphStores] the suite binds: the real [InMemoryPodGraphStores], with a
 * [PodGraphStoresTestImpl] in front of it for the trace that asks for one.
 *
 * `FindService` re-binds the caller's trace on each adapter's thread, so the SPARQL find adapter
 * reaches the block's test implementation as the expander does.
 */
class PodGraphStoresObserver private constructor(
  real: PodGraphStores,
) : GuiceAppTestProxy<PodGraphStores>(
  type = PodGraphStores::class,
  globalDefaultBehavior = real,
) {

  /** Runs [block] with a fresh [PodGraphStoresTestImpl] answering this trace's reads. */
  fun <R> observeWithTestImpl(block: (delegate: PodGraphStoresTestImpl) -> R): R = observe(
    delegate = PodGraphStoresTestImpl(real = globalDefaultBehavior, stateful = true),
    useDelegateResult = true,
    block = block,
  )

  companion object {

    @JvmStatic
    fun bindTestProxy(binder: Binder) {
      val stores: Provider<InMemoryPodGraphStores> = binder.getProvider(InMemoryPodGraphStores::class.java)
      val observer = PodGraphStoresObserver(
        real = object : PodGraphStores {
          override fun forPod(pod: PodRef): PodGraphStore? = stores.get().forPod(pod)
          override fun create(pod: PodRef) = stores.get().create(pod)
          override fun drop(pod: PodRef) = stores.get().drop(pod)
        },
      )
      binder.bind(PodGraphStores::class.java).toInstance(observer.injectableProxy)
      binder.bind(PodGraphStoresObserver::class.java).toInstance(observer)
    }
  }
}
