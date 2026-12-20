package org.sempods.commons.lifecycle

import io.github.oshai.kotlinlogging.KotlinLogging
import org.sempods.commons.lifecycle.AsyncWork.Companion.TASK_LABEL
import org.sempods.commons.logging.LoggingCtx
import org.sempods.commons.trace.TraceContext
import org.sempods.commons.trace.TraceContextHolder
import java.time.Duration
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * [AsyncWork] on a virtual thread per run. One platform thread keeps the time and starts each
 * run when it is due; it holds no idle threads otherwise. Each name has a thread-per-task executor
 * of its own, so a thread carries its task's name and the drain can say which tasks it interrupted.
 *
 * It registers its drain with [lifecycle], in [StopStage.WORK]. The drain stops the scheduled runs
 * before the executors, so a scheduled run can still fan out while it ends.
 */
class VirtualThreadAsyncWork(lifecycle: ServiceLifecycle) : AsyncWork {

  private val timer = ScheduledThreadPoolExecutor(1, Thread.ofPlatform().daemon().name("async-work-timer").factory()).apply {
    removeOnCancelPolicy = true
  }

  private val runs = Pools()

  private val executors = Pools()

  /** Whether a scheduled run may still start. */
  @Volatile
  private var accepting = true

  init {
    lifecycle.onStop(StopStage.WORK, "async work") { drain(it) }
  }

  override fun schedule(name: String, delay: Duration, task: Runnable): ScheduledTask {
    val future = timed(name, delay) { startScheduled(name, task) }
    return ScheduledTask { future.cancel(false) }
  }

  override fun scheduleEvery(name: String, period: Duration, initialDelay: Duration, task: Runnable): ScheduledTask =
    Periodic(name, period, task).also { it.first(initialDelay) }

  override fun executor(name: String): Executor = Executor { task ->
    val pool = executors[name] ?: throw RejectedExecutionException("The service is stopping; '$name' is not run")
    val trace = TraceContextHolder.get() ?: TraceContext.random()
    pool.execute { run(name, trace, task) }
  }

  private inner class Periodic(val name: String, val period: Duration, val task: Runnable) : ScheduledTask {

    @Volatile
    private var cancelled = false

    @Volatile
    private var pending: ScheduledFuture<*>? = null

    /** Schedules the first run; refused, like [schedule], while the service stops. */
    fun first(delay: Duration) {
      pending = timed(name, delay) { run() }
    }

    private fun next() {
      if (cancelled) return
      pending = try {
        timed(name, period) { run() }
      } catch (_: IllegalStateException) {
        null // the service stops; no further run
      }
    }

    private fun run() = startScheduled(name, task) { next() }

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
   * Starts a scheduled run of [task] under a trace of its own, and calls [after] once it ended. A run
   * that comes due once the drain began is dropped.
   */
  private fun startScheduled(name: String, task: Runnable, after: () -> Unit = {}) {
    if (!accepting) return
    val pool = runs[name] ?: return
    val trace = TraceContext.random()
    try {
      pool.execute {
        try {
          run(name, trace, task)
        } finally {
          after()
        }
      }
    } catch (_: RejectedExecutionException) {
      // the drain began between the check and the start
    }
  }

  private fun run(name: String, trace: TraceContext, task: Runnable) {
    TraceContextHolder.with(trace) {
      LoggingCtx.withLabels(TASK_LABEL to name) {
        try {
          task.run()
        } catch (e: Throwable) {
          if (e is InterruptedException && !accepting) {
            logger.info { "Task '$name' was interrupted as the service stopped" }
          } else {
            logger.error(e) { "Task '$name' failed" }
          }
        }
      }
    }
  }

  /**
   * Starts nothing scheduled any more and waits up to [timeout]: first for the scheduled runs, while
   * the executors still take their fan-out, then for the executors. What still runs then is
   * interrupted.
   */
  private fun drain(timeout: Duration) {
    val deadline = System.nanoTime() + timeout.toNanos()
    accepting = false
    timer.shutdownNow()
    val unfinished = awaitUntil(deadline, runs.shutdown()) + awaitUntil(deadline, executors.shutdown())
    if (unfinished.isNotEmpty()) {
      logger.warn { "Interrupting task(s) still running: ${unfinished.joinToString { it.first }}" }
      unfinished.forEach { (_, pool) -> pool.shutdownNow() }
    }
  }

  /** The pools of [pools] that have not terminated by [deadline]. */
  private fun awaitUntil(deadline: Long, pools: Map<String, ExecutorService>): List<Pair<String, ExecutorService>> =
    pools.filter { (_, pool) -> !pool.awaitTermination(maxOf(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS) }.toList()

  /** A thread-per-task executor per name, until [shutdown]. */
  private class Pools {

    private val pools = LinkedHashMap<String, ExecutorService>()

    private var shut = false

    /** The pool for [name], or null once [shutdown] was called. */
    @Synchronized
    operator fun get(name: String): ExecutorService? =
      if (shut) null else pools.getOrPut(name) { Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name(name).factory()) }

    /** Shuts every pool down, so it takes no further task, and answers them by name. */
    @Synchronized
    fun shutdown(): Map<String, ExecutorService> {
      shut = true
      pools.values.forEach { it.shutdown() }
      return pools.toMap()
    }
  }

  private companion object {
    private val logger = KotlinLogging.logger {}
  }
}
