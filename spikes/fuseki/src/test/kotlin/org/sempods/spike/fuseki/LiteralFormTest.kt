package org.sempods.spike.fuseki

import org.eclipse.rdf4j.model.Literal
import org.eclipse.rdf4j.model.datatypes.XMLDatatypeUtil
import org.eclipse.rdf4j.model.util.Literals
import org.eclipse.rdf4j.model.impl.SimpleValueFactory
import org.eclipse.rdf4j.model.vocabulary.XSD
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * R2 against a store that keeps literals by value: what TDB2 hands back for each lexical form, whether
 * the in-memory dataset differs, and whether canonicalizing before the append (the known way)
 * round-trips.
 */
class LiteralFormTest {

  // Not `Values.literal`: it refuses `"abc"^^xsd:integer`, which a store may still be handed.
  private val vf = SimpleValueFactory.getInstance()
  private fun literal(label: String, datatype: org.eclipse.rdf4j.model.IRI): Literal = vf.createLiteral(label, datatype)
  private fun literal(label: String, language: String): Literal = vf.createLiteral(label, language)

  private val literals: List<Literal> = listOf(
    literal("01", XSD.INTEGER),
    literal("+1", XSD.INTEGER),
    literal("-0", XSD.INTEGER),
    literal("0123456789012345678901234567890", XSD.INTEGER),
    literal("01", XSD.INT),
    literal("01", XSD.LONG),
    literal("01", XSD.NON_NEGATIVE_INTEGER),
    literal("1", XSD.DECIMAL),
    literal("1.0", XSD.DECIMAL),
    literal("1.50", XSD.DECIMAL),
    literal("01.5", XSD.DECIMAL),
    literal("-0.0", XSD.DECIMAL),
    literal("1e0", XSD.DOUBLE),
    literal("1.0E0", XSD.DOUBLE),
    literal("01.5E1", XSD.DOUBLE),
    literal("1.0", XSD.FLOAT),
    literal("1", XSD.BOOLEAN),
    literal("0", XSD.BOOLEAN),
    literal("true", XSD.BOOLEAN),
    literal("2026-12-08T10:00:00Z", XSD.DATETIME),
    literal("2026-12-08T10:00:00.000Z", XSD.DATETIME),
    literal("2026-12-08T10:00:00.120Z", XSD.DATETIME),
    literal("2026-12-08T10:00:00+00:00", XSD.DATETIME),
    literal("2026-12-08T11:00:00+01:00", XSD.DATETIME),
    literal("2026-12-08T10:00:00.1234567Z", XSD.DATETIME),
    literal("2026-12-08T10:00:00", XSD.DATETIME),
    literal("2026-12-08T10:00:00Z", XSD.DATETIMESTAMP),
    literal("2026-12-08", XSD.DATE),
    literal("2026-12-08Z", XSD.DATE),
    literal("2026-12-08+00:00", XSD.DATE),
    literal("abc", XSD.INTEGER),
    literal("x", XSD.STRING),
    literal("x", "EN"),
    literal("x", "en-us"),
    literal("x", "de-CH-1996"),
  )

  private fun canonical(l: Literal): Literal {
    if (l.language.isPresent) return literal(l.label, Literals.normalizeLanguageTag(l.language.get()))
    return runCatching { literal(XMLDatatypeUtil.normalize(l.label, l.datatype), l.datatype) }.getOrDefault(l)
  }

  /** Writes each literal on its own subject and reads them back in order. */
  private fun roundTrip(dataset: Dataset, values: List<Literal>): List<Literal> {
    val pod = Pod("lit")
    val c = pod.context("c")
    val p = ex("v")
    val triples = values.indices.joinToString(" ") { "${nt(pod.resource("r$it"))} ${nt(p)} ${nt(values[it])} ." }
    dataset.updateOk("INSERT DATA { GRAPH ${nt(c)} { $triples } }")
    val rows = dataset.select("SELECT ?s ?o WHERE { GRAPH ${nt(c)} { ?s ${nt(p)} ?o } }")
    val byResource = rows.associate { it.getValue("s").stringValue() to it.getValue("o") as Literal }
    return values.indices.map { byResource.getValue(pod.resource("r$it").stringValue()) }
  }

  @Test
  fun `what TDB2 and the in-memory dataset keep of each lexical form`() {
    val tdb2 = roundTrip(Fuseki.shared, literals)
    val mem = roundTrip(Fuseki.mem, literals)
    val canonical = literals.map(::canonical)
    val tdb2OfCanonical = roundTrip(Fuseki.shared, canonical)

    println("| written | TDB2 returns | in-memory returns | RDF4J canonical | TDB2 of canonical |")
    println("|---|---|---|---|---|")
    literals.indices.forEach {
      println("| `${nt(literals[it])}` | `${nt(tdb2[it])}` | `${nt(mem[it])}` | `${nt(canonical[it])}` | `${nt(tdb2OfCanonical[it])}` |")
    }

    // N-Triples, not `equals`: RDF4J compares language tags without case, and the tag's case is part
    // of what a client reads back.
    val changedByTdb2 = literals.indices.filter { nt(tdb2[it]) != nt(literals[it]) }
    val changedByMem = literals.indices.filter { nt(mem[it]) != nt(literals[it]) }
    val canonicalUnstable = literals.indices.filter { nt(tdb2OfCanonical[it]) != nt(canonical[it]) }
    finding("literals", "TDB2 changes ${changedByTdb2.size} of ${literals.size}: ${changedByTdb2.map { nt(literals[it]) }}")
    finding("literals", "in-memory changes ${changedByMem.size}: ${changedByMem.map { nt(literals[it]) }}")
    finding(
      "literals",
      "RDF4J-canonical forms TDB2 still changes: ${canonicalUnstable.map { "${nt(canonical[it])} -> ${nt(tdb2OfCanonical[it])}" }}",
    )
    assertEquals(literal("1", XSD.INTEGER), tdb2[0], "the example in #536")
    assertTrue(changedByMem.all { literals[it].language.isPresent }, "the in-memory dataset keeps every typed lexical form")
  }

  @Test
  fun `TDB2 matches by value, so the journal's lexical form still finds and deletes the stored one`() {
    val pod = Pod("lit")
    val c = pod.context("c")
    val r = pod.resource("r")
    val p = ex("v")
    for (dataset in listOf(Fuseki.shared, Fuseki.mem)) {
      dataset.updateOk("INSERT DATA { GRAPH ${nt(c)} { ${nt(r)} ${nt(p)} \"01\"^^${nt(XSD.INTEGER)} , \"1\"^^${nt(XSD.INTEGER)} } }")
      val stored = dataset.count(c)
      val askRaw = dataset.ask("ASK { GRAPH ${nt(c)} { ${nt(r)} ${nt(p)} \"001\"^^${nt(XSD.INTEGER)} } }")
      dataset.updateOk("DELETE DATA { GRAPH ${nt(c)} { ${nt(r)} ${nt(p)} \"01\"^^${nt(XSD.INTEGER)} } }")
      val left = dataset.count(c)
      finding(
        "literals",
        "${dataset.name}: \"01\" and \"1\" written to one subject and predicate are $stored statement(s); " +
          "ASK for \"001\" answers $askRaw; after DELETE DATA \"01\", $left left",
      )
      dataset.updateOk("CLEAR SILENT GRAPH ${nt(c)}")
    }
  }
}
