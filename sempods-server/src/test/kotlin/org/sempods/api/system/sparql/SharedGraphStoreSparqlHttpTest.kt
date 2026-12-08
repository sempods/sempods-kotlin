package org.sempods.api.system.sparql

import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Value
import org.eclipse.rdf4j.model.util.Values.iri
import org.eclipse.rdf4j.model.util.Values.literal
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.sempods.SempodsIntegrationTest
import org.sempods.SempodsModule
import org.sempods.SempodsTestSetup
import org.sempods.client.SempodsStatusException
import org.sempods.commons.tests.TestUtil.randomId
import org.sempods.pods.authentication.spi.PodRequestAuthentication
import org.sempods.pods.grants.SempodsCredentials
import org.sempods.pods.store.TwoPodStore
import org.sempods.spec.PodRef
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

/**
 * The SPARQL endpoint over one store holding two pods, both holding the same subject: a caller
 * reads the contexts it may read in its own pod, whatever its query names.
 */
class SharedGraphStoreSparqlHttpTest : SempodsIntegrationTest() {

  private val store = TwoPodStore(alicePod = podRef("alice-${randomId()}"), bobPod = podRef("bob-${randomId()}"))

  @AfterEach
  fun close() {
    store.close()
  }

  private fun podRef(name: String) = PodRef(uri = URI("${SempodsModule.config.apiBaseUrl}$name"), name = name, owner = "owner")

  private fun SempodsTestSetup.reading(pod: PodRef, vararg contexts: IRI) {
    graphStores.answerWith(store.stores)
    requestAuthenticator.answerWith { _, _ ->
      PodRequestAuthentication.Authenticated(
        SempodsCredentials(pod = pod, restrictedContexts = contexts.mapTo(mutableSetOf()) { URI(it.stringValue()) }, identified = true),
      )
    }
  }

  private fun SempodsTestSetup.column(pod: PodRef, query: String, variable: String): Set<Value> {
    val response = rdfAs(pod.name).sparql().select(query)
    assertEquals(200, response.status)
    return assertNotNull(response.body).bindingSets.mapNotNullTo(mutableSetOf()) { it.getValue(variable) }
  }

  @Test
  fun `GRAPH with a variable binds the caller's contexts only`() = withSetup {
    reading(store.alicePod, store.aliceNotes, store.alicePrivate)

    assertEquals(
      setOf<Value>(store.aliceNotes, store.alicePrivate),
      column(store.alicePod, "SELECT DISTINCT ?g WHERE { GRAPH ?g { ?s ?p ?o } }", "g"),
    )
  }

  @Test
  fun `a query naming the other pod's context in FROM NAMED reads the caller's own contexts`() = withSetup {
    reading(store.alicePod, store.aliceNotes)

    assertEquals(
      setOf<Value>(literal("Alice's"), store.event),
      column(store.alicePod, "SELECT ?o FROM NAMED <${store.bobNotes}> WHERE { GRAPH ?g { <${store.shared}> ?p ?o } }", "o"),
    )
  }

  @Test
  fun `a graph query over a subject both pods hold returns the caller's statements`() = withSetup {
    reading(store.bobPod, store.bobNotes)

    val response = rdfAs(store.bobPod.name).sparql().graphModel("CONSTRUCT WHERE { <${store.shared}> ?p ?o }")
    assertEquals(200, response.status)
    assertEquals(setOf<Value>(literal("Bob's")), assertNotNull(response.body).objects().toSet())
  }

  @Test
  fun `a pod the store does not hold is not found`() = withSetup {
    val carol = podRef("carol-${randomId()}")
    reading(carol, iri("${carol.uri}/_system/contexts/notes"))

    val refused = assertFailsWith<SempodsStatusException> { rdfAs(carol.name).sparql().select("SELECT * WHERE { ?s ?p ?o }") }
    assertEquals(404, refused.status)
  }
}
