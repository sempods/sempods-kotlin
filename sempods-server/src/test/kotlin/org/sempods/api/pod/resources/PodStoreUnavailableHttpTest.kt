package org.sempods.api.pod.resources

import com.google.inject.Inject
import org.eclipse.rdf4j.repository.sail.SailRepository
import org.eclipse.rdf4j.sail.memory.MemoryStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.sempods.SempodsIntegrationTest
import org.sempods.SempodsModule
import org.sempods.SempodsTestSetup
import org.sempods.SempodsUriBuilder
import org.sempods.client.SempodsContent
import org.sempods.client.SempodsContextSelection
import org.sempods.client.SempodsGraphFormat
import org.sempods.client.SempodsPod
import org.sempods.client.SempodsReadOptions
import org.sempods.client.SempodsResponse
import org.sempods.client.SempodsStatusException
import org.sempods.client.SempodsWriteOptions
import org.sempods.commons.jaxrs.errors.ApiExceptionMapper
import org.sempods.commons.logging.CapturedLog
import org.sempods.controlplane.CreatePodResult
import org.sempods.pods.PodRepositoryCache
import org.sempods.pods.contexts.persist.PodContextsDao
import org.sempods.pods.mongo.persist.PodDao
import org.sempods.pods.mongo.persist.PodDbo
import org.sempods.pods.mongo.persist.RdfResourceBackupDao
import org.sempods.pods.store.PodGraphStoresTestImpl
import org.sempods.pods.store.spi.CommitReceipt
import org.sempods.pods.store.spi.GraphChange
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.pods.store.spi.PodGraphStores
import org.sempods.spec.PodRef
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What a pod answers while its store does not hold the state at the head of its journal: `503`, to
 * reads and writes alike. While the store is behind, the answer says when to try again; where the
 * store does not match the journal, it does not. Other pods answer as usual.
 */
class PodStoreUnavailableHttpTest : SempodsIntegrationTest() {

  @Inject
  private lateinit var podContextsDao: PodContextsDao

  @Inject
  private lateinit var podDao: PodDao

  @Inject
  private lateinit var rows: RdfResourceBackupDao

  @Inject
  private lateinit var podRepositoryCache: PodRepositoryCache

  /** A store of the deployment's own that keeps its statements, one for all its pods. */
  private val own = SailRepository(MemoryStore()).apply { init() }

  /** The pod whose store applies no record, as one whose disk is full. */
  @Volatile
  private var failing: String? = null

  private val name = "https://schema.org/name"

  @AfterEach
  fun close() {
    own.shutDown()
  }

  private fun SempodsTestSetup.answerWithOwnStore() = graphStores.answerWith(object : PodGraphStores {
    override fun forPod(pod: PodRef): PodGraphStore = PodGraphStoresTestImpl.storeOver(pod, own).let { store ->
      object : PodGraphStore by store {
        override fun apply(sequence: Long, change: GraphChange?): CommitReceipt? {
          check(pod.name != failing) { "the disk is full" }
          return store.apply(sequence, change)
        }
      }
    }
    override fun create(pod: PodRef) = Unit
    override fun drop(pod: PodRef) = PodGraphStoresTestImpl.storeOver(pod, own).clearPod()
  })

  /** A pod with a context an app may read and write. */
  private inner class App(val row: PodDbo, val pod: SempodsPod, val context: String) {
    val note = "${SempodsModule.config.apiBaseUrl}${row.name}/notes/n1"

    fun put(title: String): Int =
      pod.resources().put(note, SempodsGraphFormat.JSON_LD, content(note, title), SempodsWriteOptions.inContext(context)).status

    fun names(): List<String> =
      assertNotNull(pod.sparql().select("SELECT ?name WHERE { GRAPH ?g { <$note> <$name> ?name } }").body).column("name").map { it.value }

    /** One request of each kind that needs the store. */
    val requests: Map<String, () -> SempodsResponse<*>> = mapOf(
      "GET" to { pod.resources().getText(note) },
      "GET of a slot" to { pod.slots().getJson(note, name) },
      "SELECT" to { pod.sparql().select("SELECT * WHERE { GRAPH ?g { ?s ?p ?o } }") },
      "ASK" to { pod.sparql().ask("ASK { GRAPH ?g { ?s ?p ?o } }") },
      "CONSTRUCT" to { pod.sparql().graphText("CONSTRUCT { ?s ?p ?o } WHERE { GRAPH ?g { ?s ?p ?o } }", SempodsGraphFormat.N_QUADS) },
      "PUT" to { pod.resources().put(note, SempodsGraphFormat.JSON_LD, content(note, "Refused"), SempodsWriteOptions.inContext(context)) },
      "PATCH" to { pod.resources().patch(note, SempodsContent.of("""{"$name": "Refused"}"""), SempodsWriteOptions.inContext(context)) },
      "DELETE" to { pod.resources().delete(note, SempodsWriteOptions.inContext(context)) },
      "POST to a slot" to { pod.slots().add(note, name, value("Refused"), SempodsWriteOptions.inContext(context)) },
    )
  }

  private fun content(subject: String, title: String) = SempodsContent.of("""{"@id": "$subject", "$name": "$title"}""")

  private fun value(literal: String) = SempodsContent.of("""{"@value": "$literal"}""")

  private fun SempodsTestSetup.app(row: PodDbo = sempodsTestFactory.newPod()): App {
    val context = "${SempodsModule.config.apiBaseUrl}${row.name}/${SempodsUriBuilder.CONTEXT_PATH_PREFIX}notes"
    podContextsDao.create(podId = checkNotNull(row.id), contextUri = context, label = null, description = null, createdBy = "test")
    return App(row, podAs(row.name, bearer = mintScopedToken(row.name, listOf("$context#read", "$context#write"))), context)
  }

