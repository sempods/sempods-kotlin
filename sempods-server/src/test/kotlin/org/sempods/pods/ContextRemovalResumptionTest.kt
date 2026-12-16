package org.sempods.pods

import org.junit.jupiter.api.Test
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

internal class ContextRemovalResumptionTest {

  private val retries = listOf(Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(3))

  @Test
  fun `a failed scan and removals that failed again are scanned again after each wait`() {
    val answers = ArrayDeque<() -> Int>(listOf({ throw IllegalStateException("MongoDB is not there yet") }, { 1 }, { 0 }))
    val waited = mutableListOf<Duration>()

    assertTrue(ContextRemovalResumption.resume({ answers.removeFirst()() }, retries) { waited += it })

    assertEquals(retries.take(2), waited)
    assertTrue(answers.isEmpty())
  }

  @Test
  fun `a scan that leaves nothing ends at once`() {
    val waited = mutableListOf<Duration>()

    assertTrue(ContextRemovalResumption.resume({ 0 }, retries) { waited += it })

    assertEquals(emptyList(), waited)
  }

  @Test
  fun `removals still failing after the last wait are left for the next start`() {
    var scans = 0

    assertFalse(ContextRemovalResumption.resume({ scans++; 1 }, retries) {})

    assertEquals(retries.size + 1, scans)
  }
}
