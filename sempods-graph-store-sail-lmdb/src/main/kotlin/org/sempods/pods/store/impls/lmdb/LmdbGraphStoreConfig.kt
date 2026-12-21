package org.sempods.pods.store.impls.lmdb

import java.nio.file.Path
import java.time.Duration

/**
 * What a deployment tells [LmdbGraphStores] about its data directory. Nothing in this module reads
 * an environment variable: the composition that installs [LmdbGraphStoreModule] builds this.
 *
 * @property dataDirectory where the stores keep their files. Created if it is not there.
 * @property partition how the pods share stores. The directory keeps the first one it was started
 *   with, and refuses a start with another.
 * @property forceSync whether each commit waits until the operating system wrote it to disk. Off,
 *   a power loss can take the last commits that a client was told succeeded.
 * @property idleTimeout how long a pod's store stays open after its last use, in [Partition.PER_POD].
 * @property sharedTripleMapBytes the most the [Partition.SHARED] store's statements may take, in
 *   bytes. A write past it fails and is applied again once a restart raised it. A store per pod
 *   grows instead.
 * @property sharedValueMapBytes the same for the IRIs and literals of the [Partition.SHARED] store.
 */
data class LmdbGraphStoreConfig @JvmOverloads constructor(
  val dataDirectory: Path,
  val partition: Partition = Partition.PER_POD,
  val forceSync: Boolean = true,
  val idleTimeout: Duration = Duration.ofMinutes(10),
  val sharedTripleMapBytes: Long = DEFAULT_SHARED_MAP_BYTES,
  val sharedValueMapBytes: Long = DEFAULT_SHARED_MAP_BYTES,
) {

  init {
    require(!idleTimeout.isNegative && !idleTimeout.isZero) { "the idle timeout must be positive, got $idleTimeout" }
    require(sharedTripleMapBytes > 0 && sharedValueMapBytes > 0) {
      "the shared map sizes must be positive, got $sharedTripleMapBytes and $sharedValueMapBytes"
    }
  }

  /** How the pods share stores. */
  enum class Partition(
    /** The name the data directory records, in `sempods-graph-store.properties`. */
    val key: String,
    /** The directory below the data directory that holds the stores. */
    internal val directory: String,
  ) {

    /** A store per pod, in `pods/{pod name}/`. Its maps grow as it fills. */
    PER_POD("per-pod", "pods"),

    /**
     * One store for every pod, in `shared/`. Its maps keep their size: growing one waits for every
     * reader of the store, so one pod's long read would hold up another pod's write.
     */
    SHARED("shared", "shared"),
  }

  companion object {

    /** 1 GiB. The maps are address space, not disk: the files grow only with what they hold. */
    const val DEFAULT_SHARED_MAP_BYTES: Long = 1L shl 30
  }
}
