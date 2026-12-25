package org.sempods.pods.store.impls.lmdb

import org.junit.jupiter.api.AfterEach
import org.sempods.pods.store.PodGraphStoresContractTest
import org.sempods.pods.store.impls.lmdb.LmdbGraphStoreConfig.Partition
import org.sempods.spec.PodRef
import java.nio.file.Files
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

/** The graph store contract against [LmdbGraphStores] in [partition], in a data directory of its own. */
abstract class LmdbGraphStoresContractTest(partition: Partition) : PodGraphStoresContractTest() {

  private val data = Files.createTempDirectory("lmdb-graph-stores")

  override val stores = storesIn(LmdbGraphStoreConfig(data, partition))

  override fun mintPod(): PodRef = podRef()

  override fun registerPod(pod: PodRef) = Unit

  @OptIn(ExperimentalPathApi::class)
  @AfterEach
  fun close() {
    stores.close()
    data.deleteRecursively()
  }
}

class PerPodLmdbGraphStoresContractTest : LmdbGraphStoresContractTest(Partition.PER_POD)

class SharedLmdbGraphStoresContractTest : LmdbGraphStoresContractTest(Partition.SHARED)
