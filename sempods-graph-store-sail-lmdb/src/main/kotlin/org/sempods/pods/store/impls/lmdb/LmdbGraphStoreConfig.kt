package org.sempods.pods.store.impls.lmdb

import java.nio.file.Path
import java.time.Duration

/**
 * What a deployment tells [LmdbGraphStores] about its data directory. Nothing in this module reads
 * an environment variable: the composition that installs [LmdbGraphStoreModule] builds this.
 *
 * @property dataDirectory where the stores keep their files, the only copy of the pods' statements.
 *   Created if it is not there, open to the server's own account alone.
 * @property partition how the pods share stores. The directory keeps the first one it was started
 *   with, and refuses a start with another.
 * @property forceSync whether each commit waits until the operating system wrote it to disk. Off, a
 *   power loss or a crash of the operating system can leave a store that does not open again, with
 *   every statement in it lost: for tests, and for data that can be loaded again.
 * @property idleTimeout how long a pod's store stays open after its last use, in [Partition.PER_POD].
 * @property maxOpenStores how many pods' stores stay open at a time, in [Partition.PER_POD]. Opening
 *   one more closes the longest unused. A store in use stays open, so pods used at the same moment
 *   can exceed it. The module's README says what an open store takes.
 * @property sharedTripleMapBytes the most the [Partition.SHARED] store's statements may take, in
 *   bytes. The module's README says what follows when the store is full.
 * @property sharedValueMapBytes the same for the IRIs and literals of the [Partition.SHARED] store.
 */
data class LmdbGraphStoreConfig @JvmOverloads constructor(
  val dataDirectory: Path,
  val partition: Partition = Partition.PER_POD,
  val forceSync: Boolean = true,
  val idleTimeout: Duration = Duration.ofMinutes(10),
  val maxOpenStores: Int = DEFAULT_MAX_OPEN_STORES,
  val sharedTripleMapBytes: Long = DEFAULT_SHARED_MAP_BYTES,
  val sharedValueMapBytes: Long = DEFAULT_SHARED_MAP_BYTES,
) {

  init {
    require(!idleTimeout.isNegative && !idleTimeout.isZero) { "the idle timeout must be positive, got $idleTimeout" }
    require(maxOpenStores > 0) { "at least one store must stay open, got $maxOpenStores" }
    require(sharedTripleMapBytes > 0 && sharedValueMapBytes > 0) {
      "the shared map sizes must be positive, got $sharedTripleMapBytes and $sharedValueMapBytes"
    }
  }

  /** How the pods share stores. */
  enum class Partition(
    /** The directory below the data directory that holds the stores, which records the partition. */
    internal val directory: String,
  ) {

    /** A store per pod, in `pods/{pod name}/`. Its maps grow as it fills. */
    PER_POD("pods"),

    /**
     * One store for every pod, in `shared/`. Its maps keep their size: growing one waits for every
     * reader of the store, so one pod's long read would hold up another pod's write.
     */
    SHARED("shared"),
  }

  companion object {

    const val DEFAULT_MAX_OPEN_STORES: Int = 64

    /** 1 GiB. */
    const val DEFAULT_SHARED_MAP_BYTES: Long = 1L shl 30
  }
}
