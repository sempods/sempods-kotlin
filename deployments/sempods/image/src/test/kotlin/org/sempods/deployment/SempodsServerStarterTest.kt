package org.sempods.deployment

import org.eclipse.jetty.server.Server
import org.junit.jupiter.api.Test
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SempodsServerStarterTest {

  @Test
  fun `Jetty stops within the time the lifecycle has left, and at most its share`() {
    val server = Server()
    server.stopTimeout = 30_000

    SempodsServerStarter.jettyStop(server).stop(Duration.ofSeconds(3))
    assertEquals(3_000, server.stopTimeout)
    assertTrue(server.isStopped)

    SempodsServerStarter.jettyStop(server).stop(Duration.ofSeconds(25))
    assertEquals(SempodsServerStarter.JETTY_STOP_TIMEOUT.toMillis(), server.stopTimeout)
  }
}
