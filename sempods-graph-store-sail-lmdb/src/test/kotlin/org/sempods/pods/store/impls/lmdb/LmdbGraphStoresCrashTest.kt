package org.sempods.pods.store.impls.lmdb

import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.sempods.pods.store.impls.lmdb.LmdbGraphStoreConfig.Partition
import org.sempods.pods.store.spi.GraphScope
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.pods.store.spi.SparqlRead
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit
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

  @TempDir
  lateinit var directory: Path

  @ParameterizedTest
  @EnumSource(Partition::class)
  fun `a write that returned survives a crash while another connection reads the store`(partition: Partition) {
    val writer = podRef()
    // In a shared store, a read of another pod; in a store per pod, the only reader there can be.
    val reader = if (partition == Partition.SHARED) podRef() else writer
    val dropped = podRef()

    val data = directory.resolve("data")
    val output = directory.resolve("writer.log")
    val process = startJava(
      CrashingWriter::class.java, data.toString(), partition.name, writer.name, reader.name, dropped.name,
      output = output,
    )

    val exited = process.waitFor(60, TimeUnit.SECONDS)
    if (!exited) process.destroyForcibly()
    val log = output.readText()
    assertTrue(exited, "the writer waited for the reader:\n$log")
    assertEquals(CrashingWriter.HALTED, process.exitValue(), log)

    storesIn(LmdbGraphStoreConfig(data, partition)).use { stores ->
      val store = assertNotNull(stores.forPod(writer))
      assertEquals(4L, store.applied(), "the sequence of the last write that returned")
      assertEquals(104, store.count(), "the statements of every write that returned")
      val gone = stores.forPod(dropped)
      assertNull(gone?.applied(), "a dropped pod's sequence does not come back")
      assertEquals(0, gone?.count() ?: 0, "a dropped pod's statements do not come back")
    }
  }

  private fun PodGraphStore.count(): Int =
    select(SparqlRead("SELECT ?s WHERE { ?s ?p ?o }", Duration.ofMinutes(1)), GraphScope.AllContexts) { rows -> rows.count() }

  /**
   * Writes to a pod's store while a read of [args]' reader pod has its first row and waits, then
   * halts the JVM without closing anything. Record 0 holds 100 statements, records 1 to 4 one each.
   * A third pod is dropped before the halt.
   */
  internal object CrashingWriter {

    const val HALTED = 42

    @JvmStatic
    fun main(args: Array<String>) {
      val stores = storesIn(LmdbGraphStoreConfig(Path.of(args[0]), Partition.valueOf(args[1])))
      val (writer, reader, dropped) = args.drop(2).map(::podRef)
      setOf(writer, reader, dropped).forEach { pod ->
        stores.create(pod)
        stores.forPod(pod)!!.apply(0, naming(pod, (0 until 100).associate { "r$it" to "name $it" }))
      }

      OpenRead(stores.forPod(reader)!!)

      val store = stores.forPod(writer)!!
      for (sequence in 1L..4L) store.apply(sequence, naming(writer, mapOf("late$sequence" to "name $sequence")))
      stores.drop(dropped)
      println("Applied records 1 to 4 while the read was open")
      System.out.flush()
      Runtime.getRuntime().halt(HALTED)
    }
  }
}
