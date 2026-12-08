package org.sempods.pods

import org.sempods.spec.PodRef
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
 * The locks are this instance's, so a process holds one: the singleton [PodFacade]'s. One process
 * is the pod's one writer. With several server replicas, a pod's writer role sits with one of them
 * ([#534](https://github.com/sempods/sempods-kotlin/issues/534)).
 */
internal class PodWriteBlocks {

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

  fun <T> run(pod: PodRef, block: () -> T): T {
    val entry = checkNotNull(entries.compute(pod.name) { _, held -> (held ?: Entry()).apply { users++ } })
    try {
      return entry.lock.withLock(block)
    } finally {
      entries.computeIfPresent(pod.name) { _, held -> held.takeIf { --it.users > 0 } }
    }
  }

  /** How many pods hold an entry now. */
  internal val pods: Int get() = entries.size
}
