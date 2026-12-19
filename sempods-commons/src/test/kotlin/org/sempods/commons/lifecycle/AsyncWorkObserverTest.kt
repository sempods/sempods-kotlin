package org.sempods.commons.lifecycle

import org.junit.jupiter.api.Test
import org.sempods.commons.trace.TraceContext
import org.sempods.commons.trace.TraceContextHolder
import java.time.Duration
import java.util.concurrent.CompletableFuture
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
}
