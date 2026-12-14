package org.sempods.pods.mongo.persist

import com.google.inject.Inject
import com.mongodb.client.MongoDatabase
import org.sempods.commons.identity.WebIdUriDeriver
import org.sempods.SempodsIntegrationTest
import org.sempods.SempodsUriBuilder
import org.bson.Document
import org.bson.types.ObjectId
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.Date
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What [PodDao] stores and reads back.
 *
 * **The collection with the widest blast radius**: its `_id` is the `podId` every other collection
 * is keyed by, so a pod that stops resolving takes its contexts, grants, tokens and backups with it.
 *
 * Where a *legacy* shape matters, the fixture writes the document literally (see [legacyRow])
 * rather than arranging it through the DAO: on-disk shapes are worth stating.
 *
 * **A store of its own** ([SempodsIntegrationTest.ownStore]): `fetchAll()` has no pod scope to
 * narrow by, and the pod names here are fixed.
 */
class PodDaoTest : SempodsIntegrationTest() {

  @Inject
  private lateinit var db: MongoDatabase

  @Inject
  private lateinit var webIdUriDeriver: WebIdUriDeriver

  @Inject
  private lateinit var uriBuilder: SempodsUriBuilder

  private lateinit var podDao: PodDao

  /**
   * Derived rather than written out: [PodDao] rejects an owner that is not an email-based WebID at
   * the address this deployment mints them under, and that address is a configured value.
   */
  private val owner by lazy { webIdUriDeriver.deriveFromEmail("alice@example.org") }
  private val otherOwner by lazy { webIdUriDeriver.deriveFromEmail("bob@example.org") }

  private val collection = ownStore("pods")

  @BeforeEach
  fun setUpOwnCollection() {
    podDao = PodDao(db, webIdUriDeriver, collection)
  }


  @Test
  fun `a stored row reads back field for field`() {
    val alice = podDao.insert(name = "alice", owner = owner)
    podDao.setDisplayNameAndDescription("alice", displayName = "Alice's pod", description = "Notes and lists")
    podDao.updateLastModifiedAt("alice", LAST_MODIFIED)
    podDao.insert(name = "bobby", owner = owner)

    val read = assertNotNull(podDao.fetchByName("alice"))
    assertEquals(alice.id, read.id, "the podId every other collection is keyed by must survive")
    assertEquals("alice", read.name)
    assertEquals(owner, read.owner)
    assertEquals("Alice's pod", read.displayName)
    assertEquals(LAST_MODIFIED, read.lastModifiedAt)
    assertNull(read.resourceRowCount, "the journal's hash replaced the count, so a new pod has none")
    assertEquals("Notes and lists", read.description)

    assertEquals(read, podDao.fetchById(assertNotNull(alice.id)), "both lookups answer the same row")
    assertNull(podDao.fetchByName("nobody"))
    assertNull(podDao.fetchById(ObjectId()))

    // A pod that never carried a label: absent on the wire, `null` in the row, and not `""`.
    assertNull(assertNotNull(podDao.fetchByName("bobby")).displayName)
    assertNull(assertNotNull(podDao.fetchByName("bobby")).description)

    assertEquals(setOf("alice", "bobby"), podDao.fetchAll().map { it.name }.toSet())
  }

  @Test
  fun `a row whose label was never written reads back as null`() {
    // The shape most rows on disk have: `displayName` absent rather than empty. Written as a
    // document so the absence is stated rather than arranged.
    val id = legacyRow(name = "alice")

    val read = assertNotNull(podDao.fetchByName("alice"))
    assertEquals(id, read.id)
    assertNull(read.displayName)
    assertNull(read.description, "a row from before the field has no description, and nothing migrates it")
    assertEquals(LAST_MODIFIED, read.lastModifiedAt)
    // Absent, and read back as "unknown" rather than as zero: a row written before the count
    // existed says nothing about how many resource rows the pod has, and `0` would claim it does.
    assertNull(read.resourceRowCount)
  }

  @Test
  fun `the projected read answers the same instant as the full one`() {
    // `PodMetaEndpoint` answers a conditional GET from this field alone. The projection is the one
    // place a document arrives incomplete, so it reads the value directly rather than through the
    // row mapper — which would trip over every field the projection left out.
    legacyRow(name = "alice")

    assertEquals(LAST_MODIFIED, podDao.fetchLastModifiedAt("alice"))
    assertEquals(podDao.fetchByName("alice")?.lastModifiedAt, podDao.fetchLastModifiedAt("alice"))
    assertNull(podDao.fetchLastModifiedAt("nobody"))
  }

