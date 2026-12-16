package org.sempods.pods

import com.google.inject.Inject
import io.github.oshai.kotlinlogging.KotlinLogging
import java.time.Duration

/**
 * Resumes, at boot, the context removals a stop left marked ([PodFacade.resumeContextRemovals]).
 * On a thread of its own, so the server takes requests meanwhile: a marked context already reads as
 * gone, and a request that meets it is refused until its removal ends.
 *
 * A scan that fails, or leaves removals that failed again, runs again after each of [RETRIES]. What
 * still fails after the last waits for the next start or for a `DELETE` of the context.
 */
internal class ContextRemovalResumption @Inject constructor(podFacade: PodFacade) {

  init {
    Thread.ofPlatform().daemon().name("context-removal-resumption").start {
      resume(podFacade::resumeContextRemovals, RETRIES) { Thread.sleep(it) }
    }
  }

  internal companion object {
    private val logger = KotlinLogging.logger {}

    /** The waits before each further scan. */
    val RETRIES: List<Duration> = listOf(Duration.ofSeconds(10), Duration.ofMinutes(1), Duration.ofMinutes(10))

    /**
     * Runs [scan], which answers how many removals failed again, until none failed, once more after
     * each of [retries], waiting through [sleep]. Answers whether the last scan left none.
     */
    fun resume(scan: () -> Int, retries: List<Duration>, sleep: (Duration) -> Unit): Boolean {
      for (attempt in 0..retries.size) {
        if (attempt > 0) sleep(retries[attempt - 1])
        val failed = try {
          scan()
        } catch (e: Exception) {
          logger.error(e) { "Scanning for the stopped context removals failed" }
          null
        }
        if (failed == 0) return true
        if (failed != null) logger.warn { "$failed stopped context removal(s) failed again" }
      }
      logger.error { "Stopped context removals are left after ${retries.size + 1} scans; the next start or a DELETE of the context resumes them" }
      return false
    }
  }
}
