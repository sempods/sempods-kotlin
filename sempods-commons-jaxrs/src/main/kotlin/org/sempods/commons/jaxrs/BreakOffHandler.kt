package org.sempods.commons.jaxrs

import jakarta.inject.Inject
import jakarta.inject.Provider
import jakarta.ws.rs.container.ContainerRequestContext
import jakarta.ws.rs.container.ContainerRequestFilter
import jakarta.ws.rs.container.PreMatching
import org.eclipse.jetty.server.Handler
import org.eclipse.jetty.server.Request
import org.eclipse.jetty.server.Response
import org.eclipse.jetty.util.Callback
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Offers a [ResponseBreakOff] on every request [handler] serves, as a request attribute that
 * [BreakOffFilter] hands on to Jersey.
 *
 * Breaking off fails Jetty's callback for the exchange, which ends a committed response without
 * completing it, and refuses every write after it. Both are needed: Jetty still sends what is
 * written after a failed callback, so Jersey ending the response it believes complete would send
 * the last chunk after all. The callback completes only once, so Jersey's report of success reaches
 * Jetty no more.
 */
internal class BreakOffHandler(handler: Handler) : Handler.Wrapper(handler) {

  override fun handle(request: Request, response: Response, callback: Callback): Boolean {
    val once = Once(callback)
    val brokenOff = AtomicReference<Throwable>()
    val guarded = object : Response.Wrapper(request, response) {
      override fun write(last: Boolean, content: ByteBuffer?, callback: Callback) {
        val cause = brokenOff.get() ?: return super.write(last, content, callback)
        callback.failed(IOException("the response was broken off", cause))
      }
    }
    request.setAttribute(
      ResponseBreakOff.PROPERTY,
      ResponseBreakOff { cause -> if (brokenOff.compareAndSet(null, cause)) once.failed(cause) },
    )
    return super.handle(request, guarded, once)
  }

  private class Once(private val callback: Callback) : Callback {

    private val completed = AtomicBoolean()

    override fun succeeded() {
      if (completed.compareAndSet(false, true)) callback.succeeded()
    }

    override fun failed(x: Throwable) {
      if (completed.compareAndSet(false, true)) callback.failed(x)
    }

    override fun getInvocationType() = callback.invocationType
  }
}

/** Hands the [ResponseBreakOff] [BreakOffHandler] put on the Jetty request on to Jersey's. */
@PreMatching
internal class BreakOffFilter : ContainerRequestFilter {

  @Inject
  private lateinit var request: Provider<Request>

  override fun filter(requestContext: ContainerRequestContext) {
    val breakOff = request.get().getAttribute(ResponseBreakOff.PROPERTY) as? ResponseBreakOff ?: return
    requestContext.setProperty(ResponseBreakOff.PROPERTY, breakOff)
  }
}
