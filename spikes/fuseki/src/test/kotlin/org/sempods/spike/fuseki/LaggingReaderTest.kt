package org.sempods.spike.fuseki

import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * D8: a read from a store behind the head. Record *n* sets the resource's version to *n*, so the
 * sequence a read is labelled with can be checked against the state it came with.
 *
 * A label below the state breaks the promise of §"Reads behind the head": a client that sends that
 * label back can be served an older state than the one it already saw.
 */
class LaggingReaderTest {

  private val pod = Pod("lag")
  private val c = pod.context("notes")
  private val r = pod.resource("notes/1")
  private val version = ex("version")
  private val primary = PodStore(Fuseki.shared, pod)
  private val replica = PodStore(Fuseki.replica, pod)

  private fun record(n: Long) = Record(
    sequence = n,
    deletes = if (n > 1) listOf(Quad(r, version, int(n - 1), c)) else emptyList(),
    inserts = listOf(Quad(r, version, int(n), c)),
  )

  /** A client's read: scoped through the protocol, so the marker is out of its reach. */
  private fun scopedVersion(): Long =
    Fuseki.replica.select("SELECT ?v WHERE { ${nt(r)} ${nt(version)} ?v }", ProtocolDataset.of(listOf(c)))
      .single().getValue("v").stringValue().toLong()

  /** A read the server builds itself: it names its contexts in the text and reads the marker beside them. */
  private fun versionWithMarker(): Pair<Long, Long> {
    val row = Fuseki.replica.select(
      "SELECT ?seq ?v WHERE { ${nt(pod.iri)} ${nt(APPLIED)} ?seq . GRAPH ${nt(c)} { ${nt(r)} ${nt(version)} ?v } }",
    ).single()
    return row.getValue("seq").stringValue().toLong() to row.getValue("v").stringValue().toLong()
  }

  @Test
  fun `the label of a read while the store applies`() {
    replica.create()
    replica.apply(record(1))
    val applying = AtomicBoolean(true)
    val pool = Executors.newSingleThreadExecutor()
    val applier = pool.submit {
      var n = 2L
      while (applying.get()) check(replica.apply(record(n++)).statusCode() in 200..299)
    }

    val reads = 400
    var labelBeforeBelowState = 0
    var labelAfterBelowState = 0
    var oneQueryMismatch = 0
    repeat(reads) {
      val before = replica.marker().sequence
      val state = scopedVersion()
      val after = replica.marker().sequence
      if (before < state) labelBeforeBelowState++
      if (after < state) labelAfterBelowState++
      val (seq, v) = versionWithMarker()
      if (seq != v) oneQueryMismatch++
    }
    applying.set(false)
    applier.get(1, TimeUnit.MINUTES)
    pool.shutdown()

    finding(
      "lagging reader",
      "$reads reads while the store applied ${replica.marker().sequence} records: the marker read before the data " +
        "labelled a newer state $labelBeforeBelowState time(s), the marker read after it $labelAfterBelowState, " +
        "the marker read in the same query mismatched $oneQueryMismatch",
    )
    assertEquals(0, labelAfterBelowState)
    assertEquals(0, oneQueryMismatch)
  }

  @Test
  fun `a read that names a sequence on a replica behind the primary`() {
    primary.create()
    replica.create()
    val last = 300L
    val pool = Executors.newFixedThreadPool(2)
    val writer = pool.submit { (1L..last).forEach { check(primary.apply(record(it)).statusCode() in 200..299) } }
    val follower = pool.submit {
      // The replica follows the primary's marker, behind it.
      var next = 1L
      while (next <= last) {
        if (primary.marker().sequence >= next) check(replica.apply(record(next++)).statusCode() in 200..299) else Thread.sleep(2)
      }
    }

    var reads = 0
    var tooOld = 0
    var lag = 0L
    val waits = mutableListOf<Long>()
    while (!follower.isDone) {
      val named = primary.marker().sequence
      lag = maxOf(lag, named - replica.marker().sequence)
      waits += millis { waitFor(named, Duration.ofSeconds(30)) }
      reads++
      if (named > 0 && scopedVersion() < named) tooOld++
    }
    writer.get()
    follower.get()
    pool.shutdown()

    finding(
      "lagging reader",
      "$reads reads naming the primary's head on a replica up to $lag records behind: waited up to ${waits.max()} ms " +
        "(median ${waits.sorted()[waits.size / 2]} ms), $tooOld served an older state",
    )
    assertEquals(0, tooOld)
  }

  private fun waitFor(sequence: Long, deadline: Duration) {
    val start = System.nanoTime()
    while (replica.marker().sequence < sequence) {
      check(System.nanoTime() - start < deadline.toNanos()) { "503: the replica did not reach $sequence" }
      Thread.sleep(2)
    }
  }
}
