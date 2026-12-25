package org.sempods.pods.store.spi

import org.sempods.spec.PodRef

/**
 * Where the pod layer finds a pod's statements: `PodFacade` reads and writes resources in the store
 * this hands out, and `SparqlQueryService`, and through it the `_system/sparql` route and the
 * SPARQL `find` engines, read from it. A deployment that keeps its pods' statements elsewhere binds
 * its own.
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

  /**
   * Sets up [pod]'s store, empty. The pod server calls it before it writes the pod's registry row,
   * so a pod is never served without a store. A store that is there already stays as it is. The pod
   * server asks [forPod] first, and creates no pod under a name whose store applied records already
   * ([PodGraphStore.applied]): they are an earlier pod's.
   *
   * The pod server calls this and [drop] in the pod's write block: no write to the pod and no other
   * create or drop of its name runs in this process meanwhile, so a store that addresses pods by
   * [PodRef.name] reaches the pod it was called for.
   */
  fun create(pod: PodRef)

  /**
   * Removes [pod]'s store, every statement in it and the sequence it applied
   * ([PodGraphStore.applied]): a pod created again under the name starts with a store that applied
   * none. The pod server calls it while the pod's registry row is still there, when writing that row
   * failed after [create], or for a store that applied records under a name no pod has; [PodRef.owner]
   * is empty then. The one way a resource goes from all its contexts at once. Dropping a store that
   * is not there does nothing.
   */
  fun drop(pod: PodRef)
}
