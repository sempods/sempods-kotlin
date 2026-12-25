package org.sempods.pods.store.impls.lmdb

import com.google.inject.Guice
import com.google.inject.Injector
import com.google.inject.Module
import com.google.inject.Provides
import com.google.inject.Singleton
import com.google.inject.util.Modules
import com.mongodb.client.MongoClient
import okhttp3.OkHttpClient
import org.eclipse.jetty.server.Server
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import org.sempods.SempodsModule
import org.sempods.admin.AdminAuthorizer
import org.sempods.admin.StaticCredentialAdminAuthorizer
import org.sempods.auth.core.SecretCipher
import org.sempods.client.SempodsContent
import org.sempods.client.SempodsContextSelection
import org.sempods.client.SempodsGraphFormat
import org.sempods.client.SempodsOkHttp
import org.sempods.client.SempodsPod
import org.sempods.client.SempodsPodBase
import org.sempods.client.SempodsPodTokens
import org.sempods.client.SempodsReadOptions
import org.sempods.client.SempodsRequestAuth
import org.sempods.client.SempodsResponse
import org.sempods.client.SempodsSession
import org.sempods.client.SempodsStatusException
import org.sempods.client.SempodsWriteOptions
import org.sempods.commons.guice.BaseModule
import org.sempods.commons.lifecycle.ServiceLifecycle
import org.sempods.commons.lifecycle.StopStage
import org.sempods.contexts.ContextManagementModule
import org.sempods.controlplane.CreatePodResult
import org.sempods.controlplane.SempodsControlPlaneClient
import org.sempods.pods.store.impls.lmdb.LmdbGraphStoreConfig.Partition
import org.sempods.pods.store.spi.CommitReceipt
import org.sempods.pods.store.spi.GraphChange
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.pods.store.spi.PodGraphStores
import org.sempods.spec.PodRef
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.copyToRecursively
import kotlin.io.path.deleteRecursively
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A pod server composed as a deployment composes it, with [LmdbGraphStoreModule] as its graph
 * store, driven over HTTP: the host creates and deletes pods with its admin credential, and an
 * application provisioned for the pod reads and writes it with its own. Each test stops the server
 * and starts a new one on the same data directory and database, as a restart does.
 */
// Every server listens on the module's one test port, so the methods take turns.
@ResourceLock("sempods-graph-store-sail-lmdb:port")
class LmdbGraphStoreEndToEndTest {

  private val data = Files.createTempDirectory("lmdb-graph-store-e2e")
  private val copies = Files.createTempDirectory("lmdb-graph-store-e2e-copies")
  private val http: OkHttpClient = SempodsOkHttp.install(OkHttpClient.Builder()).build()
  private val root = SempodsModule.config.apiBaseUrl
  private val admin = SempodsControlPlaneClient(SempodsSession(SempodsPodBase.of(root), SempodsRequestAuth.bearer(ADMIN_SECRET)), http)

  /** The partition of the servers [start] starts. */
  private var partition = Partition.PER_POD

  /** Set, the next apply of any pod's store fails before it reaches the store. */
  private val failNextApply = AtomicBoolean(false)

  private var running: Running? = null

  @OptIn(ExperimentalPathApi::class)
  @AfterEach
  fun stop() {
    running?.stop()
    data.deleteRecursively()
    copies.deleteRecursively()
  }

  @Test
  fun `a pod written through the server reads the same after a restart on the same directory`() {
    start()
    val app = newPodWithApp()
    val notes = app.context("notes")
    val event = app.resource("notes/event")
    assertEquals(201, app.pod.contexts().create(notes).status)
    assertEquals(201, app.pod.resources().put(event, JSON_LD, content(event, name = "Planned"), SempodsWriteOptions.inContext(notes)).status)
    assertEquals(204, app.pod.resources().patch(event, SempodsContent.of("""{"$NAME": "Held"}"""), SempodsWriteOptions.inContext(notes)).status)
    assertEquals(listOf("Held"), app.names(event))

    restart()
    val again = app.signedInAgain()

    assertEquals(listOf("Held"), again.names(event))
    assertEquals(204, again.pod.contexts().delete(notes).status)
    assertEquals(emptyList(), again.names(event))
    assertEquals(204, admin.deletePod(app.podName).status)
    assertFalse(Files.exists(data.resolve("pods").resolve(app.podName)), "deleting the pod deletes its store")
  }

