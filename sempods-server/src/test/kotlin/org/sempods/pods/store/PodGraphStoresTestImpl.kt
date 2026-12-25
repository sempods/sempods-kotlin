package org.sempods.pods.store

import org.eclipse.rdf4j.repository.Repository
import org.eclipse.rdf4j.repository.RepositoryConnection
import org.sempods.pods.store.impls.rdf4j.ConnectionGraphStore
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.pods.store.spi.PodGraphStores
import org.sempods.spec.PodRef

/**
 * The [PodGraphStores] one `withSetup { }` block's resource reads and writes and SPARQL reads reach:
 * [real] until a test says otherwise through [answerWith].
 *
 * Only a [stateful] instance takes an answer. A stateless one is [real], so it can serve every test
 * of a run.
 */
class PodGraphStoresTestImpl(val real: PodGraphStores, private val stateful: Boolean = false) : PodGraphStores {

  @Volatile
  private var answer: PodGraphStores = real

  /** Lets [stores] serve every read and write from now on. */
  fun answerWith(stores: PodGraphStores) {
    requireStateful()
    answer = stores
  }

  /**
   * Serves every pod from [repository] from now on, as a deployment whose pods share one store
   * would: each pod reads and writes its own contexts there, and creating or dropping a pod leaves
   * [repository] as it is.
   */
  fun answerWith(repository: Repository) {
    answerWith(object : PodGraphStores {
      override fun forPod(pod: PodRef): PodGraphStore = storeOver(pod, repository)
      override fun create(pod: PodRef) = Unit
      override fun drop(pod: PodRef) = Unit
    })
  }

  override fun forPod(pod: PodRef): PodGraphStore? = answer.forPod(pod)

  override fun create(pod: PodRef) = answer.create(pod)

  private fun requireStateful() {
    check(stateful) { "a stateless PodGraphStoresTestImpl keeps nothing and takes no answer; construct it with stateful = true" }
  }

  override fun drop(pod: PodRef) = answer.drop(pod)

  companion object {

    /** [pod]'s store in [repository], which may hold other pods as well. */
    fun storeOver(pod: PodRef, repository: Repository): ConnectionGraphStore = object : ConnectionGraphStore(pod) {
      override fun <T> withConnection(block: (RepositoryConnection) -> T): T = repository.connection.use(block)
    }
  }
}
