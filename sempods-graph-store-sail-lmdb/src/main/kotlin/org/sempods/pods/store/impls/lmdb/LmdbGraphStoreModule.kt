package org.sempods.pods.store.impls.lmdb

import com.google.inject.Provider
import org.sempods.commons.guice.BaseModule
import org.sempods.commons.lifecycle.AsyncWork
import org.sempods.commons.lifecycle.ServiceLifecycle
import org.sempods.commons.lifecycle.StopStage
import org.sempods.pods.store.spi.PodGraphStores

/**
 * Binds [PodGraphStores] to [LmdbGraphStores] over [config]. The stores open as the injector is
 * built, so a data directory that refuses [config] fails the start, and close when the server stops,
 * after its requests and its async work, within the time the lifecycle has left.
 *
 * `SempodsModule` binds a store of its own, so a composition installs this one over it with
 * `Modules.override`. The module's README shows it.
 */
data class LmdbGraphStoreModule(private val config: LmdbGraphStoreConfig) : BaseModule() {

  override fun configure() {
    val lifecycle = getProvider(ServiceLifecycle::class.java)
    val work = getProvider(AsyncWork::class.java)
    bind<LmdbGraphStores>().toProvider(
      Provider {
        LmdbGraphStores(config, work.get()).also { stores ->
          lifecycle.get().onStop(StopStage.RESOURCES, "lmdb graph stores") { left -> stores.close(left) }
        }
      },
    ).asEagerSingleton()
    bind<PodGraphStores>().to(LmdbGraphStores::class.java)
  }
}
