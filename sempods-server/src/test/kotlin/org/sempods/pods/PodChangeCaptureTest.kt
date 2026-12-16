package org.sempods.pods

import org.bson.types.ObjectId
import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Model
import org.eclipse.rdf4j.model.Statement
import org.eclipse.rdf4j.model.Value
import org.eclipse.rdf4j.model.impl.SimpleValueFactory
import org.eclipse.rdf4j.model.util.Values
import org.eclipse.rdf4j.model.vocabulary.RDF
import org.eclipse.rdf4j.repository.sail.SailRepository
import org.eclipse.rdf4j.sail.memory.MemoryStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.sempods.pods.changes.ChangeOperation
import org.sempods.pods.changes.Durability
import org.sempods.pods.changes.PodChangeDispatcher
import org.sempods.pods.changes.PodChangeListener
import org.sempods.pods.changes.PodChangeSet
import org.sempods.pods.mongo.persist.toPodId
import org.sempods.pods.store.spi.GraphChange
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import org.sempods.pods.journal.ChangeRecord
import org.sempods.pods.journal.StateHash
import org.sempods.pods.store.spi.CommitReceipt
import java.net.URI
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Docker-free unit test of what applying a record hands the listeners: drives [InMemoryPodRepository]
 * against a real [MemoryStore], applying each change as the journal writer does once the head moved,
 * and asserts the receipt and the [PodChangeSet] built from it (operation, net delta, grouping per
 * resource). The dispatcher carries a recording listener only.
 */
class PodChangeCaptureTest {

  private val values = SimpleValueFactory.getInstance()
  private val type = RDF.TYPE
  private val event = Values.iri("https://schema.org/Event")
  private val name = Values.iri("https://schema.org/name")
  private val ctx = Values.iri("https://pods.test/ctx/main")
  private val otherCtx = Values.iri("https://pods.test/ctx/other")

  private lateinit var repo: InMemoryPodRepository
  private lateinit var recorder: RecordingListener
  private lateinit var rdfRepository: SailRepository

  private class RecordingListener : PodChangeListener {
    val received = mutableListOf<PodChangeSet>()
    override val durability = Durability.BEST_EFFORT
    override fun onChange(changeSet: PodChangeSet) {
      received.add(changeSet)
    }

    fun last(): PodChangeSet = received.last()
  }

  @BeforeEach
  fun setUp() {
    rdfRepository = SailRepository(MemoryStore())
    rdfRepository.init()
    recorder = RecordingListener()
    repo = InMemoryPodRepository(
      podId = ObjectId().toPodId(),
      podName = "test-pod",
      rdfRepository = rdfRepository,
      podChangeDispatcher = PodChangeDispatcher(setOf(recorder)),
      journalWriter = mockk(),
      onDiscard = {},
    ).apply { loadedAt(0) }
  }

  @AfterEach
  fun tearDown() {
    rdfRepository.shutDown()
  }

  @Test
  fun `a first delta creates the resource, an update reports only what changed`() {
    val iri = Values.iri("https://example.org/e1")
    val typed = statement(iri, type, event)
    val nameA = statement(iri, name, Values.literal("A"))
    val nameB = statement(iri, name, Values.literal("B"))

    val receipt = repo.commitApplied(GraphChange.Delta(ctx, added = listOf(typed, nameA), removed = emptyList()))

    assertEquals(2, receipt.added.size)
    val created = recorder.last().resources.single()
    assertEquals(ChangeOperation.CREATED, created.operation)
    assertEquals(setOf(ctx), created.contexts, "the touched named graph is surfaced first-class")
    assertEquals(2, created.after.size)
    assertEquals(2, created.added.size)
    assertTrue(created.removed.isEmpty())

    repo.commitApplied(GraphChange.Delta(ctx, added = listOf(nameB), removed = listOf(nameA)))

    val updated = recorder.last().resources.single()
    assertEquals(ChangeOperation.UPDATED, updated.operation)
    assertEquals(setOf(nameB), updated.added.withoutContext())
    assertEquals(setOf(nameA), updated.removed.withoutContext())
    assertEquals(2, updated.after.size, "after is the resource's whole state, the unchanged type included")
  }

