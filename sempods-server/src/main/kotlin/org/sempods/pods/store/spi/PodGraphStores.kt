package org.sempods.pods.store.spi

import org.sempods.spec.PodRef

/**
 * Where the pod layer finds a pod's statements: `SparqlQueryService`, and through it the
 * `_system/sparql` route and the SPARQL `find` engines, read from the store this hands out. A
 * deployment that keeps its pods' statements elsewhere binds its own.
 *
 * The store may hold this pod alone or many pods; [PodGraphStore] says how it keeps a read inside
 * the pod either way.
 */
interface PodGraphStores {

  /**
   * [pod]'s store, or `null` when this deployment holds none for it: this server then answers
   * `404`. A store that addresses its pods by key takes it from [PodRef.name].
   */
  fun forPod(pod: PodRef): PodGraphStore?
}
