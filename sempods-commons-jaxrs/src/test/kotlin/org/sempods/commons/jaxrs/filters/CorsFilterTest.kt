package org.sempods.commons.jaxrs.filters

import io.mockk.every
import io.mockk.mockk
import jakarta.ws.rs.container.ContainerRequestContext
import jakarta.ws.rs.container.ContainerResponseContext
import jakarta.ws.rs.core.MultivaluedHashMap
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The allowlist as a constructor parameter, rather than derived from a registry of applications.
 * What is pinned here is that an explicit origin set behaves the way a derived one did, and that it
 * is normalised on the way in.
 */
class CorsFilterTest {

  @Test
  fun `should allow a configured origin with credentials`() {
    val headers = corsHeaders(
      filter = CorsFilter(setOf("https://app.example.org")),
      origin = "https://app.example.org",
    )

    assertEquals("https://app.example.org", headers.getFirst("Access-Control-Allow-Origin"))
    assertEquals("true", headers.getFirst("Access-Control-Allow-Credentials"))
    assertEquals("Origin", headers.getFirst("Vary"))
  }

  @Test
  fun `should normalise the configured origin`() {
    // A trailing slash and a path are the two ways the same origin gets written down; the
    // browser sends neither, so both have to reduce to `scheme://authority` before comparison.
    val headers = corsHeaders(
      filter = CorsFilter(setOf("https://app.example.org/")),
      origin = "https://app.example.org",
    )

    assertEquals("https://app.example.org", headers.getFirst("Access-Control-Allow-Origin"))
    assertEquals("true", headers.getFirst("Access-Control-Allow-Credentials"))
  }

  @Test
  fun `should fall back to wildcard without credentials for an unlisted origin`() {
    val headers = corsHeaders(
      filter = CorsFilter(setOf("https://app.example.org")),
      origin = "https://evil.example.org",
    )

    assertEquals("*", headers.getFirst("Access-Control-Allow-Origin"))
    assertNull(headers.getFirst("Access-Control-Allow-Credentials"))
  }

  @Test
  fun `should stay out of the way when there is no Origin header`() {
    val responseContext = mockk<ContainerResponseContext>(relaxed = true)
    val headers = MultivaluedHashMap<String, Any>()
    val requestContext = mockk<ContainerRequestContext>()
    every { requestContext.getHeaderString("Origin") } returns null
    every { responseContext.headers } returns headers

    CorsFilter(setOf("https://app.example.org")).filter(requestContext, responseContext)

    assertEquals(0, headers.size)
  }

  @Test
  fun `a preflight allows both trace context headers`() {
    // A browser that joins a trace sends both; one missing here blocks the whole request.
    val headers = corsHeaders(
      filter = CorsFilter(setOf("https://app.example.org")),
      origin = "https://app.example.org",
      method = "OPTIONS",
    )

    val allowed = headers.getFirst("Access-Control-Allow-Headers").toString().split(", ")
    assertTrue("traceparent" in allowed, "traceparent missing from $allowed")
    assertTrue("tracestate" in allowed, "tracestate missing from $allowed")
  }

  @Test
  fun `a page may read how long to wait before it tries again`() {
    val headers = corsHeaders(
      filter = CorsFilter(setOf("https://app.example.org")),
      origin = "https://app.example.org",
    )

    val exposed = headers.getFirst("Access-Control-Expose-Headers").toString().split(", ")
    assertTrue("Retry-After" in exposed, "Retry-After missing from $exposed")
  }

  private fun corsHeaders(
    filter: CorsFilter,
    origin: String,
    method: String = "GET",
  ): MultivaluedHashMap<String, Any> {
    val headers = MultivaluedHashMap<String, Any>()
    val responseContext = mockk<ContainerResponseContext>(relaxed = true)
    every { responseContext.headers } returns headers
    every { responseContext.getHeaderString("Vary") } returns null

    val requestContext = mockk<ContainerRequestContext>()
    every { requestContext.getHeaderString("Origin") } returns origin
    every { requestContext.getHeaderString("Sec-Fetch-Mode") } returns "cors"
    every { requestContext.getHeaderString("Sec-Fetch-Site") } returns "cross-site"
    every { requestContext.getHeaderString("Authorization") } returns null
    every { requestContext.getHeaderString("Cookie") } returns null
    every { requestContext.getHeaderString("Access-Control-Request-Headers") } returns null
    every { requestContext.method } returns method

    filter.filter(requestContext, responseContext)
    return headers
  }
}
