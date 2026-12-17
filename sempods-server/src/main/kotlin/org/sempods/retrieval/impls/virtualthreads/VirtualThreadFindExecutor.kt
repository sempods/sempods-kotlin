package org.sempods.retrieval.impls.virtualthreads

import org.sempods.commons.lifecycle.BackgroundWork
import org.sempods.retrieval.spi.FindExecutor
import java.util.concurrent.Executor

/**
 * [FindExecutor] on [work]'s executor named `find`: with the default `VirtualThreadBackgroundWork`,
 * a virtual thread per task, drained when the server stops.
 */
class VirtualThreadFindExecutor(work: BackgroundWork) : FindExecutor {

  private val executor: Executor = work.executor("find")

  override fun execute(task: Runnable) = executor.execute(task)
}
