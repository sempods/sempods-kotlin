package org.sempods.commons.lifecycle

import java.time.Duration
import java.util.concurrent.Executor

/**
 * Work a service runs on threads it owns and stops with: tasks once, after a delay or
 * periodically, and named executors for a request's fan-out, such as `find`. [VirtualThreadAsyncWork] is the default; a host that
 * bounds its threads through pools of its own binds one of its own here.
 *
 * What an implementation owes each task:
 *
 * - **A trace.** A scheduled task runs under a trace of its own, an executor's task under the trace
 *   bound where it was submitted, or a trace of its own where none was. Either way its log lines and
 *   its outgoing calls carry one (`docs/request-tracing.md`).
 * - **Its name.** As the logging label `task`, and in the name of its thread where it has one.
 * - **A log of its failure.** Anything a task throws, an `Error` included, is logged with its name.
 *   A periodic task runs again after a failure.
 * - **An end.** When the service stops ([ServiceLifecycle], in [StopStage.WORK]), nothing scheduled
 *   starts any more, and what runs may finish within the time left before it is interrupted. An
 *   executor takes tasks until the scheduled runs have ended, so a run can still fan out while it
 *   ends. A coroutine scope built on an executor has to end before that, as `BackgroundScope` in
 *   `sempods-commons-ktor` does.
 *
 * A task is a [Runnable], so Java calls it as Kotlin does.
 */
interface AsyncWork {

  /**
   * Runs [task] once, after [delay]. Refused with an [IllegalStateException] while the service
   * stops.
   */
  fun schedule(name: String, delay: Duration, task: Runnable): ScheduledTask

  /**
   * Runs [task] first after [initialDelay], then [period] after each run has ended, so two runs
   * never overlap. Refused with an [IllegalStateException] while the service stops.
   */
  fun scheduleEvery(name: String, period: Duration, initialDelay: Duration, task: Runnable): ScheduledTask

  /**
   * An executor whose tasks run under the trace bound where they were submitted, and are named
   * [name]. A task given once the drain has reached the executors is refused with a
   * [java.util.concurrent.RejectedExecutionException].
   */
  fun executor(name: String): Executor

  companion object {

    /** The logging label that names the task a log line comes from. */
    const val TASK_LABEL = "task"
  }
}

/** A task [AsyncWork] has scheduled. */
fun interface ScheduledTask {

  /** Starts no further run. A run under way is left to end. */
  fun cancel()
}
