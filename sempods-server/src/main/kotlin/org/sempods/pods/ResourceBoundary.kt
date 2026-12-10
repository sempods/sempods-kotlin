package org.sempods.pods

import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Literal
import org.eclipse.rdf4j.model.Model
import org.eclipse.rdf4j.model.Statement
import org.eclipse.rdf4j.model.Value

/**
 * Resource boundary invariant for the write-through store: a resource's model may only contain
 * statements **about the resource itself** (subject = the resource IRI), and pod data is
 * **fully IRI/literal-valued — blank nodes are forbidden**.
 *
 * Blank nodes have no global identity (their labels are document/parse-local), which makes them
 * unaddressable, unauthorizable (a context is the IRI-named authorization unit), and the source of
 * the hard RDF operational problems (isomorphism, relabeling, cross-context closures). sempods has
 * never produced them — the canonical JSON-LD CRUD API cannot express anonymous nested objects —
 * so they are rejected outright; a nested value must be its own IRI-named resource. External RDF
 * carrying blank nodes would be skolemized at the import boundary (a future concern). Every other
 * term goes with them, an RDF 1.2 triple term too: an object is an IRI or a literal
 * ([isStorableValue]).
 */
object ResourceBoundary {

  /**
   * Enforce the boundary on [model], the statements a write adds to [resourceIri]: every statement
   * must have [resourceIri] as subject and an IRI or a literal as object ([isStorableValue]), and
   * every IRI in it — subject, predicate, object, a literal's datatype, the context — must pass
   * [IriSyntax], and a literal's language tag [languageTagRejectionReason]. An in-process write
   * backstop, mirrored at the HTTP layer.
   *
   * [PodFacade] passes what a write adds and nothing else, so a statement stored before a rule can
   * be removed, and a write beside it is not refused for it.
   */
  fun requireWithinBoundary(resourceIri: IRI, model: Model) {
    model.forEach { st ->
      require(st.subject == resourceIri) {
        "Model for resource '$resourceIri' contains a statement about a different subject " +
          "'${st.subject.stringValue()}' — a resource may only carry statements about itself"
      }
      require(st.subject is IRI && isStorableValue(st.`object`)) {
        "Model for resource '$resourceIri' contains a value that is neither an IRI nor a literal, a " +
          "blank node say — pod data must be fully IRI/literal-valued; a nested value must be its own " +
          "IRI-named resource"
      }
      iris(st).forEach { iri ->
        IriSyntax.rejectionReason(iri.stringValue())?.let { reason ->
          throw IllegalArgumentException("Model for resource '$resourceIri' contains an IRI a pod may not store: $reason")
        }
      }
      (st.`object` as? Literal)?.language?.orElse(null)?.let(::languageTagRejectionReason)?.let { reason ->
        throw IllegalArgumentException("Model for resource '$resourceIri' contains a literal a pod may not store: $reason")
      }
    }
  }

  /**
   * Whether a pod stores [value] as an object: an IRI or a literal. A blank node is not one, and
   * neither is an RDF 1.2 triple term, which an N-Quads body can carry.
   */
  internal fun isStorableValue(value: Value): Boolean = value is IRI || value is Literal

  /**
   * Why [tag] is not a language tag a pod stores, as a message naming it — or null when it is one.
   * RDF asks for a well-formed BCP 47 tag. A pod takes RFC 5646's grammar for a tag or a private use
   * tag, and leaves out the irregular tags BCP 47 keeps for compatibility, `en-GB-oed` and
   * `i-klingon` say. The JSON-LD processor refuses those too, so a tag a pod holds reads back through
   * JSON-LD, and a merge patch keeps it.
   */
  fun languageTagRejectionReason(tag: String): String? =
    if (LANGUAGE_TAG.matches(tag)) null else "'$tag' is not a language tag a pod stores (RFC 5646 langtag or privateuse)"

  /**
   * RFC 5646 §2.1 `langtag / privateuse`, in either case. Its letters and digits are ASCII, which
   * Kotlin's `IGNORE_CASE` is not: it takes `İ` for an `i`.
   */
  private val LANGUAGE_TAG = run {
    val alpha = "[a-zA-Z]"
    val alphanum = "[a-zA-Z0-9]"
    Regex(
      "(?:$alpha{2,3}(?:-$alpha{3}){0,3}|$alpha{4,8})" + // language, with up to three extended subtags
        "(?:-$alpha{4})?" + // script
        "(?:-(?:$alpha{2}|[0-9]{3}))?" + // region
        "(?:-(?:$alphanum{5,8}|[0-9]$alphanum{3}))*" + // variants
        "(?:-[0-9a-wyzA-WYZ](?:-$alphanum{2,8})+)*" + // extensions
        "(?:-[xX](?:-$alphanum{1,8})+)?" + // private use
        "|[xX](?:-$alphanum{1,8})+",
    )
  }

  private fun iris(st: Statement): List<IRI> = listOfNotNull(
    st.subject as? IRI,
    st.predicate,
    st.`object` as? IRI,
    (st.`object` as? Literal)?.datatype,
    st.context as? IRI,
  )
}
