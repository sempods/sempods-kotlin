package org.sempods.deployment

import org.sempods.contexts.ContextManagementModule
import org.sempods.pods.management.PodManagementModule
import com.google.inject.Guice
import com.mongodb.client.MongoClient
import org.sempods.commons.config.Env
import org.sempods.commons.lifecycle.ServiceLifecycle
import org.sempods.commons.lifecycle.StopAction
import org.sempods.commons.lifecycle.StopStage
import org.sempods.commons.logging.LoggingCtx
import org.sempods.commons.logging.LoggingInitializer
import org.sempods.SempodsModule
import org.eclipse.jetty.server.Server
import io.github.oshai.kotlinlogging.KotlinLogging
import java.time.Duration
import kotlin.system.exitProcess

/**
 * The pod server as its own process.
 *
 * Nothing here consumes a pod service in-process, because nothing here is a consumer at all — the
 * applications that use a pod ship as their own artifacts and arrive over HTTP. That was already
 * true while they shared a JVM with this one; this artifact only makes it structural.
 */
object SempodsServerStarter {

  @JvmStatic
  fun main(args: Array<String>) {

    // First statement on purpose: several configuration values are companion `val`s evaluated on
    // class initialization, so anything loaded after the first config read arrives too late.
    Env.loadFileWalkingUp(LOCAL_ENV_PATH)

    LoggingInitializer.initialize()

    val (server, lifecycle) = LoggingCtx.withLabels("phase" to "initialize") {
      logger.info { "Starting sempods pod server" }

      logger.info { "Initialize Guice..." }
      try {
        // The optional modules are installed here, because `SempodsModule` cannot name them:
        // the media store a deployment selects may live in a sibling module (`SempodsMediaModule`),
        // and context creation and deletion (`ContextManagementModule`) and the owner's grant
        // administration (`PodManagementModule`) are one each. The composition is
        // the only place that holds them all, so it is the only place that can choose.
        val injector = Guice.createInjector(
          SempodsModule(),
          SempodsMediaModule,
          ContextManagementModule,
          PodManagementModule,
        )
        logger.info { "Initialized Guice" }
        // Inside the same exit: providing the `Server` builds the endpoints and the DAOs behind
        // them, and a DAO whose index the stored data refuses fails here.
        val server = injector.getInstance(Server::class.java)

        // The lifecycle stops Jetty, before the background work drains and the MongoDB client
        // closes: Jetty's own shutdown hook would run beside those, in no order.
        val lifecycle = injector.getInstance(ServiceLifecycle::class.java)
        server.stopAtShutdown = false
        lifecycle.onStop(StopStage.REQUESTS, "jetty", jettyStop(server))
        val mongoClient = injector.getInstance(MongoClient::class.java)
        lifecycle.onStop(StopStage.RESOURCES, "mongodb client") { mongoClient.close() }
        lifecycle.stopAtShutdown(SHUTDOWN_TIMEOUT)
        server to lifecycle
      } catch (e: Throwable) {
        // Exit rather than let the exception escape `main` — see `BackendStarter` for the failure
        // this prevents: a non-daemon thread keeping the JVM alive after a failed start, so the
        // container stays "Up" with nothing listening and the restart policy never fires.
        logger.error(e) { "Startup failed — exiting so the restart policy can retry" }
        exitProcess(1)
      }
    }

    logger.info { "Started; stops within $SHUTDOWN_TIMEOUT once the JVM is asked to exit" }
    server.join()
    // Jetty ended. Through the lifecycle, this does nothing; otherwise it stops the rest.
    lifecycle.stop(SHUTDOWN_TIMEOUT)
  }

  /**
   * How long a stop may take in all: Jetty's stop, the background work's drain, closing the MongoDB
   * client. Shorter than the 30 seconds Kubernetes waits by default before it kills the process.
   */
  private val SHUTDOWN_TIMEOUT: Duration = Duration.ofSeconds(25)

  /** The most of [SHUTDOWN_TIMEOUT] Jetty may take, so the drain and the close keep the rest. */
  internal val JETTY_STOP_TIMEOUT: Duration = Duration.ofSeconds(10)

  /**
   * Stops [server] within the time the lifecycle has left, and at most [JETTY_STOP_TIMEOUT]. Jetty's
   * own stop timeout, 30 seconds from `JaxRsServerModule`, would outlast the whole stop.
   */
  internal fun jettyStop(server: Server) = StopAction { timeout ->
    server.stopTimeout = minOf(timeout, JETTY_STOP_TIMEOUT).toMillis()
    server.stop()
  }

  /**
   * The local override file, if this process was started from a working copy.
   *
   * Which file that is, is a deployment decision, so it is named here rather than in `commons`:
   * that module is the shared base and has no business knowing a path under `deployments/`. Another
   * deployment in the same working copy names the same file — locally the processes then run
   * against one MongoDB.
   */
  private const val LOCAL_ENV_PATH = "deployments/local/env/local.env"

  private val logger = KotlinLogging.logger {}
}
