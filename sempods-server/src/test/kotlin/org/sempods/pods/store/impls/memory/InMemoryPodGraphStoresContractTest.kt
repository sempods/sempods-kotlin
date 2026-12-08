package org.sempods.pods.store.impls.memory

import org.sempods.SempodsUriBuilder
import org.sempods.commons.tests.TestUtil.randomId
import org.sempods.commons.identity.WebIdUriDeriver
import org.sempods.pods.mongo.persist.PodDao
import org.sempods.pods.store.PodGraphStoresContractTest
import org.sempods.pods.store.spi.PodGraphStores
import org.sempods.sempodsInjector
import org.sempods.spec.PodRef

/**
 * The graph store contract against the in-memory backend: a `MemoryStore` per pod, written through
 * to MongoDB. Taken from the suite's injector unwrapped, so no test double stands in between.
 */
class InMemoryPodGraphStoresContractTest : PodGraphStoresContractTest() {

  override val stores: PodGraphStores = sempodsInjector.getInstance(InMemoryPodGraphStores::class.java)

  private val uris = sempodsInjector.getInstance(SempodsUriBuilder::class.java)

  private val podDao = sempodsInjector.getInstance(PodDao::class.java)

  private val owner = sempodsInjector.getInstance(WebIdUriDeriver::class.java).deriveFromEmail("kit-${randomId()}@test.com")

  override fun mintPod(): PodRef {
    val name = "kit-${randomId()}"
    return PodRef(uri = uris.buildPodUri(name), name = name, owner = owner)
  }

  override fun registerPod(pod: PodRef) {
    podDao.insert(name = pod.name, owner = pod.owner)
  }
}
