package org.sempods.pods.management

import com.google.inject.Binding
import com.google.inject.Key
import com.google.inject.spi.Elements
import jakarta.ws.rs.HttpMethod
import jakarta.ws.rs.Path
import org.junit.jupiter.api.Test
import org.sempods.pods.grants.PodManagementInstalled
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What installing the module adds to a composition: the grant and service-client routes, and the
 * marker the server reads to offer what they serve. Read off the module's bindings, without an
 * injector: building one needs the whole server, and the operations behind the routes run in the
 * server's HTTP suite.
 */
class PodManagementModuleTest {

  private val bindings = Elements.getElements(PodManagementModule).filterIsInstance<Binding<*>>()

  @Test
  fun `it binds both routes and tells the server it serves them`() {
    assertTrue(bindings.any { it.key == Key.get(PodGrantsEndpoint::class.java) }, "the grant routes")
    assertTrue(bindings.any { it.key == Key.get(PodServiceClientsEndpoint::class.java) }, "the service-client routes")
    assertTrue(bindings.any { it.key.typeLiteral.rawType == PodManagementInstalled::class.java }, "the marker")
  }

  @Test
  fun `the routes sit where the owner's tools call them`() {
    assertEquals("{pod}/_system/auth/grants", PodGrantsEndpoint::class.java.getAnnotation(Path::class.java).value)
    assertEquals("{pod}/_system/auth/service-clients", PodServiceClientsEndpoint::class.java.getAnnotation(Path::class.java).value)
    assertEquals(setOf("GET", "PUT", "DELETE"), verbs(PodGrantsEndpoint::class.java))
    assertEquals(setOf("GET", "PUT", "POST", "DELETE"), verbs(PodServiceClientsEndpoint::class.java))
  }

  private fun verbs(endpoint: Class<*>): Set<String> = endpoint.methods
    .flatMap { method -> method.annotations.mapNotNull { it.annotationClass.java.getAnnotation(HttpMethod::class.java)?.value } }
    .toSet()
}
