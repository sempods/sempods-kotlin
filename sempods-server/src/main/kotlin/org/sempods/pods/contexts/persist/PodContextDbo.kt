package org.sempods.pods.contexts.persist

import org.bson.types.ObjectId
import java.time.Instant

/**
 * One row per registered context of a pod, keyed `(podId, contextUri)`.
 *
 * A plain data class: the collection name, the two indexes and the mapping onto a BSON document
 * live in [PodContextsDao], which talks to the driver. There is no no-arg constructor either — it
 * existed only so Morphia's `PojoCodec` had an entry point, and its `MorphiaUtil` sentinels were
 * values no reader ever saw.
 *
 * **The declaration order is the wire order** and is not free: it is what a row already on disk
 * carries, and `PodContextsDao.toDocument` writes the fields in exactly this sequence.
 */
internal data class PodContextDbo(
  val id: ObjectId? = null,
  val podId: ObjectId,
  val contextUri: String,
  val label: String?,
  val description: String?,
  /**
   * Single source of truth for context visibility. `true` makes the context
   * anonymously readable and lets it surface in the catalogue an unauthenticated caller reads.
   * Defaults to `false`; legacy rows without the field decode as private, which the
   * public-contexts backfill corrects for the rows written before the field existed.
   *
   * Written even when `false` — unlike a null or an empty collection, a boolean carries
   * information either way, and `fetchByPod(public = false)` filters on the stored value.
   */
  val isPublic: Boolean = false,
  val createdAt: Instant = Instant.now(),
  val createdBy: String?,
  /**
   * When the context's removal began (`PodFacade.removeContext`), absent on a live context. A row
   * with it reads as gone: the DAO's lookups leave it out, and it stays only so the removal can be
   * resumed and nothing is created under its IRI meanwhile.
   */
  val removingSince: Instant? = null,
  /**
   * When the removal's drop of the context's statements was decided, absent until then. A removal
   * that resumes skips the drop where this is set, so the journal holds one record of it.
   */
  val statementsRemovedAt: Instant? = null,
)