  @Test
  fun `a write decided before a crash, and not applied, is applied once by the restart`() {
    start()
    val app = newPodWithApp()
    val notes = app.context("notes")
    val event = app.resource("notes/event")
    assertEquals(201, app.pod.contexts().create(notes).status)
    assertEquals(201, app.pod.resources().put(event, JSON_LD, content(event, name = "Before"), SempodsWriteOptions.inContext(notes)).status)

    failNextApply.set(true)
    val decided = app.pod.resources().put(event, JSON_LD, content(event, name = "After"), SempodsWriteOptions.inContext(notes))
    assertTrue(decided.status in setOf(200, 204), "the head moved, so the write happened: ${decided.status}")
    running!!.stop()
    val behind = assertNotNull(appliedOf(app.podRef()))

    start()
    assertEquals(listOf("After"), app.signedInAgain().names(event))
    running!!.stop()
    assertEquals(behind + 1, appliedOf(app.podRef()), "the restart applied the one record the store was behind")
  }

  /** What happened to a pod after its data directory was copied, and what recovery finds once the copy is back. */
  enum class SinceTheCopy {
    /** The name went to another owner, who wrote nothing: `INCONSISTENT_HEAD`. */
    NEW_OWNER,

    /** The name went to another owner, who wrote as often as the earlier pod: `STATE_MISMATCH`. */
    NEW_OWNER_WROTE,

    /** The same pod went on: `GAP`. */
    WROTE_ON,
  }

  @ParameterizedTest
  @MethodSource("putBackCases")
  fun `a pod whose data directory was put back from an earlier copy answers 503, and nothing of the copy`(
    partition: Partition,
    since: SinceTheCopy,
  ) {
    this.partition = partition
    start()
    val other = newPodWithApp().also { it.write("Other") }
    val earlier = newPodWithApp().also { it.write("Of the copy") }
    running!!.stop()
    copy(from = data, to = copies.resolve("earlier"))
    start()
    val app = when (since) {
      SinceTheCopy.NEW_OWNER -> earlier.givenToAnotherOwner()
      SinceTheCopy.NEW_OWNER_WROTE -> earlier.givenToAnotherOwner().also { it.write("Of the new owner") }
      SinceTheCopy.WROTE_ON -> earlier.signedInAgain().also { it.write("Second"); it.write("Third") }
    }
    val names = app.names(app.note)
    running!!.stop()
    copy(from = data, to = copies.resolve("latest"))

    copy(from = copies.resolve("earlier"), to = data)
    start()
    val offline = app.signedInAgain()
    repeat(2) { offline.assertRefusesEveryRequest() }
    assertEquals(listOf("Other"), other.signedInAgain().let { it.names(it.note) }, "another pod answers as usual")
    running!!.stop()

    copy(from = copies.resolve("latest"), to = data)
    start()
    val repaired = app.signedInAgain()
    assertEquals(names, repaired.names(repaired.note), "the pod answers again once its store is back")
    repaired.write("After the repair")
  }

  @ParameterizedTest
  @EnumSource(Partition::class)
  fun `a pod whose store does not match its journal can be deleted, and created again`(partition: Partition) {
    this.partition = partition
    start()
    val earlier = newPodWithApp().also { it.write("Of the copy") }
    running!!.stop()
    copy(from = data, to = copies.resolve("earlier"))
    start()
    earlier.signedInAgain().also { it.write("Second"); it.write("Third") }
    running!!.stop()
    copy(from = copies.resolve("earlier"), to = data)
    start()
    earlier.signedInAgain().assertRefusesEveryRequest()

    val next = earlier.givenToAnotherOwner()

    assertEquals(emptyList(), next.names(next.note))
    next.write("Of the new owner")
    assertEquals(listOf("Of the new owner"), next.names(next.note))
  }

