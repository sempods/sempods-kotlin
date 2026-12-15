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
 * The pods' journals in MongoDB: the records in `journal`, one head per pod in `journal.heads`, the
 * consumers' checkpoints in `journal.checkpoints`, and in `journal.removals` the context removals
 * whose records retention deleted ([decidedRemoval]).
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
  removalsName: String,
  private val faults: JournalFaults,
  /** The most bytes of quads one part of a record holds. A parameter so a test can split small records. */
  private val maxPartBytes: Int = MAX_PART_BYTES,
) {

  /** The production constructor. The names are parameters only so a test can use collections of its own. */
  @Inject
  internal constructor(db: MongoDatabase, faults: JournalFaults) : this(
    db,
    SempodsCollections.JOURNAL,
    SempodsCollections.JOURNAL_HEADS,
    SempodsCollections.JOURNAL_CHECKPOINTS,
    SempodsCollections.JOURNAL_REMOVALS,
    faults,
  )

  private val records: MongoCollection<Document> = db.getCollection(recordsName).withWriteConcern(WRITE_CONCERN)
  private val heads: MongoCollection<Document> = db.getCollection(headsName).withWriteConcern(WRITE_CONCERN)
  private val checkpoints: MongoCollection<Document> = db.getCollection(checkpointsName).withWriteConcern(WRITE_CONCERN)
  private val removals: MongoCollection<Document> = db.getCollection(removalsName).withWriteConcern(WRITE_CONCERN)

  /** The write concern of each collection, for a test. */
  internal val writeConcerns: List<WriteConcern> get() = listOf(records, heads, checkpoints, removals).map { it.writeConcern }

  init {
    // One document per part of a record (R6).
    records.createIndex(
      Indexes.ascending(Fields.POD, Fields.SEQUENCE, Fields.PART),
      IndexOptions().unique(true),
    )
    checkpoints.createIndex(Indexes.ascending(Fields.POD, Fields.CONSUMER), IndexOptions().unique(true))
    removals.createIndex(Indexes.ascending(Fields.POD, Fields.WRITE_ID), IndexOptions().unique(true))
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
    insertIgnoringDuplicate(records, record.toParts(stagedBy = writer, maxPartBytes).single())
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
   * A record too big for one document is staged in parts, all before the head moves (R6). A record,
   * or any part of one, this writer already staged above the head was never decided, and goes
   * first; one of another writer refuses the write. A lost answer to
   * the head's move is settled by reading the head again (R5). A record that was not decided is
   * deleted before this answers.
   */
  fun decide(record: ChangeRecord, expected: PodHead): Decision {
    require(record.sequence == expected.sequence + 1) { "$record does not follow the head at ${expected.sequence}" }
    val stagedBy = expected.writer
    val parts = record.toParts(stagedBy, maxPartBytes)
    if (stagedAt(record) || !stage(record, parts)) {
      // Above the head nothing is decided, so what this writer left there from a crash goes. Only
      // while the head is still the one it read: a record the head has passed is decided, a
      // handover say, and stays. Writes pause for a handover (#534), so the head cannot move
      // between this read and the delete.
      if (head(record.pod) != expected) {
        deleteStaged(record)
        return Decision.Refused("the head of ${record.pod} moved past ${expected.sequence}")
      }
      deleteParts(
        Filters.and(
          Filters.eq(Fields.POD, record.pod.objectId()),
          Filters.gt(Fields.SEQUENCE, expected.sequence),
          Filters.eq(Fields.STAGED_BY, stagedBy),
        ),
      )
      if (stagedAt(record) || !stage(record, parts)) {
        deleteStaged(record)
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
    records(pod, after = -1, upTo = 0).complete.singleOrNull()?.change as? ChangeRecord.Change.Start

  /**
   * The records of [pod] after [after] up to [upTo], in order, each whole. A record with a part
   * missing ends the read: it is [Read.incomplete], and no record after it is read (R6).
   */
  fun records(pod: PodId, after: Long, upTo: Long): Read {
    val documents = records.find(
      Filters.and(
        Filters.eq(Fields.POD, pod.objectId()),
        Filters.gt(Fields.SEQUENCE, after),
        Filters.lte(Fields.SEQUENCE, upTo),
      ),
    ).sort(Sorts.ascending(Fields.SEQUENCE, Fields.PART)).toList()
    val complete = mutableListOf<ChangeRecord>()
    for ((sequence, parts) in documents.groupBy { (it[Fields.SEQUENCE] as Number).toLong() }) {
      val missing = parts.missingParts()
      if (missing != null) return Read(complete, Incomplete(sequence, missing))
      complete += parts.toRecord()
    }
    return Read(complete, null)
  }

  /** What [records] read: the [complete] records in order, then the [incomplete] one it stopped at, if any. */
  data class Read(val complete: List<ChangeRecord>, val incomplete: Incomplete?)

  /** A record at [sequence] whose parts are not all there, as [detail] says. */
  data class Incomplete(val sequence: Long, val detail: String)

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

  /**
   * Whether [head] has passed the context removal decided under [writeId]: its record is there at
   * or below the head, or retention deleted it and noted the removal ([deleteBelow]). A record
   * staged above the head is not decided.
   */
  fun decidedRemoval(pod: PodId, writeId: String, head: PodHead): Boolean {
    val recorded = records.find(
      Filters.and(
        Filters.eq(Fields.POD, pod.objectId()),
        Filters.eq(Fields.WRITE_ID, writeId),
        Filters.lte(Fields.SEQUENCE, head.sequence),
      ),
    ).projection(Document(Fields.ID, 1)).first() != null
    return recorded ||
      removals.find(Filters.and(Filters.eq(Fields.POD, pod.objectId()), Filters.eq(Fields.WRITE_ID, writeId))).first() != null
  }

  /**
   * Deletes [pod]'s records after record 0 and below [sequence], all their parts. Record 0 stays: it
   * keeps the hash the chain started from and the rows it accepted as missing. The record at
   * [sequence] stays too, so a load whose checkpoint is at the head still finds it.
   *
   * A context removal among them leaves a note in `journal.removals` first, its write id and
   * sequence, so a removal that resumes later still finds it decided ([decidedRemoval]). The notes
   * stay until the pod goes.
   */
  fun deleteBelow(pod: PodId, sequence: Long) {
    records.find(
      Filters.and(
        Filters.eq(Fields.POD, pod.objectId()),
        Filters.gt(Fields.SEQUENCE, 0L),
        Filters.lt(Fields.SEQUENCE, sequence),
        Filters.eq(Fields.KIND, Kinds.CONTEXT_REMOVED),
        Filters.eq(Fields.PART, 0),
      ),
    ).projection(Document(Fields.WRITE_ID, 1).append(Fields.SEQUENCE, 1)).forEach { removed ->
      val writeId = removed.getString(Fields.WRITE_ID)
      removals.updateOne(
        Filters.and(Filters.eq(Fields.POD, pod.objectId()), Filters.eq(Fields.WRITE_ID, writeId)),
        Updates.setOnInsert(Fields.SEQUENCE, removed[Fields.SEQUENCE]),
        UpdateOptions().upsert(true),
      )
    }
    records.deleteMany(
      Filters.and(
        Filters.eq(Fields.POD, pod.objectId()),
        Filters.gt(Fields.SEQUENCE, 0L),
        Filters.lt(Fields.SEQUENCE, sequence),
      ),
    )
  }

  /** Removes [pod]'s records, head, checkpoints and removal notes. Part of deleting the pod. */
  fun deleteByPod(pod: PodId) {
    records.deleteMany(Filters.eq(Fields.POD, pod.objectId()))
    heads.deleteOne(Filters.eq(Fields.ID, pod.objectId()))
    checkpoints.deleteMany(Filters.eq(Fields.POD, pod.objectId()))
    removals.deleteMany(Filters.eq(Fields.POD, pod.objectId()))
  }

  /**
   * Whether any part is staged at [record]'s sequence. A crash leaves part 0 there, but a partial
   * restore can lose it and keep a later part, which a record of fewer parts would not meet.
   */
  private fun stagedAt(record: ChangeRecord): Boolean =
    records.find(
      Filters.and(Filters.eq(Fields.POD, record.pod.objectId()), Filters.eq(Fields.SEQUENCE, record.sequence)),
    ).projection(Document(Fields.ID, 1)).first() != null

  /** Inserts [parts] in order, and answers `false` where a key is taken. */
  private fun stage(record: ChangeRecord, parts: List<Document>): Boolean {
    for ((index, part) in parts.withIndex()) {
      if (!insertIgnoringDuplicate(records, part)) return false
      faults.afterStagePart(record, index)
    }
    return true
  }

  private fun deleteStaged(record: ChangeRecord) {
    deleteParts(
      Filters.and(
        Filters.eq(Fields.POD, record.pod.objectId()),
        Filters.eq(Fields.SEQUENCE, record.sequence),
        Filters.eq(Fields.WRITE_ID, record.writeId),
      ),
    )
  }

  /**
   * Deletes the record parts [filter] matches, part 0 last: a crash in between leaves part 0, and
   * the next stage of that sequence meets it and clears the rest.
   */
  private fun deleteParts(filter: Bson) {
    records.deleteMany(Filters.and(filter, Filters.gt(Fields.PART, 0)))
    records.deleteMany(Filters.and(filter, Filters.eq(Fields.PART, 0)))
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
    const val MAX_PART_BYTES = 15 * 1024 * 1024

    fun Document.toHead(): PodHead = PodHead(
      sequence = (get(Fields.SEQUENCE) as Number).toLong(),
      writeId = getString(Fields.WRITE_ID),
      writer = getString(Fields.WRITER),
      state = StateHash.parse(getString(Fields.STATE)),
    )

    /**
     * The documents of this record: one, or several where its quads exceed [maxPartBytes]. Each part
     * carries the record's fields and some of its N-Quads lines, the removed ones first, and names
     * its index and the number of parts.
     */
    fun ChangeRecord.toParts(stagedBy: String, maxPartBytes: Int): List<Document> {
      val chunks = mutableListOf(Chunk())
      fun put(line: String, removed: Boolean) {
        val bytes = line.toByteArray(Charsets.UTF_8).size + 1
        check(bytes <= maxPartBytes) {
          "a quad of $pod at $sequence is $bytes bytes, more than one record part holds ($maxPartBytes)"
        }
        if (chunks.last().bytes + bytes > maxPartBytes) chunks += Chunk()
        chunks.last().add(line, bytes, removed)
      }
      removed.takeIf { it.isNotEmpty() }?.let(RdfWriterUtil::writeNQuads)?.lineSequence()
        ?.filter { it.isNotBlank() }?.forEach { put(it, removed = true) }
      added.takeIf { it.isNotEmpty() }?.let(RdfWriterUtil::writeNQuads)?.lineSequence()
        ?.filter { it.isNotBlank() }?.forEach { put(it, removed = false) }
      return chunks.mapIndexed { index, chunk ->
        Document()
          .append(Fields.POD, pod.objectId())
          .append(Fields.SEQUENCE, sequence)
          .append(Fields.PART, index)
          .append(Fields.PARTS, chunks.size)
          .putNotNull(Fields.PREVIOUS, previous)
          .append(Fields.WRITE_ID, writeId)
          .append(Fields.STAGED_BY, stagedBy)
          .putInstant(Fields.TIME, time)
          .append(Fields.STATE, state.hex())
          .append(Fields.KIND, kind())
          .putNotNull(Fields.CONTEXT, context()?.stringValue())
          .putNotNull(Fields.WRITER, (change as? ChangeRecord.Change.Handover)?.writer)
          .putNotNull(Fields.ADDED, chunk.added.takeIf { it.isNotEmpty() }?.joinToString("\n", postfix = "\n"))
          .putNotNull(Fields.REMOVED, chunk.removed.takeIf { it.isNotEmpty() }?.joinToString("\n", postfix = "\n"))
          .putNotNull(Fields.MISSING_ROWS, (change as? ChangeRecord.Change.Start)?.missingRows?.takeIf { it > 0 })
      }
    }

    /** The N-Quads lines of one part, and their size. */
    class Chunk {
      val added = mutableListOf<String>()
      val removed = mutableListOf<String>()
      var bytes = 0
        private set

      fun add(line: String, bytes: Int, removed: Boolean) {
        (if (removed) this.removed else added) += line
        this.bytes += bytes
      }
    }

    /**
     * What is wrong with these parts of one record, sorted by part, or `null` where they are all
     * there and belong to one write.
     */
    fun List<Document>.missingParts(): String? {
      val count = (first()[Fields.PARTS] as Number).toInt()
      val indexes = map { (it[Fields.PART] as Number).toInt() }
      val writeIds = map { it.getString(Fields.WRITE_ID) }.toSet()
      return when {
        writeIds.size > 1 -> "its parts belong to ${writeIds.size} writes"
        any { (it[Fields.PARTS] as Number).toInt() != count } -> "its parts disagree on how many there are"
        indexes != (0 until count).toList() -> "it has parts $indexes of $count"
        else -> null
      }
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

    /** The record these parts make up, all of them there ([missingParts]). */
    fun List<Document>.toRecord(): ChangeRecord {
      val first = first()
      val sequence = (first[Fields.SEQUENCE] as Number).toLong()
      val context = first.getString(Fields.CONTEXT)?.let(Values::iri)
      val change = when (val kind = first.getString(Fields.KIND)) {
        Kinds.START -> ChangeRecord.Change.Start((first[Fields.MISSING_ROWS] as? Number)?.toLong() ?: 0)
        Kinds.DATA -> ChangeRecord.Change.Data(checkNotNull(context), quads(Fields.ADDED), quads(Fields.REMOVED))
        Kinds.CONTEXT_REMOVED -> ChangeRecord.Change.ContextRemoved(checkNotNull(context), quads(Fields.REMOVED))
        Kinds.HANDOVER -> ChangeRecord.Change.Handover(first.getString(Fields.WRITER))
        else -> error("record $sequence of ${first.getObjectId(Fields.POD)} is of an unknown kind: $kind")
      }
      return ChangeRecord(
        pod = first.getObjectId(Fields.POD).toPodId(),
        sequence = sequence,
        writeId = first.getString(Fields.WRITE_ID),
        time = checkNotNull(first.getInstant(Fields.TIME)),
        state = StateHash.parse(first.getString(Fields.STATE)),
        change = change,
      )
    }

    /** The quads in [field] of all these parts, read as one document. */
    fun List<Document>.quads(field: String): Model =
      mapNotNull { it.getString(field) }.takeIf { it.isNotEmpty() }?.let { readStoredNQuads(it.joinToString("")) }
        ?: LinkedHashModel()
  }
}

/**
 * Points in a commit where a test makes it fail, as a crash or a lost answer would. The server
 * binds [NoJournalFaults].
 */
internal interface JournalFaults {

  /** After part [part] of the record is staged, before the next part or the head's move. */
  fun afterStagePart(record: ChangeRecord, part: Int) {}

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
