package org.sempods.pods.changes

import org.sempods.pods.mongo.persist.toPodId
import org.bson.types.ObjectId
import org.eclipse.rdf4j.model.impl.LinkedHashModel
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Docker-free unit test of the dispatch: it runs after the store applied a write the pod's journal
 * decided, so every listener's failure is swallowed and the others still run.
 */
class PodChangeDispatcherTest {

  private class TestListener(private val fail: Boolean = false) : PodChangeListener {
    var ran = false
    override val durability = Durability.BEST_EFFORT
    override fun onChange(changeSet: PodChangeSet) {
      ran = true
      if (fail) throw RuntimeException("boom")
    }
  }

  private fun changeSet() = PodChangeSet(
    podId = ObjectId().toPodId(),
    podName = "test-pod",
    resources = listOf(
      ResourceChange(URI("https://example.org/e1"), ChangeOperation.UPDATED, emptySet(), LinkedHashModel(), LinkedHashModel(), LinkedHashModel()),
    ),
  )

  @Test
  fun `a failing listener is swallowed and the others still run`() {
    val failing = TestListener(fail = true)
    val other = TestListener()

    PodChangeDispatcher(linkedSetOf(failing, other)).dispatch(changeSet())

    assertTrue(failing.ran)
    assertTrue(other.ran)
  }

  @Test
  fun `a listener that still declares itself critical is swallowed too`() {
    val critical = object : PodChangeListener {
      @Suppress("DEPRECATION")
      override val durability = Durability.CRITICAL
      override fun onChange(changeSet: PodChangeSet) = throw RuntimeException("boom")
    }

    PodChangeDispatcher(setOf(critical)).dispatch(changeSet())
  }

  @Test
  fun `it says whether any listener is registered`() {
    assertFalse(PodChangeDispatcher(emptySet()).hasListeners)
    assertTrue(PodChangeDispatcher(setOf(TestListener())).hasListeners)
  }

  @Test
  fun `an empty change set dispatches to nobody`() {
    val listener = TestListener()

    PodChangeDispatcher(setOf(listener)).dispatch(PodChangeSet(ObjectId().toPodId(), "test-pod", emptyList()))

    assertFalse(listener.ran)
  }
}
