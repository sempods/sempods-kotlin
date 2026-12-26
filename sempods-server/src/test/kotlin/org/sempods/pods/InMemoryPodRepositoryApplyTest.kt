package org.sempods.pods

import org.bson.types.ObjectId
import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Model
import org.eclipse.rdf4j.model.Statement
import org.eclipse.rdf4j.model.Value
import org.eclipse.rdf4j.model.impl.LinkedHashModel
import org.eclipse.rdf4j.model.impl.SimpleValueFactory
import org.eclipse.rdf4j.model.util.Values
import org.eclipse.rdf4j.model.vocabulary.RDF
import org.eclipse.rdf4j.repository.sail.SailRepository
import org.eclipse.rdf4j.sail.memory.MemoryStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.sempods.pods.journal.ChangeRecord
import org.sempods.pods.journal.StateHash
import org.sempods.pods.mongo.persist.toPodId
import org.sempods.pods.store.spi.CommitReceipt
import org.sempods.pods.store.spi.GraphChange
import io.mockk.mockk
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Docker-free unit test of what applying a record does to the in-memory store: drives
 * [InMemoryPodRepository] against a real [MemoryStore], nets each change and applies it as the
 * journal writer does once the head moved, and asserts the receipt and the store's statements.
 */
class InMemoryPodRepositoryApplyTest {

  private val values = SimpleValueFactory.getInstance()
  private val type = RDF.TYPE
  private val event = Values.iri("https://schema.org/Event")
  private val name = Values.iri("https://schema.org/name")
  private val ctx = Values.iri("https://pods.test/ctx/main")
  private val otherCtx = Values.iri("https://pods.test/ctx/other")

  private lateinit var repo: InMemoryPodRepository
  private lateinit var rdfRepository: SailRepository

  @BeforeEach
  fun setUp() {
    rdfRepository = SailRepository(MemoryStore())
    rdfRepository.init()
    repo = InMemoryPodRepository(
      podId = ObjectId().toPodId(),
      podName = "test-pod",
      rdfRepository = rdfRepository,
      journalWriter = mockk(),
      onDiscard = {},
    ).apply { loadedAt(0) }
  }

  @AfterEach
  fun tearDown() {
    rdfRepository.shutDown()
  }

  @Test
  fun `an update's receipt holds only what changed`() {
    val iri = Values.iri("https://example.org/e1")
    val typed = statement(iri, type, event)
    val nameA = statement(iri, name, Values.literal("A"))
    val nameB = statement(iri, name, Values.literal("B"))

    val created = repo.commitApplied(GraphChange.Delta(ctx, added = listOf(typed, nameA), removed = emptyList()))

    assertEquals(setOf(typed, nameA), created.added.withoutContext())
    assertTrue(created.removed.isEmpty())

    val updated = repo.commitApplied(GraphChange.Delta(ctx, added = listOf(typed, nameB), removed = listOf(nameA)))

    assertEquals(setOf(nameB), updated.added.withoutContext(), "the type was held already")
    assertEquals(setOf(nameA), updated.removed.withoutContext())
    assertEquals(setOf(typed, nameB), repo.statementsOf(iri, ctx).withoutContext())
  }

  @Test
  fun `the receipt is net against the store, and a delta that changes nothing is no change`() {
    val iri = Values.iri("https://example.org/e-net")
    val typed = statement(iri, type, event)
    val nameA = statement(iri, name, Values.literal("A"))
    repo.commitApplied(GraphChange.Delta(ctx, added = listOf(typed), removed = emptyList()))

    val receipt = repo.commitApplied(GraphChange.Delta(ctx, added = listOf(typed, nameA), removed = listOf(statement(iri, name, Values.literal("never held")))))

    assertEquals(setOf(nameA), receipt.added.withoutContext(), "the type was held already")
    assertTrue(receipt.removed.isEmpty(), "a statement that was not held is not removed")
    val appliedBefore = repo.sequence

    val again = repo.commitApplied(GraphChange.Delta(ctx, added = listOf(typed, nameA), removed = emptyList()))

    assertFalse(again.changed)
    assertEquals(appliedBefore, repo.sequence, "an unchanged commit makes no record")
  }

