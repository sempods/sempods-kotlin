package org.sempods.spike.fuseki

import org.eclipse.rdf4j.model.util.Values.literal
import java.net.Socket
import java.net.URI
import java.net.http.HttpTimeoutException
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * A lost answer (D5: "a failed or unanswered apply is repeated before the pod serves the next
 * request"). The writer does not know whether the store applied the record, so it applies it again —
 * or reads the marker, which says.
 */
class LostAnswerTest {

  private val dataset = Fuseki.shared

  private fun bigRecord(pod: Pod, size: Int, sequence: Long = 1): Record {
    val c = pod.context("bulk")
    return Record(sequence, inserts = (0 until size).map { Quad(pod.resource("r$it"), ex("n"), int(it.toLong()), c) })
  }

  @Test
  fun `the answer is lost after the request went out, and the writer applies again`() {
    val pod = Pod("lost")
    val store = PodStore(dataset, pod).also { it.create() }
    val record = bigRecord(pod, 1_000)

    rawPost("/${dataset.name}", record.let(store::applyRequest).toByteArray(), readAnswer = false)
    val again = store.apply(record)

    assertEquals(1, store.marker().sequence)
    assertEquals(1_000, dataset.count(pod.context("bulk")))
    finding("lost answer", "a repeated apply after a lost answer answers ${again.statusCode()} and leaves one copy")
  }

  @Test
  fun `does Fuseki finish an update whose client went away`() {
    val pod = Pod("gone")
    val store = PodStore(dataset, pod).also { it.create() }
    rawPost("/${dataset.name}", store.applyRequest(bigRecord(pod, 1_000)).toByteArray(), readAnswer = false)
    val waited = waitForMarker(store, 1, Duration.ofSeconds(10))
    finding("lost answer", "a client that closes after sending: Fuseki applied the update anyway: ${waited != null} (after ${waited} ms)")
  }

  @Test
  fun `the client times out while Fuseki still applies, and a repeat waits for it and changes nothing`() {
    val pod = Pod("timeout")
    val store = PodStore(dataset, pod).also { it.create() }
    val record = bigRecord(pod, 100_000)
    val request = store.applyRequest(record)

    assertFailsWith<HttpTimeoutException> { dataset.update(request, Duration.ofMillis(300)) }
    val repeat = millis { store.apply(record).also { check(it.statusCode() in 200..299) } }

    assertEquals(1, store.marker().sequence)
    assertEquals(100_000, dataset.count(pod.context("bulk")))
    finding(
      "lost answer",
      "a ${request.length / 1024} KiB apply abandoned after 300 ms; the repeat took $repeat ms and left exactly one copy",
    )

    val other = Pod("timeout")
    val otherStore = PodStore(dataset, other).also { it.create() }
    assertFailsWith<HttpTimeoutException> { dataset.update(otherStore.applyRequest(bigRecord(other, 100_000)), Duration.ofMillis(300)) }
    val committed = waitForMarker(otherStore, 1, Duration.ofSeconds(60))
    finding("lost answer", "an abandoned 100k-quad apply committed on its own: ${committed != null} (after $committed ms)")
  }

  @Test
  fun `a request cut off after a complete operation applies that operation`() {
    val pod = Pod("cut")
    fun first(c: org.eclipse.rdf4j.model.IRI) =
      "INSERT DATA { GRAPH ${nt(c)} { ${nt(pod.resource("x"))} ${nt(ex("p"))} ${nt(literal("1"))} } } ;\n"
    fun whole(c: org.eclipse.rdf4j.model.IRI) =
      first(c) + "INSERT DATA { GRAPH ${nt(c)} { ${nt(pod.resource("y"))} ${nt(ex("p"))} ${nt(literal("2"))} } }"
    val byLength = pod.context("length")
    val byChunk = pod.context("chunk")

    // Declared length, fewer bytes.
    rawPost("/${dataset.name}", whole(byLength).toByteArray(), sendBytes = first(byLength).toByteArray().size, readAnswer = false)
    // Chunked, without the closing chunk.
    rawPost("/${dataset.name}", whole(byChunk).toByteArray(), sendBytes = first(byChunk).toByteArray().size, chunked = true, readAnswer = false)
    Thread.sleep(1_000)

    finding(
      "lost answer",
      "a body cut after a complete operation applies ${dataset.count(byLength)} of 2 statements with Content-Length, " +
        "${dataset.count(byChunk)} of 2 chunked",
    )
    assertEquals(1, dataset.count(byLength))
    assertEquals(1, dataset.count(byChunk))
  }

  @Test
  fun `a single-operation apply cut off anywhere applies nothing`() {
    val outcomes = mutableListOf<String>()
    for (chunked in listOf(false, true)) {
      for (fraction in listOf(0.1, 0.5, 0.9, 0.999)) {
        val pod = Pod("cut")
        val store = PodStore(dataset, pod).also { it.create() }
        val request = store.applyRequest(bigRecord(pod, 1_000)).toByteArray()
        rawPost("/${dataset.name}", request, sendBytes = (request.size * fraction).toInt(), chunked = chunked, readAnswer = false)
        Thread.sleep(300)
        outcomes += "${if (chunked) "chunked" else "length"} cut at $fraction: marker ${store.marker().sequence}, " +
          "${dataset.count(pod.context("bulk"))} stored"
        assertEquals(0, store.marker().sequence)
        assertEquals(0, dataset.count(pod.context("bulk")))
      }
    }
    finding("lost answer", "a one-operation apply cut off: $outcomes")
  }

  private fun waitForMarker(store: PodStore, sequence: Long, deadline: Duration): Long? {
    val start = System.nanoTime()
    while (System.nanoTime() - start < deadline.toNanos()) {
      if (store.marker().sequence >= sequence) return (System.nanoTime() - start) / 1_000_000
      Thread.sleep(50)
    }
    return null
  }
}

/**
 * A `POST` over a bare socket, for what an HTTP client will not do: close before the answer, or send
 * fewer bytes than it declared.
 */
fun rawPost(
  path: String,
  body: ByteArray,
  sendBytes: Int = body.size,
  chunked: Boolean = false,
  readAnswer: Boolean,
  contentType: String = "application/sparql-update",
): String? {
  val uri = URI(Fuseki.base)
  Socket(uri.host, uri.port).use { socket ->
    val out = socket.getOutputStream()
    val framing = if (chunked) "Transfer-Encoding: chunked" else "Content-Length: ${body.size}"
    out.write("POST $path HTTP/1.1\r\nHost: ${uri.host}:${uri.port}\r\nContent-Type: $contentType\r\n$framing\r\nConnection: close\r\n\r\n".toByteArray())
    if (chunked) {
      out.write("${Integer.toHexString(sendBytes)}\r\n".toByteArray())
      out.write(body, 0, sendBytes)
      out.write("\r\n".toByteArray())
    } else {
      out.write(body, 0, sendBytes)
    }
    out.flush()
    if (!readAnswer) return null
    socket.soTimeout = 30_000
    return socket.getInputStream().readBytes().decodeToString()
  }
}
