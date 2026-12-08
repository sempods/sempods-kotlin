package org.sempods.pods.store

import org.eclipse.rdf4j.repository.Repository
import org.eclipse.rdf4j.repository.RepositoryConnection
import org.sempods.pods.store.impls.rdf4j.ConnectionGraphStore
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.pods.store.spi.PodGraphStores
import org.sempods.spec.PodRef

/**
 * The [PodGraphStores] one `withSetup { }` block's SPARQL reads reach: [real] until a test says
 * otherwise through [answerWith].
 */
class PodGraphStoresTestImpl(val real: PodGraphStores) : PodGraphStores {

  @Volatile
  private var answer: PodGraphStores = real

  /** Lets [stores] serve every read from now on. */
  fun answerWith(stores: PodGraphStores) {
    answer = stores
  }

  /** Serves every pod from [repository] from now on, as a deployment with a store per pod would. */
  fun answerWith(repository: Repository) {
    answerWith(object : PodGraphStores {
      override fun forPod(pod: PodRef): PodGraphStore = object : ConnectionGraphStore() {
        override fun <T> withConnection(block: (RepositoryConnection) -> T): T = repository.connection.use(block)
      }
    })
  }

  override fun forPod(pod: PodRef): PodGraphStore? = answer.forPod(pod)
}
