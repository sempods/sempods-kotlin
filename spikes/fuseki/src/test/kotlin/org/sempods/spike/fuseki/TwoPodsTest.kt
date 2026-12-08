package org.sempods.spike.fuseki

import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.util.Values.iri
import org.sempods.pods.store.spi.GraphScope
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * Two pods in one store, each mapped to its own graphs (D1, `SPS-SPARQL-007` to `-013`), and the
 * dataset override #536 asks every backend to show (`SPS-SPARQL-008`).
 */
class TwoPodsTest {

  private val a = Pod("a")
  private val b = Pod("b")
  private val a1 = a.context("c1")
  private val a2 = a.context("c2")
  private val b1 = b.context("c1")
  private val says = ex("says")

  private val aData = """
    GRAPH ${nt(a1)} { ${nt(a.resource("r1"))} ${nt(says)} "a1" }
    GRAPH ${nt(a2)} { ${nt(a.resource("r2"))} ${nt(says)} "a2" }
  """
  private val bData = """GRAPH ${nt(b1)} { ${nt(b.resource("r1"))} ${nt(says)} "b1" }"""

  @BeforeTest
  fun seed() {
    Fuseki.shared.updateOk("INSERT DATA { $aData $bData }")
    Fuseki.podA.updateOk("INSERT DATA { $aData }")
    Fuseki.podB.updateOk("INSERT DATA { $bData }")
  }

  private fun said(dataset: Dataset, query: String, protocol: ProtocolDataset? = null, endpoint: String = ""): Set<String> =
    dataset.select(query, protocol, endpoint).map { it.getValue("o").stringValue() }.toSet()

  @Test
  fun `the protocol dataset wins over FROM in the query text`() {
    val seen = said(Fuseki.shared, "SELECT ?o FROM ${nt(b1)} WHERE { ?s ${nt(says)} ?o }", ProtocolDataset.of(listOf(a1)))
    assertEquals(setOf("a1"), seen)
  }

  @Test
  fun `the protocol dataset wins over FROM NAMED in the query text`() {
    val seen = said(
      Fuseki.shared,
      "SELECT ?o FROM NAMED ${nt(b1)} WHERE { GRAPH ?g { ?s ${nt(says)} ?o } }",
      ProtocolDataset.of(listOf(a1, a2)),
    )
    assertEquals(setOf("a1", "a2"), seen)
  }

  @Test
  fun `GRAPH naming a graph outside the protocol dataset reads nothing`() {
    val seen = said(Fuseki.shared, "SELECT ?o WHERE { GRAPH ${nt(b1)} { ?s ${nt(says)} ?o } }", ProtocolDataset.of(listOf(a1)))
    assertEquals(emptySet(), seen)
  }

  @Test
  fun `named graphs alone leave the default graph empty, and a default graph alone leaves no named graph`() {
    assertEquals(emptySet(), said(Fuseki.shared, "SELECT ?o WHERE { ?s ${nt(says)} ?o }", ProtocolDataset(emptyList(), listOf(a1))))
    assertEquals(
      emptySet(),
      said(Fuseki.shared, "SELECT ?o WHERE { GRAPH ?g { ?s ${nt(says)} ?o } }", ProtocolDataset(listOf(a1), emptyList())),
    )
  }

  @Test
  fun `the store reads another pod's context when the scope names it, so the backend bounds the scope`() {
    val raw = said(Fuseki.shared, "SELECT ?o WHERE { ?s ${nt(says)} ?o }", ProtocolDataset.of(listOf(a1, b1)))
    assertEquals(setOf("a1", "b1"), raw, "a shared dataset knows no pod")

    val bounded = sharedDataset(a, GraphScope.Contexts(listOf(a1, b1))) { podGraphs(Fuseki.shared, a) }
    assertEquals(setOf("a1"), said(Fuseki.shared, "SELECT ?o WHERE { ?s ${nt(says)} ?o }", bounded))
    assertNull(sharedDataset(a, GraphScope.Contexts(listOf(b1))) { podGraphs(Fuseki.shared, a) }, "reads nothing, asks no store")
    finding("two pods", "a shared dataset reads any graph a scope names; the backend drops the other pod's contexts first")
  }

