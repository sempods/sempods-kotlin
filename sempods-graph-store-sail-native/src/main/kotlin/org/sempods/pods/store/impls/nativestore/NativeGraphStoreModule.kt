package org.sempods.pods.store.impls.nativestore

import com.google.inject.Provider
import org.sempods.commons.guice.BaseModule
import org.sempods.commons.lifecycle.ServiceLifecycle
import org.sempods.commons.lifecycle.StopAction
import org.sempods.commons.lifecycle.StopStage
import org.sempods.pods.store.spi.PodGraphStores

/**
 * Binds [PodGraphStores] to [NativeGraphStores] over [config]. The stores open as the injector is
 * built, so a data directory that refuses [config] fails the start, and close when the server stops,
 * after its requests and its async work.
 *
 * `SempodsModule` binds a store of its own, so a composition installs this one over it:
 *
 * ```kotlin
 * Guice.createInjector(Modules.override(SempodsModule()).with(NativeGraphStoreModule(config)))
 * ```
 */
data class NativeGraphStoreModule(private val config: NativeGraphStoreConfig) : BaseModule() {

  override fun configure() {
    val lifecycle = getProvider(ServiceLifecycle::class.java)
    bind<NativeGraphStores>().toProvider(
      Provider {
        NativeGraphStores(config).also { stores ->
          lifecycle.get().onStop(StopStage.RESOURCES, "native graph stores", StopAction { stores.close() })
        }
      },
    ).asEagerSingleton()
    bind<PodGraphStores>().to(NativeGraphStores::class.java)
  }
}