  @Test
  fun `the receipt is net against the store, and a delta that changes nothing dispatches nothing`() {
    val iri = Values.iri("https://example.org/e-net")
    val typed = statement(iri, type, event)
    val nameA = statement(iri, name, Values.literal("A"))
    repo.commitApplied(GraphChange.Delta(ctx, added = listOf(typed), removed = emptyList()))
    val afterCreate = recorder.received.size

    val receipt = repo.commitApplied(GraphChange.Delta(ctx, added = listOf(typed, nameA), removed = listOf(statement(iri, name, Values.literal("never held")))))

    assertEquals(setOf(nameA), receipt.added.withoutContext(), "the type was held already")
    assertTrue(receipt.removed.isEmpty(), "a statement that was not held is not removed")
    assertEquals(afterCreate + 1, recorder.received.size)

    val again = repo.commitApplied(GraphChange.Delta(ctx, added = listOf(typed, nameA), removed = emptyList()))

    assertFalse(again.changed)
    assertEquals(afterCreate + 1, recorder.received.size, "an unchanged commit sends no change set")
  }

  @Test
  fun `removing a resource's last statements reports it deleted`() {
    val iri = Values.iri("https://example.org/e2")
    val typed = statement(iri, type, event)
    repo.commitApplied(GraphChange.Delta(ctx, added = listOf(typed), removed = emptyList()))

    assertTrue(repo.commitApplied(GraphChange.Delta(ctx, added = emptyList(), removed = listOf(typed))).changed)

    val change = recorder.last().resources.single()
    assertEquals(ChangeOperation.DELETED, change.operation)
    assertTrue(change.after.isEmpty())
    assertEquals(1, change.removed.size)
    assertTrue(change.added.isEmpty())
  }

  @Test
  fun `a listener failure leaves the write applied`() {
    val failing = object : PodChangeListener {
      override val durability = Durability.BEST_EFFORT
      override fun onChange(changeSet: PodChangeSet) = throw RuntimeException("boom")
    }
    val failingRepo = InMemoryPodRepository(
      podId = ObjectId().toPodId(),
      podName = "test-pod",
      rdfRepository = rdfRepository,
      podChangeDispatcher = PodChangeDispatcher(setOf(failing)),
      journalWriter = mockk(),
      onDiscard = {},
    ).apply { loadedAt(0) }
    val iri = Values.iri("https://example.org/e6")

    // The journal decided the write before the store applied it, so no listener can take it back.
    assertTrue(failingRepo.commitApplied(GraphChange.Delta(ctx, added = listOf(statement(iri, type, event)), removed = emptyList())).changed)

    rdfRepository.connection.use { conn ->
      assertTrue(conn.hasStatement(iri, null, null, false))
    }
  }

  @Test
  fun `a subject a change set cannot name is applied and reaches no listener`() {
    // An IRI RDF4J accepts and `java.net.URI` does not. The pod layer refuses it before the journal
    // (`ResourceBoundary`); a commit that gets here anyway is decided, so it stands.
    val unnamed = values.createIRI("urn:an event")

    repo.commitApplied(GraphChange.Delta(ctx, added = listOf(statement(unnamed, type, event)), removed = emptyList()))

    rdfRepository.connection.use { conn ->
      assertTrue(conn.hasStatement(unnamed, null, null, false))
    }
    assertTrue(recorder.received.isEmpty())
  }

  @Test
  fun `dropping a context yields one grouped change per affected resource`() {
    val iri1 = Values.iri("https://example.org/e4")
    val iri2 = Values.iri("https://example.org/e5")
    listOf(iri1, iri2).forEachIndexed { i, iri ->
      repo.commitApplied(GraphChange.Delta(ctx, added = listOf(statement(iri, type, event)), removed = emptyList()))
      repo.commitApplied(GraphChange.Delta(otherCtx, added = listOf(statement(iri, name, Values.literal("kept-$i"))), removed = emptyList()))
    }

    val receipt = repo.commitApplied(GraphChange.DropContext(ctx))

    assertEquals(2, receipt.removed.size)
    val change = recorder.last()
    assertEquals(2, change.resources.size)
    change.resources.forEach { rc ->
      assertEquals(ChangeOperation.UPDATED, rc.operation)
      assertEquals(setOf(ctx), rc.contexts, "only the dropped context is reported as touched")
      assertEquals(1, rc.removed.size, "only the ctx triple removed")
      assertTrue(rc.removed.contains(null, type, event, ctx))
      assertEquals(1, rc.after.size, "the otherCtx triple survives")
    }
  }

