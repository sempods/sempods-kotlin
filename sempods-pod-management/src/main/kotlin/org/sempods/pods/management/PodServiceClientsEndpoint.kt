package org.sempods.pods.management

import com.google.inject.Inject
import jakarta.ws.rs.DELETE
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
import jakarta.ws.rs.POST
import jakarta.ws.rs.PUT
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.container.ContainerRequestContext
import jakarta.ws.rs.core.Context
import jakarta.ws.rs.core.HttpHeaders
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.sempods.api.PodBaseEndpoint
import org.sempods.api.pod.system.auth.PodServiceClientManagementRoutes

/**
 * The owner's service-client administration, experimental and specific to this implementation:
 *
 * - `GET    {pod}/_system/auth/service-clients` — every registration.
 * - `GET    {pod}/_system/auth/service-clients/{clientId}` — one, with its grants version as `ETag`.
 * - `PUT    {pod}/_system/auth/service-clients/{clientId}/grants` — replace its grants, at `If-Match`.
 * - `POST   {pod}/_system/auth/service-clients/{clientId}/secret` — a new secret.
 * - `DELETE {pod}/_system/auth/service-clients/{clientId}` — remove it.
 *
 * Who may and what each answers are the server's, run as one checked operation per route
 * ([PodServiceClientManagementRoutes]). What is here is the wire surface.
 */
@Path("{pod}/_system/auth/service-clients")
@Produces(MediaType.APPLICATION_JSON)
class PodServiceClientsEndpoint @Inject constructor(
  private val routes: PodServiceClientManagementRoutes,
) : PodBaseEndpoint() {

  @GET
  fun list(@PathParam("pod") pod: String, @Context requestContext: ContainerRequestContext): Response =
    routes.list(pod, requestContext)

  @POST
  @Path("{clientId}/secret")
  fun rotate(
    @PathParam("pod") pod: String,
    @PathParam("clientId") clientId: String,
    @Context requestContext: ContainerRequestContext,
  ): Response = routes.rotate(pod, clientId, requestContext)

  @GET
  @Path("{clientId}")
  fun get(
    @PathParam("pod") pod: String,
    @PathParam("clientId") clientId: String,
    @Context requestContext: ContainerRequestContext,
  ): Response = routes.get(pod, clientId, requestContext)

  @PUT
  @Path("{clientId}/grants")
  // No `@Consumes`: Jersey would answer another media type 415 before the bearer is read. A body
  // that is not a JSON array of strings is 400, after it.
  fun replaceGrants(
    @PathParam("pod") pod: String,
    @PathParam("clientId") clientId: String,
    @HeaderParam(HttpHeaders.IF_MATCH) ifMatch: String?,
    body: String?,
    @Context requestContext: ContainerRequestContext,
  ): Response = routes.replaceGrants(pod, clientId, ifMatch, body, requestContext)

  @DELETE
  @Path("{clientId}")
  fun revoke(
    @PathParam("pod") pod: String,
    @PathParam("clientId") clientId: String,
    @Context requestContext: ContainerRequestContext,
  ): Response = routes.revoke(pod, clientId, requestContext)
}
