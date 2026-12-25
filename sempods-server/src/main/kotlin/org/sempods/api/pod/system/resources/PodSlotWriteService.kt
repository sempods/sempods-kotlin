package org.sempods.api.pod.system.resources

import com.google.inject.Inject
import org.sempods.commons.json.JsonMappers
import org.sempods.pods.grants.SempodsCredentials
import org.sempods.api.pod.resources.PodContextWriteAuthorizer
import org.sempods.api.pod.resources.RepresentationTags
import org.sempods.api.pod.resources.WriteConditions
import org.sempods.pods.PodFacade
import org.sempods.pods.ResourceBoundary
import org.sempods.pods.contexts.ContextPathRules
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import jakarta.ws.rs.core.EntityTag
import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Model
import org.eclipse.rdf4j.model.Value
import org.eclipse.rdf4j.model.impl.SimpleValueFactory
import org.eclipse.rdf4j.model.util.Values
import org.eclipse.rdf4j.model.vocabulary.XSD
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import org.sempods.spec.PodRef
import java.net.URI

/**
 * Shared write path for the LOD-CRUD **System layer** slot operations, used by
 * [PodSystemResourcesEndpoint].
 *
 * Layered on top of [PodFacade]'s slot methods; this service handles transport-level
 * concerns: parse JSON-LD value objects into RDF [Value]s, validate the `?context=`
 * parameter, run the `<ctx>#write` / `<root>#write**` authorization check, then evaluate the
 * write's [WriteConditions] against the slot in the write context.
 *
 * [replaceSlot] and [addSlotValue] first refuse a subject under the pod's context namespace with
 * `400` ([ContextPathRules.reservedSubjectReason]), before authorization. The removals do not.
 */
