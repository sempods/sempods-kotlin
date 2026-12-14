package org.sempods.pods.mongo.persist

import com.google.inject.Inject
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Filters
import com.mongodb.client.model.FindOneAndUpdateOptions
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import com.mongodb.client.model.Projections
import com.mongodb.client.model.ReturnDocument
import com.mongodb.client.model.Sorts
import com.mongodb.client.model.Updates
import org.sempods.SempodsCollections
import org.sempods.commons.identity.WebIdUriDeriver
import org.sempods.commons.mongo.getInstant
import org.sempods.commons.mongo.putInstant
import org.sempods.commons.mongo.putNotNull
import org.sempods.SempodsUriBuilder
import org.bson.Document
import org.bson.types.ObjectId
import java.time.Instant

/**
 * Persistence for [PodDbo] — the pod registry, and the row every other collection is keyed by.
 *
 * **On the MongoDB driver, mapped by hand** — see `sempods-commons-mongo/docs/document-contract.md`. The document this writes is identical
 * to what Morphia's `PojoCodec` wrote for the same entity — field order included — which is pinned
 * without a database by a wire-format test on the mapping side. No stored row was rewritten, and a
 * process on either side of the change reads what the other wrote.
 */
class PodDao internal constructor(
  db: MongoDatabase,
  private val webIdUriDeriver: WebIdUriDeriver,
  collectionName: String,
) {

  /**
   * The production constructor — the one collection this DAO exists for. The name is a parameter
   * only so that a test can point an instance at a collection of its own, for the reason
   * `OAuthSigningKeyDao` states.
   */
  @Inject
  internal constructor(db: MongoDatabase, webIdUriDeriver: WebIdUriDeriver) : this(db, webIdUriDeriver, SempodsCollections.PODS)

  private val pods = db.getCollection(collectionName)

  init {
    // The one index `@Indexes` declared, with the same options — measured against the running
    // database, which carries `name_1` (unique). `createIndex` throws `IndexOptionsConflict`
    // against an existing index whose *options* differ, and that failure lands at boot rather than
    // at the first query.
    pods.createIndex(Indexes.ascending(PodDboFields.name), IndexOptions().unique(true))
    // The admin listing reads by owner, once per sign-in at an owner console.
    pods.createIndex(Indexes.ascending(PodDboFields.owner))
  }

  /**
   * Registers a pod and returns the row **carrying the id it was stored under**.
   *
   * The generated id is not optional here the way it was for the append-only collections:
   * `SempodsTestFactory.newPod` and every caller downstream of it key their pod-scoped rows by it,
   * and `datastore.save()` used to write it back into the instance it was handed. `insertOne` does
   * not, so the id is minted before the write instead of read off it.
   *
   * A second pod under the same name is rejected by the unique index, as before — the write throws
   * rather than silently replacing the existing registration.
   */
  internal fun insert(name: String, owner: String): PodDbo = insert(name, owner, ObjectId(), serviceClientEpoch = null)

  /**
   * The same, under an [id] the caller minted, so rows keyed by it can be written first; and with
   * [serviceClientEpoch] already counted where such a row took one ([nextServiceClientEpoch]). A
   * null [displayName] or [description] leaves the field out, as on a pod that never had one.
   */
  internal fun insert(
    name: String,
    owner: String,
    id: ObjectId,
    serviceClientEpoch: Long?,
    displayName: String? = null,
    description: String? = null,
  ): PodDbo {
    SempodsUriBuilder.checkPodName(name)
    webIdUriDeriver.requireEmailBasedWebId(owner)
    val dbo = PodDbo(
      id = id,
      name = name,
      owner = owner,
      displayName = displayName,
      description = description,
    )
    pods.insertOne(dbo.toDocument().putNotNull(PodDboFields.serviceClientEpoch, serviceClientEpoch))
    return dbo
  }

  /**
   * The next of [podId]'s service-client epochs, counted on the pod's row from 1: one per `did:web`
   * registration, which starts its grants version there (`PodServiceClientDbo.grantsVersion`). On
   * the row, because it has to outlive the registration it numbered and no clock may decide it.
   * Not read into [PodDbo]: nothing but this counter uses it.
   */
  internal fun nextServiceClientEpoch(podId: ObjectId): Long {
    val row = checkNotNull(
      pods.findOneAndUpdate(
        Filters.eq(PodDboFields.id, podId),
        Updates.inc(PodDboFields.serviceClientEpoch, 1L),
        FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER).projection(Projections.include(PodDboFields.serviceClientEpoch)),
      ),
    ) { "no pod row for $podId" }
    return (row.get(PodDboFields.serviceClientEpoch) as Number).toLong()
  }

  internal fun setOwner(podId: ObjectId, owner: String) {
    webIdUriDeriver.requireEmailBasedWebId(owner)
    pods.updateOne(
      Filters.eq(PodDboFields.id, podId),
      Updates.set(PodDboFields.owner, owner),
    )
  }

  /**
   * Sets [PodDbo.displayName] and [PodDbo.description], the two texts the pod's RFC 9728
   * protected-resource metadata advertises, on the pod named [name], in one update. Where [owners]
   * is not null, only while the stored owner is one of them. Returns the row as it is afterwards, or
   * null where no row matched and nothing was set.
   *
   * A null text keeps the stored value; `""` clears it, and the field stays with an empty string in
   * it.
   *
   * @throws IllegalArgumentException where both texts are null: there is nothing to set.
   */
  internal fun setDisplayNameAndDescription(
    name: String,
    owners: Collection<String>? = null,
    displayName: String? = null,
    description: String? = null,
  ): PodDbo? {
    val updates = listOfNotNull(
      displayName?.let { Updates.set(PodDboFields.displayName, it) },
      description?.let { Updates.set(PodDboFields.description, it) },
    )
    require(updates.isNotEmpty()) { "nothing to set" }
    val pod = Filters.eq(PodDboFields.name, name)
    return pods.findOneAndUpdate(
      owners?.let { Filters.and(pod, Filters.`in`(PodDboFields.owner, it)) } ?: pod,
      Updates.combine(updates),
      FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER),
    )?.toDbo()
  }

  internal fun fetchByName(name: String): PodDbo? =
    pods.find(Filters.eq(PodDboFields.name, name)).first()?.toDbo()

  internal fun fetchById(id: ObjectId): PodDbo? =
    pods.find(Filters.eq(PodDboFields.id, id)).first()?.toDbo()

  /**
   * The pod's `dateModified`, without reading the rest of the row.
   *
   * The one projected read in the milestone. It stays projected because the caller is
   * `PodMetaEndpoint`, which answers a conditional GET from this single field — and reads the
   * value off the document directly rather than through [toDbo], which a partial document could
   * not satisfy.
   */
  internal fun fetchLastModifiedAt(name: String): Instant? =
    pods.find(Filters.eq(PodDboFields.name, name))
      .projection(Projections.include(PodDboFields.lastModifiedAt))
      .first()
      ?.getInstant(PodDboFields.lastModifiedAt)

  internal fun fetchAll(): List<PodDbo> = pods.find().map { it.toDbo() }.toList()

  /** The pods whose stored owner is one of [owners], by name. Each pod once, however many match it. */
  internal fun fetchByOwners(owners: Collection<String>): List<PodDbo> =
    pods.find(Filters.`in`(PodDboFields.owner, owners))
      .sort(Sorts.ascending(PodDboFields.name))
      .map { it.toDbo() }
      .toList()

  internal fun updateLastModifiedAt(name: String, lastModifiedAt: Instant = Instant.now()) {
    pods.updateOne(
      Filters.eq(PodDboFields.name, name),
      Updates.set(PodDboFields.lastModifiedAt, lastModifiedAt),
    )
  }

  /** Removes the registration stored under [id]. Returns `true` if a row was actually deleted. */
  internal fun delete(id: ObjectId): Boolean =
    pods.deleteOne(Filters.eq(PodDboFields.id, id)).deletedCount > 0L

  private companion object {

    /**
     * The field order Morphia wrote, kept because a row that differs from its neighbours only in
     * order reads differently in a dump. Pinned by that wire-format test.
     *
     * `resourceRowCount` and then `description` came after Morphia and are therefore written last:
     * appending leaves every field a stored row already carries exactly where it is.
     */
    private fun PodDbo.toDocument(): Document = Document()
      .putNotNull(PodDboFields.id, id)
      .putNotNull(PodDboFields.name, name)
      .putNotNull(PodDboFields.owner, owner)
      .putNotNull(PodDboFields.displayName, displayName)
      .putInstant(PodDboFields.lastModifiedAt, lastModifiedAt)
      .putNotNull(PodDboFields.resourceRowCount, resourceRowCount)
      .putNotNull(PodDboFields.description, description)

    private fun Document.toDbo(): PodDbo = PodDbo(
      id = getObjectId(PodDboFields.id),
      name = getString(PodDboFields.name),
      owner = getString(PodDboFields.owner),
      // Null for a pod that never carried a label, `""` for one whose label was cleared — the two
      // are different states on the wire and the RFC 9728 metadata renders them differently.
      displayName = getString(PodDboFields.displayName),
      // Every row has one — it is non-null in the entity and has been since the collection existed.
      // Failing loudly beats defaulting to `now`, which would make every conditional GET on a
      // corrupt row answer "modified just now" and never serve a 304 again.
      lastModifiedAt = checkNotNull(getInstant(PodDboFields.lastModifiedAt)) {
        "pod row without lastModifiedAt: ${getString(PodDboFields.name)}"
      },
      // Absent on every row written before the field existed, and `null` says exactly that — not
      // `0`, which would claim the write path had recorded an empty pod and turn the first recovery
      // of such a pod into a false all-clear. Read through `Number` rather than `getLong`, which
      // throws on an Int32: everything writing this field writes an Int64, but a row that stops
      // mapping stops resolving, and this is the collection every other one is keyed by.
      resourceRowCount = (get(PodDboFields.resourceRowCount) as? Number)?.toLong(),
      // As `displayName`: absent on a row without one, every row written before the field existed
      // among them, and `""` once cleared.
      description = getString(PodDboFields.description),
    )
  }
}
