package org.sempods.spike.fuseki

import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * R4 and R6 across a crash: Fuseki's JVM is killed (SIGKILL) while a large record applies, and the
 * container's `run.sh` starts it again. After the restart the record is in the store whole, with the
 * marker moved, or not at all. Runs only with `-PspikeCrash=true`.
 */
@EnabledIfSystemProperty(named = "spike.crash", matches = "true")
class CrashTest {

  private val cli = System.getProperty("spike.containerCli") ?: "docker"
  private val container = System.getProperty("spike.container") ?: "sempods-spike-fuseki"

  @Test
  fun `a kill during a large apply leaves the record whole or absent`() {
    val size = 100_000
    for (delay in listOf(200L, 800L, 1_500L, 2_500L, 4_000L, 6_000L)) {
      val pod = Pod("crash")
      val store = PodStore(Fuseki.shared, pod).also { it.create() }
      val c = pod.context("bulk")
      val record = Record(1, inserts = (0 until size).map { Quad(pod.resource("r$it"), ex("n"), int(it.toLong()), c) })
      val request = store.applyRequest(record)

      val pool = Executors.newSingleThreadExecutor()
      val sent = pool.submit<Int> { runCatching { Fuseki.shared.update(request).statusCode() }.getOrDefault(-1) }
      Thread.sleep(delay)
      run(cli, "exec", container, "sh", "-c", "kill -9 \"$(cat /fuseki/fuseki.pid)\"")
      val answer = sent.get()
      pool.shutdown()
      Thread.sleep(1_000)
      awaitUp()

      val count = Fuseki.shared.count(c)
      val marker = store.marker().sequence
      finding("crash", "killed $delay ms into a $size-quad apply (answer $answer): $count stored, marker $marker")
      assertTrue((count == 0L && marker == 0L) || (count == size.toLong() && marker == 1L), "count $count, marker $marker")
    }
  }

  private fun run(vararg command: String) {
    val process = ProcessBuilder(*command).redirectErrorStream(true).start()
    val output = process.inputStream.readBytes().decodeToString()
    check(process.waitFor() == 0) { "${command.joinToString(" ")}: $output" }
  }

  private fun awaitUp() {
    val start = System.nanoTime()
    while (System.nanoTime() - start < Duration.ofMinutes(2).toNanos()) {
      val up = runCatching {
        Fuseki.http.send(
          HttpRequest.newBuilder(URI("${Fuseki.base}/\$/ping")).timeout(Duration.ofSeconds(2)).GET().build(),
          HttpResponse.BodyHandlers.discarding(),
        ).statusCode() == 200
      }.getOrDefault(false)
      if (up) return
      Thread.sleep(500)
    }
    error("Fuseki did not come back")
  }
}
