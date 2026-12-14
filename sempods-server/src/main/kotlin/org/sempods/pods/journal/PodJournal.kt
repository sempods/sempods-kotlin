package org.sempods.pods.journal

import com.google.inject.Inject
import com.mongodb.WriteConcern
import com.mongodb.MongoWriteException
import com.mongodb.client.MongoCollection
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Filters
import com.mongodb.client.model.IndexOptions
import com.mongodb.client.model.Indexes
import com.mongodb.client.model.Sorts
import com.mongodb.client.model.UpdateOptions
import com.mongodb.client.model.Updates
import org.bson.Document
import org.bson.conversions.Bson
import org.eclipse.rdf4j.model.Model
import org.eclipse.rdf4j.model.impl.LinkedHashModel
import org.eclipse.rdf4j.model.util.Values
import org.sempods.SempodsCollections
import org.sempods.commons.mongo.getInstant
import org.sempods.commons.mongo.isDuplicateKey
import org.sempods.commons.mongo.putInstant
import org.sempods.commons.mongo.putNotNull
import org.sempods.pods.PodId
import org.sempods.pods.mongo.persist.objectId
import org.sempods.pods.mongo.persist.toPodId
import org.sempods.rdf.RdfWriterUtil
import java.time.Instant

/**
 * The pods' journals in MongoDB: the records in `journal`, one head per pod in `journal.heads`, and
 * the consumers' checkpoints in `journal.checkpoints`.
 *
 * MongoDB here runs without a replica set, so no transaction spans two documents. A write is
 * decided by one conditional update of the pod's head document ([decide]); everything else is
 * ordered around that update.
 *
 * Every write here waits for the on-disk journal of a majority ([WRITE_CONCERN]), whatever the
 * connection string asks for: a decided write is answered, so it has to survive a crash of MongoDB.
 */