  @Test
  fun `a dataset per pod holds nothing of the other pod, whatever the query names`() {
    assertEquals(emptySet(), said(Fuseki.podA, "SELECT ?o FROM ${nt(b1)} WHERE { ?s ${nt(says)} ?o }"))
    assertEquals(emptySet(), said(Fuseki.podA, "SELECT ?o WHERE { ?s ${nt(says)} ?o }", ProtocolDataset.of(listOf(b1))))
  }

  @Test
  fun `AllContexts in a shared dataset lists the pod's graphs, and FROM can then no longer narrow it`() {
    val all = sharedDataset(a, GraphScope.AllContexts) { podGraphs(Fuseki.shared, a) }!!
    assertEquals(setOf(a1, a2), all.namedGraphs.toSet())

    val narrowed = said(Fuseki.shared, "SELECT ?o FROM ${nt(a1)} WHERE { ?s ${nt(says)} ?o }", all)
    assertEquals(setOf("a1", "a2"), narrowed)
    finding(
      "two pods",
      "AllContexts over a shared dataset: once the backend sends the pod's graphs, a query's own FROM no longer " +
        "narrows the scope (the protocol wins); the backend must intersect the query's FROM/FROM NAMED itself",
    )
  }

  @Test
  fun `AllContexts in a dataset per pod is the union graph, which leaves the marker in the default graph out`() {
    PodStore(Fuseki.podA, a).create()
    val union: IRI = iri("urn:x-arq:UnionGraph")

    val viaProtocol = said(Fuseki.podA, "SELECT ?o WHERE { ?s ${nt(says)} ?o }", ProtocolDataset(listOf(union), emptyList()))
    val viaEndpoint = said(Fuseki.podA, "SELECT ?o WHERE { ?s ${nt(says)} ?o }", endpoint = "sparql-union")
    val narrowed = said(Fuseki.podA, "SELECT ?o FROM ${nt(a1)} WHERE { ?s ${nt(says)} ?o }", endpoint = "sparql-union")
    val markerVisible = Fuseki.podA.select("SELECT ?o WHERE { ?s ${nt(APPLIED)} ?o }", endpoint = "sparql-union").isNotEmpty()
    val markerInGraphs = Fuseki.podA.select("SELECT ?g WHERE { GRAPH ?g { ?s ${nt(APPLIED)} ?o } }").isNotEmpty()

    finding("two pods", "urn:x-arq:UnionGraph as default-graph-uri reads $viaProtocol")
    finding("two pods", "the sparql-union endpoint reads $viaEndpoint, and with FROM <a1> $narrowed")
    finding("two pods", "marker visible through the union: $markerVisible; through GRAPH ?g: $markerInGraphs")
    assertEquals(setOf("a1", "a2"), viaEndpoint)
    assertEquals(setOf("a1"), narrowed)
    assertFalse(markerVisible)
    assertFalse(markerInGraphs)
  }

  @Test
  fun `a statement in two contexts of the scope`() {
    val dup = a.resource("dup")
    Fuseki.shared.updateOk(
      "INSERT DATA { GRAPH ${nt(a1)} { ${nt(dup)} ${nt(says)} \"twice\" } GRAPH ${nt(a2)} { ${nt(dup)} ${nt(says)} \"twice\" } }",
    )
    val rows = Fuseki.shared.select("SELECT ?o WHERE { ${nt(dup)} ${nt(says)} ?o }", ProtocolDataset.of(listOf(a1, a2)))
    finding("two pods", "a statement held in two contexts of the scope appears ${rows.size} time(s) in the default graph")
  }
}
