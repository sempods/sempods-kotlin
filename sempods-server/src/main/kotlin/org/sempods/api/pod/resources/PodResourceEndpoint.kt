package org.sempods.api.pod.resources

import org.sempods.api.PodBaseEndpoint
import jakarta.ws.rs.core.Context
import jakarta.ws.rs.container.ContainerRequestContext
import com.google.inject.Inject
import org.sempods.SempodsUriBuilder
import org.sempods.pods.grants.ScopePermission
import org.sempods.pods.grants.SempodsCredentials
import org.sempods.pods.IriSyntax
import org.sempods.rdf.RdfWriterUtil
import org.sempods.rdf.toIri
import org.sempods.rdf.stream.RdfSource
import org.sempods.rdf.stream.toStreamingOutput
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.DELETE
import jakarta.ws.rs.GET
import jakarta.ws.rs.HEAD
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.OPTIONS
import jakarta.ws.rs.PATCH
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.PUT
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.HttpHeaders
import jakarta.ws.rs.core.Response
import io.github.oshai.kotlinlogging.KotlinLogging
import java.net.URI
import org.eclipse.rdf4j.rio.RDFFormat

@Path("{pod: [^/]+}")
class PodResourceEndpoint @Inject constructor(
  private val sempodsUriBuilder: SempodsUriBuilder,
  private val podResourceWriteService: PodResourceWriteService,
  private val podResourceReadService: PodResourceReadService,
  private val podContextWriteAuthorizer: PodContextWriteAuthorizer,
) : PodBaseEndpoint() {

  companion object {
    private val logger = KotlinLogging.logger {}
  }

  @PUT
  @Path("{resourcePath: .+}")
  @Consumes("application/json", "application/ld+json", "application/n-quads")
  fun put(
    @PathParam("pod") pod: String,
    @PathParam("resourcePath") resourcePath: String,
    @QueryParam("context") contextParams: List<String>?,
    @HeaderParam("Content-Type") contentTypeHeader: String?,
    body: String,
    @Context requestContext: ContainerRequestContext,
  ): Response {
    rejectSystemArea(resourcePath)
    val credentials = authenticate(pod, requestContext)
    requireAuthenticatedOrThrow(credentials)
    val resourceUri = buildResourceUri(pod, resourcePath)
    val contextUri = podContextWriteAuthorizer.resolveSingleWriteContextOrThrow(pod, contextParams)

    val outcome = podResourceWriteService.putResource(
      pod = pod,
      resourceUri = resourceUri,
      contextUri = contextUri,
      contentTypeHeader = contentTypeHeader,
      body = body,
      credentials = credentials,
      conditions = writeConditions(requestContext),
    )
    val auditOutcome = when (outcome) {
      PodResourceWriteService.PutResourceOutcome.CREATED -> "created"
      PodResourceWriteService.PutResourceOutcome.UPDATED -> "replaced"
    }
    logLodAudit(auditOutcome, pod, resourceUri, contextUri, credentials)
    return when (outcome) {
      PodResourceWriteService.PutResourceOutcome.CREATED -> {
        // A header carries the IRI's URI form: `Location` holds a URI reference (RFC 9110 §10.2.2).
        Response.status(201).header("Location", resourceUri.toASCIIString()).build()
      }
      PodResourceWriteService.PutResourceOutcome.UPDATED -> Response.status(200).build()
    }
  }

  @PATCH
  @Path("{resourcePath: .+}")
  @Consumes("application/merge-patch+json")
  fun patch(
    @PathParam("pod") pod: String,
    @PathParam("resourcePath") resourcePath: String,
    @QueryParam("context") contextParams: List<String>?,
    body: String,
    @Context requestContext: ContainerRequestContext,
  ): Response {
    rejectSystemArea(resourcePath)
    val credentials = authenticate(pod, requestContext)
    requireAuthenticatedOrThrow(credentials)
    val resourceUri = buildResourceUri(pod, resourcePath)
    val contextUri = podContextWriteAuthorizer.resolveSingleWriteContextOrThrow(pod, contextParams)

    podResourceWriteService.mergePatchResource(
      pod = pod,
      resourceUri = resourceUri,
      contextUri = contextUri,
      body = body,
      credentials = credentials,
      conditions = writeConditions(requestContext),
    )
    logLodAudit("patched", pod, resourceUri, contextUri, credentials)
    return Response.status(204).build()
  }

  @DELETE
  @Path("{resourcePath: .+}")
  fun delete(
    @PathParam("pod") pod: String,
    @PathParam("resourcePath") resourcePath: String,
    @QueryParam("context") contextParams: List<String>?,
    @Context requestContext: ContainerRequestContext,
  ): Response {
    rejectSystemArea(resourcePath)
    val credentials = authenticate(pod, requestContext)
    requireAuthenticatedOrThrow(credentials)
    val resourceUri = buildResourceUri(pod, resourcePath)
    val contextUri = podContextWriteAuthorizer.resolveSingleWriteContextOrThrow(pod, contextParams)

    podResourceWriteService.deleteResource(
      pod = pod,
      resourceUri = resourceUri,
      contextUri = contextUri,
      credentials = credentials,
      conditions = writeConditions(requestContext),
    )
    logLodAudit("deleted", pod, resourceUri, contextUri, credentials)
    return Response.status(204).build()
  }

  @GET
  @Path("{resourcePath: .+}")
  @Produces("application/json", "application/ld+json")
  fun getEntry(
    @PathParam("pod") pod: String,
    @PathParam("resourcePath") resourcePath: String,
    @QueryParam("context") contextParams: List<String>?,
    @QueryParam("include_contexts") includeContextsParam: String?,
    @Context requestContext: ContainerRequestContext,
  ): Response {
    rejectSystemArea(resourcePath)
    val includeContexts = parseIncludeContextsOrThrow(includeContextsParam)
    val credentials = authenticate(pod, requestContext)
    val resourceUri = buildResourceUri(pod, resourcePath)

    // Resolve visibility and load the visible representation BEFORE any precondition handling. A
    // caller who cannot see the resource (it lives only in unreadable contexts, or does not exist)
    // must get 404 here — otherwise a conditional request would short-circuit to 304 (If-None-Match)
    // or 412 (If-Match) and leak the resource's existence, bypassing the read sandbox.
    val scope = podResourceReadService.resolveReadScope(pod, credentials, contextParams)
    val model = podResourceReadService.loadVisibleResourceModelOrThrow(credentials.pod, resourceUri, scope.visible)

    val form = if (includeContexts) RepresentationTags.Form.JSON_LD_WITH_CONTEXTS else RepresentationTags.Form.JSON_LD
    val entityTag = RepresentationTags.resource(model, scope.selection, form)
    evaluatePreconditions(requestContext, entityTag)?.let { return Response.fromResponse(it).revalidatedPrivately().build() }

    val body = if (includeContexts) {
      RdfWriterUtil.toJsonLdNamedGraphs(model = model, resource = resourceUri.toIri())
    } else {
      // Canonical JSON-LD per `SPS-CRUD-023` (sempods-spec): absolute
      // IRI predicate keys, no @context, value objects as arrays. This is the only shape the
      // LOD-layer PATCH endpoint accepts as patch document — same shape on the way out.
      RdfWriterUtil.toCanonicalJsonLdEntry(
        model = model,
        resource = resourceUri.toIri(),
      )
    }
    return Response.ok(body).tag(entityTag).revalidatedPrivately().build()
  }

  @GET
  @Path("{resourcePath: .+}")
  @Produces("application/n-quads")
  fun nQuads(
    @PathParam("pod") pod: String,
    @PathParam("resourcePath") resourcePath: String,
    @QueryParam("context") contextParams: List<String>?,
    @Context requestContext: ContainerRequestContext,
  ): Response {
    rejectSystemArea(resourcePath)
    val credentials = authenticate(pod, requestContext)
    val resourceUri = buildResourceUri(pod, resourcePath)

    // Visibility 404 before any precondition handling — see getEntry for the rationale.
    val scope = podResourceReadService.resolveReadScope(pod, credentials, contextParams)
    val model = podResourceReadService.loadVisibleResourceModelOrThrow(credentials.pod, resourceUri, scope.visible)

    val entityTag = RepresentationTags.resource(model, scope.selection, RepresentationTags.Form.N_QUADS)
    evaluatePreconditions(requestContext, entityTag)?.let { return Response.fromResponse(it).revalidatedPrivately().build() }

    return Response.ok(RdfSource.of(model).toStreamingOutput(RDFFormat.NQUADS)).tag(entityTag).revalidatedPrivately().build()
  }

  // HEAD is automatically routed to the matching @GET handler by JAX-RS, which discards the
  // entity body and emits the headers only (Jersey behaviour). We still declare @HEAD methods
  // so OPTIONS' auto-generated Allow header includes HEAD without explicit overrides.

  @HEAD
  @Path("{resourcePath: .+}")
  @Produces("application/json", "application/ld+json")
  fun head(
    @PathParam("pod") pod: String,
    @PathParam("resourcePath") resourcePath: String,
    @QueryParam("context") contextParams: List<String>?,
    @QueryParam("include_contexts") includeContextsParam: String?,
    @Context requestContext: ContainerRequestContext,
  ): Response = getEntry(pod, resourcePath, contextParams, includeContextsParam, requestContext)

  @HEAD
  @Path("{resourcePath: .+}")
  @Produces("application/n-quads")
  fun headNQuads(
    @PathParam("pod") pod: String,
    @PathParam("resourcePath") resourcePath: String,
    @QueryParam("context") contextParams: List<String>?,
    @Context requestContext: ContainerRequestContext,
  ): Response = nQuads(pod, resourcePath, contextParams, requestContext)

  @OPTIONS
  @Path("{resourcePath: .+}")
  fun options(
    @PathParam("pod") pod: String,
    @PathParam("resourcePath") resourcePath: String,
    @Context requestContext: ContainerRequestContext,
  ): Response {
    rejectSystemArea(resourcePath)
    val credentials = authenticate(pod, requestContext)
    // Only for its refusal: a path that names no resource has no methods to advertise.
    buildResourceUri(pod, resourcePath)
    val allow = buildAllowHeader(pod, resourcePath, credentials)
    return Response.ok().header(HttpHeaders.ALLOW, allow).build()
  }

  /**
   * Compute the `Allow` header for [resourcePath] based on what [credentials] may actually do:
   *
   * - Reads (`GET`, `HEAD`, `OPTIONS`) are always available — the LOD layer is read-public
   *   by design; resources without readable statements return `404` at request time.
   * - Writes (`PUT`, `PATCH`, `DELETE`) are advertised only when the caller is authenticated
   *   and holds at least one `<context>#write` or `<root>#write**` grant. We do not require a
   *   specific context here because `?context=` is per-call and the caller may legitimately
   *   target different contexts on subsequent requests.
   */
  private fun buildAllowHeader(pod: String, resourcePath: String, credentials: SempodsCredentials): String {
    val methods = mutableListOf("GET", "HEAD", "OPTIONS")
    val hasWriteScope = credentials.oauthScopes.any { ScopePermission.ofGrant(it)?.writes == true }
    if (hasWriteScope) {
      methods.addAll(listOf("PUT", "PATCH", "DELETE"))
    }
    return methods.joinToString(", ")
  }

  private fun buildResourceUri(pod: String, resourcePath: String): URI {
    val resourceUri = try {
      sempodsUriBuilder.buildResourceUri(
        podName = pod,
        resourcePath = resourcePath,
      )
    } catch (_: IllegalArgumentException) {
      // The path arrives decoded, so `%25zz` is `%zz` here, which no URI may contain.
      throw WebApplicationException(
        Response.status(400).entity("resource path does not form a URI").type("text/plain").build()
      )
    }
    IriSyntax.rejectionReason(resourceUri.toString())?.let { reason ->
      throw WebApplicationException(Response.status(400).entity(reason).type("text/plain").build())
    }
    return resourceUri
  }

  private fun rejectSystemArea(resourcePath: String) {
    if (resourcePath == "_system" || resourcePath.startsWith("_system/") ||
      resourcePath == ".well-known" || resourcePath.startsWith(".well-known/")
    ) {
      throw WebApplicationException(Response.status(404).build())
    }
  }

  /**
   * Audit line for LOD-layer writes. Counterpart to `[mcp/audit]` (see
   * [org.sempods.api.pod.system.mcp.McpEndpoint]) and `[slot/audit]` (System layer).
   * The `[lod/audit]` marker lets ops split resource-level writes from slot-level writes
   * with a single grep against one log stream.
   */
  private fun logLodAudit(
    outcome: String,
    pod: String,
    resourceUri: URI,
    contextUri: URI,
    credentials: SempodsCredentials,
  ) {
    logger.info {
      "[lod/audit] outcome=$outcome pod='$pod' resource='$resourceUri' context='$contextUri' " +
        "client_id='${credentials.oauthClientId ?: "(anon)"}'"
    }
  }

}
