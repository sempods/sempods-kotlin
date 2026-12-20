package org.sempods.pods.media

import java.nio.file.Path

/**
 * The [PodMediaStore] one `withSetup { }` block's requests reach: [real], with a hook a test sets
 * through [afterPut]. An upload writes its assignment after its bytes, so this is where a test gets
 * between the two.
 */
class PodMediaStoreTestImpl(private val real: PodMediaStore) : PodMediaStore by real {

  @Volatile
  private var afterPut: (PodMediaRef) -> Unit = {}

  /** Runs [hook] once each put's bytes are in, from now on. */
  fun afterPut(hook: (PodMediaRef) -> Unit) {
    afterPut = hook
  }

  override fun put(ref: PodMediaRef, contentType: String, source: Path) {
    real.put(ref, contentType, source)
    afterPut(ref)
  }
}
