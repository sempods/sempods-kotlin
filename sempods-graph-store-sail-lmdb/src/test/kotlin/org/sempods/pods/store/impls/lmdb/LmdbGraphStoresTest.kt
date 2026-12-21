package org.sempods.pods.store.impls.lmdb

import org.eclipse.rdf4j.model.util.Values
import org.eclipse.rdf4j.repository.sail.SailRepository
import org.eclipse.rdf4j.sail.lmdb.LmdbStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.api.Test
import org.sempods.SempodsUriBuilder
import org.sempods.pods.store.impls.lmdb.LmdbGraphStoreConfig.Partition
import org.sempods.pods.store.spi.GraphChange
import org.sempods.pods.store.spi.GraphScope
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.spec.PodRef
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readAttributes
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What [LmdbGraphStores] promises beyond the graph store contract: its stores outlive the process
 * that wrote them, the data directory keeps its partition, and a pod's store frees its directory
 * when it is idle or dropped.
 */
class LmdbGraphStoresTest {

  private val data = Files.createTempDirectory("lmdb-graph-stores")
  private val opened = mutableListOf<LmdbGraphStores>()

  private val name = Values.iri("https://schema.org/name")

  @OptIn(ExperimentalPathApi::class)
  @AfterEach
  fun close() {
    opened.forEach(LmdbGraphStores::close)
    data.deleteRecursively()
  }

  private fun open(partition: Partition, idleTimeout: Duration = Duration.ofMinutes(10)) =
    LmdbGraphStores(LmdbGraphStoreConfig(data, partition, idleTimeout = idleTimeout)).also(opened::add)

  private fun context(pod: PodRef) = Values.iri("${pod.uri}/${SempodsUriBuilder.CONTEXT_PATH_PREFIX}main")

  private fun PodGraphStore.write(pod: PodRef, value: String) = assertNotNull(
    apply((applied() ?: -1) + 1, GraphChange.Delta(context(pod), added = listOf(Values.getValueFactory().createStatement(Values.iri("${pod.uri}/a"), name, Values.literal(value))), removed = emptyList())),
  )

  private fun PodGraphStore.names(pod: PodRef): Set<String> =
    resource(Values.iri("${pod.uri}/a"), GraphScope.AllContexts).mapTo(HashSet()) { it.`object`.stringValue() }

  @ParameterizedTest
  @EnumSource(Partition::class)
  fun `a store started again on its directory holds the statements and the sequence it applied`(partition: Partition) {
    val pod = newPodRef()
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
    val pod = newPodRef()
    val small = LmdbGraphStoreConfig(data, Partition.SHARED, sharedTripleMapBytes = SMALL_MAP, sharedValueMapBytes = SMALL_MAP)
    val stores = LmdbGraphStores(small).also(opened::add)
    stores.forPod(pod)!!.write(pod, "before")
    val large = GraphChange.Delta(
      context(pod),
      added = (0 until 20_000).map { i ->
        Values.getValueFactory().createStatement(Values.iri("${pod.uri}/r$i"), name, Values.literal("name $i ${"x".repeat(200)}"))
      },
      removed = emptyList(),
    )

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

    assertTrue("per-pod" in refused.message!!, refused.message)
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
  fun `a data directory that holds stores without its partition is refused`() {
    Files.createDirectories(data.resolve("pods"))

    assertFailsWith<IllegalStateException> { open(Partition.PER_POD) }
  }

  @Test
  fun `a pod's store is there once created, and gone once dropped`() {
    val stores = open(Partition.PER_POD)
    val pod = newPodRef()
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
    val pod = newPodRef()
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
    Files.writeString(data.resolve("sempods-graph-store.properties"), "partition=per-pod\n")

    open(Partition.PER_POD)

    assertFalse(Files.exists(left.parent))
    assertEquals(emptyList(), data.resolve("pods").listDirectoryEntries())
  }

  @Test
  fun `an idle store frees its directory, and opens again on its next use`() {
    val stores = open(Partition.PER_POD, idleTimeout = Duration.ofMillis(50))
    val pod = newPodRef()
    stores.create(pod)
    stores.forPod(pod)!!.write(pod, "before")
    val directory = data.resolve("pods").resolve(pod.name)

    // LmdbStore locks its directory while it is open: another store opens it once ours closed.
    val deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos()
    while (runCatching { SailRepository(LmdbStore(directory.toFile())).apply { init() }.shutDown() }.isFailure) {
      assertTrue(System.nanoTime() < deadline, "the idle store still holds its directory")
      Thread.sleep(20)
    }

    stores.forPod(pod)!!.write(pod, "after")
    assertEquals(setOf("before", "after"), stores.forPod(pod)!!.names(pod))
  }

  private companion object {
    /** Room for a store and a few statements, not for 20,000 long literals. */
    const val SMALL_MAP = 1L shl 20
  }

  @Test
  fun `a name that is no pod name reaches no directory`() {
    val stores = open(Partition.PER_POD)

    assertFailsWith<IllegalArgumentException> {
      stores.create(PodRef(uri = java.net.URI("https://pods.test/x"), name = "../outside", owner = "https://id.test/owner"))
    }
    assertEquals(emptyList(), data.resolve("pods").listDirectoryEntries())
  }
}
