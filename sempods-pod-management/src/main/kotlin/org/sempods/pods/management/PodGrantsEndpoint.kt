package org.sempods.pods.management

import com.google.inject.Inject
import jakarta.ws.rs.DELETE
import jakarta.ws.rs.GET
import jakarta.ws.rs.HeaderParam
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
import org.sempods.api.pod.system.auth.PodGrantManagementRoutes

/**
 * The owner's grant administration, experimental and specific to this implementation:
 *
 * - `GET    {pod}/_system/auth/grants` — how many hold grants on each context.
 * - `GET    {pod}/_system/auth/grants/{context}` — who holds them on one.
 * - `PUT    {pod}/_system/auth/grants/{context}/people/{webId}` — set a person's direct grants.
 * - `DELETE {pod}/_system/auth/grants/{context}/people/{webId}` — withdraw a person's direct grants.
 * - `DELETE {pod}/_system/auth/grants/{context}/people/{webId}/apps/{clientId}` — withdraw one of their delegations.
 * - `DELETE {pod}/_system/auth/grants/{context}/apps/{clientId}` — withdraw an owner's delegation.
 * - `DELETE {pod}/_system/auth/grants/{context}/services/{clientId}` — withdraw a service's, at `If-Match`.
 * - `DELETE {pod}/_system/auth/grants/apps/{clientId}` — revoke an owner's app on every context.
 * - `DELETE {pod}/_system/auth/grants/people/{webId}/apps/{clientId}` — revoke one of a person's apps on every context.
 *
 * Who may and what each answers are the server's, run as one checked operation per route
 * ([PodGrantManagementRoutes]): they are its grant model. What is here is the wire surface.
 */
@Path("{pod}/_system/auth/grants")
@Produces(MediaType.APPLICATION_JSON)
class PodGrantsEndpoint @Inject constructor(
  private val routes: PodGrantManagementRoutes,
) : PodBaseEndpoint() {

  @GET
  fun counts(@PathParam("pod") pod: String, @Context requestContext: ContainerRequestContext): Response =
    routes.counts(pod, requestContext)

  @GET
  @Path("{context}")
  fun holders(
    @PathParam("pod") pod: String,
    @PathParam("context") context: String,
    @Context requestContext: ContainerRequestContext,
  ): Response = routes.holders(pod, context, requestContext)

  @PUT
  @Path("{context}/people/{webId}")
  // No `@Consumes`, as on the service-client grants: another media type is answered after the bearer.
  fun setPerson(
    @PathParam("pod") pod: String,
    @PathParam("context") context: String,
    @PathParam("webId") webId: String,
    body: String?,
    @Context requestContext: ContainerRequestContext,
  ): Response = routes.setPerson(pod, context, webId, body, requestContext)

  @DELETE
  @Path("{context}/people/{webId}")
  fun withdrawPerson(
    @PathParam("pod") pod: String,
    @PathParam("context") context: String,
    @PathParam("webId") webId: String,
    @Context requestContext: ContainerRequestContext,
  ): Response = routes.withdrawPerson(pod, context, webId, requestContext)

  @DELETE
  @Path("{context}/people/{webId}/apps/{clientId}")
  fun withdrawDelegation(
    @PathParam("pod") pod: String,
    @PathParam("context") context: String,
    @PathParam("webId") webId: String,
    @PathParam("clientId") clientId: String,
    @Context requestContext: ContainerRequestContext,
  ): Response = routes.withdrawDelegation(pod, context, webId, clientId, requestContext)

  @DELETE
  @Path("{context}/apps/{clientId}")
  fun withdrawApp(
    @PathParam("pod") pod: String,
    @PathParam("context") context: String,
    @PathParam("clientId") clientId: String,
    @Context requestContext: ContainerRequestContext,
  ): Response = routes.withdrawApp(pod, context, clientId, requestContext)

  @DELETE
  @Path("apps/{clientId}")
  fun revokeApp(
    @PathParam("pod") pod: String,
    @PathParam("clientId") clientId: String,
    @Context requestContext: ContainerRequestContext,
  ): Response = routes.revokeApp(pod, clientId, requestContext)

  @DELETE
  @Path("people/{webId}/apps/{clientId}")
  fun revokeDelegation(
    @PathParam("pod") pod: String,
    @PathParam("webId") webId: String,
    @PathParam("clientId") clientId: String,
    @Context requestContext: ContainerRequestContext,
  ): Response = routes.revokeDelegation(pod, webId, clientId, requestContext)

  @DELETE
  @Path("{context}/services/{clientId}")
  fun withdrawService(
    @PathParam("pod") pod: String,
    @PathParam("context") context: String,
    @PathParam("clientId") clientId: String,
    @HeaderParam(HttpHeaders.IF_MATCH) ifMatch: String?,
    @Context requestContext: ContainerRequestContext,
  ): Response = routes.withdrawService(pod, context, clientId, ifMatch, requestContext)
}
