package org.sempods.commons.lifecycle

import org.junit.jupiter.api.Test
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ServiceLifecycleTest {

  @Test
  fun `the stages stop in order, and within one the last registered first`() {
    val lifecycle = ServiceLifecycle()
    val stopped = mutableListOf<String>()
    lifecycle.onStop(StopStage.RESOURCES, "database") { stopped += "database" }
    lifecycle.onStop(StopStage.WORK, "work") { stopped += "work" }
    lifecycle.onStop(StopStage.WORK, "scope on the work") { stopped += "scope on the work" }
    lifecycle.onStop(StopStage.REQUESTS, "http") { stopped += "http" }

    lifecycle.stop(Duration.ofSeconds(1))

    assertEquals(listOf("http", "scope on the work", "work", "database"), stopped)
  }

  @Test
  fun `a failing step leaves the others to run, and a second stop does nothing`() {
    val lifecycle = ServiceLifecycle()
    var closed = 0
    lifecycle.onStop(StopStage.WORK, "failing") { throw OutOfMemoryError("simulated") }
    lifecycle.onStop(StopStage.RESOURCES, "database") { closed++ }

    lifecycle.stop(Duration.ofSeconds(1))
    lifecycle.stop(Duration.ofSeconds(1))

    assertEquals(1, closed)
    assertTrue(lifecycle.isStopping)
    assertFailsWith<IllegalStateException> { lifecycle.onStop(StopStage.WORK, "late") {} }
  }

  @Test
  fun `each step gets the time that is left`() {
    val lifecycle = ServiceLifecycle()
    var left = Duration.ZERO
    lifecycle.onStop(StopStage.REQUESTS, "slow") { Thread.sleep(200) }
    lifecycle.onStop(StopStage.WORK, "next") { left = it }

    lifecycle.stop(Duration.ofSeconds(1))

    assertTrue(left < Duration.ofMillis(850), "$left")
  }
}
