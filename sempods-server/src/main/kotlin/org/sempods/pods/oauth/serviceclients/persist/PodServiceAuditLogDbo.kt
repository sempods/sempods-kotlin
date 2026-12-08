package org.sempods.pods.oauth.serviceclients.persist

import org.bson.types.ObjectId
import java.time.Instant

/**
 * One row per request made by a service client (a caller authenticated via the OAuth
 * `client_credentials` grant), written once its answer is known
 * (`org.sempods.api.ServiceAuditResponseFilter`).
 *
 * Kept deliberately lean: timestamp + caller identity + request shape + answer, the [expiresAt]
 * anchor that bounds how long the row is kept, and what a grant change changed.
 *
 * A plain data class: the collection name, the three indexes and the mapping onto a BSON document
 * live in [PodServiceAuditLogDao], which talks to the driver. There is no no-arg constructor
 * either — it existed only so Morphia's `PojoCodec` had an entry point, and its `MorphiaUtil`
 * sentinels were values no reader ever saw.
 *
 * **The declaration order is the wire order** and is not free: down to [statusCode] it is what a
 * row already on disk carries, and `PodServiceAuditLogDao.toDocument` writes the fields in exactly
 * this sequence. [expiresAt] is appended after it for that reason — a field placed anywhere else
 * would reorder every row written from here on against every row already stored.
 */
internal data class PodServiceAuditLogDbo(
  val id: ObjectId? = null,

  val ts: Instant = Instant.now(),

  val podId: ObjectId,
  val clientId: String,

  /** HTTP method (e.g. `GET`, `PUT`). */
  val operation: String,

  /** Request path, including query string when present. */
  val path: String,

  /** HTTP response status code. Null on a row written before the answer was recorded. */
  val statusCode: Int? = null,

  /**
   * When this row expires — the anchor Mongo's TTL index on the collection reaps by.
   *
   * **The DAO owns it**, exactly as it owns [id]: a caller builds the row without one and
   * [PodServiceAuditLogDao.record] stamps `ts` + the configured retention over whatever is
   * here, so no call site can write a row that never expires. What a caller passes is therefore
   * ignored; what [PodServiceAuditLogDao.record] *returns* carries the stamped value.
   *
   * **Null on a row written before the retention existed.** A TTL index only reaps rows that
   * carry the field, so those are kept for ever unless an operator backfills them — the choice,
   * and the one-off command, are in `sempods-server/docs/auth/operations.md`.
   */
  val expiresAt: Instant? = null,

  /** What the request changed in a person's or a client's grants, where it changed any. */
  val grantChange: AuditedGrantChange? = null,
)

/**
 * One grant change, as the audit log keeps it.
 *
 * @param recipient the WebID or client identifier whose grants changed.
 * @param context the context they are anchored at; `null` for an app revoked entirely, whose grants
 *   span the pod and each name their own.
 * @param before the grants anchored there before, as `<context>#<permission>` strings. For an app
 *   revoked entirely, every grant it held, a feature scope such as `public-read` as it is stored.
 * @param after the same after the change; empty for a withdrawal.
 */
internal data class AuditedGrantChange(
  val recipient: String,
  val context: String?,
  val before: Set<String>,
  val after: Set<String>,
)
