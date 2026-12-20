package org.sempods.pods

import com.google.inject.Inject
import io.github.oshai.kotlinlogging.KotlinLogging
import org.sempods.pods.contexts.persist.PodContextDbo
import org.sempods.pods.contexts.persist.PodContextsDao
import org.sempods.pods.grants.PodGrantsFacade
import org.sempods.pods.media.persist.PodMediaDao
import org.sempods.pods.mongo.persist.objectId
import java.net.URI
import java.time.Instant

/**
 * The effects of a context's removal, one method per step, in the order [ContextRemoval] calls
 * them on the marked registry row. Each runs in the pod's write block and is safe to repeat: a
 * removal that stops after any of them runs them all again when it is resumed.
 *
 * The test seam of a removal: a test stops or pauses one at any step through the test observer
 * (`docs/testing.md`), over HTTP too.
 */
internal interface ContextRemovalSteps {

  /**
   * Revokes the grants on [row]'s context and ends the refresh families of the apps that leaves
   * holding nothing ([PodGrantsFacade.revokeContextGrants]).
   */
  fun revokeGrants(pod: HostedPod, row: PodContextDbo)

  /** Pulls [row]'s context out of every media assignment of [pod]; the bytes stay. */
  fun unassignMedia(pod: HostedPod, row: PodContextDbo)

  /**
   * Drops the statements of [row]'s context from [pod]'s store and notes the drop on the row
   * ([PodContextDbo.statementsRemovedAt]). [ContextRemoval] skips it on a row that carries the
   * note.
   */
  fun dropStatements(pod: HostedPod, row: PodContextDbo)

  /**
   * Revokes the grants anchored on [row]'s context that a grant write added after the mark
   * ([PodGrantsFacade.revokeAnchoredAfterRemoval]).
   */
  fun revokeLateGrants(pod: HostedPod, row: PodContextDbo)

  /** Deletes the marked [row], which ends the removal. */
  fun deleteRow(row: PodContextDbo)
}

/** The steps against this server's grant store, media registry, graph store and context registry. */
internal class DefaultContextRemovalSteps @Inject constructor(
  private val podGrantsFacade: PodGrantsFacade,
  private val podMediaDao: PodMediaDao,
  private val podContextsDao: PodContextsDao,
  private val podFacade: PodFacade,
) : ContextRemovalSteps {

  override fun revokeGrants(pod: HostedPod, row: PodContextDbo) {
    podGrantsFacade.revokeContextGrants(pod, row.contextUri)
  }

  override fun unassignMedia(pod: HostedPod, row: PodContextDbo) {
    // Media are not RDF and do not go with the statements: pulling the context out of every
    // assignment stamps the ones it leaves with no context at all as sweep candidates. The DAO
    // directly rather than `PodMediaFacade`: this touches no byte, and the facade exists only on a
    // deployment that configured a store (`docs/media.md` §"The seam").
    val unassigned = podMediaDao.removeContextFromAll(podId = pod.id.objectId(), context = row.contextUri, now = Instant.now())
    if (unassigned > 0) {
      logger.info { "Removed context ${row.contextUri} from $unassigned media assignment(s) of pod ${pod.name}" }
    }
  }

  override fun dropStatements(pod: HostedPod, row: PodContextDbo) {
    podFacade.dropContext(pod.ref, URI(row.contextUri))
    podContextsDao.markStatementsRemoved(checkNotNull(row.id), now = Instant.now())
  }

  override fun revokeLateGrants(pod: HostedPod, row: PodContextDbo) {
    // Again after the mark: a grant write writes, then asks the registry
    // (`PodGrantsFacade.replaceGrants`), which reads a marked row as gone, so one of the two sees
    // the other.
    podGrantsFacade.revokeAnchoredAfterRemoval(pod, row.contextUri)
  }

  override fun deleteRow(row: PodContextDbo) {
    podContextsDao.deleteMarked(checkNotNull(row.id))
  }

  private companion object {
    private val logger = KotlinLogging.logger {}
  }
}