  @Test
  fun `removing a resource's last statements leaves nothing of it`() {
    val iri = Values.iri("https://example.org/e2")
    val typed = statement(iri, type, event)
    repo.commitApplied(GraphChange.Delta(ctx, added = listOf(typed), removed = emptyList()))

    val receipt = repo.commitApplied(GraphChange.Delta(ctx, added = emptyList(), removed = listOf(typed)))

    assertEquals(setOf(typed), receipt.removed.withoutContext())
    assertTrue(receipt.added.isEmpty())
    rdfRepository.connection.use { conn ->
      assertFalse(conn.hasStatement(iri, null, null, false))
    }
  }

  @Test
  fun `dropping a context removes its statements alone`() {
    val iri1 = Values.iri("https://example.org/e4")
    val iri2 = Values.iri("https://example.org/e5")
    listOf(iri1, iri2).forEachIndexed { i, iri ->
      repo.commitApplied(GraphChange.Delta(ctx, added = listOf(statement(iri, type, event)), removed = emptyList()))
      repo.commitApplied(GraphChange.Delta(otherCtx, added = listOf(statement(iri, name, Values.literal("kept-$i"))), removed = emptyList()))
    }

    val receipt = repo.commitApplied(GraphChange.DropContext(ctx))

    assertEquals(2, receipt.removed.size)
    assertTrue(receipt.removed.all { it.context == ctx && it.predicate == type })
    listOf(iri1, iri2).forEach { iri ->
      assertTrue(repo.statementsOf(iri, ctx).isEmpty())
      assertEquals(1, repo.statementsOf(iri, otherCtx).size, "the otherCtx statement of $iri survives")
    }
  }

  @Test
  fun `dropping a context that holds nothing changes nothing`() {
    assertFalse(repo.commitApplied(GraphChange.DropContext(Values.iri("https://pods.test/ctx/empty"))).changed)
  }

  @Test
  fun `a removal whose record names other quads than the context holds fails and changes nothing`() {
    val iri = Values.iri("https://example.org/e6")
    val typed = statement(iri, type, event)
    val named = statement(iri, name, Values.literal("held"))
    repo.commitApplied(GraphChange.Delta(ctx, added = listOf(typed, named), removed = emptyList()))
    val inContext = { st: Statement -> values.createStatement(st.subject, st.predicate, st.`object`, ctx) }

    val fewer = LinkedHashModel(listOf(inContext(typed)))
    val other = LinkedHashModel(listOf(inContext(typed), inContext(statement(iri, name, Values.literal("never held")))))
    listOf(fewer, other).forEach { removed ->
      val record = ChangeRecord(repo.podId, repo.sequence + 1, "write-bad", Instant.now(), StateHash.EMPTY, ChangeRecord.Change.ContextRemoved(ctx, removed))

      assertFailsWith<IllegalStateException> { repo.applyRecord(record, live = true) }

      assertEquals(setOf(typed, named), repo.statementsOf(iri, ctx).withoutContext(), "the context is as it was")
    }
  }

  /** What the journal writer does once the head moved: the store applies the record. */
  private fun InMemoryPodRepository.commitApplied(change: GraphChange): CommitReceipt {
    val net = changeOf(change) ?: return CommitReceipt.unchanged()
    val record = ChangeRecord(podId, sequence + 1, "write-${sequence + 1}", Instant.now(), StateHash.EMPTY, net)
    applyRecord(record, live = true)
    return CommitReceipt(record.added, record.removed)
  }

  private fun statement(subject: IRI, predicate: IRI, value: Value): Statement =
    values.createStatement(subject, predicate, value)

  /** The statements without their context, to compare with the ones a delta was built from. */
  private fun Model.withoutContext(): Set<Statement> = mapTo(HashSet()) { values.createStatement(it.subject, it.predicate, it.`object`) }
}
