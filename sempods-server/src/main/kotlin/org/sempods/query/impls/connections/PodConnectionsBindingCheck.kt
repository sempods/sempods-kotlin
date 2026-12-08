@file:Suppress("DEPRECATION")

package org.sempods.query.impls.connections

import com.google.inject.Inject
import com.google.inject.Injector
import com.google.inject.Key
import com.google.inject.spi.LinkedKeyBinding
import org.sempods.pods.store.impls.memory.InMemoryPodGraphStores
import org.sempods.pods.store.spi.PodGraphStores
import org.sempods.query.spi.PodConnections

/**
 * Fails the boot of a deployment that binds a [PodConnections] but leaves [PodGraphStores] at this
 * server's in-memory store: SPARQL and `find` would read that store, and the deployment's would go
 * unread. It reads bindings only, and goes together with [PodConnections].
 */
internal class PodConnectionsBindingCheck @Inject constructor(injector: Injector) {

  init {
    val legacy = injector.getExistingBinding(Key.get(PodConnections::class.java))
    val stores = injector.getBinding(PodGraphStores::class.java) as? LinkedKeyBinding<*>
    check(legacy == null || stores?.linkedKey != Key.get(InMemoryPodGraphStores::class.java)) {
      "A PodConnections is bound, but PodGraphStores still reads this server's in-memory store. " +
        "Bind PodGraphStores to PodConnectionsGraphStores or to a store of your own (docs/migration/0.4.md)."
    }
  }
}
