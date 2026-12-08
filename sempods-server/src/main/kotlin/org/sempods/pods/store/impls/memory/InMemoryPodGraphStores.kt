package org.sempods.pods.store.impls.memory

import com.google.inject.Inject
import org.sempods.pods.PodRepositoryCache
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.pods.store.spi.PodGraphStores
import org.sempods.spec.PodRef

/**
 * [PodGraphStores] from [PodRepositoryCache]: an in-memory store per pod, loaded from MongoDB and
 * written through to it (`write-through.md`).
 *
 * [create] has nothing to set up: a pod's store is loaded on its first use, from the backup rows,
 * of which a new pod has none. [drop] removes those rows and the cached store.
 */
class InMemoryPodGraphStores @Inject internal constructor(
  private val podRepositoryCache: PodRepositoryCache,
) : PodGraphStores {

  override fun forPod(pod: PodRef): PodGraphStore? = podRepositoryCache.get(pod.name)

  override fun create(pod: PodRef) = Unit

  override fun drop(pod: PodRef) = podRepositoryCache.drop(pod.name)
}
