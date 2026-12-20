package org.sempods.commons.lifecycle

import org.junit.jupiter.api.Test
import org.sempods.commons.trace.TraceContext
import org.sempods.commons.trace.TraceContextHolder
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AsyncWorkObserverTest {

  private val lifecycle = ServiceLifecycle()
  private val observer = AsyncWorkObserver(VirtualThreadAsyncWork(lifecycle))

  /** Taken once, outside any trace, as a service takes it while it is wired. */
  private val fanOut = observer.executor("fan-out")

  private fun runOn(executor: java.util.concurrent.Executor) {
    val done = CompletableFuture<Unit>()
    executor.execute { done.complete(Unit) }
    done.get(5, TimeUnit.SECONDS)
  }

  @Test
  fun `a test sees the tasks its own trace ran, and no other trace's`() {
    observer.observeWithTestImpl { testImpl ->
      runOn(fanOut)
      TraceContextHolder.with(TraceContext.random()) { runOn(fanOut) }
      runOn(fanOut)

      assertEquals(listOf("fan-out", "fan-out"), testImpl.ran)
    }
  }

  @Test
  fun `a refused executor refuses this trace's tasks, and serves every other trace`() {
    observer.observeWithTestImpl { testImpl ->
      testImpl.refuse("fan-out")

      assertFailsWith<RejectedExecutionException> { fanOut.execute {} }
      TraceContextHolder.with(TraceContext.random()) { runOn(fanOut) }
      assertEquals(emptyList(), testImpl.ran)
    }
  }

  @Test
  fun `a test sees what its trace scheduled, and the task still runs`() {
    val ran = CompletableFuture<Unit>()

    observer.observeWithTestImpl { testImpl ->
      observer.schedule("later", Duration.ZERO) { ran.complete(Unit) }

      assertEquals(listOf("later"), testImpl.scheduled)
    }

    ran.get(5, TimeUnit.SECONDS)
    assertTrue(ran.isDone)
  }

  @Test
  fun `a task the test holds runs under a trace of its own, and what it schedules is held too`() {
    val traces = mutableListOf<String?>()

    observer.observeWithTestImpl { testImpl ->
      testImpl.hold()
      val testTrace = TraceContextHolder.getTraceId()
      observer.schedule("first", Duration.ofSeconds(1)) {
        traces += TraceContextHolder.getTraceId()
        observer.schedule("second", Duration.ofSeconds(1)) { traces += TraceContextHolder.getTraceId() }
      }

      assertEquals(listOf("first"), testImpl.advance(Duration.ofSeconds(1)))
      assertEquals(listOf("second"), testImpl.held.map { it.name })
      assertEquals(listOf("second"), testImpl.advance(Duration.ofSeconds(1)))
      assertEquals(listOf("first", "second"), testImpl.scheduled)
      assertEquals(2, traces.filterNotNull().toSet().size)
      assertTrue(testTrace !in traces)
    }
  }

  @Test
  fun `a trace without a test implementation is recorded nowhere`() {
    val ran = CompletableFuture<Unit>()

    observer.observeWithTestImpl { testImpl ->
      TraceContextHolder.with(TraceContext.random()) { observer.schedule("other", Duration.ZERO) { ran.complete(Unit) } }

      assertEquals(emptyList(), testImpl.scheduled)
    }

    ran.get(5, TimeUnit.SECONDS)
  }

  @Test
  fun `what a held task's executor work schedules after the task returned is held too`() {
    val released = CountDownLatch(1)
    val scheduled = CountDownLatch(1)
    val worker = observer.executor("worker")

    observer.observeWithTestImpl { testImpl ->
      testImpl.hold()
      observer.schedule("first", Duration.ZERO) {
        worker.execute {
          released.await(5, TimeUnit.SECONDS)
          observer.schedule("retry", Duration.ZERO) {}
          scheduled.countDown()
        }
      }

      assertEquals(listOf("first"), testImpl.advance())
      released.countDown()
      assertTrue(scheduled.await(5, TimeUnit.SECONDS))

      assertEquals(listOf("retry"), testImpl.held.map { it.name })
      assertEquals(listOf("retry"), testImpl.advance())
    }
  }
}
