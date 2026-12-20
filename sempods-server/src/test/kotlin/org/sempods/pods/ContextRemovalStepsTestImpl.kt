package org.sempods.pods

import org.sempods.pods.contexts.persist.PodContextDbo
import java.net.URI

/**
 * The [ContextRemovalSteps] one `withSetup { }` block's removals run: [real], with a hook a test
 * sets through [beforeStep]. What the hook throws stops the removal before that step, as a crash
 * there would; a hook that waits pauses it there.
 */
internal class ContextRemovalStepsTestImpl(private val real: ContextRemovalSteps) : ContextRemovalSteps {

  /** A step of a removal, in the order [ContextRemoval] runs them. */
  enum class Step { REVOKE_GRANTS, UNASSIGN_MEDIA, DROP_STATEMENTS, REVOKE_LATE_GRANTS, DELETE_ROW }

  @Volatile
  private var hook: (Step, URI) -> Unit = { _, _ -> }

  /** Runs [hook] before each step from now on, with the context the removal removes. */
  fun beforeStep(hook: (step: Step, context: URI) -> Unit) {
    this.hook = hook
  }

  override fun revokeGrants(pod: HostedPod, row: PodContextDbo) {
    before(Step.REVOKE_GRANTS, row)
    real.revokeGrants(pod, row)
  }

  override fun unassignMedia(pod: HostedPod, row: PodContextDbo) {
    before(Step.UNASSIGN_MEDIA, row)
    real.unassignMedia(pod, row)
  }

  override fun dropStatements(pod: HostedPod, row: PodContextDbo) {
    before(Step.DROP_STATEMENTS, row)
    real.dropStatements(pod, row)
  }

  override fun revokeLateGrants(pod: HostedPod, row: PodContextDbo) {
    before(Step.REVOKE_LATE_GRANTS, row)
    real.revokeLateGrants(pod, row)
  }

  override fun deleteRow(row: PodContextDbo) {
    before(Step.DELETE_ROW, row)
    real.deleteRow(row)
  }

  private fun before(step: Step, row: PodContextDbo) = hook(step, URI(row.contextUri))
}
