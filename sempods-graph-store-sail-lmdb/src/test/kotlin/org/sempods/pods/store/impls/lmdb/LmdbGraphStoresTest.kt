package org.sempods.pods.store.impls.lmdb

import org.eclipse.rdf4j.model.util.Values
import org.eclipse.rdf4j.repository.sail.SailRepository
import org.eclipse.rdf4j.sail.lmdb.LmdbStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.sempods.pods.store.impls.lmdb.LmdbGraphStoreConfig.Partition
import org.sempods.pods.store.spi.GraphScope
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.spec.PodRef
import java.net.URI
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.io.path.deleteExisting
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readAttributes
import kotlin.io.path.readText
import kotlin.system.exitProcess
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What [LmdbGraphStores] promises beyond the graph store contract: its stores outlive the process
 * that wrote them, the data directory keeps its partition and one instance at a time, a pod's store
 * frees its directory when it is idle, one too many or dropped, and closing ends every use.
 */
class LmdbGraphStoresTest {

  @TempDir
  lateinit var data: Path

  private val opened = mutableListOf<LmdbGraphStores>()

  @AfterEach
  fun close() {
    opened.forEach(LmdbGraphStores::close)
  }

  private fun open(config: LmdbGraphStoreConfig) = storesIn(config).also(opened::add)

  private fun open(partition: Partition) = open(LmdbGraphStoreConfig(data, partition))

  /** Adds [name] to the names of [pod]'s resource `a`. */
  private fun PodGraphStore.write(pod: PodRef, name: String) =
    assertNotNull(apply((applied() ?: -1) + 1, naming(pod, mapOf("a" to name))))

  private fun PodGraphStore.names(pod: PodRef): Set<String> =
    resource(Values.iri("${pod.uri}/a"), GraphScope.AllContexts).mapTo(HashSet()) { it.`object`.stringValue() }

  private fun directoryOf(pod: PodRef): Path = data.resolve("pods").resolve(pod.name)

  /** Whether [pod]'s store is closed: LmdbStore locks its directory while it is open. */
  private fun isClosed(pod: PodRef): Boolean =
    runCatching { SailRepository(LmdbStore(directoryOf(pod).toFile())).apply { init() }.shutDown() }.isSuccess

  private fun hundredNames(pod: PodRef) = naming(pod, (0 until 100).associate { "r$it" to "name $it" })

  @ParameterizedTest
  @EnumSource(Partition::class)
  fun `a store started again on its directory holds the statements and the sequence it applied`(partition: Partition) {
    val pod = podRef()
    val first = open(partition)
    first.create(pod)
    first.forPod(pod)!!.write(pod, "one")
    first.forPod(pod)!!.write(pod, "two")
    first.close()

    val again = assertNotNull(open(partition).forPod(pod))

    assertEquals(1L, again.applied())
    assertEquals(setOf("one", "two"), again.names(pod))
  }

  @Test
  fun `a write past the shared store's maps fails, leaves the store at its sequence, and applies once they are larger`() {
    val pod = podRef()
    val stores = open(LmdbGraphStoreConfig(data, Partition.SHARED, sharedTripleMapBytes = SMALL_MAP, sharedValueMapBytes = SMALL_MAP))
    stores.forPod(pod)!!.write(pod, "before")
    val large = naming(pod, (0 until 2_000).associate { i -> "r$i" to "name $i ${"x".repeat(1_000)}" })

    val full = assertNotNull(runCatching { stores.forPod(pod)!!.apply(1, large) }.exceptionOrNull(), "the write fits $SMALL_MAP bytes")
    // What an operator finds in the log, under the pod layer's "did not apply it".
    assertTrue("MDB_MAP_FULL" in full.message.orEmpty(), full.message)
    assertEquals(0L, stores.forPod(pod)!!.applied(), "a write that failed moves no sequence")
    assertEquals(setOf("before"), stores.forPod(pod)!!.names(pod))
    stores.close()

    val again = assertNotNull(open(Partition.SHARED).forPod(pod))
    assertNotNull(again.apply(1, large))
    assertEquals(1L, again.applied())
  }

  @Test
  fun `a data directory refuses a start with another partition`() {
    open(Partition.PER_POD).close()

    val refused = assertFailsWith<IllegalStateException> { open(Partition.SHARED) }

    assertTrue("PER_POD" in refused.message!!, refused.message)
    open(Partition.PER_POD)
  }

  @Test
  fun `a second instance on the data directory is refused until the first closes`() {
    val first = open(Partition.PER_POD)

    val refused = assertFailsWith<IllegalStateException> { open(Partition.PER_POD) }

    assertTrue("in use" in refused.message!!, refused.message)
    first.close()
    open(Partition.PER_POD)
  }

