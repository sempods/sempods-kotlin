package org.sempods.pods.store.impls.nativestore

import org.junit.jupiter.api.AfterEach
import org.sempods.pods.store.PodGraphStoresContractTest
import org.sempods.pods.store.impls.nativestore.NativeGraphStoreConfig.Partition
import org.sempods.spec.PodRef
import java.net.URI
import java.nio.file.Files
import java.util.UUID
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

/** The graph store contract against [NativeGraphStores] in [partition], in a data directory of its own. */
abstract class NativeGraphStoresContractTest(partition: Partition) : PodGraphStoresContractTest() {

  private val data = Files.createTempDirectory("native-graph-stores")

  private val native = NativeGraphStores(NativeGraphStoreConfig(data, partition))

  override val stores = native

  override fun mintPod(): PodRef = newPodRef()

  override fun registerPod(pod: PodRef) = Unit

  @OptIn(ExperimentalPathApi::class)
  @AfterEach
  fun close() {
    native.close()
    data.deleteRecursively()
  }
}

class PerPodNativeGraphStoresContractTest : NativeGraphStoresContractTest(Partition.PER_POD)

class SharedNativeGraphStoresContractTest : NativeGraphStoresContractTest(Partition.SHARED)

/** A pod with a name the pod server accepts. */
internal fun newPodRef(): PodRef {
  val name = "pod-${UUID.randomUUID().toString().take(8)}"
  return PodRef(uri = URI("https://pods.test/$name"), name = name, owner = "https://id.test/owner")
}