  @Test
  fun `the updates land in place rather than adding a row`() {
    // All three are single-field `$set` updates, and all three run `updateOne`.
    val id = legacyRow(name = "alice")

    podDao.setOwner(id, otherOwner)
    podDao.setDisplayNameAndDescription("alice", displayName = "Alice's pod")
    podDao.updateLastModifiedAt("alice", LAST_MODIFIED.plusSeconds(60))

    val read = assertNotNull(podDao.fetchByName("alice"))
    assertEquals(id, read.id, "an update in place, not a second row")
    assertEquals(otherOwner, read.owner)
    assertEquals("Alice's pod", read.displayName)
    assertEquals(LAST_MODIFIED.plusSeconds(60), read.lastModifiedAt)
    assertEquals(1, podDao.fetchAll().size)

    // Clearing is a written empty string, not a removed field — the state the metadata endpoint
    // renders as "no label" without falling back to the one it had before.
    podDao.setDisplayNameAndDescription("alice", displayName = "")
    assertEquals("", assertNotNull(podDao.fetchByName("alice")).displayName)
  }

  @Test
  fun `the display name and the description are set together or alone, and the row comes back`() {
    val id = legacyRow(name = "alice")

    val both = assertNotNull(podDao.setDisplayNameAndDescription("alice", displayName = "Alice's pod", description = "Notes"))
    assertEquals("Alice's pod" to "Notes", both.displayName to both.description)

    // A null argument keeps what is stored.
    val renamed = assertNotNull(podDao.setDisplayNameAndDescription("alice", displayName = "Journal"))
    assertEquals("Journal" to "Notes", renamed.displayName to renamed.description)
    val cleared = assertNotNull(podDao.setDisplayNameAndDescription("alice", description = ""))
    assertEquals("Journal" to "", cleared.displayName to cleared.description)
    assertEquals(cleared, podDao.fetchById(id), "the answer is the row as stored")

    assertNull(podDao.setDisplayNameAndDescription("nobody", displayName = "Nobody's"), "no row, nothing set")
    assertFailsWith<IllegalArgumentException> { podDao.setDisplayNameAndDescription("alice") }
  }

  @Test
  fun `the texts are set only while the stored owner is one of those named`() {
    legacyRow(name = "alice")

    assertNull(podDao.setDisplayNameAndDescription("alice", owners = listOf(otherOwner), displayName = "Bob's"))
    assertNull(assertNotNull(podDao.fetchByName("alice")).displayName, "another owner's update sets nothing")

    val set = assertNotNull(podDao.setDisplayNameAndDescription("alice", owners = listOf(otherOwner, owner), displayName = "Alice's pod"))
    assertEquals("Alice's pod", set.displayName)
  }

  @Test
  fun `a cleared display name reaches the pod's ref as none`() {
    podDao.insert(name = "alice", owner = owner)
    podDao.setDisplayNameAndDescription("alice", displayName = "")

    // Stored as `""`, and handed to the seams as no label, as the metadata publishes none.
    val row = assertNotNull(podDao.fetchByName("alice"))
    assertEquals("", row.displayName)
    assertNull(row.toRef(uriBuilder).displayName)

    podDao.setDisplayNameAndDescription("alice", displayName = "Alice's pod")
    assertEquals("Alice's pod", assertNotNull(podDao.fetchByName("alice")).toRef(uriBuilder).displayName)
  }

  @Test
  fun `delete removes exactly the pod it names`() {
    val alice = podDao.insert(name = "alice", owner = owner)
    podDao.insert(name = "bobby", owner = owner)

    assertTrue(podDao.delete(checkNotNull(alice.id)))
    assertFalse(podDao.delete(checkNotNull(alice.id)), "already gone is `false`, not an error")
    assertNull(podDao.fetchByName("alice"))
    assertEquals(listOf("bobby"), podDao.fetchAll().map { it.name })
  }

  @Test
  fun `delete leaves a pod created again under the same name`() {
    val first = podDao.insert(name = "alice", owner = owner)
    assertTrue(podDao.delete(checkNotNull(first.id)))
    val second = podDao.insert(name = "alice", owner = otherOwner)

    assertFalse(podDao.delete(checkNotNull(first.id)), "the id names the first pod, which is gone")
    assertEquals(second.id, podDao.fetchByName("alice")?.id)
  }

  /**
   * A row exactly as it sits on disk — `displayName` absent, which is the shape most rows have —
   * returning the `_id` it was stored under.
   *
   * `lastModifiedAt` is a BSON date, which is millisecond precision — there is nowhere to put the
   * nanoseconds, which is why [LAST_MODIFIED] has none.
   */
  private fun legacyRow(name: String): ObjectId {
    val id = ObjectId()
    db.getCollection(collection).insertOne(
      Document()
        .append(PodDboFields.id, id)
        .append(PodDboFields.name, name)
        .append(PodDboFields.owner, owner)
        .append(PodDboFields.lastModifiedAt, Date.from(LAST_MODIFIED)),
    )
    return id
  }

  private companion object {

    /** Millisecond-precise on purpose: BSON has nowhere to put the nanoseconds. */
    val LAST_MODIFIED: Instant = Instant.parse("2026-08-16T00:00:00Z")
  }
}
