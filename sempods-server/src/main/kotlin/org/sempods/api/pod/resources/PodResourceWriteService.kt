package org.sempods.api.pod.resources

import com.google.inject.Inject
import org.sempods.commons.jaxrs.errors.ApiException
import org.sempods.commons.json.JsonMappers
import org.sempods.pods.grants.SempodsCredentials
import org.sempods.api.pod.errors.PodResourceErrors
import org.sempods.pods.IriSyntax
import org.sempods.pods.ResourceBoundary
import org.sempods.pods.PodFacade
import org.sempods.pods.contexts.ContextPathRules
import org.sempods.rdf.RdfWriterUtil
import org.sempods.rdf.toIri
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.eclipse.rdf4j.model.BNode
import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Literal
import org.eclipse.rdf4j.model.Model
import org.eclipse.rdf4j.rio.ParserConfig
import org.eclipse.rdf4j.rio.RDFFormat
import org.eclipse.rdf4j.rio.RDFParseException
import org.eclipse.rdf4j.rio.Rio
import org.eclipse.rdf4j.rio.jsonld.JSONLDSettings
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.io.StringReader
import java.net.URI

/**
 * Shared write path for pod resources, used by [PodResourceEndpoint] (canonical LOD path) and
 * [org.sempods.api.pod.system.resources.PodSystemResourcesEndpoint] (b64-IRI route).
 *
 * All methods throw [WebApplicationException] or [ApiException] with a meaningful 4xx
 * status when preconditions fail, so callers can translate to their transport's error shape
 * (HTTP or JSON-RPC).
 */
