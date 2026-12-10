package org.sempods.api.system.sparql

import io.github.oshai.kotlinlogging.KotlinLogging
import jakarta.ws.rs.core.StreamingOutput
import org.sempods.commons.jaxrs.ResponseBreakOff
import java.io.ByteArrayOutputStream
import java.io.OutputStream

/**
 * A query result as a response body, of which the first [HELD_BACK] bytes reach the client only once
 * the result is complete or longer than that.
 *
 * A failure while the result is still held back, the execution bound above all, reaches the client
 * as an error status: nothing of the body has been sent, so the status can still change. Past that
 * point the status is sent, and a failure breaks off the transfer through [breakOff] instead; the
 * client reads an incomplete response, never a complete-looking one. Without a [breakOff] the
 * container ends the body as if it were complete.
 *
 * Memory stays bounded per request, and no result is too long: a longer one streams as before.
 */
internal class HeldBackResult(
  private val breakOff: ResponseBreakOff?,
  private val result: (OutputStream) -> Unit,
) : StreamingOutput {

  override fun write(out: OutputStream) {
    val held = HoldingStream(out, HELD_BACK)
    try {
      result(held)
    } catch (e: Exception) {
      if (held.released) {
        logger.warn(e) { "breaking off a SPARQL result after its status was sent" }
        breakOff?.breakOff(e)
      }
      throw e
    }
    held.release()
  }

  /** Holds what is written until there is more than [limit], then passes everything on to [out]. */
  private class HoldingStream(private val out: OutputStream, private val limit: Int) : OutputStream() {

    private var held: ByteArrayOutputStream? = ByteArrayOutputStream()

    /** Whether anything has been passed on, and with it the status. */
    val released: Boolean get() = held == null

    override fun write(b: Int) {
      write(byteArrayOf(b.toByte()), 0, 1)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
      val buffer = held ?: return out.write(b, off, len)
      buffer.write(b, off, len)
      if (buffer.size() > limit) release()
    }

    // A serializer flushes as it goes; a flush while the result is held back must not send it.
    override fun flush() {
      if (held == null) out.flush()
    }

    // The container closes the response stream once the body is complete.
    override fun close() = Unit

    fun release() {
      val buffer = held ?: return
      held = null
      buffer.writeTo(out)
    }
  }

  companion object {
    private val logger = KotlinLogging.logger {}

    /** 1 MiB per request: results up to this size answer a failure with its status. */
    const val HELD_BACK = 1 shl 20
  }
}
