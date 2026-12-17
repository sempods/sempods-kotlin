package org.sempods.commons.ktor.lifecycle

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.sempods.commons.ktor.trace.TraceContextElement
import org.sempods.commons.lifecycle.BackgroundWork
import org.sempods.commons.lifecycle.BackgroundWork.Companion.TASK_LABEL
import org.sempods.commons.lifecycle.ServiceLifecycle
import org.sempods.commons.lifecycle.StopStage
import org.sempods.commons.logging.LoggingCtx
import org.sempods.commons.trace.TraceContext
import java.time.Duration
import kotlin.coroutines.CoroutineContext

/**
 * A [CoroutineScope] for a service's background work, so a coroutine-based service uses the same
 * seam as a thread-based one: its coroutines run on [work]'s executor named [name], and the scope
 * ends when [lifecycle] stops. It is cancelled in [StopStage.WORK] and waits for its coroutines
 * within the time left. It registers after [work] did, so it ends before [work] drains.
 *
 * [launchTask] and [launchEvery] run a task as [BackgroundWork] runs one: under a trace of its own
 * as a [TraceContextElement], with its name as the logging label `task`, and with its failure
 * logged. A plain `launch` in this scope gets none of the three.
 */
class BackgroundScope(
  name: String,
  work: BackgroundWork,
  lifecycle: ServiceLifecycle,
) : CoroutineScope {

  private val job = SupervisorJob()

  override val coroutineContext: CoroutineContext = job + work.executor(name).asCoroutineDispatcher() + CoroutineName(name)

  init {
    lifecycle.onStop(StopStage.WORK, name) { timeout ->
      job.cancel()
      runBlocking { withTimeoutOrNull(timeout.toMillis()) { job.join() } }
    }
  }

  /** Runs [block] once. */
  fun launchTask(name: String, block: suspend CoroutineScope.() -> Unit): Job =
    launch(taskContext(name)) { guarded(name, block) }

  /**
   * Runs [block] first after [initialDelay], then [period] after each run has ended, each run under a
   * trace of its own. A run that fails is logged, and the next one still comes.
   */
  fun launchEvery(name: String, period: Duration, initialDelay: Duration, block: suspend CoroutineScope.() -> Unit): Job =
    launch(CoroutineName(name)) {
      delay(initialDelay.toMillis())
      while (isActive) {
        withContext(taskContext(name)) { guarded(name, block) }
        delay(period.toMillis())
      }
    }

  private fun taskContext(name: String): CoroutineContext =
    TraceContextElement(TraceContext.random()) + TaskLabelElement(name) + CoroutineName(name)

  private suspend fun CoroutineScope.guarded(name: String, block: suspend CoroutineScope.() -> Unit) {
    try {
      block()
    } catch (e: CancellationException) {
      throw e
    } catch (e: Throwable) {
      logger.error(e) { "Background task '$name' failed" }
    }
  }

  private companion object {
    private val logger = KotlinLogging.logger {}
  }
}

/** Carries the logging label `task` across dispatches, as [TraceContextElement] carries the trace. */
private class TaskLabelElement(private val name: String) : ThreadContextElement<Map<String, String>?> {

  companion object Key : CoroutineContext.Key<TaskLabelElement>

  override val key: CoroutineContext.Key<TaskLabelElement> get() = Key

  override fun updateThreadContext(context: CoroutineContext): Map<String, String>? =
    LoggingCtx.putLabels(TASK_LABEL to name)

  override fun restoreThreadContext(context: CoroutineContext, oldState: Map<String, String>?) =
    LoggingCtx.removeLabels(TASK_LABEL, replacements = oldState)
}