  @Test
  fun `dropping a large context reports each resource's removal`() {
    val subjects = 10_000
    val perSubject = 10
    val iris = (0 until subjects).map { Values.iri("https://example.org/bulk/$it") }
    // Loaded as the restart base is: straight into the store, past the journal and the listeners.
    rdfRepository.connection.use { conn ->
      conn.begin()
      iris.forEach { iri ->
        conn.add(iri, type, event, ctx)
        (1 until perSubject).forEach { i -> conn.add(iri, name, Values.literal("n$i"), ctx) }
      }
      conn.add(iris.first(), name, Values.literal("kept"), otherCtx)
      conn.commit()
    }

    val started = System.nanoTime()
    val receipt = repo.commitApplied(GraphChange.DropContext(ctx))
    val elapsedMillis = (System.nanoTime() - started) / 1_000_000
    println("Dropping a context of ${subjects * perSubject} statements over $subjects resources took $elapsedMillis ms")

    assertEquals(subjects * perSubject, receipt.removed.size)
    val resources = recorder.last().resources
    assertEquals(iris.map { URI(it.stringValue()) }.toSet(), resources.map { it.uri }.toSet())
    resources.forEach { rc ->
      assertEquals(perSubject, rc.removed.size, "${rc.uri} lost its statements in ctx alone")
      assertTrue(rc.removed.all { it.subject.stringValue() == rc.uri.toString() && it.context == ctx })
      assertTrue(rc.added.isEmpty())
      assertEquals(setOf(ctx), rc.contexts)
    }
    val (kept, deleted) = resources.partition { it.uri == URI(iris.first().stringValue()) }
    assertEquals(ChangeOperation.UPDATED, kept.single().operation, "its otherCtx statement survives")
    assertEquals(1, kept.single().after.size)
    assertTrue(deleted.all { it.operation == ChangeOperation.DELETED && it.after.isEmpty() })
    // On a laptop: 5.4 s while each resource filtered the whole delta, 0.4 s grouped once. The bound
    // leaves room for a slow CI machine and catches only a gross regression; the printed time is the
    // measurement.
    assertTrue(elapsedMillis < 10_000, "the drop took $elapsedMillis ms")
  }

  @Test
  fun `with no listener registered, a write is applied and no change set is built`() {
    val dispatcher = spyk(PodChangeDispatcher(emptySet()))
    val silentRepo = InMemoryPodRepository(
      podId = ObjectId().toPodId(),
      podName = "test-pod",
      rdfRepository = rdfRepository,
      podChangeDispatcher = dispatcher,
      journalWriter = mockk(),
      onDiscard = {},
    ).apply { loadedAt(0) }
    val iri = Values.iri("https://example.org/e-silent")

    assertTrue(silentRepo.commitApplied(GraphChange.Delta(ctx, added = listOf(statement(iri, type, event)), removed = emptyList())).changed)
    assertTrue(silentRepo.commitApplied(GraphChange.DropContext(ctx)).changed)

    rdfRepository.connection.use { conn ->
      assertFalse(conn.hasStatement(iri, null, null, false))
    }
    verify(exactly = 0) { dispatcher.dispatch(any()) }
  }

  @Test
  fun `dropping a context that holds nothing changes nothing`() {
    assertFalse(repo.commitApplied(GraphChange.DropContext(Values.iri("https://pods.test/ctx/empty"))).changed)
    assertTrue(recorder.received.isEmpty())
  }

  private var sequence = 0L

  /** What the journal writer does once the head moved: the store applies the record. */
  private fun InMemoryPodRepository.commitApplied(change: GraphChange): CommitReceipt {
    val net = net(change) ?: return CommitReceipt.unchanged()
    val record = ChangeRecord(podId, ++sequence, "write-$sequence", Instant.now(), StateHash.EMPTY, net)
    apply(record)
    return CommitReceipt(record.added, record.removed)
  }

  private fun statement(subject: IRI, predicate: IRI, value: Value): Statement =
    values.createStatement(subject, predicate, value)

  /** The statements without their context, to compare with the ones a delta was built from. */
  private fun Model.withoutContext(): Set<Statement> = mapTo(HashSet()) { values.createStatement(it.subject, it.predicate, it.`object`) }
}
