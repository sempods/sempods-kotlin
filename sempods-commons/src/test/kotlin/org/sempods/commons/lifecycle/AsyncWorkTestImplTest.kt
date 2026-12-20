package org.sempods.commons.lifecycle

import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AsyncWorkTestImplTest {

  private val real = VirtualThreadAsyncWork(ServiceLifecycle())

  @Test
  fun `a stateless one passes every task on and takes no change`() {
    val work = AsyncWorkTestImpl(real)
    val ran = CompletableFuture<Unit>()

    work.schedule("later", Duration.ZERO) { ran.complete(Unit) }
    ran.get(5, TimeUnit.SECONDS)

    assertFailsWith<IllegalStateException> { work.scheduled }
    assertFailsWith<IllegalStateException> { work.ran }
    assertFailsWith<IllegalStateException> { work.hold() }
    assertFailsWith<IllegalStateException> { work.refuse("fan-out") }
  }

  @Test
  fun `a held task runs when the clock reaches it, and a periodic one again after each period`() {
    val work = AsyncWorkTestImpl(real, stateful = true).apply { hold() }
    var runs = 0

    val periodic = work.scheduleEvery("tick", period = Duration.ofSeconds(2), initialDelay = Duration.ofSeconds(1)) { runs++ }
    work.schedule("once", Duration.ofSeconds(3)) {}

    assertEquals(emptyList(), work.advance(Duration.ofMillis(999)))
    assertEquals(listOf(Duration.ofMillis(1), Duration.ofMillis(2001)), work.held.map { it.dueIn })
    assertEquals(listOf("tick", "once", "tick"), work.advance(Duration.ofSeconds(3)))
    periodic.cancel()

    assertEquals(emptyList(), work.advance(Duration.ofMinutes(1)))
    assertEquals(2, runs)
    assertEquals(listOf("tick", "once"), work.scheduled)
  }

  @Test
  fun `a refused executor refuses, and another one runs and is recorded`() {
    val work = AsyncWorkTestImpl(real, stateful = true)
    work.refuse("blocked")
    val done = CompletableFuture<Unit>()

    assertFailsWith<RejectedExecutionException> { work.executor("blocked").execute {} }
    work.executor("fan-out").execute { done.complete(Unit) }
    done.get(5, TimeUnit.SECONDS)

    assertEquals(listOf("fan-out"), work.ran)
    assertTrue(work.held.isEmpty())
  }
}