  @Test
  fun `a second instance refused in this process leaves the directory locked for others`() {
    open(Partition.PER_POD)
    assertFailsWith<IllegalStateException> { open(Partition.PER_POD) }

    val output = Files.createTempFile("second-server", ".log")
    val other = startJava(SecondServer::class.java, data.toString(), output = output)

    assertTrue(other.waitFor(60, TimeUnit.SECONDS), "the other process did not end")
    assertEquals(SecondServer.REFUSED, other.exitValue(), output.readText())
    output.deleteExisting()
  }

  /** Starts on the data directory another process holds. */
  internal object SecondServer {

    const val REFUSED = 43

    @JvmStatic
    fun main(args: Array<String>) {
      val refused = runCatching { storesIn(LmdbGraphStoreConfig(Path.of(args[0]))) }.exceptionOrNull()
      println(refused ?: "opened the directory")
      exitProcess(if (refused is IllegalStateException && "in use" in refused.message.orEmpty()) REFUSED else 0)
    }
  }

  @Test
  fun `a data directory made here is open to its owner alone, and one that is there keeps its permissions`() {
    assumeTrue("posix" in FileSystems.getDefault().supportedFileAttributeViews())
    val made = data.resolve("parent").resolve("graphs")
    open(LmdbGraphStoreConfig(made))
    assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(made)))

    val there = Files.createDirectory(data.resolve("there"))
    Files.setPosixFilePermissions(there, PosixFilePermissions.fromString("rwxr-x---"))
    open(LmdbGraphStoreConfig(there))
    assertEquals("rwxr-x---", PosixFilePermissions.toString(Files.getPosixFilePermissions(there)))
  }

  @ParameterizedTest
  @EnumSource(Partition::class)
  fun `closed stores refuse every use, and the next instance on the directory serves both pods`(partition: Partition) {
    val used = podRef()
    val unused = podRef()
    open(partition).use { stores ->
      listOf(used, unused).forEach { pod ->
        stores.create(pod)
        stores.forPod(pod)!!.write(pod, "held")
      }
    }
    val stores = open(partition)
    val handedOut = stores.forPod(used)!!
    assertEquals(0L, handedOut.applied())

    stores.close()

    assertFailsWith<IllegalStateException> { handedOut.applied() }
    assertFailsWith<IllegalStateException> { stores.forPod(used)!!.applied() }
    assertFailsWith<IllegalStateException>("a pod not used since the start") { stores.forPod(unused)!!.applied() }
    assertFailsWith<IllegalStateException> { stores.drop(used) }
    val next = open(partition)
    listOf(used, unused).forEach { pod -> assertEquals(setOf("held"), next.forPod(pod)!!.names(pod)) }
  }

  @ParameterizedTest
  @EnumSource(Partition::class)
  fun `closing cuts off a read that outlasts its time`(partition: Partition) {
    val stores = open(partition)
    val pod = podRef()
    stores.create(pod)
    stores.forPod(pod)!!.apply(0, hundredNames(pod))
    val read = OpenRead(stores.forPod(pod)!!)

    assertTimeoutPreemptively(Duration.ofSeconds(30)) { stores.close(Duration.ofMillis(100)) }

    assertFailsWith<ExecutionException> { read.finish() }
    assertEquals(0L, open(partition).forPod(pod)!!.applied())
  }

  @Test
  fun `a drop cuts off a read that does not end`() {
    val stores = open(Partition.PER_POD)
    val pod = podRef()
    stores.create(pod)
    stores.forPod(pod)!!.apply(0, hundredNames(pod))
    val read = OpenRead(stores.forPod(pod)!!)

    assertTimeoutPreemptively(Duration.ofSeconds(30)) { stores.drop(pod) }

    assertFailsWith<ExecutionException> { read.finish() }
    assertFalse(Files.exists(directoryOf(pod)))
  }

  @Test
  fun `a pod's store takes 100,000 statements while a read of it stays open`() {
    val stores = open(Partition.PER_POD)
    val pod = podRef()
    stores.create(pod)
    val store = stores.forPod(pod)!!
    store.apply(0, naming(pod, (0 until 4_000).associate { "r$it" to "name $it" }))
    val read = OpenRead(store)

    // More statements than RDF4J's own start size holds: growing waits for the read, and then cuts it off.
    for (sequence in 1L..10L) {
      store.apply(sequence, naming(pod, (0 until 10_000).associate { "r$sequence-$it" to "name $sequence $it" }))
    }

    assertEquals(4_000, read.finish(), "the read ends on the state it began with")
  }

  @Test
  fun `opening one store more than the most closes the longest unused, and none in use`() {
    val stores = open(LmdbGraphStoreConfig(data, maxOpenStores = 2))
    val pods = List(4) { podRef() }
    val (inUse, longestUnused, second, third) = pods
    listOf(inUse, longestUnused).forEach(stores::create)
    stores.forPod(inUse)!!.apply(0, hundredNames(inUse))
    stores.forPod(longestUnused)!!.write(longestUnused, "held")
    val read = OpenRead(stores.forPod(inUse)!!)

    stores.create(second)
    assertTrue(isClosed(longestUnused))
    stores.create(third)

    assertTrue(isClosed(second))
    assertFalse(isClosed(third))
    assertEquals(100, read.finish(), "the store in use stayed open, though it was opened first")
    assertEquals(setOf("held"), stores.forPod(longestUnused)!!.names(longestUnused), "a closed store opens again")
  }

  @Test
  fun `a pod's store is there once created, and gone once dropped`() {
    val stores = open(Partition.PER_POD)
    val pod = podRef()
    assertNull(stores.forPod(pod))

    stores.create(pod)
    stores.forPod(pod)!!.write(pod, "held")
    val beforeDrop = assertNotNull(stores.forPod(pod))
    stores.drop(pod)

    assertNull(stores.forPod(pod))
    assertFalse(Files.exists(data.resolve("pods").resolve(pod.name)))
    assertFailsWith<IllegalStateException>("a store handed out before the drop refuses a use") { beforeDrop.applied() }
    stores.create(pod)
    assertNull(stores.forPod(pod)!!.applied(), "a pod created again under the name starts with a store that applied none")
  }

  @Test
  fun `a drop that cannot look at the pod's directory fails, and leaves its store`() {
    assumeTrue("posix" in FileSystems.getDefault().supportedFileAttributeViews())
    val stores = open(Partition.PER_POD)
    val pod = podRef()
    stores.create(pod)
    stores.forPod(pod)!!.write(pod, "kept")
    val pods = data.resolve("pods")
    val permissions = Files.getPosixFilePermissions(pods)

    Files.setPosixFilePermissions(pods, PosixFilePermissions.fromString("rw-------"))
    try {
      assumeTrue(runCatching { pods.resolve(pod.name).readAttributes<BasicFileAttributes>() }.isFailure, "the process searches any directory")
      assertFailsWith<AccessDeniedException> { stores.drop(pod) }
    } finally {
      Files.setPosixFilePermissions(pods, permissions)
    }

    assertEquals(0L, stores.forPod(pod)!!.applied())
    assertEquals(setOf("kept"), stores.forPod(pod)!!.names(pod))
  }

  @Test
  fun `a drop that stopped half way is deleted on the next start`() {
    val left = Files.createDirectories(data.resolve("pods").resolve(".dropped-pod-a-1").resolve("inner"))

    open(Partition.PER_POD)

    assertFalse(Files.exists(left.parent))
    assertEquals(emptyList(), data.resolve("pods").listDirectoryEntries())
  }

  @Test
  fun `what a drop left behind and nobody can delete does not stop the start`() {
    assumeTrue("posix" in FileSystems.getDefault().supportedFileAttributeViews())
    val pod = podRef()
    open(Partition.PER_POD).use { it.create(pod) }
    val left = Files.createDirectories(data.resolve("pods").resolve(".dropped-pod-a-1").resolve("inner"))
    Files.createFile(left.resolve("data.mdb"))
    Files.setPosixFilePermissions(left, PosixFilePermissions.fromString("r-x------"))
    try {
      assumeTrue(runCatching { Files.createFile(left.resolve("probe")) }.isFailure, "the process writes any directory")

      assertNotNull(open(Partition.PER_POD).forPod(pod))

      assertTrue(Files.exists(left))
    } finally {
      Files.setPosixFilePermissions(left, PosixFilePermissions.fromString("rwx------"))
    }
  }

  @Test
  fun `an idle store frees its directory, and opens again on its next use`() {
    val stores = open(LmdbGraphStoreConfig(data, idleTimeout = Duration.ofMillis(50)))
    val pod = podRef()
    stores.create(pod)
    stores.forPod(pod)!!.write(pod, "before")

    val deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos()
    while (!isClosed(pod)) {
      assertTrue(System.nanoTime() < deadline, "the idle store still holds its directory")
      Thread.sleep(20)
    }

    stores.forPod(pod)!!.write(pod, "after")
    assertEquals(setOf("before", "after"), stores.forPod(pod)!!.names(pod))
  }

  @Test
  fun `a name that is no pod name reaches no directory`() {
    val stores = open(Partition.PER_POD)

    assertFailsWith<IllegalArgumentException> {
      stores.create(PodRef(uri = URI("https://pods.test/x"), name = "../outside", owner = "https://id.test/owner"))
    }
    assertEquals(emptyList(), data.resolve("pods").listDirectoryEntries())
  }

  private companion object {
    /** Room for a store and a few statements, not for 2,000 literals of 1,000 characters. */
    const val SMALL_MAP = 1L shl 20
  }
}
