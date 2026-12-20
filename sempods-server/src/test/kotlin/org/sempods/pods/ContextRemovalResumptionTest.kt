package org.sempods.pods

import org.junit.jupiter.api.Test
import org.sempods.commons.lifecycle.AsyncWorkTestImpl
import org.sempods.commons.lifecycle.ServiceLifecycle
import org.sempods.commons.lifecycle.VirtualThreadAsyncWork
import org.sempods.pods.ContextRemovalResumption.Companion.TASK
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertTrue

internal class ContextRemovalResumptionTest {

  private val retries = listOf(Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(3))
  private val work = AsyncWorkTestImpl(VirtualThreadAsyncWork(ServiceLifecycle()), stateful = true).apply { hold() }

  @Test
  fun `a failed scan and removals that failed again are scanned again after each wait`() {
    val answers = ArrayDeque<() -> Int>(listOf({ throw IllegalStateException("MongoDB is not there yet") }, { 1 }, { 0 }))

    ContextRemovalResumption.resume(work, { answers.removeFirst()() }, retries)

    assertEquals(listOf(TASK), work.advance(), "the first scan runs at once")
    assertEquals(listOf(Duration.ofSeconds(1)), work.held.map { it.dueIn })
    assertEquals(listOf(TASK), work.advance(Duration.ofSeconds(1)))
    assertEquals(listOf(Duration.ofSeconds(2)), work.held.map { it.dueIn })
    assertEquals(listOf(TASK), work.advance(Duration.ofSeconds(2)))
    assertTrue(answers.isEmpty())
    assertEquals(emptyList(), work.held, "the last scan left nothing")
  }

  @Test
  fun `a scan that leaves nothing ends at once`() {
    ContextRemovalResumption.resume(work, { 0 }, retries)

    assertEquals(listOf(TASK), work.advance())
    assertEquals(emptyList(), work.held)
  }

  @Test
  fun `removals still failing after the last wait are left for the next start`() {
    var scans = 0

    ContextRemovalResumption.resume(work, { scans++; 1 }, retries)
    work.advance(Duration.ofMinutes(1))

    assertEquals(retries.size + 1, scans)
    assertEquals(emptyList(), work.held)
  }
}
