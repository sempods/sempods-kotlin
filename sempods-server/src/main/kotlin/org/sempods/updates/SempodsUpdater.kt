package org.sempods.updates

import com.google.inject.Inject
import com.google.inject.Injector
import java.util.concurrent.Executors
import io.github.oshai.kotlinlogging.KotlinLogging

/**
 * Runs a fixed list of startup maintenance tasks on every boot, without recording run history. A task
 * that must run once records that itself ([ManageWithoutData]).
 */
class SempodsUpdater {

  private val updates: List<SempodsUpdate> = listOf(
    DcrFingerprintUniqueness(),
    ManageWithoutData(),
  )

  private val updateExecutor = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "sempods-updates").apply {
      isDaemon = true
    }
  }

  /**
   * Invoked while Guice builds the injector. Runs blocking tasks before scheduling background
   * tasks, as defined by [SempodsUpdate.blocking]. A blocking task's exception is rethrown after
   * logging, so building the injector fails and the server does not start; the tasks after it do
   * not run. A background task's exception is logged, and the tasks after it run.
   */
  @Inject
  fun runUpdates(injector: Injector) {
    val (blocking, background) = updates.partition { it.blocking }

    if (blocking.isNotEmpty()) {
      logger.info { "[sempods/updates] Running ${blocking.size} blocking update(s) BEFORE startup completes" }
      blocking.forEach { update ->
        runUpdate(injector, update)?.let { failure ->
          throw IllegalStateException("[sempods/updates] Blocking update '${update.name}' failed — the server does not start", failure)
        }
      }
      logger.info { "[sempods/updates] Blocking updates finished — server may start" }
    }

    if (background.isEmpty()) {
      return
    }
    logger.info { "[sempods/updates] Scheduling ${background.size} background update(s)" }
    updateExecutor.submit {
      background.forEach { runUpdate(injector, it) }
      logger.info { "[sempods/updates] Background updates finished" }
    }
  }

  /** Runs [update] and answers the exception it failed with, logged; `null` where it succeeded. */
  private fun runUpdate(injector: Injector, update: SempodsUpdate): Exception? =
    try {
      logger.info { "[sempods/updates] Starting update '${update.name}'" }
      injector.injectMembers(update)
      update.run()
      logger.info { "[sempods/updates] Finished update '${update.name}'" }
      null
    } catch (e: Exception) {
      logger.error(e) { "[sempods/updates] Update failed '${update.name}'" }
      e
    }

  companion object {
    private val logger = KotlinLogging.logger {}
  }
}
