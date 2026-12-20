package org.sempods.commons.lifecycle

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.RejectedExecutionException

/**
 * What one test sees of the [AsyncWork], through [AsyncWorkObserver]: the tasks its trace scheduled
 * and ran, and the executors it has told to refuse. It changes nothing until the test calls
 * [refuse].
 */
class AsyncWorkTestImpl internal constructor() {

  private val scheduledNames = CopyOnWriteArrayList<String>()

  private val ranNames = CopyOnWriteArrayList<String>()

  private val refused = ConcurrentHashMap.newKeySet<String>()

  /** The names of the tasks this trace scheduled, in order. They run under a trace of their own. */
  val scheduled: List<String> get() = scheduledNames.toList()

  /** The names of the executors whose tasks ran under this trace, once per task, in the order they started. */
  val ran: List<String> get() = ranNames.toList()

  /**
   * Refuses this trace's tasks for the executor [name] with a [RejectedExecutionException], as a
   * pool that is full or stopping refuses them.
   */
  fun refuse(name: String) {
    refused += name
  }

  internal fun scheduledBy(name: String) {
    scheduledNames += name
  }

  internal fun submitted(name: String) {
    if (name in refused) throw RejectedExecutionException("The test refuses tasks for '$name'")
  }

  internal fun runObserved(name: String, task: Runnable) {
    ranNames += name
    task.run()
  }
}
