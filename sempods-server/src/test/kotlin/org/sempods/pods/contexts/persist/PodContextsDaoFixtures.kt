package org.sempods.pods.contexts.persist

import org.bson.types.ObjectId
import java.time.Instant

/**
 * Deletes [contextUri]'s registry row of [podId] the way a context's removal ends: marked, then
 * deleted. For a test that needs the context gone without the rest of the removal.
 */
internal fun PodContextsDao.deleteAsRemoval(podId: ObjectId, contextUri: String) {
  markRemoving(podId, contextUri, Instant.now())?.id?.let(::deleteMarked)
}
