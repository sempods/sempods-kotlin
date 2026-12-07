@file:Suppress("DEPRECATION")

package org.sempods.query

import com.google.inject.AbstractModule
import com.google.inject.Guice
import org.eclipse.rdf4j.model.util.Values.iri
import org.eclipse.rdf4j.model.util.Values.literal
import org.eclipse.rdf4j.repository.RepositoryConnection
import org.eclipse.rdf4j.repository.sail.SailRepository
import org.eclipse.rdf4j.sail.memory.MemoryStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.sempods.pods.store.spi.GraphScope
import org.sempods.pods.store.spi.PodGraphStores
import org.sempods.query.impls.connections.PodConnectionsGraphStores
import org.sempods.query.spi.PodConnections
import org.sempods.spec.PodRef
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A deployment that binds its [PodConnections] keeps reading, through the adapter bound as its [PodGraphStores]. */
class PodConnectionsAdapterTest {

  private val pod = PodRef(uri = URI("https://pods.example/elsewhere"), name = "elsewhere", owner = "owner")
  private val public = iri("${pod.uri}/public")
  private val private = iri("${pod.uri}/private")
  private val subject = iri("${pod.uri}/harbour")
  private val label = iri("http://www.w3.org/2000/01/rdf-schema#label")

  private val repository = SailRepository(MemoryStore()).apply {
    init()
    connection.use { conn ->
      conn.add(subject, label, literal("Harbour"), public)
      conn.add(subject, label, literal("Harbour, internal"), private)
    }
  }

  @AfterEach
  fun shutDown() {
    repository.shutDown()
  }

  private val injector = Guice.createInjector(object : AbstractModule() {
    override fun configure() {
      bind(SparqlQueryService::class.java).asEagerSingleton()
      bind(PodGraphStores::class.java).to(PodConnectionsGraphStores::class.java)
      bind(PodConnections::class.java).toInstance(object : PodConnections {
        override fun <T> withConnection(pod: PodRef, block: (RepositoryConnection) -> T): T = repository.connection.use(block)
      })
    }
  })

  @Test
  fun `SPARQL reads reach the deployment's store, scoped as asked`() {
    val service = injector.getInstance(SparqlQueryService::class.java)
    val construct = "CONSTRUCT WHERE { <$subject> ?p ?o }"

    assertEquals(2, service.executeGraphToModel(pod = pod, query = construct, scope = GraphScope.AllContexts).size)
    assertEquals(
      setOf(literal("Harbour")),
      service.executeGraphToModel(pod = pod, query = construct, scope = GraphScope.Contexts(listOf(public))).objects(),
    )
    assertTrue(service.executeBoolean(pod = pod, query = "ASK { GRAPH <$private> { ?s ?p ?o } }", scope = GraphScope.AllContexts))
    assertFalse(service.executeBoolean(pod = pod, query = "ASK { GRAPH <$private> { ?s ?p ?o } }", scope = GraphScope.Contexts(listOf(public))))
  }
}