class PodResourceWriteService @Inject constructor(
  private val podFacade: PodFacade,
  private val podContextWriteAuthorizer: PodContextWriteAuthorizer,
) {

  /**
   * Outcome of [putResource] — distinguishes the two cases the HTTP `PUT` needs to translate
   * to `201 Created` vs. `200 OK` per RFC 9110 §9.3.4.
   */
  enum class PutResourceOutcome { CREATED, UPDATED }

  /**
   * Resolve a write-context URI for a pod from a raw input that is either an absolute URI or a
   * pod-relative path. Validates the URI is inside the pod namespace; whether the context exists
   * is checked after the caller's authority, by each write below.
   */
  fun resolveWriteContextOrThrow(pod: String, rawContext: String?): URI {
    return podContextWriteAuthorizer.resolveWriteContextOrThrow(pod, rawContext)
  }

  /**
   * Replace all statements for [resourceUri] in [contextUri] with the parsed body. Mirrors
   * `PUT /{pod}/{resourcePath}` semantics. Returns [PutResourceOutcome.CREATED] when the
   * target context contained no statements for the resource before this call, otherwise
   * [PutResourceOutcome.UPDATED].
   *
   * [conditions] are evaluated against the resource's statements in [contextUri] alone, so
   * `If-None-Match: *` creates it there even when another context already holds it.
   *
   * A subject under the pod's context namespace, [resourceUri] or one in the body, is `400`
   * ([ContextPathRules.reservedSubjectReason]). For [resourceUri] that comes before authorization,
   * so it says nothing about [contextUri]. So is a predicate, an object or a literal's datatype in
   * the body that is not an absolute RFC 3987 IRI ([IriSyntax]); the endpoints check [resourceUri].
   */
  fun putResource(
    resourceUri: URI,
    contextUri: URI,
    contentTypeHeader: String?,
    body: String,
    credentials: SempodsCredentials,
    conditions: WriteConditions,
  ): PutResourceOutcome {
    rejectReservedSubject(credentials, resourceUri.toString())
    podContextWriteAuthorizer.authorizeWriteOrThrow(credentials, contextUri)
    return podFacade.writeBlock(credentials.pod) {
      val preExisting = podFacade.loadResourceStatementsInContext(
        pod = credentials.pod,
        resourceUri = resourceUri,
        contextUri = contextUri,
      )
      conditions.requireHold(RepresentationTags.resourceWriteTarget(preExisting, contextUri))
      val inputModel = parseRequestModelOrThrow(contentTypeHeader, body)
      validateReplacementModelOrThrow(
        model = inputModel,
        resourceUri = resourceUri,
        targetContextUri = contextUri,
        allowEmptyModel = false,
        credentials = credentials,
      )
      podFacade.patchResource(
        pod = credentials.pod,
        resourceUri = resourceUri,
        contextUri = contextUri,
        replacementModel = inputModel,
      )
      if (preExisting.isNotEmpty()) PutResourceOutcome.UPDATED else PutResourceOutcome.CREATED
    }
  }

  /**
   * Apply a strict RFC 7396 JSON merge-patch to the resource's canonical JSON-LD
   * representation in [contextUri]. The patch body MUST be in the canonical JSON-LD shape
   * defined by `SPS-CRUD-023` (sempods-spec):
   *
   * - top-level `@id` only when it equals the request resource URI
   * - `@type` allowed (string, array of strings, or `null` to remove all `rdf:type` triples)
   * - all other keys must be absolute IRIs — `@context` and compact terms like
   *   `schema:name` are rejected with `400`
   * - JSON-LD keywords other than `@id` / `@type` are rejected with `400`
   *
   * RFC 7396 array-replace semantics apply unchanged: writing a multivalued property
   * replaces every existing value. Use the System-layer property-value tools for additive
   * multivalued operations.
   *
   * A subject under the pod's context namespace is `400`, as for [putResource] — also when
   * statements about [resourceUri] are already stored there. [deleteResource] removes them. An IRI
   * in the body [IriSyntax] rejects is `400` as for [putResource].
   */
  fun mergePatchResource(
    resourceUri: URI,
    contextUri: URI,
    body: String,
    credentials: SempodsCredentials,
    conditions: WriteConditions,
  ): Boolean {
    rejectReservedSubject(credentials, resourceUri.toString())
    podContextWriteAuthorizer.authorizeWriteOrThrow(credentials, contextUri)

    return podFacade.writeBlock(credentials.pod) {
      val existingStatements = podFacade.loadResourceStatementsInContext(
        pod = credentials.pod,
        resourceUri = resourceUri,
        contextUri = contextUri,
      )
      if (existingStatements.isEmpty()) {
        PodResourceErrors.throwResourceNotFoundInContext(
          resourceUri = resourceUri,
          contextUri = contextUri,
          hint = "use create_resource to create it",
        )
      }
      conditions.requireHold(RepresentationTags.resourceWriteTarget(existingStatements, contextUri))

      val patch = parseStrictPatchOrThrow(body, resourceUri)
      val currentDocument = objectMapper.valueToTree<JsonNode>(
        RdfWriterUtil.toCanonicalJsonLdEntry(
          model = existingStatements,
          resource = resourceUri.toIri(),
        )
      ) as ObjectNode
      // The patch by itself first: a caller who may not read [contextUri] hears what is wrong with
      // the body, and of the stored statements only that they do not merge (`SPS-GRANT-024`).
      val mayRead = credentials.restrictedContexts?.contains(contextUri) != false
      if (!mayRead) replacementModelOrThrow(applyVanillaJsonMergePatch(null, patch), resourceUri, contextUri, credentials)

      val merged = applyVanillaJsonMergePatch(currentDocument, patch)
      if (!merged.isObject) {
        throw WebApplicationException(
          Response.status(400).entity("merge patch result must be a JSON object").type(MediaType.TEXT_PLAIN).build()
        )
      }
      val patchedModel = try {
        replacementModelOrThrow(merged, resourceUri, contextUri, credentials)
      } catch (e: WebApplicationException) {
        throw if (mayRead) e else badRequest("the patch does not merge with what is stored; replace the resource instead")
      }

      podFacade.patchResource(
        pod = credentials.pod,
        resourceUri = resourceUri,
        contextUri = contextUri,
        replacementModel = patchedModel,
      )
    }
  }

  /** The statements [document], a merge patch's result, stands for, checked as a replacement of [resourceUri]. */
  private fun replacementModelOrThrow(
    document: JsonNode,
    resourceUri: URI,
    contextUri: URI,
    credentials: SempodsCredentials,
  ): Model {
    // `@id` survives the merge naturally (canonical document carries it, patch is required to
    // match if it sets one), but re-pin defensively so a removed `@id` cannot fall through.
    (document as ObjectNode).put("@id", resourceUri.toString())
    val model = parseRequestModelOrThrow(
      contentTypeHeader = "application/ld+json",
      body = objectMapper.writeValueAsString(document),
    )
    validateReplacementModelOrThrow(
      model = model,
      resourceUri = resourceUri,
      targetContextUri = contextUri,
      allowEmptyModel = true,
      credentials = credentials,
    )
    return model
  }

  /**
   * Remove the resource from [contextUri]. Returns true if something was deleted. Throws 404 if
   * the resource does not exist in that context, whatever [conditions] say.
   */
  fun deleteResource(
    resourceUri: URI,
    contextUri: URI,
    credentials: SempodsCredentials,
    conditions: WriteConditions,
  ): Boolean {
    podContextWriteAuthorizer.authorizeWriteOrThrow(credentials, contextUri)
    return podFacade.writeBlock(credentials.pod) {
      val existing = podFacade.loadResourceStatementsInContext(
        pod = credentials.pod,
        resourceUri = resourceUri,
        contextUri = contextUri,
      )
      if (existing.isEmpty()) {
        PodResourceErrors.throwResourceNotFoundInContext(resourceUri = resourceUri, contextUri = contextUri)
      }
      conditions.requireHold(RepresentationTags.resourceWriteTarget(existing, contextUri))
      podFacade.deleteFromContext(
        pod = credentials.pod,
        resourceUri = resourceUri,
        contextUri = contextUri,
      )
    }
  }

  private fun parseRequestModelOrThrow(contentTypeHeader: String?, body: String): Model {
    if (body.isBlank()) {
      throw WebApplicationException(
        Response.status(400).entity("missing request body").type(MediaType.TEXT_PLAIN).build()
      )
    }
    val mediaType = contentTypeHeader
      ?.substringBefore(";")
      ?.trim()
      ?.lowercase()
      ?: MediaType.APPLICATION_JSON
    return try {
      when (mediaType) {
        "application/json", "application/ld+json" -> readJsonLd(body)
        RDFFormat.NQUADS.defaultMIMEType -> RdfWriterUtil.readNQuads(body.byteInputStream())
        else -> throw WebApplicationException(
          Response.status(415).entity("unsupported content type '$mediaType'").type(MediaType.TEXT_PLAIN).build()
        )
      }
    } catch (e: WebApplicationException) {
      throw e
    } catch (e: RDFParseException) {
      // RDF4J's JSON-LD parser names the processor's complaint in the cause.
      throw badRequest("invalid RDF request body: ${e.cause?.message ?: e.message}")
    } catch (_: Exception) {
      throw badRequest("invalid RDF request body")
    }
  }

  /**
   * [body] as JSON-LD, refused where the JSON-LD processor warns. There it would drop a value
   * without a word, one in a language tag outside BCP 47 or with a datatype that is not an absolute
   * IRI say, and the rest of the body would be stored without it. The processor reads the body's
   * `@context`, so a value it coerces to `@json` stays JSON data.
   */
  private fun readJsonLd(body: String): Model =
    Rio.parse(StringReader(body), RDFFormat.JSONLD, ParserConfig().set(JSONLDSettings.EXCEPTION_ON_WARNING, true))

  private fun validateReplacementModelOrThrow(
    model: Model,
    resourceUri: URI,
    targetContextUri: URI,
    allowEmptyModel: Boolean,
    credentials: SempodsCredentials,
  ) {
    val resourceIri = resourceUri.toIri()
    val subjects = model.map { it.subject }.toSet()
    if (!allowEmptyModel && subjects.isEmpty()) {
      // Most common cause for an AI-generated JSON-LD body: bare-key predicates
      // (e.g. `{"@id": "...", "text": "hello"}`) without a `@context` mapping.
      // JSON-LD 1.1 drops those during expansion → zero triples. Surface the root
      // cause so the caller can actually fix it rather than guessing at phantom fields.
      throw WebApplicationException(
        Response.status(400).entity(
          "request body parsed to 0 RDF statements (nothing to store). " +
              "Most common cause: JSON-LD predicates used as bare keys without a \"@context\" " +
              "mapping. Either use absolute IRIs as keys (e.g. \"https://schema.org/text\": \"…\") " +
              "or add a \"@context\" block that maps your shorthand keys to IRIs (e.g. " +
              "{\"@context\": {\"schema\": \"https://schema.org/\"}, \"@id\": \"…\", \"schema:text\": \"…\"}). " +
              "The resource object MUST contain at least one predicate/value pair besides \"@id\" and \"@type\"."
        ).type(MediaType.TEXT_PLAIN).build()
      )
    }
    // Pod data is IRI/literal-valued: no blank node (a nested JSON-LD object without `@id` expands to
    // one), and no RDF 1.2 triple term (an N-Quads body can carry one). Reject here with 400 —
    // otherwise such an object passes the subject check and only the ResourceBoundary backstop
    // catches it, as a 500.
    if (model.any { it.subject is BNode || !ResourceBoundary.isStorableValue(it.`object`) }) {
      throw WebApplicationException(
        Response.status(400)
          .entity(
            "request body contains a value that is neither an IRI nor a literal, a blank node say — " +
              "pod data must be fully IRI/literal-valued; a nested value must be its own resource with an \"@id\""
          )
          .type(MediaType.TEXT_PLAIN)
          .build()
      )
    }
    // ResourceBoundary refuses the same IRIs and language tags as a 500; here they are the caller's
    // 400. Subjects and contexts are compared with the request's own IRIs below, which already passed.
    model.forEach { stmt ->
      rejectMalformedIri(stmt.predicate.stringValue())
      (stmt.`object` as? IRI)?.let { rejectMalformedIri(it.stringValue()) }
      (stmt.`object` as? Literal)?.let { literal ->
        rejectMalformedIri(literal.datatype.stringValue())
        // The N-Quads parser takes any tag of letters, digits and hyphens.
        literal.language.orElse(null)?.let(ResourceBoundary::languageTagRejectionReason)?.let { throw badRequest(it) }
      }
    }
    // Before the foreign-subject check, so a nested subject is refused for the namespace too.
    subjects.forEach { rejectReservedSubject(credentials, it.stringValue()) }
    if (subjects.any { it != resourceIri }) {
      throw WebApplicationException(
        Response.status(400)
          .entity("request body must only contain statements for '$resourceUri'")
          .type(MediaType.TEXT_PLAIN)
          .build()
      )
    }

    val mismatchingContexts = model.asSequence()
      .mapNotNull { stmt -> stmt.context?.stringValue() }
      .filter { explicitContext -> explicitContext != targetContextUri.toString() }
      .toSet()
    if (mismatchingContexts.isNotEmpty()) {
      throw WebApplicationException(
        Response.status(400)
          .entity("request body contains statements for context(s) other than '$targetContextUri'")
          .type(MediaType.TEXT_PLAIN)
          .build()
      )
    }
  }

  /**
   * Parse a PATCH body in canonical JSON-LD shape. The patch is validated against the
   * canonical-form rules in [mergePatchResource]; everything else is forwarded unchanged to
   * [applyVanillaJsonMergePatch].
   */
  private fun parseStrictPatchOrThrow(body: String, resourceUri: URI): ObjectNode {
    if (body.isBlank()) {
      throw badRequest("missing request body")
    }
    val root = try {
      objectMapper.readTree(body)
    } catch (_: Exception) {
      throw badRequest("invalid merge patch body")
    } ?: throw badRequest("invalid merge patch body")

    if (!root.isObject) {
      throw badRequest("merge patch body must be a JSON object")
    }
    val patch = root as ObjectNode
    val resourceUriString = resourceUri.toString()

    for ((key, node) in patch.properties()) {
      when {
        key == "@id" -> {
          if (node.isNull) {
            throw badRequest(
              "JSON-LD keyword '@id' is not allowed with null value in canonical patch bodies " +
                "(only '@type' accepts null to remove all rdf:type triples)"
            )
          }
          if (!node.isString || node.asString() != resourceUriString) {
            throw badRequest(
              "@id in the merge patch must equal the request resource URI '$resourceUriString'"
            )
          }
        }
        key == "@type" -> {
          val valid = when {
            node.isNull -> true
            node.isString -> isCanonicalAbsoluteIri(node.asString())
            node.isArray -> node.all { it.isString && isCanonicalAbsoluteIri(it.asString()) }
            else -> false
          }
          if (!valid) {
            throw badRequest(
              "@type must be an absolute IRI string, an array of absolute IRI strings, or null " +
                "(compact terms like 'schema:Event' are not accepted on this endpoint)"
            )
          }
        }
        key.startsWith("@") -> throw badRequest(
          "JSON-LD keyword '$key' is not allowed in canonical patch bodies " +
            "(only '@id' and '@type' are accepted; '@context' and compact terms must be " +
            "expanded to absolute IRIs by the client)"
        )
        else -> {
          if (!isCanonicalAbsoluteIri(key)) {
            throw badRequest(
              "predicate key '$key' is not an absolute IRI — canonical JSON-LD requires " +
                "fully-qualified predicate URIs (e.g. 'https://schema.org/name'); '@context' " +
                "and compact terms like 'schema:name' are not accepted on this endpoint"
            )
          }
        }
      }
    }
    return patch
  }

  /**
   * Strict RFC 7396 merge-patch application: object fields are merged recursively, `null`
   * deletes the field, arrays and other JSON values replace. No JSON-LD-specific logic — the
   * caller pre-validated the patch shape so both target and patch use absolute-IRI keys.
   */
  private fun applyVanillaJsonMergePatch(target: JsonNode?, patch: JsonNode): JsonNode {
    if (!patch.isObject) return patch.deepCopy()
    val targetObject = (target as? ObjectNode)?.deepCopy() ?: objectMapper.createObjectNode()
    for ((field, patchValue) in patch.properties()) {
      if (patchValue.isNull) {
        targetObject.remove(field)
      } else {
        val mergedValue = applyVanillaJsonMergePatch(targetObject.get(field), patchValue)
        targetObject.set(field, mergedValue)
      }
    }
    return targetObject
  }

  private fun badRequest(message: String): WebApplicationException =
    WebApplicationException(
      Response.status(400).entity(message).type(MediaType.TEXT_PLAIN).build()
    )

  private fun rejectMalformedIri(iri: String) {
    IriSyntax.rejectionReason(iri)?.let { throw badRequest(it) }
  }

  private fun rejectReservedSubject(credentials: SempodsCredentials, subject: String) {
    ContextPathRules.reservedSubjectReason("${credentials.pod.uri}/", subject)?.let { throw badRequest(it) }
  }

  /**
   * A canonical absolute IRI — strict enough to reject JSON-LD compact terms like
   * `schema:name` while still accepting opaque-form absolutes like `urn:isbn:...` and
   * `did:web:...`.
   *
   * `URI.isAbsolute` alone is too lax: `schema:name` parses as URI with `scheme="schema"` and
   * `isAbsolute=true`, which would silently allow compact patches to slip through.
   *
   * Rule:
   * - hierarchical schemes (anything with `//` right after the colon) → accept; the `//`
   *   marks an authority component that compact terms never carry
   * - opaque schemes → accept only a small allowlist of LOD-relevant schemes that legitimately
   *   appear as bare IRIs (URN, DID, mailto, tag, news, data). Other opaque schemes are
   *   indistinguishable from compact terms at the syntax level and must therefore be rejected
   *   on this endpoint
   */
  private fun isCanonicalAbsoluteIri(key: String): Boolean {
    val parsed = try { URI(key) } catch (_: Exception) { return false }
    if (!parsed.isAbsolute) return false
    val ssp = parsed.rawSchemeSpecificPart ?: return false
    if (ssp.startsWith("//")) return true
    return parsed.scheme.lowercase() in ABSOLUTE_OPAQUE_IRI_SCHEMES
  }

  companion object {
    private val objectMapper = JsonMappers.default()
    private val ABSOLUTE_OPAQUE_IRI_SCHEMES = setOf("urn", "did", "mailto", "tag", "news", "data")
  }
}
