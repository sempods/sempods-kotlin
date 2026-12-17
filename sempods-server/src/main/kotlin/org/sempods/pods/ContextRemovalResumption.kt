package org.sempods.pods

import com.google.inject.Inject
import io.github.oshai.kotlinlogging.KotlinLogging
import org.sempods.commons.lifecycle.BackgroundWork
import java.time.Duration

/**
 * Resumes, at boot, the context removals a stop left marked ([PodFacade.resumeContextRemovals]).
 * As a task of the [BackgroundWork], so the server takes requests meanwhile: a marked context
 * already reads as gone, and a request that meets it is refused until its removal ends.
 *
 * A scan that fails, or leaves removals that failed again, is scheduled again after each of
 * [RETRIES]. What still fails after the last waits for the next start or for a `DELETE` of the
 * context.
 */
internal class ContextRemovalResumption @Inject constructor(podFacade: PodFacade, work: BackgroundWork) {

  init {
    resume(work, podFacade::resumeContextRemovals, RETRIES)
  }

  internal companion object {
    private val logger = KotlinLogging.logger {}

    /** The task's name, and the label of its log lines. */
    const val TASK = "context-removal-resumption"

    /** The waits before each further scan. */
    val RETRIES: List<Duration> = listOf(Duration.ofSeconds(10), Duration.ofMinutes(1), Duration.ofMinutes(10))

    /**
     * Schedules [scan], which answers how many removals failed again, on [work] now, and again after
     * each of [retries] until none failed.
     */
    fun resume(work: BackgroundWork, scan: () -> Int, retries: List<Duration>) {
      scheduleScan(work, scan, retries, attempt = 0)
    }

    private fun scheduleScan(work: BackgroundWork, scan: () -> Int, retries: List<Duration>, attempt: Int) {
      val delay = if (attempt == 0) Duration.ZERO else retries[attempt - 1]
      work.schedule(TASK, delay) {
        val failed = try {
          scan()
        } catch (e: Exception) {
          logger.error(e) { "Scanning for the stopped context removals failed" }
          null
        }
        if (failed == 0) return@schedule
        if (failed != null) logger.warn { "$failed stopped context removal(s) failed again" }
        if (attempt < retries.size) {
          scheduleScan(work, scan, retries, attempt + 1)
        } else {
          logger.error { "Stopped context removals are left after ${retries.size + 1} scans; the next start or a DELETE of the context resumes them" }
        }
      }
    }
  }
}
