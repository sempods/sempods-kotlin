package org.sempods.pods.store.impls.nativestore

import java.nio.file.Path
import java.time.Duration

/**
 * What a deployment tells [NativeGraphStores] about its data directory. Nothing in this module reads
 * an environment variable: the composition that installs [NativeGraphStoreModule] builds this.
 *
 * @property dataDirectory where the stores keep their files. Created if it is not there.
 * @property partition how the pods share stores. The directory keeps the first one it was started
 *   with, and refuses a start with another.
 * @property forceSync whether each commit waits until the operating system wrote it to disk. Off,
 *   a power loss can take the last commits that a client was told succeeded.
 * @property idleTimeout how long a pod's store stays open after its last use, in [Partition.PER_POD].
 */
data class NativeGraphStoreConfig @JvmOverloads constructor(
  val dataDirectory: Path,
  val partition: Partition = Partition.PER_POD,
  val forceSync: Boolean = true,
  val idleTimeout: Duration = Duration.ofMinutes(10),
) {

  init {
    require(!idleTimeout.isNegative && !idleTimeout.isZero) { "the idle timeout must be positive, got $idleTimeout" }
  }

  /** How the pods share stores. */
  enum class Partition(
    /** The name the data directory records, in `sempods-graph-store.properties`. */
    val key: String,
    /** The directory below the data directory that holds the stores. */
    internal val directory: String,
  ) {

    /** A store per pod, in `pods/{pod name}/`. */
    PER_POD("per-pod", "pods"),

    /** One store for every pod, in `shared/`. */
    SHARED("shared", "shared"),
  }
}
