package org.sempods.commons.lifecycle

import io.github.oshai.kotlinlogging.KotlinLogging
import java.time.Duration
import java.time.Instant

/**
 * The phases of a running service, and the order it stops in.
 *
 * A lifecycle is running from construction. [stop] moves it to stopping and runs what was
 * registered with [onStop], stage by stage in the order of [StopStage]: first the service stops
 * taking requests, then its background work drains, then it closes its resources, such as the
 * MongoDB client. Within a stage the last registered runs first, so what was built on top of
 * something stops before it.
 *
 * The starter drives it: [stopAtShutdown] stops it when the JVM exits. A host that embeds a service
 * calls [stop] from its own lifecycle instead.
 */
class ServiceLifecycle {

  private class Registration(val stage: StopStage, val name: String, val action: StopAction)

  private val registrations = mutableListOf<Registration>()

  @Volatile
  private var stopping = false

  /** Whether [stop] has begun. */
  val isStopping: Boolean get() = stopping

  /**
   * Runs [action] when the service stops, in [stage]. Registered while the lifecycle is stopping, it
   * is refused.
   */
  fun onStop(stage: StopStage, name: String, action: StopAction) {
    synchronized(registrations) {
      check(!stopping) { "The service is stopping; '$name' was registered too late" }
      registrations += Registration(stage, name, action)
    }
  }

  /**
   * Stops the service, within [timeout] in all. Each action gets the time that is left. One that
   * fails is logged, and the others still run. A second call does nothing.
   */
  fun stop(timeout: Duration) {
    val ordered = synchronized(registrations) {
      if (stopping) return
      stopping = true
      StopStage.entries.flatMap { stage -> registrations.filter { it.stage == stage }.asReversed() }
    }
    val deadline = Instant.now().plus(timeout)
    logger.info { "Stopping, within $timeout" }
    for (registration in ordered) {
      val left = Duration.between(Instant.now(), deadline).coerceAtLeast(Duration.ZERO)
      try {
        registration.action.stop(left)
      } catch (e: Throwable) {
        logger.error(e) { "Stopping '${registration.name}' (${registration.stage}) failed" }
      }
    }
    logger.info { "Stopped" }
  }

  /** Calls [stop] with [timeout] when the JVM shuts down. */
  fun stopAtShutdown(timeout: Duration) {
    Runtime.getRuntime().addShutdownHook(Thread.ofPlatform().name("service-lifecycle-stop").unstarted { stop(timeout) })
  }

  private companion object {
    private val logger = KotlinLogging.logger {}
  }
}

/** The stages a service stops in, in this order. */
enum class StopStage {

  /** Stop taking requests, and let those under way finish. */
  REQUESTS,

  /** Drain the background work: what runs may finish within the time left, and is then interrupted. */
  WORK,

  /** Close what the requests and the work used, such as the MongoDB client. */
  RESOURCES,
}

/** One step of [ServiceLifecycle.stop]. */
fun interface StopAction {

  /** Stops, within [timeout] if it can. */
  fun stop(timeout: Duration)
}
