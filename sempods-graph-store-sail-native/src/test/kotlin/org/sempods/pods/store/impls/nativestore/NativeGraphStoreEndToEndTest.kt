package org.sempods.pods.store.impls.nativestore

import com.google.inject.Guice
import com.google.inject.Injector
import com.google.inject.Module
import com.google.inject.Provides
import com.google.inject.Singleton
import com.google.inject.util.Modules
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Filters
import okhttp3.OkHttpClient
import org.eclipse.jetty.server.Server
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.sempods.SempodsModule
import org.sempods.admin.AdminAuthorizer
import org.sempods.admin.StaticCredentialAdminAuthorizer
import org.sempods.auth.core.SecretCipher
import org.sempods.client.SempodsContent
import org.sempods.client.SempodsGraphFormat
import org.sempods.client.SempodsOkHttp
import org.sempods.client.SempodsPod
import org.sempods.client.SempodsPodBase
import org.sempods.client.SempodsPodTokens
import org.sempods.client.SempodsRequestAuth
import org.sempods.client.SempodsSession
import org.sempods.client.SempodsWriteOptions
import org.sempods.commons.guice.BaseModule
import org.sempods.commons.lifecycle.ServiceLifecycle
import org.sempods.commons.lifecycle.StopAction
import org.sempods.commons.lifecycle.StopStage
import org.sempods.contexts.ContextManagementModule
import org.sempods.controlplane.CreatePodResult
import org.sempods.controlplane.SempodsControlPlaneClient
import org.sempods.pods.store.impls.nativestore.NativeGraphStoreConfig.Partition
import org.sempods.pods.store.spi.CommitReceipt
import org.sempods.pods.store.spi.GraphChange
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.pods.store.spi.PodGraphStores
import org.sempods.spec.PodRef
import java.net.URI
import java.nio.file.Files
import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A pod server composed as a deployment composes it, with [NativeGraphStoreModule] as its graph
 * store, driven over HTTP: the host creates and deletes pods with its admin credential, and an
 * application provisioned for the pod reads and writes it with its own. Each test stops the server
 * and starts a new one on the same data directory and database, as a restart does.
 */
// Every server listens on the module's one test port, so the methods take turns.
@ResourceLock("sempods-graph-store-sail-native:port")
class NativeGraphStoreEndToEndTest {

  private val data = Files.createTempDirectory("native-graph-store-e2e")
  private val config = NativeGraphStoreConfig(data)
  private val http: OkHttpClient = SempodsOkHttp.install(OkHttpClient.Builder()).build()
  private val root = SempodsModule.config.apiBaseUrl
  private val admin = SempodsControlPlaneClient(SempodsSession(SempodsPodBase.of(root), SempodsRequestAuth.bearer(ADMIN_SECRET)), http)

  /** Set, the next apply of any pod's store fails before it reaches the store. */
  private val failNextApply = AtomicBoolean(false)

  private var running: Running? = null

  @OptIn(ExperimentalPathApi::class)
  @AfterEach
  fun stop() {
    running?.stop()
    data.deleteRecursively()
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
    val head = headOf(app.podName)
    running!!.stop()
    assertEquals(head - 1, appliedOf(app.podRef()), "the store stopped one record behind the head")

    start()
    assertEquals(listOf("After"), app.signedInAgain().names(event))
    running!!.stop()
    assertEquals(head, appliedOf(app.podRef()), "the restart applied the record")

    start()
    assertEquals(listOf("After"), app.signedInAgain().names(event))
    running!!.stop()
    assertEquals(head, appliedOf(app.podRef()), "a second restart finds the store at the head")
  }

  /** A pod and an application provisioned for it, signed in. */
  private fun newPodWithApp(): App {
    val podName = "e2e-${UUID.randomUUID().toString().take(8)}"
    assertEquals(CreatePodResult.created, admin.createPod(podName, "owner-$podName@example.com").body)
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

    fun context(local: String) = "$contextRoot/$local"

    fun resource(path: String) = "$root$podName/$path"

    fun podRef() = PodRef(uri = URI("$root$podName"), name = podName, owner = "")

    /** The names [subject] has, as a SPARQL read finds them. */
    fun names(subject: String): List<String> =
      assertNotNull(pod.sparql().select("SELECT ?name WHERE { GRAPH ?g { <$subject> <$NAME> ?name } }").body)
        .column("name").map { it.value }
  }

  private fun content(subject: String, name: String) = SempodsContent.of("""{"@id": "$subject", "$NAME": "$name"}""")

  /** The sequence [podName]'s journal decided last (`write-through.md` §"The journal"). */
  private fun headOf(podName: String): Long {
    val db = running!!.injector.getInstance(MongoDatabase::class.java)
    val podId = assertNotNull(db.getCollection("pods").find(Filters.eq("name", podName)).first())["_id"]
    return (assertNotNull(db.getCollection("journal.heads").find(Filters.eq("_id", podId)).first())["sequence"] as Number).toLong()
  }

  /** The sequence [pod]'s store applied, read from its directory while no server holds it. */
  private fun appliedOf(pod: PodRef): Long? = NativeGraphStores(config).use { it.forPod(pod)?.applied() }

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
    val config = NativeGraphStoreConfig(dataDirectory = data, partition = Partition.PER_POD)
    val composition = Modules.override(SempodsModule(), ContextManagementModule).with(NativeGraphStoreModule(config))
    // doc-example:end install
    return composition
  }

  /** The server, started as the sempods deployment starts it, and stopped through its lifecycle. */
  private inner class Running {

    val injector: Injector = Guice.createInjector(Modules.override(composition()).with(TestHost()))

    private val lifecycle = injector.getInstance(ServiceLifecycle::class.java)

    init {
      val server = injector.getInstance(Server::class.java)
      server.stopAtShutdown = false
      lifecycle.onStop(StopStage.REQUESTS, "jetty", StopAction { server.stop() })
      val mongo = injector.getInstance(MongoClient::class.java)
      lifecycle.onStop(StopStage.RESOURCES, "mongodb client", StopAction { mongo.close() })
    }

    fun stop() {
      lifecycle.stop(Duration.ofSeconds(25))
      // A kept-alive connection to the stopped server would carry the next request.
      http.connectionPool.evictAll()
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
    fun stores(native: NativeGraphStores): PodGraphStores = object : PodGraphStores by native {
      override fun forPod(pod: PodRef): PodGraphStore? = native.forPod(pod)?.let { store ->
        object : PodGraphStore by store {
          override fun apply(sequence: Long, change: GraphChange?): CommitReceipt? {
            check(!failNextApply.compareAndSet(true, false)) { "the store stopped before it committed record $sequence" }
            return store.apply(sequence, change)
          }
        }
      }
    }
  }

  private companion object {
    const val ADMIN_SECRET = "e2e-admin-secret"
    const val NAME = "https://schema.org/name"
    val JSON_LD = SempodsGraphFormat.JSON_LD
  }
}
