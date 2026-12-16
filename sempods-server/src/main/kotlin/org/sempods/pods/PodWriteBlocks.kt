package org.sempods.pods

import com.google.inject.Inject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The pod layer's write blocks: a pod's blocks run one at a time in this process, so reading a
 * resource, deciding and committing the change is one step. Blocks of different pods run side by
 * side.
 *
 * Every write that computes its change from a read needs this. Two such writes computed from the
 * same read would otherwise each drop what the other changed, and two conditional writes could both
 * pass a precondition that only one may. A block nested in another block of the same pod does not
 * wait for itself.
 *
 * A pod's lifecycle runs in its block too: creating it (`AdminPodsEndpoint.createPod`) and deleting
 * it ([org.sempods.SempodsFacade.deletePod]). So while one sets a pod's store up or drops it, no
 * write to the pod and no other create or delete of its name runs.
 *
 * One instance per process, bound as a singleton: the blocks of [PodFacade] and of the lifecycle are
 * the same. One process is the pod's one writer. With several server replicas, a pod's writer role
 * sits with one of them ([#534](https://github.com/sempods/sempods-kotlin/issues/534)).
 */
internal class PodWriteBlocks @Inject constructor() {

  /** A pod's lock, and how many blocks hold it or wait for it. */
  private class Entry {
    val lock = ReentrantLock()
    var users = 0
  }

  /**
   * One entry per pod name while a block of the pod runs or waits, and none after: a pod that is no
   * longer written costs nothing. A pod created again under a name shares the entry while one is
   * there. The map's atomic updates of a name are what count [Entry.users].
   */
  private val entries = ConcurrentHashMap<String, Entry>()

  fun <T> run(podName: String, block: () -> T): T {
    val entry = checkNotNull(entries.compute(podName) { _, held -> (held ?: Entry()).apply { users++ } })
    try {
      return entry.lock.withLock(block)
    } finally {
      entries.computeIfPresent(podName) { _, held -> held.takeIf { --it.users > 0 } }
    }
  }

  /** Whether a block of [podName] runs or waits now. */
  internal fun runs(podName: String): Boolean = entries.containsKey(podName)

  /** How many blocks of [podName] wait for the one that runs now, for a test. */
  internal fun queued(podName: String): Int = entries[podName]?.lock?.queueLength ?: 0

  /** How many pods hold an entry now. */
  internal val pods: Int get() = entries.size
}
