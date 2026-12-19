package org.sempods.commons.ktor.lifecycle

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.sempods.commons.ktor.trace.TraceContextElement
import org.sempods.commons.lifecycle.AsyncWork
import org.sempods.commons.lifecycle.AsyncWork.Companion.TASK_LABEL
import org.sempods.commons.lifecycle.ServiceLifecycle
import org.sempods.commons.lifecycle.StopStage
import org.sempods.commons.logging.LoggingCtx
import org.sempods.commons.trace.TraceContext
import java.time.Duration
import kotlin.coroutines.CoroutineContext

/**
 * A [CoroutineScope] for a service's background work, so a coroutine-based service uses the same
 * seam as a thread-based one: its coroutines run on [work]'s executor named [name], and the scope
 * ends when [lifecycle] stops. It registers after [work] did, so it ends before [work] drains.
 *
 * It ends as [AsyncWork] does, in [StopStage.WORK]: no periodic task starts another run, and what
 * runs may finish within the time left. What still runs then is cancelled.
 *
 * [launchTask] and [launchEvery] run a task as [AsyncWork] runs one: under a trace of its own
 * as a [TraceContextElement], with its name as the logging label `task`, and with its failure
 * logged. A plain `launch` in this scope gets none of the three.
 */
class BackgroundScope(
  name: String,
  work: AsyncWork,
  lifecycle: ServiceLifecycle,
) : CoroutineScope {

  private val job = SupervisorJob()

  /** Completed when the stop begins; a periodic task waits on it between runs. */
  private val stopping = Job()

  override val coroutineContext: CoroutineContext = job + work.executor(name).asCoroutineDispatcher() + CoroutineName(name)

  init {
    lifecycle.onStop(StopStage.WORK, name) { timeout -> stop(timeout) }
  }

  /** Runs [block] once. */
  fun launchTask(name: String, block: suspend CoroutineScope.() -> Unit): Job =
    launch(taskContext(name)) { guarded(name, block) }

  /**
   * Runs [block] first after [initialDelay], then [period] after each run has ended, each run under a
   * trace of its own. A run that fails is logged, a child's failure and a timeout of its own
   * included, and the next one still comes.
   */
  fun launchEvery(name: String, period: Duration, initialDelay: Duration, block: suspend CoroutineScope.() -> Unit): Job =
    launch(CoroutineName(name)) {
      var wait = initialDelay
      while (!waitUnlessStopping(wait)) {
        withContext(taskContext(name)) { guarded(name, block) }
        wait = period
      }
    }

  /** Waits [wait], or less if the stop begins meanwhile. Answers whether it began. */
  private suspend fun waitUnlessStopping(wait: Duration): Boolean {
    withTimeoutOrNull(wait.toMillis()) { stopping.join() }
    return stopping.isCompleted
  }

  /**
   * Starts no further run, lets what runs finish until a short grace before [timeout], then cancels
   * what is left and waits that grace for it to end.
   */
  private fun stop(timeout: Duration) {
    stopping.cancel()
    job.complete()
    val grace = minOf(timeout.dividedBy(4), CANCEL_GRACE)
    runBlocking {
      if (withTimeoutOrNull(timeout.minus(grace).toMillis()) { job.join() } == null) {
        logger.warn { "Cancelling background coroutines still running: ${job.children.mapNotNull { it[CoroutineName]?.name }.joinToString()}" }
        job.cancel()
        withTimeoutOrNull(grace.toMillis()) { job.join() }
      }
    }
  }

  private fun taskContext(name: String): CoroutineContext =
    TraceContextElement(TraceContext.random()) + TaskLabelElement(name) + CoroutineName(name)

  /**
   * Runs [block] and its children to their end, and logs what fails. A cancellation that is not the
   * scope's own, such as a timeout inside the run, is a failure of the run.
   */
  private suspend fun guarded(name: String, block: suspend CoroutineScope.() -> Unit) {
    try {
      coroutineScope { block() }
    } catch (e: CancellationException) {
      currentCoroutineContext().ensureActive()
      logger.error(e) { "Background task '$name' failed" }
    } catch (e: Throwable) {
      logger.error(e) { "Background task '$name' failed" }
    }
  }

  private companion object {
    private val logger = KotlinLogging.logger {}

    /** The longest a stop waits for cancelled coroutines to end. */
    private val CANCEL_GRACE: Duration = Duration.ofSeconds(1)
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
