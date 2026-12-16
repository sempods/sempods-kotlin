package org.sempods.pods.media

import org.sempods.pods.PodId
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * The suite's media store: [store], with a hook a test sets for one pod that runs once that pod's
 * bytes are in. An upload writes its assignment after its bytes, so this is where a test gets
 * between the two.
 */
internal class InterveningPodMediaStore(private val store: PodMediaStore) : PodMediaStore by store {

  override fun put(ref: PodMediaRef, contentType: String, source: Path) {
    store.put(ref, contentType, source)
    afterPut[ref.podId]?.invoke()
  }

  companion object {

    /** Per pod, so tests that run side by side do not meet each other's hooks. */
    private val afterPut = ConcurrentHashMap<PodId, () -> Unit>()

    /** Runs [block] with [hook] running after each put of [podId]'s bytes. */
    fun <T> afterPut(podId: PodId, hook: () -> Unit, block: () -> T): T {
      afterPut[podId] = hook
      try {
        return block()
      } finally {
        afterPut.remove(podId)
      }
    }
  }
}
