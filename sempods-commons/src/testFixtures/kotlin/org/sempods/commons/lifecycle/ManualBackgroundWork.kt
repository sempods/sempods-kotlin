package org.sempods.commons.lifecycle

import org.sempods.commons.trace.TraceContext
import org.sempods.commons.trace.TraceContextHolder
import java.time.Duration
import java.util.concurrent.Executor

/**
 * [BackgroundWork] on a clock the test moves, with no thread of its own: [advance] runs each task
 * that comes due, on the test's thread, in the order they are due. A scheduled task runs under a
 * trace of its own, an executor's task at once under the caller's, as the default does.
 *
 * A task's failure is not caught here: it fails the test that ran it.
 */
class ManualBackgroundWork : BackgroundWork {

  /** A task waiting for its time. */
  inner class Pending internal constructor(
    val name: String,
    dueAt: Duration,
    internal val period: Duration?,
    internal val task: Runnable,
  ) : ScheduledTask {

    internal var cancelled = false

    /** When it is due, counted from this work's start. A periodic task moves on after each run. */
    var dueAt: Duration = dueAt
      internal set

    /** How long from now until it is due. */
    val dueIn: Duration get() = dueAt.minus(now)

    override fun cancel() {
      cancelled = true
      pending -= this
    }
  }

  private val pending = mutableListOf<Pending>()

  /** The time this work has advanced by. */
  var now: Duration = Duration.ZERO
    private set

  /** The tasks waiting, the first due first. */
  val scheduled: List<Pending> get() = pending.sortedBy { it.dueAt }

  override fun schedule(name: String, delay: Duration, task: Runnable): ScheduledTask =
    Pending(name, now.plus(delay), period = null, task).also { pending += it }

  override fun scheduleEvery(name: String, period: Duration, initialDelay: Duration, task: Runnable): ScheduledTask =
    Pending(name, now.plus(initialDelay), period, task).also { pending += it }

  override fun executor(name: String): Executor = Executor { it.run() }

  /** Moves the clock by [by], running each task due on the way. Answers the names of those it ran. */
  fun advance(by: Duration = Duration.ZERO): List<String> {
    val until = now.plus(by)
    val ran = mutableListOf<String>()
    while (true) {
      val next = pending.filter { it.dueAt <= until }.minByOrNull { it.dueAt } ?: break
      pending -= next
      now = next.dueAt
      ran += next.name
      try {
        TraceContextHolder.with(TraceContext.random()) { next.task.run() }
      } finally {
        if (next.period != null && !next.cancelled) {
          next.dueAt = now.plus(next.period)
          pending += next
        }
      }
    }
    now = until
    return ran
  }
}
