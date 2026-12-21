package org.sempods.pods.store.impls.lmdb

import org.junit.jupiter.api.AfterEach
import org.sempods.pods.store.PodGraphStoresContractTest
import org.sempods.pods.store.impls.lmdb.LmdbGraphStoreConfig.Partition
import org.sempods.spec.PodRef
import java.net.URI
import java.nio.file.Files
import java.util.UUID
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

/** The graph store contract against [LmdbGraphStores] in [partition], in a data directory of its own. */
abstract class LmdbGraphStoresContractTest(partition: Partition) : PodGraphStoresContractTest() {

  private val data = Files.createTempDirectory("lmdb-graph-stores")

  private val lmdb = LmdbGraphStores(LmdbGraphStoreConfig(data, partition))

  override val stores = lmdb

  override fun mintPod(): PodRef = newPodRef()

  override fun registerPod(pod: PodRef) = Unit

  @OptIn(ExperimentalPathApi::class)
  @AfterEach
  fun close() {
    lmdb.close()
    data.deleteRecursively()
  }
}

class PerPodLmdbGraphStoresContractTest : LmdbGraphStoresContractTest(Partition.PER_POD)

class SharedLmdbGraphStoresContractTest : LmdbGraphStoresContractTest(Partition.SHARED)

/** A pod with a name the pod server accepts. */
internal fun newPodRef(): PodRef {
  val name = "pod-${UUID.randomUUID().toString().take(8)}"
  return PodRef(uri = URI("https://pods.test/$name"), name = name, owner = "https://id.test/owner")
}
