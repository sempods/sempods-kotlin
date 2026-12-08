@file:Suppress("DEPRECATION")

package org.sempods.query

import com.google.inject.AbstractModule
import com.google.inject.CreationException
import com.google.inject.Guice
import com.google.inject.Provider
import org.eclipse.rdf4j.model.util.Values.iri
import org.eclipse.rdf4j.model.util.Values.literal
import org.eclipse.rdf4j.repository.RepositoryConnection
import org.eclipse.rdf4j.repository.sail.SailRepository
import org.eclipse.rdf4j.sail.memory.MemoryStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.sempods.commons.jaxrs.errors.ApiErrors
import org.sempods.commons.jaxrs.errors.ApiException
import org.sempods.pods.store.impls.memory.InMemoryPodGraphStores
import org.sempods.pods.store.spi.GraphScope
import org.sempods.pods.store.spi.PodGraphStores
import org.sempods.query.impls.connections.PodConnectionsBindingCheck
import org.sempods.query.impls.connections.PodConnectionsGraphStores
import org.sempods.query.spi.PodConnections
import org.sempods.spec.PodRef
import java.net.URI
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * A deployment that binds its [PodConnections] keeps reading, through the adapter bound as its
 * [PodGraphStores], and fails at startup when it binds no [PodGraphStores] over this server's default.
 */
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

  private val connections = object : PodConnections {
    override fun <T> withConnection(pod: PodRef, block: (RepositoryConnection) -> T): T = repository.connection.use(block)
  }

  private val injector = Guice.createInjector(object : AbstractModule() {
    override fun configure() {
      bind(SparqlQueryService::class.java).asEagerSingleton()
      bind(PodGraphStores::class.java).to(PodConnectionsGraphStores::class.java)
      bind(PodConnections::class.java).toInstance(connections)
      bind(PodConnectionsBindingCheck::class.java).asEagerSingleton()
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

  @Test
  fun `a pod the deployment's PodConnections does not hold is not found`() {
    val service = Guice.createInjector(object : AbstractModule() {
      override fun configure() {
        bind(PodGraphStores::class.java).to(PodConnectionsGraphStores::class.java)
        bind(PodConnections::class.java).toInstance(object : PodConnections {
          override fun <T> withConnection(pod: PodRef, block: (RepositoryConnection) -> T): T =
            throw ApiErrors.throwNotFoundError("pod", pod.name)
        })
      }
    }).getInstance(SparqlQueryService::class.java)

    val refused = assertFailsWith<ApiException> {
      service.executeBoolean(pod = pod, query = "ASK { ?s ?p ?o }", scope = GraphScope.AllContexts)
    }
    assertEquals(404, refused.statusCode)
  }

  @Test
  fun `a deployment that binds PodConnections but leaves the in-memory store bound fails at startup`() {
    val failure = assertFailsWith<CreationException> {
      Guice.createInjector(object : AbstractModule() {
        override fun configure() {
          bind(InMemoryPodGraphStores::class.java).toProvider(Provider<InMemoryPodGraphStores> { fail("the check reads bindings only") })
          bind(PodGraphStores::class.java).to(InMemoryPodGraphStores::class.java)
          bind(PodConnections::class.java).toInstance(connections)
          bind(PodConnectionsBindingCheck::class.java).asEagerSingleton()
        }
      })
    }
    assertContains(failure.message.orEmpty(), "PodConnectionsGraphStores")
  }
}
