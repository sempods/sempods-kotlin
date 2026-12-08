package org.sempods.spike.fuseki

import org.eclipse.rdf4j.model.util.Values.literal
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** R4: readers see only complete states. A GET while a PATCH applies (RFC 5789 §2). */
class AtomicApplyTest {

  @ParameterizedTest
  @ValueSource(strings = ["shared", "mem"])
  fun `a read while a large record applies sees the state before or after, never a mix`(name: String) {
    val dataset = Dataset(name)
    val pod = Pod("atomic")
    val store = PodStore(dataset, pod).also { it.create() }
    val c = pod.context("notes")
    val version = ex("version")
    val size = 20_000
    val records = 6L

    fun record(n: Long) = Record(
      sequence = n,
      deletes = if (n > 1) (0 until size).map { Quad(pod.resource("r$it"), version, int(n - 1), c) } else emptyList(),
      inserts = (0 until size).map { Quad(pod.resource("r$it"), version, int(n), c) },
    )
    store.apply(record(1))

    val query = "SELECT ?v (COUNT(*) AS ?n) WHERE { GRAPH ${nt(c)} { ?s ${nt(version)} ?v } } GROUP BY ?v"
    val writing = AtomicBoolean(true)
    val observed = ConcurrentLinkedQueue<Map<Long, Long>>()
    val latencies = ConcurrentLinkedQueue<Long>()
    val readers = Executors.newFixedThreadPool(4)
    repeat(4) {
      readers.submit {
        while (writing.get()) {
          var rows: Map<Long, Long> = emptyMap()
          latencies += millis {
            rows = dataset.select(query).associate {
              it.getValue("v").stringValue().toLong() to it.getValue("n").stringValue().toLong()
            }
          }
          observed += rows
        }
      }
    }
    val applyTimes = (2L..records).map { n -> millis { check(store.apply(record(n)).statusCode() in 200..299) } }
    writing.set(false)
    readers.shutdown()
    readers.awaitTermination(1, java.util.concurrent.TimeUnit.MINUTES)

    val mixed = observed.filter { it.size != 1 || it.values.single() != size.toLong() }
    val versionsSeen = observed.map { it.keys.singleOrNull() }.toSet()
    finding(
      "GET while PATCH",
      "$name: ${observed.size} reads during ${records - 1} applies of ${2 * size} quads " +
        "(apply ${applyTimes.min()}–${applyTimes.max()} ms); read latency ${latencies.min()}–${latencies.max()} ms; " +
        "versions seen $versionsSeen; mixed states ${mixed.size}",
    )
    assertTrue(mixed.isEmpty(), "mixed states: ${mixed.take(3)}")
    assertTrue(observed.size > records, "readers ran during the applies")
  }

  @Test
  fun `a request whose second operation fails applies nothing`() {
    val pod = Pod("abort")
    val c = pod.context("c")
    val response = Fuseki.shared.update(
      """
      INSERT DATA { GRAPH ${nt(c)} { ${nt(pod.resource("x"))} ${nt(ex("p"))} ${nt(literal("1"))} } } ;
      LOAD <http://127.0.0.1:9/nothing> INTO GRAPH ${nt(c)}
      """.trimIndent(),
    )
    val left = Fuseki.shared.count(c)
    finding("GET while PATCH", "a request whose second operation fails answers ${response.statusCode()} and leaves $left statement(s)")
    assertEquals(0, left)
  }
}
