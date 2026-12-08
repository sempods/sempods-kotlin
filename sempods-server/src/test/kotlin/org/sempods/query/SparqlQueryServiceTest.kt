package org.sempods.query

import org.sempods.commons.jaxrs.errors.ApiException
import org.sempods.commons.json.JsonMappers
import org.sempods.pods.store.spi.GraphScope
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.pods.store.spi.PodGraphStores
import org.sempods.spec.PodRef
import java.net.URI
import io.mockk.every
import io.mockk.mockk
import org.sempods.rdf.stream.write
import org.eclipse.rdf4j.rio.RDFFormat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SparqlQueryServiceTest {

  private val service = SparqlQueryService(mockk<PodGraphStores>(relaxed = true))
  private val objectMapper = JsonMappers.default()

  @Test
  fun `empty store ASK preserves data-independent truth`() {
    assertTrue(
      service.executeBooleanAsJsonOnEmptyStore("ASK WHERE { BIND(1 AS ?x) }").contains("\"boolean\":true")
    )
    assertTrue(
      service.executeBooleanAsJsonOnEmptyStore("ASK WHERE { FILTER(true) }").contains("\"boolean\":true")
    )
    assertTrue(
      service.executeBooleanAsJsonOnEmptyStore("ASK { ?s ?p ?o }").contains("\"boolean\":false")
    )
  }

  @Test
  fun `empty store SELECT uses RDF4J result writer`() {
    val json = service.executeTupleAsJsonOnEmptyStore("SELECT ?b ?a WHERE { ?s ?p ?o }")
    val root = objectMapper.readValue(json, Map::class.java)
    val head = root["head"] as Map<*, *>
    val results = root["results"] as Map<*, *>

    assertEquals(listOf("b", "a"), head["vars"])
    assertTrue((results["bindings"] as List<*>).isEmpty())
  }

  @Test
  fun `empty store CONSTRUCT writes the data-independent template`() {
    val nQuads = service.executeGraphAsStringOnEmptyStore(
      "CONSTRUCT { <urn:s> <urn:p> \"o\" } WHERE {}",
      RDFFormat.NQUADS,
    )

    assertEquals("<urn:s> <urn:p> \"o\" .", nQuads.trim())
  }

  private val pod = PodRef(uri = URI("https://pods.example/elsewhere"), name = "elsewhere", owner = "owner")

  @Test
  fun `a graph source picks the pod's store at once and reads it only when it is written`() {
    var read = false
    val store = mockk<PodGraphStore>()
    every { store.construct<Any?>(any(), any(), any()) } answers {
      read = true
      throw IllegalStateException("the store is down")
    }
    val source = SparqlQueryService(stores { store }).graphSource(pod = pod, query = "CONSTRUCT WHERE { ?s ?p ?o }", scope = GraphScope.AllContexts)

    assertFalse(read)
    assertThrows<IllegalStateException> { source.write(RDFFormat.NQUADS, ByteArrayOutputStream()) }
    assertTrue(read)
  }

  @Test
  fun `a pod without a store is not found before any result is begun`() {
    val service = SparqlQueryService(stores { null })

    for (begin in listOf<() -> Any>(
      { service.graphSource(pod = pod, query = "CONSTRUCT WHERE { ?s ?p ?o }", scope = GraphScope.AllContexts) },
      { service.tupleWriter(pod = pod, query = "SELECT * WHERE { ?s ?p ?o }", scope = GraphScope.AllContexts) },
    )) {
      assertEquals(404, assertThrows<ApiException> { begin() }.statusCode)
    }
  }

  private fun stores(answer: (PodRef) -> PodGraphStore?) = object : PodGraphStores {
    override fun forPod(pod: PodRef): PodGraphStore? = answer(pod)
    override fun create(pod: PodRef) = error("SPARQL creates no store")
    override fun drop(pod: PodRef) = error("SPARQL drops no store")
  }
}
