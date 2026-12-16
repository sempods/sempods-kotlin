package org.sempods.pods.changes

import com.google.inject.Inject
import io.github.oshai.kotlinlogging.KotlinLogging

/**
 * Fans an applied [PodChangeSet] out to every registered [PodChangeListener].
 *
 * Listeners are contributed via a Guice `Multibinder` (see `SempodsModule`), so new sinks plug in
 * without changing the write path. Dispatch is **synchronous** and runs after the store applied a
 * record the pod's journal decided. The write has happened by then, so a listener's failure is
 * logged and changes nothing about it, whatever [PodChangeListener.durability] it declares.
 *
 * Scoped as a singleton by an explicit binding in `SempodsModule` (the project binds in the module,
 * not via class-level annotations).
 */
class PodChangeDispatcher @Inject constructor(
  // @JvmSuppressWildcards so Guice injects Set<PodChangeListener>, not Set<? extends ...>.
  private val listeners: Set<@JvmSuppressWildcards PodChangeListener>,
) {

  /** Whether any listener is registered. Without one, a store need not build the change set. */
  val hasListeners: Boolean get() = listeners.isNotEmpty()

  fun dispatch(changeSet: PodChangeSet) {
    if (changeSet.resources.isEmpty()) return
    listeners.forEach { listener ->
      try {
        listener.onChange(changeSet)
      } catch (e: Exception) {
        logger.warn(e) {
          "Pod change listener ${listener::class.java.simpleName} failed for pod ${changeSet.podName}; that sink is now behind and " +
            "will be reconciled later"
        }
      }
    }
  }

  companion object {
    private val logger = KotlinLogging.logger {}
  }
}
