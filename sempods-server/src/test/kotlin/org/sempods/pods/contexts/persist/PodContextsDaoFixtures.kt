package org.sempods.pods.contexts.persist

import org.bson.types.ObjectId
import java.time.Instant

/** Marks [contextUri]'s registry row of [podId] as a removal does; `null` where there is none. */
internal fun PodContextsDao.markRemoving(podId: ObjectId, contextUri: String, now: Instant = Instant.now()): PodContextDbo? =
  fetchRow(podId, contextUri)?.id?.let { markRemoving(it, now) }

/**
 * Deletes [contextUri]'s registry row of [podId] the way a context's removal ends: marked, then
 * deleted. For a test that needs the context gone without the rest of the removal.
 */
internal fun PodContextsDao.deleteAsRemoval(podId: ObjectId, contextUri: String) {
  markRemoving(podId, contextUri)?.id?.let(::deleteMarked)
}
