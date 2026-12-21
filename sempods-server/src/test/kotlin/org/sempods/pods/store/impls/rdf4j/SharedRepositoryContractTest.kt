package org.sempods.pods.store.impls.rdf4j

import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Literal
import org.eclipse.rdf4j.model.util.Values.iri
import org.eclipse.rdf4j.model.util.Values.literal
import org.eclipse.rdf4j.repository.Repository
import org.eclipse.rdf4j.repository.RepositoryConnection
import org.junit.jupiter.api.AfterEach
import org.sempods.pods.contexts.ContextPathRules
import org.sempods.pods.store.PodGraphStoresContractTest
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.pods.store.spi.PodGraphStores
import org.sempods.spec.PodRef
import java.net.URI
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * The graph store contract against [ConnectionGraphStore] over one [repository] that holds every
 * pod, each context a graph under `{pod}/_system/contexts/` and its sequence in
 * [ConnectionGraphStore.journalGraph]. Statements of no pod sit beside them, in the default graph
 * and in a graph of their own, as on a store that tenants share.
 */
abstract class SharedRepositoryContractTest(protected val repository: Repository) : PodGraphStoresContractTest() {

  init {
    repository.connection.use { conn ->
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
        val journal = ConnectionGraphStore.journalGraph(pod)
        val graphs = conn.contextIDs.use { ids ->
          ids.filterIsInstance<IRI>().filter { it == journal || ContextPathRules.isContextOf("${pod.uri}/", it.stringValue()) }
        }
        // `clear()` without a context clears every graph of the store.
        if (graphs.isNotEmpty()) conn.clear(*graphs.toTypedArray())
      }
      pods.remove(pod.name)
    }
  }

  /** [pod]'s store, on the connection [wrap] makes of one of [repository]'s. */
  protected fun storeOf(pod: PodRef, wrap: (RepositoryConnection) -> RepositoryConnection = { it }): PodGraphStore =
    object : ConnectionGraphStore(pod) {
      override fun <T> withConnection(block: (RepositoryConnection) -> T): T = repository.connection.use { block(wrap(it)) }

      override fun stored(literal: Literal): Literal = heldForm(literal)
    }

  /** The form [repository] holds [literal] in ([ConnectionGraphStore.stored]). */
  protected open fun heldForm(literal: Literal): Literal = literal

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
