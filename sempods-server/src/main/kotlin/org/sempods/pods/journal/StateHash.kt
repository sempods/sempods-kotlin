package org.sempods.pods.journal

import org.eclipse.rdf4j.model.BNode
import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Literal
import org.eclipse.rdf4j.model.Statement
import org.eclipse.rdf4j.model.Value
import org.eclipse.rdf4j.model.vocabulary.XSD
import java.math.BigInteger
import java.security.MessageDigest
import java.util.Locale

/**
 * A hash of a pod's quads: the sum, modulo 2²⁵⁶, of the SHA-256 of each quad's line in canonical
 * N-Quads ([RDF Dataset Canonicalization](https://www.w3.org/TR/rdf-canon/)). A pod has no blank
 * nodes, so no quad needs a new label.
 *
 * A sum, so the writer moves it with the net delta alone: [plus] the quads a record adds, [minus]
 * the ones it removes. That holds because a record adds only absent quads and removes only present
 * ones. Two spellings of one literal, `"é"` and `"\u00E9"`, parse to one value and give one line;
 * so do `"hi"@en` and `"hi"@EN`, which RDF4J holds as one statement.
 *
 * It finds loss and damage. It does not stop someone who can write rows.
 */
internal class StateHash private constructor(private val sum: BigInteger) {

  /** The hash after [statements] were added. */
  fun plus(statements: Iterable<Statement>): StateHash =
    StateHash(statements.fold(sum) { acc, st -> acc.add(lineHash(st)) }.mod(MODULUS))

  /** The hash after [statements] were removed. */
  fun minus(statements: Iterable<Statement>): StateHash =
    StateHash(statements.fold(sum) { acc, st -> acc.subtract(lineHash(st)) }.mod(MODULUS))

  /** 64 lowercase hex digits. */
  fun hex(): String = sum.toString(16).padStart(64, '0')

  override fun equals(other: Any?): Boolean = other is StateHash && other.sum == sum

  override fun hashCode(): Int = sum.hashCode()

  override fun toString(): String = hex()

  companion object {

    private val MODULUS: BigInteger = BigInteger.ONE.shiftLeft(256)

    /** The hash of a pod without quads. */
    val EMPTY = StateHash(BigInteger.ZERO)

    /** The hash of [statements], each counted once. */
    fun of(statements: Iterable<Statement>): StateHash = EMPTY.plus(statements.toSet())

    /** The hash [hex] spells. */
    fun parse(hex: String): StateHash {
      require(hex.length == 64 && hex.all { it in '0'..'9' || it in 'a'..'f' }) { "not a state hash: $hex" }
      return StateHash(BigInteger(hex, 16))
    }

    private fun lineHash(st: Statement): BigInteger =
      BigInteger(1, MessageDigest.getInstance("SHA-256").digest(canonicalLine(st).toByteArray(Charsets.UTF_8)))

    /**
     * [st] as one line of canonical N-Quads, with its newline. A statement without a context is in
     * the default graph, which a pod never holds (`SPS-CTX-001`), so it has no graph label here.
     */
    internal fun canonicalLine(st: Statement): String = buildString {
      append(term(st.subject)).append(' ')
      append(term(st.predicate)).append(' ')
      append(term(st.`object`))
      st.context?.let { append(' ').append(term(it)) }
      append(" .\n")
    }

    private fun term(value: Value): String = when (value) {
      is IRI -> "<${value.stringValue()}>"
      is Literal -> literal(value)
      is BNode -> "_:${value.id}"
      else -> error("a quad holds no ${value.javaClass.simpleName}")
    }

    private fun literal(literal: Literal): String {
      val lexical = "\"${escape(literal.label)}\""
      // Lowercase, as RDF4J compares language tags: `"hi"@EN` removes a stored `"hi"@en`, and the
      // hash has to move back by the line it moved forward by.
      val language = literal.language.orElse(null)?.lowercase(Locale.ROOT)
      return when {
        language != null -> "$lexical@$language"
        literal.datatype == XSD.STRING -> lexical
        else -> "$lexical^^<${literal.datatype.stringValue()}>"
      }
    }

    /** N-Triples' canonical form: ECHAR for the six it names, UCHAR for other controls. */
    private fun escape(text: String): String = buildString(text.length) {
      text.forEach { c ->
        when (c) {
          '"' -> append("\\\"")
          '\\' -> append("\\\\")
          '\b' -> append("\\b")
          '\t' -> append("\\t")
          '\n' -> append("\\n")
          '\u000C' -> append("\\f")
          '\r' -> append("\\r")
          else -> if (c < ' ' || c == '\u007F') append("\\u%04X".format(c.code)) else append(c)
        }
      }
    }
  }
}
