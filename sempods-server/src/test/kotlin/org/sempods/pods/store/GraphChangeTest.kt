package org.sempods.pods.store

import org.eclipse.rdf4j.model.impl.SimpleValueFactory
import org.eclipse.rdf4j.model.util.Values
import org.eclipse.rdf4j.model.vocabulary.RDF
import org.junit.jupiter.api.Test
import org.sempods.pods.store.spi.GraphChange
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** A [GraphChange.Delta] holds statements of its own context, adds only IRI and literal values, and holds nothing twice. */
class GraphChangeTest {

  private val values = SimpleValueFactory.getInstance()
  private val subject = Values.iri("https://pod.example/events/summer-party")
  private val context = Values.iri("https://pod.example/main")
  private val name = Values.iri("https://schema.org/name")
  private val event = Values.iri("https://schema.org/Event")

  @Test
  fun `a statement with no context is held in the delta's context`() {
    val delta = GraphChange.Delta(
      context = context,
      added = listOf(values.createStatement(subject, RDF.TYPE, event)),
      removed = emptyList(),
    )

    assertEquals(setOf(context), delta.added.contexts())
  }

  @Test
  fun `a statement of another context is refused`() {
    assertFailsWith<IllegalArgumentException> {
      GraphChange.Delta(
        context = context,
        added = listOf(values.createStatement(subject, RDF.TYPE, event, Values.iri("https://pod.example/other"))),
        removed = emptyList(),
      )
    }
  }

  @Test
  fun `a delta adds no blank node, and may remove a blank-node value stored before that rule`() {
    assertFailsWith<IllegalArgumentException> {
      GraphChange.Delta(context, added = listOf(values.createStatement(Values.bnode(), name, Values.literal("x"))), removed = emptyList())
    }
    assertFailsWith<IllegalArgumentException> {
      GraphChange.Delta(context, added = listOf(values.createStatement(subject, name, Values.bnode())), removed = emptyList())
    }
    assertFailsWith<IllegalArgumentException> {
      GraphChange.Delta(context, added = emptyList(), removed = listOf(values.createStatement(Values.bnode(), name, Values.literal("x"))))
    }

    val legacy = values.createStatement(subject, name, Values.bnode())
    val delta = GraphChange.Delta(context, added = emptyList(), removed = listOf(legacy))

    assertEquals(setOf(values.createStatement(subject, name, legacy.`object`, context)), delta.removed.toSet())
  }

  @Test
  fun `a delta adds no RDF 1_2 triple term, and may remove one stored before that rule`() {
    val said = Values.tripleTerm(subject, name, Values.literal("said"))

    assertFailsWith<IllegalArgumentException> {
      GraphChange.Delta(context, added = listOf(values.createStatement(subject, name, said)), removed = emptyList())
    }

    val delta = GraphChange.Delta(context, added = emptyList(), removed = listOf(values.createStatement(subject, name, said)))

    assertEquals(setOf(values.createStatement(subject, name, said, context)), delta.removed.toSet())
  }

  @Test
  fun `a statement both added and removed is refused`() {
    val statement = values.createStatement(subject, name, Values.literal("x"), context)

    assertFailsWith<IllegalArgumentException> {
      GraphChange.Delta(context, added = listOf(statement), removed = listOf(statement))
    }
  }

  @Test
  fun `a delta cannot be changed once it is built`() {
    val held = values.createStatement(subject, name, Values.literal("held"), context)
    val delta = GraphChange.Delta(context, added = listOf(held), removed = emptyList())
    val elsewhere = values.createStatement(subject, name, Values.literal("x"), Values.iri("https://pod.example/other"))

    assertFailsWith<UnsupportedOperationException> { delta.added.add(elsewhere) }
    assertFailsWith<UnsupportedOperationException> { delta.removed.add(held) }
    assertEquals(setOf(held), delta.added.toSet())
  }

  @Test
  fun `a delta with nothing in it is empty`() {
    assertTrue(GraphChange.Delta(context, added = emptyList(), removed = emptyList()).isEmpty())
  }
}
