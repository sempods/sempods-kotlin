package org.sempods.pods

import com.google.inject.Inject
import io.github.oshai.kotlinlogging.KotlinLogging
import org.sempods.SempodsUriBuilder
import org.sempods.commons.jaxrs.errors.ApiErrors
import org.sempods.pods.contexts.ContextRemovalInProgressException
import org.sempods.pods.contexts.persist.PodContextDbo
import org.sempods.pods.contexts.persist.PodContextsDao
import org.sempods.pods.grants.PodGrantsFacade
import org.sempods.pods.mongo.persist.PodDao
import org.sempods.pods.mongo.persist.PodDbo
import org.sempods.pods.mongo.persist.toHostedPod
import java.net.URI
import java.time.Instant

/**
 * Cascade-deletes a context: marks its registry row as being removed, then runs the
 * [ContextRemovalSteps] in order: drops the matching `<contextUri>#read|write|manage` grants, ends
 * the refresh families of the apps that deletion leaves holding nothing, pulls the context out of
 * every media assignment naming it, strips the context from every RDF resource (resources with no
 * remaining statements are deleted), revokes the grants a write added after the mark, and removes
 * the [PodContextDbo] registry row.
 *
 * This class decides the order; the steps do the effects. A test stops or pauses a removal at a
 * step through the steps' test observer, and cannot change the order or the write block.
 *
 * **The whole removal runs in the pod's write block** ([PodWriteBlocks]), the mark included. No
 * write to the pod and no other removal of a context of it runs meanwhile, so a write either
 * commits before the mark or meets it (`PodFacade.requireWritableContext`). The row is chosen
 * before the call waits for the block, and marked by its id: a second removal of the same context
 * waits until this one is done and then finds that row gone, and a context created again under the
 * IRI meanwhile stays. A row still marked is this removal's to finish.
 *
 * **The mark comes first and the row goes last**, so a removal that stops between two steps can
 * be resumed: every step is safe to repeat, and a second call, or [resumeStopped] at the next
 * start, runs them all again on the marked row. While the mark stands the context reads as gone to
 * every registry lookup, a creation under its IRI fails with
 * [ContextRemovalInProgressException], and so does every write to its statements. Once the drop
 * is decided, the row notes it ([PodContextDbo.statementsRemovedAt]), and a resumed removal skips
 * the drop, so the journal holds one record of it (R7). A stop between the drop and that note
 * leaves a second record, which removes nothing.
 *
 * The media half is a registry write and nothing more: the bytes stay, and a media left with no
 * assignment at all becomes a candidate for the sweep after its grace period
 * ([org.sempods.pods.media.PodMediaFacade.sweepUnreferenced]). Deleting them here would make an
 * accidental context deletion unrecoverable.
 *
 * Order matters for security: tokens and grants are killed *before* the data so a stale
 * session cannot snipe in between (the revocation half lives in
 * [PodGrantsFacade.revokeContextGrants], which documents that ordering and the reach). What
 * closes the re-create-with-same-URI window is the grant deletion, not a token sweep: a refresh
 * row carries feature scopes only and permissions are resolved per request, so no family holds
 * authority over a context to lose. Access tokens are self-contained and expire naturally; the
 * live context-existence check at the write endpoint blocks them meanwhile.
 *
 * Does NOT cascade into sub-contexts. `R/sub` is a separate context with its own
 * grants and resources; deleting `R` leaves them intact. Subtree *authority* however cannot
 * live on past its root: deleting `R` removes the subtree grants anchored there (`R#write**`,
 * `R#manage`, …), and [PodGrantsFacade.revokeContextGrants] then re-derives the app level so
 * delegations that were only backed by them — including ones naming a surviving descendant — go
 * with them.
 */
internal class ContextRemoval @Inject constructor(
  private val podDao: PodDao,
  private val podContextsDao: PodContextsDao,
  private val writeBlocks: PodWriteBlocks,
  private val sempodsUriBuilder: SempodsUriBuilder,
  private val steps: ContextRemovalSteps,
) {

  /**
   * Removes [context] from the pod named [podName]: `false` where no row exists, marked or not, and
   * `404` for an unknown pod.
   */
  fun remove(podName: String, context: URI): Boolean {
    // The row this call removes is the one there now, before it waits for the block: a removal
    // queued behind another finds its row gone, and a context created again meanwhile stays.
    val podId = podDao.fetchByName(podName)?.id ?: throw ApiErrors.throwNotFoundError("pod", podName)
    val rowId = podContextsDao.fetchRow(podId, context.toString())?.id ?: return false
    return writeBlocks.run(podName) {
      val podDbo = podDao.fetchById(podId)?.takeIf { it.name == podName } ?: return@run false
      val row = podContextsDao.markRemoving(rowId, now = Instant.now()) ?: return@run false
      logger.info { "Removing context $context from pod $podName" }
      run(podDbo, row)
      true
    }
  }

  /**
   * Resumes every context removal a stop left marked ([remove]), on every pod this process serves,
   * and answers how many failed again. A failed removal is logged and stays marked, and the others
   * still run: a removal that dies of an [Error], out of memory on a huge context say, is caught
   * too.
   *
   * Each row is resumed by its id, in its pod's write block: a removal another caller finished
   * meanwhile, and a context created again under the IRI since, are no longer that row and stay.
   */
  fun resumeStopped(): Int = podContextsDao.fetchRemoving().count { row ->
    val rowId = checkNotNull(row.id)
    try {
      val podName = podDao.fetchById(row.podId)?.name ?: run {
        // The pod went, and its deletion stopped before its contexts did.
        steps.deleteRow(row)
        return@count false
      }
      writeBlocks.run(podName) {
        val podDbo = podDao.fetchById(row.podId)?.takeIf { it.name == podName } ?: return@run
        val marked = podContextsDao.fetchMarked(rowId) ?: return@run
        logger.info { "Resuming the removal of context ${marked.contextUri} from pod $podName, begun at ${marked.removingSince}" }
        run(podDbo, marked)
      }
      false
    } catch (e: Throwable) {
      logger.error(e) { "The removal of context ${row.contextUri} of pod ${row.podId} failed again" }
      true
    }
  }

  /** The steps after the mark, for the marked [row] of [podDbo], in the pod's write block. */
  private fun run(podDbo: PodDbo, row: PodContextDbo) {
    val pod = podDbo.toHostedPod(sempodsUriBuilder)
    steps.revokeGrants(pod, row)
    steps.unassignMedia(pod, row)
    if (row.statementsRemovedAt == null) {
      steps.dropStatements(pod, row)
    }
    steps.revokeLateGrants(pod, row)
    steps.deleteRow(row)

    // TODO: the data side of this removal is a journal record (`ContextRemoved`, with the quads it
    //   removes), but the context lifecycle itself is not: the registry delete above plus the
    //   grant/service-client revocations, and likewise `createContext` / `setContextPublic` /
    //   `replaceContext`, leave no record. When audit or a context-scoped ChangeStream reading the
    //   journal (#533) needs it, record it from here. Give it the row's id, so a consumer recognises
    //   the second, empty `ContextRemoved` record a stop between the drop and its note leaves.
  }

  private companion object {
    private val logger = KotlinLogging.logger {}
  }
}