  @Test
  fun `a slot write echoes the tag of the value as the store holds it`() {
    start()
    val app = newPodWithApp().also { it.write("Planned") }
    val colour = "https://schema.org/color"

    val written = app.pod.slots()
      .add(app.note, colour, SempodsContent.of("""{"@value": "Red", "@language": "en-GB"}"""), SempodsWriteOptions.inContext(app.context("notes")))

    val read = app.pod.slots().getJson(app.note, colour, SempodsReadOptions.of(SempodsContextSelection.of(app.context("notes"))))
    assertTrue("en-gb" in assertNotNull(read.body), "the store holds the tag in lower case: ${read.body}")
    assertEquals(tag(read), tag(written))
  }

  /** The tag [answer] carries, without the suffix of a compressed one. */
  private fun tag(answer: SempodsResponse<*>) = assertNotNull(answer.headers["ETag"]).replace("--gzip", "")

  /** Replaces [to] with a copy of [from], while no server holds either. */
  @OptIn(ExperimentalPathApi::class)
  private fun copy(from: Path, to: Path) {
    to.deleteRecursively()
    from.copyToRecursively(to, followLinks = false, overwrite = false)
  }

  /** A pod and an application provisioned for it, signed in. */
  private fun newPodWithApp(podName: String = "e2e-${UUID.randomUUID().toString().take(8)}", owner: String = "owner"): App {
    assertEquals(CreatePodResult.created, admin.createPod(podName, "$owner-$podName@example.com").body)
    val provisioned = assertNotNull(admin.provisionServiceClient(podName, "notes-app", null, null).body)
    return App(podName, provisioned.clientId, assertNotNull(provisioned.secret), provisioned.contextRoot)
  }

  private inner class App(val podName: String, val clientId: String, val secret: String, val contextRoot: URI) {

    val base: SempodsPodBase = SempodsPodBase.of("$root$podName/")

    val pod: SempodsPod = signIn()

    private fun signIn(): SempodsPod {
      val credentials = SempodsSession(base, SempodsRequestAuth.clientSecretBasic(clientId, secret))
      val token = assertNotNull(SempodsPodTokens(credentials, http).clientCredentials().body).accessToken
      return SempodsPod(SempodsSession(base, SempodsRequestAuth.bearer(token)), http)
    }

    /** A new token: the old one was issued by a server that stopped. */
    fun signedInAgain() = App(podName, clientId, secret, contextRoot)

    /**
     * The pod under this name after it was deleted and created for another owner, with an application
     * and the context `notes` of its own.
     */
    fun givenToAnotherOwner(): App {
      assertEquals(204, admin.deletePod(podName).status)
      return newPodWithApp(podName, owner = "next").also { it.pod.contexts().create(it.context("notes")) }
    }

    val note = resource("notes/note")

    /** Writes [name] as the [note]'s only name. */
    fun write(name: String) {
      pod.contexts().create(context("notes"))
      val written = pod.resources().put(note, JSON_LD, content(note, name), SempodsWriteOptions.inContext(context("notes")))
      assertTrue(written.status in 200..204, "status ${written.status}")
    }

    /** Reads, a query and a write answer `503`, without a time to try again and without a statement. */
    fun assertRefusesEveryRequest() {
      val requests = listOf<() -> Any>(
        { pod.resources().getText(note) },
        { pod.sparql().select("SELECT * WHERE { GRAPH ?g { ?s ?p ?o } }") },
        { pod.resources().put(note, JSON_LD, content(note, "Refused"), SempodsWriteOptions.inContext(context("notes"))) },
      )
      requests.forEach { send ->
        val refused = assertFailsWith<SempodsStatusException> { send() }
        assertEquals(503, refused.status, refused.bodyExcerpt)
        assertNull(refused.headers["Retry-After"], "waiting does not help")
        assertFalse("Of the copy" in refused.bodyExcerpt, refused.bodyExcerpt)
      }
    }

    fun context(local: String) = "$contextRoot/$local"

    fun resource(path: String) = "$root$podName/$path"

    fun podRef() = PodRef(uri = URI("$root$podName"), name = podName, owner = "")

    /** The names [subject] has, as a SPARQL read finds them. */
    fun names(subject: String): List<String> =
      assertNotNull(pod.sparql().select("SELECT ?name WHERE { GRAPH ?g { <$subject> <$NAME> ?name } }").body)
        .column("name").map { it.value }
  }

