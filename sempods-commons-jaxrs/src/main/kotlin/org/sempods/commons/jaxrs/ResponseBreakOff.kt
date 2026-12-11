package org.sempods.commons.jaxrs

import jakarta.ws.rs.container.ContainerRequestContext

/**
 * Breaks off a response whose status and part of whose body have already gone out.
 *
 * Once a response is committed, JAX-RS has no way left to report a failure: Jersey logs it and ends
 * the body as if it were complete, so the client reads a cut-off body as a whole one. A resource
 * that writes a long body and can fail half-way calls [breakOff] instead. The container then ends
 * the exchange without completing the body — on HTTP/1.1 without the last chunk — and the client
 * reads an incomplete response.
 *
 * [JaxRsServerModule]'s Jetty container offers one on every request, as the property [PROPERTY].
 * A resource served by another container finds none and keeps Jersey's behaviour.
 */
fun interface ResponseBreakOff {

  /** Ends the exchange without completing the body; [cause] is what the container logs. */
  fun breakOff(cause: Throwable)

  companion object {

    /** The request property under which the container offers it. */
    const val PROPERTY: String = "org.sempods.commons.jaxrs.ResponseBreakOff"

    /** The one the container offers for [request], or `null` where it offers none. */
    fun of(request: ContainerRequestContext): ResponseBreakOff? = request.getProperty(PROPERTY) as? ResponseBreakOff
  }
}
