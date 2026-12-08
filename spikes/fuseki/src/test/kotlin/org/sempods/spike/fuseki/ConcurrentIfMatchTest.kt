package org.sempods.spike.fuseki

import org.eclipse.rdf4j.model.util.Values.literal
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import kotlin.test.assertEquals

/**
 * Concurrent `If-Match`: writers that read the same head and the same tag each stage a record under
 * the same next sequence. Nothing serializes them here — no pod-layer lock, no journal — so this asks
 * whether the store's own condition on the marker is enough to let exactly one of them in.
 */
class ConcurrentIfMatchTest {

  @ParameterizedTest
  @ValueSource(strings = ["shared", "mem"])
  fun `one record applies, the others change nothing, and each writer can tell which happened`(name: String) {
    val dataset = Dataset(name)
    val pod = Pod("ifmatch")
    val store = PodStore(dataset, pod).also { it.create() }
    val c = pod.context("notes")
    val r = pod.resource("notes/1")
    val value = ex("value")
    store.apply(Record(1, inserts = listOf(Quad(r, value, literal("v0"), c))))

    fun values() = dataset.select("SELECT ?v WHERE { GRAPH ${nt(c)} { ${nt(r)} ${nt(value)} ?v } }").map { it.getValue("v").stringValue() }

    val writers = 8
    val rounds = 30
    val pool = Executors.newFixedThreadPool(writers)
    try {
      repeat(rounds) { round ->
        val head = store.marker()
        val current = values().single() // what every writer read: the same representation, the same tag
        val barrier = CyclicBarrier(writers)
        val outcomes = (0 until writers).map { w ->
          pool.submit<Int> {
            val record = Record(
              sequence = head.sequence + 1,
              writeId = "round$round-writer$w",
              deletes = listOf(Quad(r, value, literal(current), c)),
              inserts = listOf(Quad(r, value, literal("round$round-writer$w"), c)),
            )
            barrier.await()
            val response = store.apply(record)
            check(response.statusCode() in 200..299) { response.body() }
            // The answer does not say whether the condition held; the marker does.
            if (store.marker().writeId == record.writeId) 200 else 412
          }
        }.map { it.get() }

        assertEquals(1, outcomes.count { it == 200 }, "round $round: $outcomes")
        val winner = store.marker().writeId
        assertEquals(listOf(winner), values(), "round $round: the winner's value, alone")
      }
    } finally {
      pool.shutdownNow()
    }
    finding("concurrent If-Match", "$name: $rounds rounds of $writers writers on one tag: exactly one record applied each round")
  }
}
