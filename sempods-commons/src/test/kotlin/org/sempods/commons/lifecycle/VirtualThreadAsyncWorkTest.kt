package org.sempods.commons.lifecycle

import org.junit.jupiter.api.Test
import org.sempods.commons.logging.CapturedLog
import org.sempods.commons.trace.TraceContext
import org.sempods.commons.trace.TraceContextHolder
import org.sempods.commons.tests.TestUtil.randomId
import org.slf4j.MDC
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class VirtualThreadAsyncWorkTest {

  private val lifecycle = ServiceLifecycle()
  private val work = VirtualThreadAsyncWork(lifecycle)

  private class Seen(val trace: TraceContext?, val label: String?, val thread: String)

  private fun seen() = Seen(TraceContextHolder.get(), MDC.get(AsyncWork.TASK_LABEL), Thread.currentThread().name)

  @Test
  fun `a scheduled task runs under a trace of its own, named as the task`() {
    val result = CompletableFuture<Seen>()
    val caller = TraceContext.random()

    TraceContextHolder.with(caller) {
      work.schedule("nightly", Duration.ZERO) { result.complete(seen()) }
    }

    val seen = result.get(5, TimeUnit.SECONDS)
    val trace = assertNotNull(seen.trace, "the task carries a trace")
    assertNotEquals(caller.traceId, trace.traceId, "a scheduled task does not join the trace it was scheduled from")
    assertEquals("nightly", seen.label)
    assertEquals("nightly", seen.thread)
  }

  @Test
  fun `an executor's task runs under the trace it was submitted from, or one of its own`() {
    val caller = TraceContext.random()
    val joined = CompletableFuture<Seen>()
    val alone = CompletableFuture<Seen>()
    val executor = work.executor("fan-out")

    TraceContextHolder.with(caller) { executor.execute { joined.complete(seen()) } }
    executor.execute { alone.complete(seen()) }

    assertEquals(caller, joined.get(5, TimeUnit.SECONDS).trace)
    assertEquals("fan-out", joined.get().label)
    assertNotNull(alone.get(5, TimeUnit.SECONDS).trace, "a task submitted outside a trace gets one")
  }

  @Test
  fun `a failing task, an Error included, is logged, and a periodic one runs again`() {
    val name = "failing-${randomId()}"
    val runs = AtomicInteger()
    val third = CountDownLatch(1)

    val lines = CapturedLog.linesFrom(VirtualThreadAsyncWork::class.java) {
      val task = work.scheduleEvery(name, Duration.ofMillis(10), Duration.ZERO) {
        when (runs.incrementAndGet()) {
          1 -> throw IllegalStateException("first")
          2 -> throw OutOfMemoryError("second")
          else -> third.countDown()
        }
      }
      assertTrue(third.await(5, TimeUnit.SECONDS), "the task ran again after each failure")
      task.cancel()
    }

    assertEquals(2, lines.count { it == "Task '$name' failed" }, lines.toString())
  }

  @Test
  fun `a cancelled periodic task runs no more`() {
    val runs = AtomicInteger()
    val first = CountDownLatch(1)
    val task = work.scheduleEvery("cancelled", Duration.ofMillis(20), Duration.ZERO) {
      runs.incrementAndGet()
      first.countDown()
    }
    assertTrue(first.await(5, TimeUnit.SECONDS))

    task.cancel()
    val after = runs.get()
    Thread.sleep(100)

    assertTrue(runs.get() <= after + 1, "at most the run under way when it was cancelled")
  }

  @Test
  fun `stopping lets a run finish within the timeout`() {
    val started = CountDownLatch(1)
    val finished = CountDownLatch(1)
    work.schedule("short", Duration.ZERO) {
      started.countDown()
      Thread.sleep(200)
      finished.countDown()
    }
    assertTrue(started.await(5, TimeUnit.SECONDS))

    lifecycle.stop(Duration.ofSeconds(5))

    assertEquals(0, finished.count, "stop returned only after the run had ended")
  }

  @Test
  fun `a run that ends during the stop can still fan out`() {
    val started = CountDownLatch(1)
    val stopping = CountDownLatch(1)
    val fannedOut = CompletableFuture<String>()
    val executor = work.executor("fan-out")
    work.schedule("ending", Duration.ZERO) {
      started.countDown()
      stopping.await()
      val part = CompletableFuture<String>()
      executor.execute { part.complete("part") }
      fannedOut.complete(part.get(5, TimeUnit.SECONDS))
    }
    assertTrue(started.await(5, TimeUnit.SECONDS))

    val stop = Thread.ofVirtual().start { lifecycle.stop(Duration.ofSeconds(5)) }
    Thread.sleep(100)
    stopping.countDown()
    stop.join()

    assertEquals("part", fannedOut.getNow(null), "the executor served the run until it had ended")
    assertFailsWith<RejectedExecutionException> { executor.execute {} }
  }

  @Test
  fun `stopping interrupts a run that outlasts the timeout, and starts nothing scheduled`() {
    val started = CountDownLatch(1)
    val interrupted = CountDownLatch(1)
    val late = AtomicInteger()
    work.schedule("stuck", Duration.ZERO) {
      started.countDown()
      try {
        Thread.sleep(Duration.ofMinutes(1))
      } catch (e: InterruptedException) {
        interrupted.countDown()
        throw e
      }
    }
    work.schedule("later", Duration.ofMillis(300)) { late.incrementAndGet() }
    assertTrue(started.await(5, TimeUnit.SECONDS))

    lifecycle.stop(Duration.ofMillis(100))

    assertTrue(interrupted.await(5, TimeUnit.SECONDS), "the run was interrupted")
    Thread.sleep(400)
    assertEquals(0, late.get(), "a run due after the stop never starts")
    assertFailsWith<IllegalStateException> { work.schedule("refused", Duration.ZERO) {} }
    assertFailsWith<IllegalStateException> { work.scheduleEvery("refused", Duration.ofSeconds(1), Duration.ZERO) {} }
    assertFailsWith<RejectedExecutionException> { work.executor("refused").execute {} }
  }
}
