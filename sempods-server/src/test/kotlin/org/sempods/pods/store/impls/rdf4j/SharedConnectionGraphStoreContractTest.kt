package org.sempods.pods.store.impls.rdf4j

import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.util.Values.iri
import org.eclipse.rdf4j.model.util.Values.literal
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
 * The graph store contract against [SharedConnectionGraphStore] over one `MemoryStore` that holds
 * every pod, each context a graph under the pod's IRI. Statements of no pod sit beside them, in the
 * default graph and in a graph of their own.
 */
class SharedConnectionGraphStoreContractTest : PodGraphStoresContractTest() {

  private val repository = SailRepository(MemoryStore()).apply {
    init()
    connection.use { conn ->
      val subject = iri("urn:store:pods")
      conn.add(subject, iri("urn:store:count"), literal(0))
      conn.add(subject, iri("urn:store:count"), literal(0), iri("urn:store:metadata"))
    }
  }

  private val pods = ConcurrentHashMap.newKeySet<String>()

  override val stores: PodGraphStores = object : PodGraphStores {
    override fun forPod(pod: PodRef): PodGraphStore? = if (pod.name in pods) storeOf(pod) else null

    override fun create(pod: PodRef) {
      pods.add(pod.name)
    }

    override fun drop(pod: PodRef) {
      repository.connection.use { conn ->
        val graphs = conn.contextIDs.use { ids -> ids.filterIsInstance<IRI>().filter { it.isOf(pod) } }
        // `clear()` without a context clears every graph of the store.
        if (graphs.isNotEmpty()) conn.clear(*graphs.toTypedArray())
      }
      pods.remove(pod.name)
    }
  }

  private fun storeOf(pod: PodRef): PodGraphStore = object : SharedConnectionGraphStore() {
    override fun <T> withConnection(block: (RepositoryConnection) -> T): T = repository.connection.use(block)
    override fun isPodContext(context: IRI): Boolean = context.isOf(pod)
  }

  private fun IRI.isOf(pod: PodRef): Boolean = stringValue().startsWith("${pod.uri}/")

  override fun mintPod(): PodRef {
    val name = "kit-${UUID.randomUUID()}"
    return PodRef(uri = URI("https://pods.test/$name"), name = name, owner = "https://id.test/owner")
  }

  override fun registerPod(pod: PodRef) = Unit

  @AfterEach
  fun shutDown() {
    repository.shutDown()
  }
}
