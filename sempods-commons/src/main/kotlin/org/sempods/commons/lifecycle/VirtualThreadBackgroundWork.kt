package org.sempods.commons.lifecycle

import io.github.oshai.kotlinlogging.KotlinLogging
import org.sempods.commons.lifecycle.BackgroundWork.Companion.TASK_LABEL
import org.sempods.commons.logging.LoggingCtx
import org.sempods.commons.trace.TraceContext
import org.sempods.commons.trace.TraceContextHolder
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * [BackgroundWork] on a virtual thread per run. One platform thread keeps the time and starts each
 * run when it is due; it holds no idle threads otherwise. It registers its drain with [lifecycle],
 * in [StopStage.WORK].
 */
class VirtualThreadBackgroundWork(lifecycle: ServiceLifecycle) : BackgroundWork {

  private val timer = ScheduledThreadPoolExecutor(1, Thread.ofPlatform().daemon().name("background-work-timer").factory()).apply {
    removeOnCancelPolicy = true
  }

  /** The runs under way, scheduled or submitted to an executor. */
  private val running: MutableSet<Thread> = ConcurrentHashMap.newKeySet()

  private val lock = Any()

  /** Whether a scheduled run may still start. */
  @Volatile
  private var accepting = true

  /** Whether the drain is over, after which an executor takes no task either. */
  @Volatile
  private var drained = false

  init {
    lifecycle.onStop(StopStage.WORK, "background work") { drain(it) }
  }

  override fun schedule(name: String, delay: Duration, task: Runnable): ScheduledTask {
    val future = timed(name, delay) { start(name, TraceContext.random(), scheduled = true, task) }
    return ScheduledTask { future.cancel(false) }
  }

  override fun scheduleEvery(name: String, period: Duration, initialDelay: Duration, task: Runnable): ScheduledTask =
    Periodic(name, period, task).also { it.next(initialDelay) }

  override fun executor(name: String): Executor = Executor { task ->
    start(name, TraceContextHolder.get() ?: TraceContext.random(), scheduled = false, task)
  }

  private inner class Periodic(val name: String, val period: Duration, val task: Runnable) : ScheduledTask {

    @Volatile
    private var cancelled = false

    @Volatile
    private var pending: ScheduledFuture<*>? = null

    fun next(delay: Duration) {
      if (cancelled) return
      pending = try {
        timed(name, delay) { start(name, TraceContext.random(), scheduled = true, task) { next(period) } }
      } catch (_: IllegalStateException) {
        null // the service stops; no further run
      }
    }

    override fun cancel() {
      cancelled = true
      pending?.cancel(false)
    }
  }

  private fun timed(name: String, delay: Duration, run: () -> Unit): ScheduledFuture<*> {
    check(accepting) { "The service is stopping; '$name' is not scheduled" }
    return try {
      timer.schedule(run, delay.toNanos(), TimeUnit.NANOSECONDS)
    } catch (_: RejectedExecutionException) {
      throw IllegalStateException("The service is stopping; '$name' is not scheduled")
    }
  }

  /**
   * Starts [task] on a virtual thread of its own, under [trace], and calls [after] once it ended. A
   * [scheduled] run is dropped once the drain began; an executor's task is refused once it is over.
   */
  private fun start(name: String, trace: TraceContext, scheduled: Boolean, task: Runnable, after: () -> Unit = {}) {
    val thread = Thread.ofVirtual().name(name).unstarted {
      try {
        run(name, trace, task)
      } finally {
        running.remove(Thread.currentThread())
        after()
      }
    }
    synchronized(lock) {
      if (scheduled && !accepting) return
      if (drained) throw RejectedExecutionException("The service has stopped; '$name' is not run")
      running += thread
      thread.start()
    }
  }

  private fun run(name: String, trace: TraceContext, task: Runnable) {
    TraceContextHolder.with(trace) {
      LoggingCtx.withLabels(TASK_LABEL to name) {
        try {
          task.run()
        } catch (e: Throwable) {
          if (e is InterruptedException && !accepting) {
            logger.info { "Background task '$name' was interrupted as the service stopped" }
          } else {
            logger.error(e) { "Background task '$name' failed" }
          }
        }
      }
    }
  }

  /**
   * Starts nothing scheduled any more, waits up to [timeout] for the runs under way, and interrupts
   * those still running then.
   */
  private fun drain(timeout: Duration) {
    val deadline = System.nanoTime() + timeout.toNanos()
    synchronized(lock) { accepting = false }
    timer.shutdownNow()
    while (true) {
      val thread = running.firstOrNull() ?: break
      val left = deadline - System.nanoTime()
      if (left <= 0) break
      thread.join(Duration.ofNanos(left))
    }
    synchronized(lock) { drained = true }
    val unfinished = running.toList()
    if (unfinished.isNotEmpty()) {
      logger.warn { "Interrupting ${unfinished.size} background task(s) still running: ${unfinished.joinToString { it.name }}" }
      unfinished.forEach { it.interrupt() }
    }
  }

  private companion object {
    private val logger = KotlinLogging.logger {}
  }
}
