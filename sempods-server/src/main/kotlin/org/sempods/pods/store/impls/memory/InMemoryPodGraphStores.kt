package org.sempods.pods.store.impls.memory

import com.google.inject.Inject
import org.sempods.commons.jaxrs.errors.ApiErrors
import org.sempods.pods.PodRepositoryCache
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.pods.store.spi.PodGraphStores
import org.sempods.spec.PodRef

/**
 * [PodGraphStores] from [PodRepositoryCache]: an in-memory store per pod, loaded from MongoDB and
 * written through to it (`write-through.md`).
 */
class InMemoryPodGraphStores @Inject internal constructor(
  private val podRepositoryCache: PodRepositoryCache,
) : PodGraphStores {

  override fun forPod(pod: PodRef): PodGraphStore =
    podRepositoryCache.get(pod.name) ?: throw ApiErrors.throwNotFoundError("pod", pod.name)
}
