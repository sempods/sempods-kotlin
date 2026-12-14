package org.sempods.pods.journal

import org.eclipse.rdf4j.model.util.Values
import org.eclipse.rdf4j.model.vocabulary.XSD
import org.junit.jupiter.api.Test
import org.sempods.rdf.RdfWriterUtil
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/** The state hash: canonical N-Quads lines, summed modulo 2²⁵⁶, moved by the net delta alone. */
class StateHashTest {

  private fun parse(nquads: String) = RdfWriterUtil.readNQuads(nquads.byteInputStream())

  @Test
  fun `two spellings of one literal give one hash`() {
    val plain = parse("<https://ex.org/s> <https://ex.org/p> \"\u00e9\" <https://ex.org/g> .\n")
    val escaped = parse("<https://ex.org/s> <https://ex.org/p> \"\\u00E9\" <https://ex.org/g> .\n")

    assertEquals(StateHash.of(plain), StateHash.of(escaped))
  }

  @Test
  fun `a language tag in another case removes what it added`() {
    val lower = parse("<https://ex.org/s> <https://ex.org/p> \"hello\"@en <https://ex.org/g> .\n")
    val upper = parse("<https://ex.org/s> <https://ex.org/p> \"hello\"@EN <https://ex.org/g> .\n")

    assertEquals(StateHash.EMPTY, StateHash.EMPTY.plus(lower).minus(upper))
  }

  @Test
  fun `a line is canonical N-Quads`() {
    val st = Values.getValueFactory().createStatement(
      Values.iri("https://ex.org/s"),
      Values.iri("https://ex.org/p"),
      Values.literal("a\"b\\c\nd\u0001\u00e9"),
      Values.iri("https://ex.org/g"),
    )

    assertEquals(
      "<https://ex.org/s> <https://ex.org/p> \"a\\\"b\\\\c\\nd\\u0001\u00e9\" <https://ex.org/g> .\n",
      StateHash.canonicalLine(st),
    )
    assertEquals(
      "<https://ex.org/s> <https://ex.org/p> \"1\"^^<http://www.w3.org/2001/XMLSchema#integer> <https://ex.org/g> .\n",
      StateHash.canonicalLine(Values.getValueFactory().createStatement(st.subject, st.predicate, Values.literal("1", XSD.INTEGER), st.context)),
    )
    assertEquals(
      "<https://ex.org/s> <https://ex.org/p> \"hi\"@en <https://ex.org/g> .\n",
      StateHash.canonicalLine(Values.getValueFactory().createStatement(st.subject, st.predicate, Values.literal("hi", "en"), st.context)),
    )
  }

  @Test
  fun `the hash moves with the delta as it would from the whole state`() {
    val a = parse("<https://ex.org/a> <https://ex.org/p> \"1\" <https://ex.org/g> .\n")
    val b = parse("<https://ex.org/b> <https://ex.org/p> \"2\" <https://ex.org/g> .\n")

    val both = StateHash.of(a + b)
    assertEquals(both, StateHash.of(a).plus(b))
    assertEquals(StateHash.of(a), both.minus(b))
    assertEquals(StateHash.EMPTY, both.minus(a).minus(b))
    assertNotEquals(StateHash.EMPTY, both)
    assertEquals(both, StateHash.parse(both.hex()))
  }
}
