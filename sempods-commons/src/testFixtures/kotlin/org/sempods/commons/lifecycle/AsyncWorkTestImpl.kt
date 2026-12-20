package org.sempods.commons.lifecycle

import org.sempods.commons.trace.TraceContext
import org.sempods.commons.trace.TraceContextHolder
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/**
 * [AsyncWork] that passes every task to [real] until a test changes it: [refuse] an executor, or
 * [hold] the scheduled tasks and run them with [advance] on a clock the test moves. A unit test
 * constructs it directly; an integration test gets one per `withSetup` block through
 * [AsyncWorkObserver].
 *
 * Only a [stateful] instance records what it ran, holds tasks or takes a change. A stateless one
 * passes everything to [real] and keeps nothing, so it can serve every test of a run.
 */
class AsyncWorkTestImpl internal constructor(
  private val real: AsyncWork,
  private val stateful: Boolean,
  private val underOwnTrace: (testImpl: AsyncWorkTestImpl, task: Runnable) -> Unit,
) : AsyncWork {

  constructor(real: AsyncWork, stateful: Boolean = false) : this(
    real = real,
    stateful = stateful,
    underOwnTrace = { _, task -> TraceContextHolder.with(TraceContext.random()) { task.run() } },
  )

  /** A scheduled task held for [advance]. */
  inner class Held internal constructor(
    val name: String,
    internal var dueAt: Duration,
    internal val period: Duration?,
    internal val task: Runnable,
  ) : ScheduledTask {

    internal var cancelled = false

    /** How long from now until it is due. A periodic task moves on after each run. */
    val dueIn: Duration get() = synchronized(lock) { dueAt.minus(now) }

    override fun cancel() {
      synchronized(lock) {
        cancelled = true
        waiting -= this
      }
    }
  }

  private val lock = Any()

  private val scheduledNames = CopyOnWriteArrayList<String>()

  private val ranNames = CopyOnWriteArrayList<String>()

  private val refused = ConcurrentHashMap.newKeySet<String>()

  private val executors = ConcurrentHashMap<String, Executor>()

  private val waiting = mutableListOf<Held>()

  @Volatile
  private var holding = false

  private var now: Duration = Duration.ZERO

  /** The names of the tasks scheduled through this work, held or not, in order. */
  val scheduled: List<String>
    get() {
      requireStateful()
      return scheduledNames.toList()
    }

  /** The names of the executors whose tasks ran through this work, once per task, in the order they started. */
  val ran: List<String>
    get() {
      requireStateful()
      return ranNames.toList()
    }

  /** The tasks [hold] keeps waiting, the first due first. */
  val held: List<Held>
    get() {
      requireStateful()
      return synchronized(lock) { waiting.sortedBy { it.dueAt } }
    }

  /**
   * Refuses the tasks for the executor [name] with a [RejectedExecutionException], as a pool that is
   * full or stopping refuses them.
   */
  fun refuse(name: String) {
    requireStateful()
    refused += name
  }

  /** Holds every task scheduled from now on, instead of passing it to [real], until [advance] runs it. */
  fun hold() {
    requireStateful()
    holding = true
  }

  /**
   * Moves the test's clock by [by], running each held task due on the way on the calling thread, in
   * the order they are due, each under a trace of its own. Answers the names of those it ran. A task's
   * failure is not caught here: it fails the test that ran it.
   */
  fun advance(by: Duration = Duration.ZERO): List<String> {
    requireStateful()
    val until = synchronized(lock) { now.plus(by) }
    val ran = mutableListOf<String>()
    while (true) {
      val next = synchronized(lock) {
        waiting.filter { it.dueAt <= until }.minByOrNull { it.dueAt }?.also {
          waiting -= it
          now = it.dueAt
        }
      } ?: break
      ran += next.name
      try {
        underOwnTrace(this, next.task)
      } finally {
        synchronized(lock) {
          if (next.period != null && !next.cancelled) {
            next.dueAt = now.plus(next.period)
            waiting += next
          }
        }
      }
    }
    synchronized(lock) { now = until }
    return ran
  }

  override fun schedule(name: String, delay: Duration, task: Runnable): ScheduledTask {
    if (stateful) scheduledNames += name
    return if (holding) holdTask(name, delay, period = null, task) else real.schedule(name, delay, task)
  }

  override fun scheduleEvery(name: String, period: Duration, initialDelay: Duration, task: Runnable): ScheduledTask {
    if (stateful) scheduledNames += name
    return if (holding) holdTask(name, initialDelay, period, task) else real.scheduleEvery(name, period, initialDelay, task)
  }

  override fun executor(name: String): Executor = executors.computeIfAbsent(name) {
    val executor = real.executor(name)
    if (!stateful) {
      executor
    } else {
      Executor { task ->
        if (name in refused) throw RejectedExecutionException("The test refuses tasks for '$name'")
        executor.execute {
          ranNames += name
          task.run()
        }
      }
    }
  }

  private fun holdTask(name: String, delay: Duration, period: Duration?, task: Runnable): Held =
    synchronized(lock) { Held(name, now.plus(delay), period, task).also { waiting += it } }

  private fun requireStateful() {
    check(stateful) { "a stateless AsyncWorkTestImpl records, holds and changes nothing; construct it with stateful = true" }
  }
}