  private fun content(subject: String, name: String) = SempodsContent.of("""{"@id": "$subject", "$NAME": "$name"}""")

  /** The sequence [pod]'s store applied, read from its directory while no server holds it. */
  private fun appliedOf(pod: PodRef): Long? = storesIn(LmdbGraphStoreConfig(data)).use { it.forPod(pod)?.applied() }

  private fun start() {
    check(running == null) { "a server is running" }
    running = Running()
  }

  private fun restart() {
    running!!.stop()
    start()
  }

  /** What a deployment composes: the pod server, context management, and this module as its graph store. */
  private fun composition(): Module {
    // doc-example:start install
    val config = LmdbGraphStoreConfig(dataDirectory = data, partition = Partition.PER_POD)
    val composition = Modules.override(SempodsModule(), ContextManagementModule).with(LmdbGraphStoreModule(config))
    // doc-example:end install
    if (partition == Partition.PER_POD) return composition
    return Modules.override(composition).with(LmdbGraphStoreModule(config.copy(partition = partition)))
  }

  /** The server, started as the sempods deployment starts it, and stopped through its lifecycle. */
  private inner class Running {

    private val injector: Injector = Guice.createInjector(Modules.override(composition()).with(TestHost()))

    private val lifecycle = injector.getInstance(ServiceLifecycle::class.java)

    init {
      val server = injector.getInstance(Server::class.java)
      server.stopAtShutdown = false
      lifecycle.onStop(StopStage.REQUESTS, "jetty") { server.stop() }
      val mongo = injector.getInstance(MongoClient::class.java)
      lifecycle.onStop(StopStage.RESOURCES, "mongodb client") { mongo.close() }
    }

    fun stop() {
      // Before the server stops, which waits for them. One kept alive would also carry the next
      // request to the server that is gone.
      http.connectionPool.evictAll()
      lifecycle.stop(Duration.ofSeconds(25))
      running = null
    }
  }

  /**
   * What the test host sets that a deployment takes from its environment: the admin credential and
   * the key for stored secrets. Its stores fail the next apply when the test says so.
   */
  private inner class TestHost : BaseModule() {

    override fun configure() {
      bind<AdminAuthorizer>().toInstance(StaticCredentialAdminAuthorizer(mapOf("e2e-admin" to ADMIN_SECRET)))
      bind<SecretCipher>().toInstance(SecretCipher(ByteArray(SecretCipher.KEY_BYTES) { (it + 1).toByte() }))
    }

    @Provides
    @Singleton
    fun stores(lmdb: LmdbGraphStores): PodGraphStores = object : PodGraphStores by lmdb {
      override fun forPod(pod: PodRef): PodGraphStore? = lmdb.forPod(pod)?.let { store ->
        object : PodGraphStore by store {
          override fun apply(sequence: Long, change: GraphChange?): CommitReceipt? {
            check(!failNextApply.compareAndSet(true, false)) { "the store stopped before it committed record $sequence" }
            return store.apply(sequence, change)
          }
        }
      }
    }
  }

  companion object {
    @JvmStatic
    fun putBackCases(): List<Arguments> =
      Partition.entries.flatMap { partition -> SinceTheCopy.entries.map { Arguments.of(partition, it) } }

    private const val ADMIN_SECRET = "e2e-admin-secret"
    private const val NAME = "https://schema.org/name"
    private val JSON_LD = SempodsGraphFormat.JSON_LD
  }
}
