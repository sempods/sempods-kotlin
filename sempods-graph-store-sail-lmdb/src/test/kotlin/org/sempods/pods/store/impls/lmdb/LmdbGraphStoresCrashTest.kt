package org.sempods.pods.store.impls.lmdb

import org.eclipse.rdf4j.model.util.Values
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.sempods.SempodsUriBuilder
import org.sempods.pods.store.impls.lmdb.LmdbGraphStoreConfig.Partition
import org.sempods.pods.store.spi.GraphChange
import org.sempods.pods.store.spi.GraphScope
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.pods.store.spi.SparqlRead
import org.sempods.spec.PodRef
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.readText
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A write that [PodGraphStore.apply] answered survives the process stopping dead, while another
 * connection still reads the store: the journal deletes the records below the sequence the store
 * answers, so a write still in memory would be lost for good. [CrashingWriter] writes and halts in
 * a JVM of its own; the test opens the directory afterwards.
 */
class LmdbGraphStoresCrashTest {

  private val data = Files.createTempDirectory("lmdb-graph-stores-crash")

  @OptIn(ExperimentalPathApi::class)
  @AfterEach
  fun delete() {
    data.deleteRecursively()
  }

  @ParameterizedTest
  @EnumSource(Partition::class)
  fun `a write that returned survives a crash while another connection reads the store`(partition: Partition) {
    val writer = newPodRef()
    // In a shared store, a read of another pod; in a store per pod, the only reader there can be.
    val reader = if (partition == Partition.SHARED) newPodRef() else writer
    val dropped = if (partition == Partition.SHARED) newPodRef() else null

    val output = data.resolveSibling("${data.fileName}.out")
    val child = ProcessBuilder(
      ProcessHandle.current().info().command().get(),
      "-Djava.io.tmpdir=${System.getProperty("java.io.tmpdir")}",
      CrashingWriter::class.java.name,
      data.toString(),
      partition.key,
      writer.name,
      reader.name,
      dropped?.name ?: NONE,
    ).redirectErrorStream(true).redirectOutput(output.toFile())
    child.environment()["CLASSPATH"] = System.getProperty("java.class.path")
    val process = child.start()

    val exited = process.waitFor(60, TimeUnit.SECONDS)
    if (!exited) process.destroyForcibly()
    val log = runCatching { output.readText() }.getOrDefault("").also { Files.deleteIfExists(output) }
    assertTrue(exited, "the writer waited for the reader:\n$log")
    assertEquals(CrashingWriter.HALTED, process.exitValue(), log)

    LmdbGraphStores(LmdbGraphStoreConfig(data, partition)).use { stores ->
      val store = assertNotNull(stores.forPod(writer))
      assertEquals(4L, store.applied(), "the sequence of the last write that returned")
      assertEquals(104, store.count(), "the statements of every write that returned")
      if (dropped != null) {
        val gone = assertNotNull(stores.forPod(dropped))
        assertNull(gone.applied(), "a dropped pod's sequence does not come back")
        assertEquals(0, gone.count(), "a dropped pod's statements do not come back")
      }
    }
  }

  private fun PodGraphStore.count(): Int =
    select(SparqlRead("SELECT ?s WHERE { ?s ?p ?o }", Duration.ofMinutes(1)), GraphScope.AllContexts) { rows -> rows.count() }

  /**
   * Writes to a pod's store while a read of [args]' reader pod has its first row and waits, then
   * halts the JVM without closing anything. Record 0 holds 100 statements, records 1 to 4 one each;
   * in a shared store, a third pod is dropped as well.
   */
  internal object CrashingWriter {

    const val HALTED = 42

    @JvmStatic
    fun main(args: Array<String>) {
      val (data, partition, writer, reader, dropped) = args
      val stores = LmdbGraphStores(LmdbGraphStoreConfig(Path.of(data), Partition.entries.single { it.key == partition }))
      val pods = listOf(writer, reader, dropped).filter { it != NONE }.distinct().map(::podRef)
      pods.forEach(stores::create)
      pods.forEach { pod -> stores.forPod(pod)!!.apply(0, names(pod, 0 until 100)) }

      val reading = CountDownLatch(1)
      thread(isDaemon = true) {
        val query = SparqlRead("SELECT ?s WHERE { ?s ?p ?o }", Duration.ofMinutes(5))
        stores.forPod(podRef(reader))!!.select(query, GraphScope.AllContexts) { rows ->
          rows.next()
          reading.countDown()
          Thread.sleep(Long.MAX_VALUE)
        }
      }
      check(reading.await(30, TimeUnit.SECONDS)) { "the read did not start" }

      val store = stores.forPod(podRef(writer))!!
      for (sequence in 1L..4L) store.apply(sequence, names(podRef(writer), (99 + sequence.toInt()).let { it..it }))
      if (dropped != NONE) stores.drop(podRef(dropped))
      println("Applied records 1 to 4 while the read was open")
      System.out.flush()
      Runtime.getRuntime().halt(HALTED)
    }

    private fun names(pod: PodRef, range: IntRange) = GraphChange.Delta(
      Values.iri("${pod.uri}/${SempodsUriBuilder.CONTEXT_PATH_PREFIX}main"),
      added = range.map { i ->
        Values.getValueFactory().createStatement(Values.iri("${pod.uri}/r$i"), Values.iri("https://schema.org/name"), Values.literal("name $i"))
      },
      removed = emptyList(),
    )
  }

  private companion object {
    const val NONE = "-"

    fun podRef(name: String) = PodRef(uri = URI("https://pods.test/$name"), name = name, owner = "https://id.test/owner")
  }
}
