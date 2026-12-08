package org.sempods.pods

import org.junit.jupiter.api.Test
import org.sempods.spec.PodRef
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** A pod's write blocks run one at a time, a nested one does not wait for itself, and none leaves an entry behind. */
class PodWriteBlocksTest {

  private val blocks = PodWriteBlocks()
  private val alice = PodRef(uri = URI("https://pods.example/alice/"), name = "alice", owner = "https://id.example/e/alice")
  private val bob = PodRef(uri = URI("https://pods.example/bob/"), name = "bob", owner = "https://id.example/e/bob")

  @Test
  fun `blocks of one pod run one at a time, and the pod's entry goes with the last of them`() {
    val inside = AtomicInteger()
    val most = AtomicInteger()
    val writers = (1..8).map {
      thread {
        repeat(200) {
          blocks.run(alice) {
            most.accumulateAndGet(inside.incrementAndGet(), ::maxOf)
            Thread.yield()
            inside.decrementAndGet()
          }
        }
      }
    }
    writers.forEach { it.join() }

    assertEquals(1, most.get(), "two blocks of one pod ran at once")
    assertEquals(0, blocks.pods)
  }

  @Test
  fun `a nested block of the same pod does not wait for itself`() {
    assertEquals("inner", blocks.run(alice) { blocks.run(alice) { "inner" } })
    assertEquals(0, blocks.pods)
  }

  @Test
  fun `blocks of different pods hold an entry each while they run`() {
    val held = blocks.run(alice) { blocks.run(bob) { blocks.pods } }

    assertEquals(2, held)
    assertEquals(0, blocks.pods)
  }

  @Test
  fun `a block that fails leaves no entry`() {
    assertFailsWith<IllegalStateException> { blocks.run(alice) { error("refused") } }
    assertEquals(0, blocks.pods)
  }
}
