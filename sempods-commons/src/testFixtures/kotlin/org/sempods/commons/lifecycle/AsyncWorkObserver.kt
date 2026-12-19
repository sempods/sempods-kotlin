package org.sempods.commons.lifecycle

import org.sempods.commons.trace.TraceContextHolder
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor

/**
 * The [AsyncWork] a suite binds: [delegate] runs every task, and an [AsyncWorkTestImpl] observes the
 * tasks of the trace that asked for one, the test observer of `docs/testing.md`.
 *
 * It does not proxy method calls as `GuiceAppTestProxy` does, because a service takes its executors
 * while it is wired, outside any test's trace. It looks at each task instead: an executor's task is
 * submitted and runs under the caller's trace, so a test reaches the tasks its own requests fan out
 * to, and no other test's. A scheduled task runs under a trace of its own, which no test holds; a test
 * sees only that its trace scheduled it. A test that runs scheduled tasks itself uses
 * [ManualAsyncWork].
 */
class AsyncWorkObserver(private val delegate: AsyncWork) : AsyncWork {

  private val testImpls = ConcurrentHashMap<String, AsyncWorkTestImpl>()

  private val executors = ConcurrentHashMap<String, Executor>()

  /** Runs [block] with a fresh [AsyncWorkTestImpl] observing this trace's tasks. */
  fun <R> observeWithTestImpl(block: (testImpl: AsyncWorkTestImpl) -> R): R =
    TraceContextHolder.withInherited { bound ->
      val testImpl = AsyncWorkTestImpl()
      check(testImpls.putIfAbsent(bound.traceId, testImpl) == null) { "Trace '${bound.traceId}' already observes the async work" }
      try {
        block(testImpl)
      } finally {
        testImpls.remove(bound.traceId, testImpl)
      }
    }

  override fun schedule(name: String, delay: Duration, task: Runnable): ScheduledTask {
    current()?.scheduledBy(name)
    return delegate.schedule(name, delay, task)
  }

  override fun scheduleEvery(name: String, period: Duration, initialDelay: Duration, task: Runnable): ScheduledTask {
    current()?.scheduledBy(name)
    return delegate.scheduleEvery(name, period, initialDelay, task)
  }

  override fun executor(name: String): Executor {
    val executor = executors.computeIfAbsent(name) { delegate.executor(it) }
    return Executor { task ->
      current()?.submitted(name)
      executor.execute { current()?.runObserved(name, task) ?: task.run() }
    }
  }

  private fun current(): AsyncWorkTestImpl? = TraceContextHolder.getTraceId()?.let(testImpls::get)
}
