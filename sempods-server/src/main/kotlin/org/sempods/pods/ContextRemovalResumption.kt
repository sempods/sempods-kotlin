package org.sempods.pods

import com.google.inject.Inject
import io.github.oshai.kotlinlogging.KotlinLogging

/**
 * Resumes, once at boot, the context removals a stop left marked ([PodFacade.resumeContextRemovals]).
 * On a thread of its own, so the server takes requests meanwhile: a marked context already reads as
 * gone, and a request that meets it is refused until its removal ends.
 */
internal class ContextRemovalResumption @Inject constructor(podFacade: PodFacade) {

  init {
    Thread.ofPlatform().daemon().name("context-removal-resumption").start {
      try {
        podFacade.resumeContextRemovals()
      } catch (e: Exception) {
        logger.error(e) { "Resuming the stopped context removals failed; the next start tries again" }
      }
    }
  }

  private companion object {
    private val logger = KotlinLogging.logger {}
  }
}
