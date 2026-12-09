package org.sempods.pods.store.impls.rdf4j

import org.eclipse.rdf4j.repository.Repository
import org.eclipse.rdf4j.repository.RepositoryConnection
import org.eclipse.rdf4j.repository.sail.SailRepository
import org.eclipse.rdf4j.sail.memory.MemoryStore
import org.junit.jupiter.api.AfterEach
import org.sempods.pods.store.PodGraphStoresContractTest
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.pods.store.spi.PodGraphStores
import org.sempods.spec.PodRef
import java.net.URI
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * The graph store contract against [ConnectionGraphStore] over a `MemoryStore` per pod, as a
 * deployment with a repository per pod builds its stores.
 */
class ConnectionGraphStoreContractTest : PodGraphStoresContractTest() {

  private val repositories = ConcurrentHashMap<String, Repository>()

  override val stores: PodGraphStores = object : PodGraphStores {
    override fun forPod(pod: PodRef): PodGraphStore? = repositories[pod.name]?.let { repository ->
      object : ConnectionGraphStore(pod) {
        override fun <T> withConnection(block: (RepositoryConnection) -> T): T = repository.connection.use(block)
      }
    }

    override fun create(pod: PodRef) {
      repositories.computeIfAbsent(pod.name) { SailRepository(MemoryStore()).apply { init() } }
    }

    override fun drop(pod: PodRef) {
      repositories.remove(pod.name)?.shutDown()
    }
  }

  override fun mintPod(): PodRef {
    val name = "kit-${UUID.randomUUID()}"
    return PodRef(uri = URI("https://pods.test/$name"), name = name, owner = "https://id.test/owner")
  }

  override fun registerPod(pod: PodRef) = Unit

  @AfterEach
  fun shutDown() {
    repositories.values.forEach(Repository::shutDown)
  }
}