internal class PodJournal internal constructor(
  db: MongoDatabase,
  recordsName: String,
  headsName: String,
  checkpointsName: String,
  private val faults: JournalFaults,
) {

  /** The production constructor. The names are parameters only so a test can use collections of its own. */
  @Inject
  internal constructor(db: MongoDatabase, faults: JournalFaults) : this(
    db,
    SempodsCollections.JOURNAL,
    SempodsCollections.JOURNAL_HEADS,
    SempodsCollections.JOURNAL_CHECKPOINTS,
    faults,
  )

  private val records: MongoCollection<Document> = db.getCollection(recordsName).withWriteConcern(WRITE_CONCERN)
  private val heads: MongoCollection<Document> = db.getCollection(headsName).withWriteConcern(WRITE_CONCERN)
  private val checkpoints: MongoCollection<Document> = db.getCollection(checkpointsName).withWriteConcern(WRITE_CONCERN)

  /** The write concern of each collection, for a test. */
  internal val writeConcerns: List<WriteConcern> get() = listOf(records, heads, checkpoints).map { it.writeConcern }

  init {
    // `part` from the start, so the split records of R6 need no new unique index.
    records.createIndex(
      Indexes.ascending(Fields.POD, Fields.SEQUENCE, Fields.PART),
      IndexOptions().unique(true),
    )
    checkpoints.createIndex(Indexes.ascending(Fields.POD, Fields.CONSUMER), IndexOptions().unique(true))
  }

  /** [pod]'s head, or `null` if its head document is absent. */
  fun head(pod: PodId): PodHead? = heads.find(Filters.eq(Fields.ID, pod.objectId())).first()?.toHead()

  /** A record above 0 proves that [pod] had a head, even if the record itself was only staged. */
  fun hasRecordsAfterStart(pod: PodId): Boolean =
    records.find(
      Filters.and(Filters.eq(Fields.POD, pod.objectId()), Filters.gt(Fields.SEQUENCE, 0L)),
    ).projection(Document(Fields.ID, 1)).first() != null

  /**
   * Starts [pod]'s chain at [state]: record 0, then the head at it, naming [writer]. [missingRows]
   * goes into record 0 ([ChangeRecord.Change.Start]). Answers the head that is there afterwards,
   * which is another's where a start raced this one.
   */
  fun start(pod: PodId, state: StateHash, writer: String, writeId: String, missingRows: Long = 0): PodHead {
    val record = ChangeRecord(pod, 0, writeId, Instant.now(), state, ChangeRecord.Change.Start(missingRows))
    insertIgnoringDuplicate(records, record.toDocument(stagedBy = writer))
    insertIgnoringDuplicate(
      heads,
      Document(Fields.ID, pod.objectId())
        .append(Fields.SEQUENCE, 0L)
        .append(Fields.WRITE_ID, writeId)
        .append(Fields.WRITER, writer)
        .append(Fields.STATE, state.hex()),
    )
    return checkNotNull(head(pod)) { "the head of $pod is gone right after its start" }
  }

  /**
   * Stages [record] under `expected.sequence + 1`, then moves the head to it, on the condition that
   * the head still names [expected]'s sequence and writer. Only the moved head decides.
   *
   * A record of this writer already staged above the head was never decided, and goes first. A lost
   * answer to the head's move is settled by reading the head again (R5). A record that was not
   * decided is deleted before this answers.
   */
  fun decide(record: ChangeRecord, expected: PodHead): Decision {
    require(record.sequence == expected.sequence + 1) { "$record does not follow the head at ${expected.sequence}" }
    val stagedBy = expected.writer
    val document = record.toDocument(stagedBy)
    if (!insertIgnoringDuplicate(records, document)) {
      // Above the head nothing is decided, so what this writer left there from a crash goes. Only
      // while the head is still the one it read: a record the head has passed is decided, a
      // handover say, and stays. Writes pause for a handover (#534), so the head cannot move
      // between this read and the delete.
      if (head(record.pod) != expected) {
        return Decision.Refused("the head of ${record.pod} moved past ${expected.sequence}")
      }
      records.deleteMany(
        Filters.and(
          Filters.eq(Fields.POD, record.pod.objectId()),
          Filters.gt(Fields.SEQUENCE, expected.sequence),
          Filters.eq(Fields.STAGED_BY, stagedBy),
        ),
      )
      if (!insertIgnoringDuplicate(records, document)) {
        return Decision.Refused("a record of another writer is staged at ${record.sequence} of ${record.pod}")
      }
    }
    faults.afterStage(record)

    val moved = try {
      val matched = heads.updateOne(
        Filters.and(
          Filters.eq(Fields.ID, record.pod.objectId()),
          Filters.eq(Fields.SEQUENCE, expected.sequence),
          Filters.eq(Fields.WRITER, expected.writer),
        ),
        Updates.combine(
          Updates.set(Fields.SEQUENCE, record.sequence),
          Updates.set(Fields.WRITE_ID, record.writeId),
          Updates.set(Fields.WRITER, (record.change as? ChangeRecord.Change.Handover)?.writer ?: expected.writer),
          Updates.set(Fields.STATE, record.state.hex()),
        ),
      ).matchedCount == 1L
      faults.afterHeadMove(record)
      matched
    } catch (e: Exception) {
      // The answer is lost: the head says whether the update happened.
      val head = head(record.pod)
      if (head != null && head.writeId == record.writeId) return Decision.Decided(head)
      deleteStaged(record)
      throw e
    }
    if (moved) return Decision.Decided(checkNotNull(head(record.pod)))
    deleteStaged(record)
    return Decision.Refused("the head of ${record.pod} no longer names ${expected.sequence} and ${expected.writer}")
  }

  /** [pod]'s record 0, or `null` where its chain has not started. */
  fun startOf(pod: PodId): ChangeRecord.Change.Start? =
    records(pod, after = -1, upTo = 0).singleOrNull()?.change as? ChangeRecord.Change.Start

  /** The records of [pod] after [after] up to [upTo], in order, each whole. */
  fun records(pod: PodId, after: Long, upTo: Long): List<ChangeRecord> =
    records.find(
      Filters.and(
        Filters.eq(Fields.POD, pod.objectId()),
        Filters.gt(Fields.SEQUENCE, after),
        Filters.lte(Fields.SEQUENCE, upTo),
      ),
    ).sort(Sorts.ascending(Fields.SEQUENCE, Fields.PART)).map { it.toRecord() }.toList()

  /** The sequence [consumer] has applied for [pod], or `null` where it has applied none. */
  fun checkpoint(pod: PodId, consumer: String): Long? =
    checkpoints.find(checkpointKey(pod, consumer)).first()?.let { (it[Fields.SEQUENCE] as Number).toLong() }

  /** Moves [consumer]'s checkpoint of [pod] to [sequence]. It only ever moves forward. */
  fun moveCheckpoint(pod: PodId, consumer: String, sequence: Long) {
    checkpoints.updateOne(
      checkpointKey(pod, consumer),
      Updates.max(Fields.SEQUENCE, sequence),
      UpdateOptions().upsert(true),
    )
  }

  /** Removes [pod]'s records, head and checkpoints. Part of deleting the pod. */
  fun deleteByPod(pod: PodId) {
    records.deleteMany(Filters.eq(Fields.POD, pod.objectId()))
    heads.deleteOne(Filters.eq(Fields.ID, pod.objectId()))
    checkpoints.deleteMany(Filters.eq(Fields.POD, pod.objectId()))
  }

  private fun deleteStaged(record: ChangeRecord) {
    records.deleteMany(
      Filters.and(
        Filters.eq(Fields.POD, record.pod.objectId()),
        Filters.eq(Fields.SEQUENCE, record.sequence),
        Filters.eq(Fields.WRITE_ID, record.writeId),
      ),
    )
  }

  private fun checkpointKey(pod: PodId, consumer: String): Bson =
    Filters.and(Filters.eq(Fields.POD, pod.objectId()), Filters.eq(Fields.CONSUMER, consumer))

  /** Inserts [document], and answers `false` where the key is taken. */
  private fun insertIgnoringDuplicate(collection: MongoCollection<Document>, document: Document): Boolean =
    try {
      collection.insertOne(document)
      true
    } catch (e: MongoWriteException) {
      if (!e.isDuplicateKey()) throw e
      false
    }

  /** What [decide] answers. */
  sealed interface Decision {

    /** The head moved to the record: the write happened. */
    data class Decided(val head: PodHead) : Decision

    /** The head did not move, and the staged record is gone: the write did not happen. */
    data class Refused(val reason: String) : Decision
  }

  private object Fields {
    const val ID = "_id"
    const val POD = "podId"
    const val SEQUENCE = "sequence"
    const val PART = "part"
    const val PARTS = "parts"
    const val PREVIOUS = "previous"
    const val WRITE_ID = "writeId"
    const val STAGED_BY = "stagedBy"
    const val TIME = "time"
    const val STATE = "state"
    const val KIND = "kind"
    const val CONTEXT = "context"
    const val WRITER = "writer"
    const val ADDED = "added"
    const val REMOVED = "removed"
    const val MISSING_ROWS = "missingRows"
    const val CONSUMER = "consumer"
  }

  private object Kinds {
    const val START = "start"
    const val DATA = "data"
    const val CONTEXT_REMOVED = "contextRemoved"
    const val HANDOVER = "handover"
  }

  private companion object {

    /** A majority's on-disk journal: on a single MongoDB, its own. */
    val WRITE_CONCERN: WriteConcern = WriteConcern.MAJORITY.withJournal(true)

    /** Below MongoDB's 16 MiB document limit, with room for the other fields. */
    const val MAX_RECORD_BYTES = 15 * 1024 * 1024

    fun Document.toHead(): PodHead = PodHead(
      sequence = (get(Fields.SEQUENCE) as Number).toLong(),
      writeId = getString(Fields.WRITE_ID),
      writer = getString(Fields.WRITER),
      state = StateHash.parse(getString(Fields.STATE)),
    )

    fun ChangeRecord.toDocument(stagedBy: String): Document {
      val added = added.takeIf { it.isNotEmpty() }?.let(RdfWriterUtil::writeNQuads)
      val removed = removed.takeIf { it.isNotEmpty() }?.let(RdfWriterUtil::writeNQuads)
      val bytes = (added?.toByteArray(Charsets.UTF_8)?.size ?: 0) + (removed?.toByteArray(Charsets.UTF_8)?.size ?: 0)
      check(bytes <= MAX_RECORD_BYTES) {
        "the change of $pod at $sequence is $bytes bytes, more than one record holds ($MAX_RECORD_BYTES)"
      }
      return Document()
        .append(Fields.POD, pod.objectId())
        .append(Fields.SEQUENCE, sequence)
        .append(Fields.PART, 0)
        .append(Fields.PARTS, 1)
        .putNotNull(Fields.PREVIOUS, previous)
        .append(Fields.WRITE_ID, writeId)
        .append(Fields.STAGED_BY, stagedBy)
        .putInstant(Fields.TIME, time)
        .append(Fields.STATE, state.hex())
        .append(Fields.KIND, kind())
        .putNotNull(Fields.CONTEXT, context()?.stringValue())
        .putNotNull(Fields.WRITER, (change as? ChangeRecord.Change.Handover)?.writer)
        .putNotNull(Fields.ADDED, added)
        .putNotNull(Fields.REMOVED, removed)
        .putNotNull(Fields.MISSING_ROWS, (change as? ChangeRecord.Change.Start)?.missingRows?.takeIf { it > 0 })
    }

    fun ChangeRecord.kind(): String = when (change) {
      is ChangeRecord.Change.Start -> Kinds.START
      is ChangeRecord.Change.Data -> Kinds.DATA
      is ChangeRecord.Change.ContextRemoved -> Kinds.CONTEXT_REMOVED
      is ChangeRecord.Change.Handover -> Kinds.HANDOVER
    }

    fun ChangeRecord.context() = when (val c = change) {
      is ChangeRecord.Change.Data -> c.context
      is ChangeRecord.Change.ContextRemoved -> c.context
      else -> null
    }

    fun Document.toRecord(): ChangeRecord {
      val parts = (get(Fields.PARTS) as Number).toInt()
      val sequence = (get(Fields.SEQUENCE) as Number).toLong()
      check(parts == 1) { "record $sequence of ${getObjectId(Fields.POD)} has $parts parts; this server reads whole records only" }
      val context = getString(Fields.CONTEXT)?.let(Values::iri)
      val change = when (val kind = getString(Fields.KIND)) {
        Kinds.START -> ChangeRecord.Change.Start((get(Fields.MISSING_ROWS) as? Number)?.toLong() ?: 0)
        Kinds.DATA -> ChangeRecord.Change.Data(checkNotNull(context), quads(Fields.ADDED), quads(Fields.REMOVED))
        Kinds.CONTEXT_REMOVED -> ChangeRecord.Change.ContextRemoved(checkNotNull(context), quads(Fields.REMOVED))
        Kinds.HANDOVER -> ChangeRecord.Change.Handover(getString(Fields.WRITER))
        else -> error("record $sequence of ${getObjectId(Fields.POD)} is of an unknown kind: $kind")
      }
      return ChangeRecord(
        pod = getObjectId(Fields.POD).toPodId(),
        sequence = sequence,
        writeId = getString(Fields.WRITE_ID),
        time = checkNotNull(getInstant(Fields.TIME)),
        state = StateHash.parse(getString(Fields.STATE)),
        change = change,
      )
    }

    fun Document.quads(field: String): Model =
      getString(field)?.let(::readStoredNQuads) ?: LinkedHashModel()
  }
}

/**
 * Points in a commit where a test makes it fail, as a crash or a lost answer would. The server
 * binds [NoJournalFaults].
 */
internal interface JournalFaults {

  /** After the record is staged, before the head moves. */
  fun afterStage(record: ChangeRecord) {}

  /** After the head moved, before its answer arrives. */
  fun afterHeadMove(record: ChangeRecord) {}

  /** After the decision, before the store applies the record. */
  fun beforeApply(record: ChangeRecord) {}

  /** After the restart base wrote a record's rows, before it moves its checkpoint. */
  fun beforeCheckpoint(record: ChangeRecord) {}
}

/** No faults. */
internal object NoJournalFaults : JournalFaults
