package org.sempods.commons.lifecycle

import org.sempods.commons.trace.TraceContext
import org.sempods.commons.trace.TraceContextHolder
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor

/**
 * The [AsyncWork] a suite binds: a stateless [AsyncWorkTestImpl] over [delegate] for every trace,
 * and a stateful one for the trace that asked for one, the test observer of `docs/testing.md`.
 *
 * It does not proxy method calls as `GuiceAppTestProxy` does, because a service takes its executors
 * while it is wired, outside any test's trace. It picks the test implementation for each task
 * instead: an executor's task is submitted and runs under the caller's trace, so a test reaches the
 * tasks its own requests fan out to, and no other test's. A scheduled task runs under a trace of its
 * own; a task the test holds runs under one that leads back to the test's implementation, so what it
 * schedules in turn is held too.
 */
class AsyncWorkObserver(delegate: AsyncWork) : AsyncWork {

  private val testImpls = ConcurrentHashMap<String, AsyncWorkTestImpl>()

  /** [delegate], asked once for each executor however many test implementations ask. */
  private val real = object : AsyncWork by delegate {
    private val executors = ConcurrentHashMap<String, Executor>()
    override fun executor(name: String): Executor = executors.computeIfAbsent(name) { delegate.executor(it) }
  }

  private val globalDefaultBehavior = AsyncWorkTestImpl(real, stateful = false)

  /** Runs [block] with a fresh, stateful [AsyncWorkTestImpl] serving this trace's tasks. */
  fun <R> observeWithTestImpl(block: (testImpl: AsyncWorkTestImpl) -> R): R =
    TraceContextHolder.withInherited { bound ->
      val testImpl = AsyncWorkTestImpl(real, stateful = true, underOwnTrace = ::runUnderOwnTrace)
      serve(bound.traceId, testImpl)
      try {
        block(testImpl)
      } finally {
        synchronized(testImpls) { testImpls.values.removeIf { it === testImpl } }
      }
    }

  override fun schedule(name: String, delay: Duration, task: Runnable): ScheduledTask =
    current().schedule(name, delay, task)

  override fun scheduleEvery(name: String, period: Duration, initialDelay: Duration, task: Runnable): ScheduledTask =
    current().scheduleEvery(name, period, initialDelay, task)

  override fun executor(name: String): Executor = Executor { task -> current().executor(name).execute(task) }

  private fun current(): AsyncWorkTestImpl =
    TraceContextHolder.getTraceId()?.let(testImpls::get) ?: globalDefaultBehavior

  /**
   * Runs a held [task] under a trace of its own that leads back to [testImpl] until the test's block
   * ends, not only while the task runs: work the task handed to an executor carries the trace and
   * may schedule after the task has returned.
   */
  private fun runUnderOwnTrace(testImpl: AsyncWorkTestImpl, task: Runnable) {
    TraceContextHolder.with(TraceContext.random()) { own ->
      synchronized(testImpls) { if (testImpl in testImpls.values) serve(own.traceId, testImpl) }
      task.run()
    }
  }

  private fun serve(traceId: String, testImpl: AsyncWorkTestImpl) {
    check(testImpls.putIfAbsent(traceId, testImpl) == null) { "Trace '$traceId' already observes the async work" }
  }
}
