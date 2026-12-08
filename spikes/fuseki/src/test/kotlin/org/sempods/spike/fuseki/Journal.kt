package org.sempods.spike.fuseki

import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Resource
import org.eclipse.rdf4j.model.Value
import org.eclipse.rdf4j.model.util.Values.iri
import org.eclipse.rdf4j.model.util.Values.literal
import java.util.UUID

/** A pod of the spike: its IRI, and the contexts under `{pod}/_system/contexts/` (`SPS-CTX-002`). */
class Pod(prefix: String) {

  val iri: IRI = iri("https://$prefix-${UUID.randomUUID().toString().take(8)}.example/")

  fun context(name: String): IRI = iri("${iri.stringValue()}_system/contexts/$name")

  fun resource(name: String): IRI = iri("${iri.stringValue()}$name")
}

val EX = "https://vocab.example/"
fun ex(local: String): IRI = iri(EX + local)

/** The store's marker: the last record it applied, and the write that record came from. */
val APPLIED: IRI = iri("urn:sempods:spike:applied")
val WRITE: IRI = iri("urn:sempods:spike:write")

data class Quad(val s: Resource, val p: IRI, val o: Value, val g: IRI) {
  fun triple() = "${nt(s)} ${nt(p)} ${nt(o)} ."
}

/**
 * A change record as the journal would hold it: a net delta under one sequence number, from one
 * write. [drop] names a context whose removal the record carries (R6, R7).
 */
data class Record(
  val sequence: Long,
  val writeId: String = UUID.randomUUID().toString(),
  val deletes: List<Quad> = emptyList(),
  val inserts: List<Quad> = emptyList(),
  val drop: IRI? = null,
)

data class Marker(val sequence: Long, val writeId: String)

/**
 * One pod in one dataset, applied to the known way of R3: the store keeps the last applied sequence
 * beside the data, and record *n* applies only on top of *n* − 1, in one update request.
 *
 * The marker is a statement in the store's **default graph**. A read through the protocol names its
 * dataset, so the marker never shows in a scoped read, and a union of the named graphs leaves it out.
 */
class PodStore(val dataset: Dataset, val pod: Pod) {

  fun create() {
    dataset.updateOk("INSERT DATA { ${nt(pod.iri)} ${nt(APPLIED)} 0 ; ${nt(WRITE)} \"genesis\" . }")
  }

  /** The marker, read without a protocol dataset: the store's real default graph. */
  fun marker(): Marker {
    val rows = dataset.select("SELECT ?seq ?w WHERE { ${nt(pod.iri)} ${nt(APPLIED)} ?seq ; ${nt(WRITE)} ?w }")
    check(rows.size == 1) { "expected one marker for ${pod.iri}, found ${rows.size}" }
    return Marker(rows[0].getValue("seq").stringValue().toLong(), rows[0].getValue("w").stringValue())
  }

  fun apply(record: Record) = dataset.update(applyRequest(record))

  fun applyRequest(record: Record): String {
    val previous = record.sequence - 1
    val podTerm = nt(pod.iri)
    val markerCheck = "$podTerm ${nt(APPLIED)} $previous ; ${nt(WRITE)} ?previousWrite ."
    // One operation, always. Fuseki applies the complete operations of a request body that breaks
    // off after them (`LostAnswerTest`), so a record split over two operations could be half
    // applied. A drop is the context's pattern beside the marker, optional so an empty context still
    // moves the marker.
    val dropPattern = record.drop?.let { "GRAPH ${nt(it)} { ?s ?p ?o }" } ?: ""
    val dropMatch = record.drop?.let { "OPTIONAL { GRAPH ${nt(it)} { ?s ?p ?o } }" } ?: ""
    return """
      DELETE {
        $markerCheck
        ${graphs(record.deletes)}
        $dropPattern
      }
      INSERT {
        $podTerm ${nt(APPLIED)} ${record.sequence} ; ${nt(WRITE)} ${nt(literal(record.writeId))} .
        ${graphs(record.inserts)}
      }
      WHERE { $markerCheck $dropMatch }
    """.trimIndent()
  }

  private fun graphs(quads: List<Quad>): String =
    quads.groupBy { it.g }.entries.joinToString("\n") { (g, qs) ->
      "GRAPH ${nt(g)} { ${qs.joinToString(" ") { it.triple() }} }"
    }
}