class PodSlotWriteService @Inject constructor(
  private val podFacade: PodFacade,
  private val podContextWriteAuthorizer: PodContextWriteAuthorizer,
) {

  /** The two RDF set-semantics cases of [addSlotValue], which the endpoint answers as `201` and `200`. */
  enum class SlotAddOutcome { CREATED, ALREADY_PRESENT }

  /** @property tag the slot's tag after this write, whatever other write runs next. */
  data class SlotAddResult(
    val outcome: SlotAddOutcome,
    val addedValue: Value,
    val tag: EntityTag,
  )

  /** @property cleared whether the slot held anything. @property tag as on [SlotAddResult]. */
  data class SlotClearResult(val cleared: Boolean, val tag: EntityTag)

  /** @property removed whether the edge was there. @property tag as on [SlotAddResult]. */
  data class EdgeRemoveResult(val removed: Boolean, val tag: EntityTag)

  fun resolveWriteContextOrThrow(pod: String, rawContext: String?): URI =
    podContextWriteAuthorizer.resolveWriteContextOrThrow(pod, rawContext)

  /**
   * Load all `(subject, predicate, *)` statements visible to [credentials], optionally
   * downscoped to [requestedContexts] (System-layer GET filter). Caller-side filtering
   * by readable contexts already happened (`credentials.restrictedContexts`).
   *
   * Returns empty model when the resource does not exist or no matching statements are
   * visible — the endpoint translates an empty result to `404 Not Found`.
   */
  fun getSlot(
    subjectUri: URI,
    predicateUri: URI,
    requestedContexts: Collection<URI>?,
    credentials: SempodsCredentials,
  ): Model {
    val readable = credentials.restrictedContexts
    val effectiveContexts: Collection<URI>? = when {
      requestedContexts == null -> readable
      readable == null -> requestedContexts
      else -> requestedContexts.intersect(readable)
    }
    return podFacade.getSlot(
      pod = credentials.pod,
      subjectUri = subjectUri,
      predicateUri = predicateUri,
      contexts = effectiveContexts,
    )
  }

  /** The slot's statements in [contextUri] alone — what a write there replaces, and what its tag describes. */
  private fun slotInContext(pod: PodRef, subjectUri: URI, predicateUri: URI, contextUri: URI): Model =
    podFacade.getSlot(pod = pod, subjectUri = subjectUri, predicateUri = predicateUri, contexts = listOf(contextUri))

  /** The slot's tag in [contextUri] after [write] — what a slot write echoes (`SPS-CRUD-052`). */
  private fun slotTag(write: PodFacade.SlotWrite, subjectUri: URI, predicateUri: URI, contextUri: URI): EntityTag =
    RepresentationTags.slot(write.slot, subjectUri, predicateUri, contextUri, false)

  fun replaceSlot(
    subjectUri: URI,
    predicateUri: URI,
    contextUri: URI,
    body: String,
    credentials: SempodsCredentials,
    conditions: WriteConditions,
  ): EntityTag {
    rejectReservedSubject(credentials, subjectUri)
    podContextWriteAuthorizer.authorizeWriteOrThrow(credentials, contextUri)
    return podFacade.writeBlock(credentials.pod) {
      requireConditions(conditions, credentials.pod, subjectUri, predicateUri, contextUri)
      val written = podFacade.replaceSlot(
        pod = credentials.pod,
        subjectUri = subjectUri,
        predicateUri = predicateUri,
        contextUri = contextUri,
        newSlotStatements = parseSlotBodyAsArrayOrThrow(body),
      )
      slotTag(written, subjectUri, predicateUri, contextUri)
    }
  }

  fun addSlotValue(
    subjectUri: URI,
    predicateUri: URI,
    contextUri: URI,
    body: String,
    credentials: SempodsCredentials,
    conditions: WriteConditions,
  ): SlotAddResult {
    rejectReservedSubject(credentials, subjectUri)
    podContextWriteAuthorizer.authorizeWriteOrThrow(credentials, contextUri)
    return podFacade.writeBlock(credentials.pod) {
      requireConditions(conditions, credentials.pod, subjectUri, predicateUri, contextUri)
      val value = parseSingleValueOrThrow(body)
      val written = podFacade.addSlotValue(
        pod = credentials.pod,
        subjectUri = subjectUri,
        predicateUri = predicateUri,
        contextUri = contextUri,
        value = value,
      )
      SlotAddResult(
        outcome = if (written.changed) SlotAddOutcome.CREATED else SlotAddOutcome.ALREADY_PRESENT,
        addedValue = value,
        tag = slotTag(written, subjectUri, predicateUri, contextUri),
      )
    }
  }

  /**
   * Remove the single edge `(subject, predicate, target)` in [contextUri]. The route is
   * `SPS-CRUD-042`; that this operation is **idempotent**, and the `removed` / `already_absent`
   * words it answers with, are `SPS-CRUD-044` — a missing edge yields the same outcome as
   * removing a present one. [EdgeRemoveResult.removed] tells the two apart for the audit log and
   * the outcome body; it is not a success/failure signal.
   *
   * An edge has no tag of its own, so [conditions] are evaluated against its slot in [contextUri]
   * (`SPS-CRUD-059`), under the same lock as the removal (`SPS-CRUD-060`). An absent edge is
   * `already_absent` when they hold and `412` when they do not.
   */
  fun removeSlotEdge(
    subjectUri: URI,
    predicateUri: URI,
    contextUri: URI,
    targetIri: IRI,
    credentials: SempodsCredentials,
    conditions: WriteConditions,
  ): EdgeRemoveResult {
    podContextWriteAuthorizer.authorizeWriteOrThrow(credentials, contextUri)
    return podFacade.writeBlock(credentials.pod) {
      requireConditions(conditions, credentials.pod, subjectUri, predicateUri, contextUri)
      val written = podFacade.removeSlotEdge(
        pod = credentials.pod,
        subjectUri = subjectUri,
        predicateUri = predicateUri,
        contextUri = contextUri,
        targetIri = targetIri,
      )
      EdgeRemoveResult(removed = written.changed, tag = slotTag(written, subjectUri, predicateUri, contextUri))
    }
  }

  /**
   * Empty the slot `(subject, predicate)` in [contextUri]. The verb is `SPS-CRUD-041`; that
   * whole-slot DELETE is **idempotent**, and the `cleared` / `already_empty` words it answers
   * with, are `SPS-CRUD-044` — a slot that was already empty yields the same outcome as one that
   * held triples. Returned boolean carries the secondary "did anything actually change" signal
   * for audit / MCP outcome reporting, not success/failure.
   */
  fun clearSlot(
    subjectUri: URI,
    predicateUri: URI,
    contextUri: URI,
    credentials: SempodsCredentials,
    conditions: WriteConditions,
  ): SlotClearResult {
    podContextWriteAuthorizer.authorizeWriteOrThrow(credentials, contextUri)
    return podFacade.writeBlock(credentials.pod) {
      requireConditions(conditions, credentials.pod, subjectUri, predicateUri, contextUri)
      val written = podFacade.clearSlot(
        pod = credentials.pod,
        subjectUri = subjectUri,
        predicateUri = predicateUri,
        contextUri = contextUri,
      )
      SlotClearResult(cleared = written.changed, tag = slotTag(written, subjectUri, predicateUri, contextUri))
    }
  }

  /**
   * `If-None-Match: *` holds while the slot is empty in [contextUri] (`SPS-CRUD-053`); a tag holds
   * while it describes the slot there. Statements of other predicates and other contexts do not
   * enter either. Called inside [PodFacade.writeBlock] with the write it guards.
   */
  private fun requireConditions(
    conditions: WriteConditions,
    pod: PodRef,
    subjectUri: URI,
    predicateUri: URI,
    contextUri: URI,
  ) {
    val current = slotInContext(pod, subjectUri, predicateUri, contextUri)
    conditions.requireHold(
      current = RepresentationTags.slotWriteTarget(current, subjectUri, predicateUri, contextUri),
      exists = current.isNotEmpty(),
    )
  }

  // -- body parsing --

  /**
   * Parse a `PUT` body — must be a JSON array of value objects (`{"@id": "..."}` or
   * `{"@value": "...", ...}`). An empty array is valid and clears the slot.
   */
  private fun parseSlotBodyAsArrayOrThrow(body: String): List<Value> {
    val root = parseJsonOrThrow(body)
    val array = when {
      root.isArray -> root as ArrayNode
      else -> throw badRequest("slot body must be a JSON array of value objects")
    }
    return array.values().map { jsonNodeToValueOrThrow(it) }
  }

  /**
   * Parse a `POST` body — either a single value object `{"@id": "..."}` /
   * `{"@value": "..."}` (Spec example) OR a single-element array.
   */
  internal fun parseSingleValueOrThrow(body: String): Value {
    val root = parseJsonOrThrow(body)
    val node = when {
      root.isObject -> root
      root.isArray && root.size() == 1 -> root.get(0)
      root.isArray -> throw badRequest("POST body must contain exactly one value object")
      else -> throw badRequest("POST body must be a JSON value object")
    }
    return jsonNodeToValueOrThrow(node)
  }

  private fun parseJsonOrThrow(body: String): JsonNode {
    if (body.isBlank()) throw badRequest("missing request body")
    return try {
      objectMapper.readTree(body) ?: throw badRequest("invalid JSON body")
    } catch (e: WebApplicationException) {
      throw e
    } catch (_: Exception) {
      throw badRequest("invalid JSON body")
    }
  }

  private fun jsonNodeToValueOrThrow(node: JsonNode): Value {
    if (!node.isObject) {
      throw badRequest("each value must be a JSON-LD value object (\"@id\" or \"@value\")")
    }
    val obj = node as ObjectNode
    val idNode = obj.get("@id")
    val valueNode = obj.get("@value")

    if (idNode != null && valueNode != null) {
      throw badRequest("value object must not carry both \"@id\" and \"@value\"")
    }
    if (idNode != null) {
      if (!idNode.isString || idNode.asString().isBlank()) {
        throw badRequest("\"@id\" must be a non-empty IRI string")
      }
      return try {
        Values.iri(idNode.asString())
      } catch (e: Exception) {
        throw badRequest("invalid \"@id\" IRI: ${e.message}")
      }
    }
    if (valueNode != null) {
      // A tag the value names is checked, a blank one included; only one it leaves out, or sets to null, makes a plain literal.
      val language = obj.get("@language")?.takeUnless(JsonNode::isNull)?.let { node ->
        if (!node.isString) throw badRequest("\"@language\" must be a language tag")
        node.asString().also { tag -> ResourceBoundary.languageTagRejectionReason(tag)?.let { throw badRequest(it) } }
      }
      val datatype = obj.get("@type")?.asString("")?.takeIf(String::isNotBlank)
      if (language != null && datatype != null) {
        throw badRequest("literal value must not carry both \"@language\" and \"@type\"")
      }
      val literalString = when {
        valueNode.isString -> valueNode.asString()
        valueNode.isNumber || valueNode.isBoolean -> valueNode.asString()
        else -> throw badRequest("\"@value\" must be a string, number, or boolean")
      }
      return when {
        // Not `Values.literal`, which judges the tag by Java's `Locale` and refuses some the boundary takes.
        language != null -> SimpleValueFactory.getInstance().createLiteral(literalString, language)
        datatype != null -> try {
          Values.literal(literalString, Values.iri(datatype))
        } catch (e: Exception) {
          throw badRequest("invalid \"@type\" IRI: ${e.message}")
        }
        valueNode.isBoolean -> Values.literal(literalString, XSD.BOOLEAN)
        valueNode.isIntegralNumber -> Values.literal(literalString, XSD.INTEGER)
        valueNode.isFloatingPointNumber -> Values.literal(literalString, XSD.DECIMAL)
        else -> Values.literal(literalString)
      }
    }
    throw badRequest("value object must declare \"@id\" or \"@value\"")
  }

  private fun badRequest(message: String): WebApplicationException =
    WebApplicationException(
      Response.status(400).entity(message).type(MediaType.TEXT_PLAIN).build()
    )

  private fun rejectReservedSubject(credentials: SempodsCredentials, subjectUri: URI) {
    ContextPathRules.reservedSubjectReason("${credentials.pod.uri}/", subjectUri.toString())?.let { throw badRequest(it) }
  }

  companion object {
    private val objectMapper = JsonMappers.default()
  }
}
