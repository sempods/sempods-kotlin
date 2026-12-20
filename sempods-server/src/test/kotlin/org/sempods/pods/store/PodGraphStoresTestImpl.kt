package org.sempods.pods.store

import org.eclipse.rdf4j.repository.Repository
import org.eclipse.rdf4j.repository.RepositoryConnection
import org.sempods.pods.store.impls.rdf4j.ConnectionGraphStore
import org.sempods.pods.store.impls.rdf4j.ConnectionGraphStore.WholeConnection
import org.sempods.pods.store.spi.CommitReceipt
import org.sempods.pods.store.spi.GraphChange
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.pods.store.spi.PodGraphStores
import org.sempods.spec.PodRef
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The [PodGraphStores] one `withSetup { }` block's resource reads and writes and SPARQL reads reach:
 * [real] until a test says otherwise through [answerWith]. Every commit through it is kept in
 * [commits].
 *
 * Only a [stateful] instance keeps commits or takes an answer. A stateless one is [real], so it can
 * serve every test of a run.
 */
class PodGraphStoresTestImpl(val real: PodGraphStores, private val stateful: Boolean = false) : PodGraphStores {

  @Volatile
  private var answer: PodGraphStores = real

  /** A commit made through these stores, and what the store answered. */
  class Commit(val pod: PodRef, val change: GraphChange, val receipt: CommitReceipt)

  private val recorded = CopyOnWriteArrayList<Commit>()

  /** Every commit made through these stores so far, in order. */
  val commits: List<Commit>
    get() {
      requireStateful()
      return recorded.toList()
    }

  /** Lets [stores] serve every read from now on. */
  fun answerWith(stores: PodGraphStores) {
    requireStateful()
    answer = stores
  }

  /**
   * Serves every pod from [repository] from now on, as a deployment with a store per pod would: it
   * reads and commits there, and creating or dropping a pod leaves [repository] as it is.
   */
  fun answerWith(repository: Repository) {
    answerWith(object : PodGraphStores {
      override fun forPod(pod: PodRef): PodGraphStore = storeOver(repository)
      override fun create(pod: PodRef) = Unit
      override fun drop(pod: PodRef) = Unit
    })
  }

  override fun forPod(pod: PodRef): PodGraphStore? {
    val store = answer.forPod(pod) ?: return null
    if (!stateful) return store
    return object : PodGraphStore by store {
      override fun commit(change: GraphChange): CommitReceipt =
        store.commit(change).also { recorded.add(Commit(pod, change, it)) }
    }
  }

  override fun create(pod: PodRef) = answer.create(pod)

  private fun requireStateful() {
    check(stateful) { "a stateless PodGraphStoresTestImpl keeps nothing and takes no answer; construct it with stateful = true" }
  }

  override fun drop(pod: PodRef) = answer.drop(pod)

  companion object {

    /** A store that reads and commits in [repository], which holds one pod. */
    fun storeOver(repository: Repository): PodGraphStore = object : ConnectionGraphStore(WholeConnection) {
      override fun <T> withConnection(block: (RepositoryConnection) -> T): T = repository.connection.use(block)
    }
  }
}