  /** Every request of [app] that needs the store answers `503`, and the answers' `Retry-After`. */
  private fun assertUnavailable(app: App): Set<String?> = app.requests.mapTo(HashSet()) { (request, send) ->
    val refused = assertFailsWith<SempodsStatusException>(request) { send() }
    assertEquals(503, refused.status, request)
    refused.headers["Retry-After"]
  }

  @Test
  fun `a write whose store cannot apply it succeeds, and the pod answers 503 with Retry-After until the store can`() = withSetup {
    answerWithOwnStore()
    val (app, other) = app() to app()
    assertEquals(201, app.put("Before"))
    assertEquals(201, other.put("Other"))
    failing = app.row.name

    assertEquals(200, app.put("After"), "the journal decided the write")

    val lines = CapturedLog.linesFrom(ApiExceptionMapper::class.java) {
      val retryAfter = assertUnavailable(app).single()
      assertTrue(assertNotNull(retryAfter).toInt() > 0, "OkHttp repeats a 503 with Retry-After 0 at once")
    }.filter { app.row.name in it }
    assertTrue(lines.isNotEmpty() && lines.all { "the store of pod ${app.row.id} cannot apply record 2: the disk is full" in it }, "$lines")
    assertEquals(200, app.pod.contexts().listText().status, "the registry needs no store")
    assertEquals(listOf("Other"), other.names())
    assertEquals(200, other.put("Other again"))

    failing = null
    assertEquals(200, app.pod.resources().getText(app.note).status)
    assertEquals(listOf("After"), app.names())
    assertEquals(200, app.put("Later"))
  }

  @Test
  fun `a slot write whose store cannot apply it echoes the tag the slot has afterwards`() = withSetup {
    answerWithOwnStore()
    val app = app()
    assertEquals(201, app.put("Before"))
    val slots = app.pod.slots()
    val inContext = SempodsWriteOptions.inContext(app.context)
    val writes = listOf(
      { slots.add(app.note, name, value("Added"), inContext) },
      { slots.put(app.note, name, SempodsContent.of("""[{"@value": "One"}, {"@value": "Two"}]"""), inContext) },
    )

    writes.forEach { write ->
      failing = app.row.name
      val written = write()
      failing = null

      assertTrue(written.status in 200..299, "status ${written.status}")
      val read = slots.getJson(app.note, name, SempodsReadOptions.of(SempodsContextSelection.of(app.context)))
      assertEquals(tag(read), tag(written))
    }
    assertEquals(setOf("One", "Two"), app.names().toSet())
  }

  /** The tag [answer] carries, without the suffix of a compressed one. */
  private fun tag(answer: SempodsResponse<*>) = assertNotNull(answer.headers["ETag"]).replace("--gzip", "")

  @Test
  fun `a pod's first write is not decided while its store cannot apply record 0`() = withSetup {
    answerWithOwnStore()
    val app = app()
    failing = app.row.name

    val refused = assertFailsWith<SempodsStatusException> { app.put("Refused") }

    assertEquals(503, refused.status)
    assertTrue(assertNotNull(refused.headers["Retry-After"]).toInt() > 0)
    assertUnavailable(app)
    failing = null
    assertEquals(201, app.put("First"), "nothing was there")
    assertEquals(listOf("First"), app.names())
  }

  @Test
  fun `a pod whose store does not match its journal answers 503 without Retry-After until it is repaired`() = withSetup {
    val (app, other) = app() to app()
    assertEquals(201, app.put("Kept"))
    assertEquals(201, other.put("Other"))
    val lost = rows.fetchAllByPod(app.row.id!!).single()
    rows.delete(app.row.id!!, URI(app.note), URI(app.context))
    restart(app)

    repeat(2) { assertEquals(setOf<String?>(null), assertUnavailable(app)) }
    assertEquals(200, app.pod.contexts().listText().status, "the registry needs no store")
    assertEquals(listOf("Other"), other.names())
    assertEquals(200, other.put("Other again"))

    rows.upsert(app.row.id!!, URI(app.note), URI(app.context), lost.nquads)
    restart(app)
    assertEquals(listOf("Kept"), app.names())
    assertEquals(200, app.put("Later"))
  }

  @Test
  fun `a pod whose store does not match its journal can be deleted, and created again`() = withSetup {
    val app = app()
    assertEquals(201, app.put("Kept"))
    rows.delete(app.row.id!!, URI(app.note), URI(app.context))
    restart(app)
    assertUnavailable(app)

    assertEquals(204, adminAs().deletePod(app.row.name).status)
    assertEquals(CreatePodResult.created, adminAs().createPod(app.row.name, "next-${app.row.name}@example.com").body)

    val again = app(assertNotNull(podDao.fetchByName(app.row.name)))
    assertEquals(emptyList(), again.names())
    assertEquals(201, again.put("New"))
    assertEquals(listOf("New"), again.names())
  }

  @Test
  fun `the answer names neither the pod's id nor what is wrong`() = withSetup {
    val app = app()
    assertEquals(201, app.put("Kept"))
    rows.delete(app.row.id!!, URI(app.note), URI(app.context))
    restart(app)

    val answer = assertFailsWith<SempodsStatusException> { app.pod.resources().getText(app.note) }

    val body = answer.bodyExcerpt
    assertTrue("pod.store.unavailable" in body, body)
    assertFalse(app.row.id.toString() in body || "STATE_MISMATCH" in body, body)
    assertNull(answer.headers["Retry-After"])
  }

  /** What a restart does to [app]'s in-memory store: the next request loads it again. */
  private fun restart(app: App) = podRepositoryCache.invalidate(app.row.name)
}
