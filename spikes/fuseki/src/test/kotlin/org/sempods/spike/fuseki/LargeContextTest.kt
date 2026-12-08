package org.sempods.spike.fuseki

import org.eclipse.rdf4j.model.IRI
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * R6: a large commit is applied whole or not at all. Dropping a context is one pattern `DELETE`
 * conditioned on the marker, so the request stays small however large the context is; a large data
 * record is one request too, and this measures how far that carries.
 */
class LargeContextTest {

  private val dataset = Fuseki.shared

  private fun nquads(pod: Pod, c: IRI, size: Int): String = buildString {
    val p = nt(ex("n"))
    val g = nt(c)
    for (i in 0 until size) append("${nt(pod.resource("r$i"))} $p ${nt(int(i.toLong()))} $g .\n")
  }

  @Test
  fun `dropping a large context is one conditional pattern delete`() {
    for (size in listOf(100_000, 300_000)) {
      val pod = Pod("large")
      val store = PodStore(dataset, pod).also { it.create() }
      val c = pod.context("big")
      val load = millis { dataset.load(nquads(pod, c, size)) }

      val refused = millis { store.apply(Record(2, drop = c)) }
      assertEquals(size.toLong(), dataset.count(c), "a drop out of order removes nothing")

      val dropped = millis { check(store.apply(Record(1, drop = c)).statusCode() in 200..299) }
      assertEquals(0, dataset.count(c))
      assertEquals(1, store.marker().sequence)

      dataset.load(nquads(pod, c, size))
      val plainDrop = millis { dataset.updateOk("DROP GRAPH ${nt(c)}") }

      finding(
        "large context",
        "$size statements: GSP load $load ms; conditional drop $dropped ms (request ${store.applyRequest(Record(1, drop = c)).length} bytes); " +
          "refused drop $refused ms; plain DROP GRAPH $plainDrop ms",
      )
    }
  }

  @Test
  fun `a large data record in one request`() {
    for (size in listOf(10_000, 50_000, 100_000)) {
      val pod = Pod("bulk")
      val store = PodStore(dataset, pod).also { it.create() }
      val c = pod.context("bulk")
      val record = Record(1, inserts = (0 until size).map { Quad(pod.resource("r$it"), ex("n"), int(it.toLong()), c) })
      val request = store.applyRequest(record)
      var status = 0
      val took = millis { status = store.apply(record).statusCode() }
      val stored = dataset.count(c)
      finding("large context", "a record of $size inserts: ${request.length / 1024} KiB, answered $status in $took ms, $stored stored")
      assertEquals(size.toLong(), stored)
    }
  }
}
