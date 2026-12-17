package org.sempods.commons.ktor.lifecycle

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.jupiter.api.Test
import org.sempods.commons.lifecycle.BackgroundWork
import org.sempods.commons.lifecycle.ServiceLifecycle
import org.sempods.commons.lifecycle.VirtualThreadBackgroundWork
import org.sempods.commons.trace.TraceContext
import org.sempods.commons.trace.TraceContextHolder
import org.slf4j.MDC
import java.time.Duration
import java.util.Collections
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class BackgroundScopeTest {

  private val lifecycle = ServiceLifecycle()
  private val scope = BackgroundScope("scope", VirtualThreadBackgroundWork(lifecycle), lifecycle)

  @Test
  fun `a task carries its trace and its name across a dispatch`() = runBlocking {
    val seen = CompletableDeferred<List<Any?>>()

    scope.launchTask("sweep") {
      val before = TraceContextHolder.get()
      delay(10)
      yield()
      seen.complete(listOf(before, TraceContextHolder.get(), MDC.get(BackgroundWork.TASK_LABEL)))
    }

    val (before, after, label) = withTimeout(5_000) { seen.await() }
    assertNotNull(before, "the task runs under a trace")
    assertEquals(before, after, "the same trace after resuming, on whichever thread")
    assertEquals("sweep", label)
  }

  @Test
  fun `each run of a periodic task has a trace of its own, and a failed run is followed by the next`() = runBlocking {
    val traces = Collections.synchronizedList(mutableListOf<TraceContext>())
    val third = CompletableDeferred<Unit>()

    val job = scope.launchEvery("tick", Duration.ofMillis(10), Duration.ZERO) {
      traces += checkNotNull(TraceContextHolder.get())
      when (traces.size) {
        1 -> throw IllegalStateException("simulated")
        3 -> third.complete(Unit)
      }
    }
    withTimeout(5_000) { third.await() }
    job.cancel()

    assertNotEquals(traces[0].traceId, traces[1].traceId)
    assertNotEquals(traces[1].traceId, traces[2].traceId)
  }

  @Test
  fun `the scope ends with the lifecycle`() {
    val waiting = scope.launchTask("waits") { delay(Long.MAX_VALUE) }

    lifecycle.stop(Duration.ofSeconds(5))

    assertTrue(waiting.isCancelled, "the waiting task was cancelled")
    assertTrue(waiting.isCompleted, "and it ended before the stop returned")
  }
}
