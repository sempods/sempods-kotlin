package org.sempods.pods.store.impls.rdf4j

import org.apache.jena.fuseki.main.FusekiServer
import org.apache.jena.tdb2.TDB2Factory
import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.impl.SimpleValueFactory
import org.eclipse.rdf4j.model.vocabulary.RDF
import org.eclipse.rdf4j.model.vocabulary.XSD
import org.eclipse.rdf4j.model.util.Values.iri
import org.eclipse.rdf4j.model.util.Values.literal
import org.eclipse.rdf4j.repository.RepositoryConnection
import org.eclipse.rdf4j.repository.contextaware.ContextAwareConnection
import org.eclipse.rdf4j.repository.sparql.SPARQLRepository
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.sempods.SempodsUriBuilder
import org.sempods.pods.contexts.ContextPathRules
import org.sempods.pods.store.PodGraphStoresContractTest
import org.sempods.pods.store.spi.GraphChange
import org.sempods.pods.store.spi.GraphScope
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.pods.store.spi.PodGraphStores
import org.sempods.query.impls.connections.PodConnectionsGraphStores
import org.sempods.query.spi.PodConnections
import org.sempods.spec.PodRef
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The graph store contract against [ConnectionGraphStore] over a SPARQL 1.1 Protocol store, reached
 * the way a deployment reaches a remote one: RDF4J's [SPARQLRepository] in quad mode, against Apache
 * Jena Fuseki over a TDB2 dataset, both in this JVM. The dataset holds every pod. Its default graph
 * is not the union of the named graphs, and it holds a statement of no pod, as on a store that
 * tenants share.
 *
 * TDB2 keeps the dataset in a directory: TDB2 in memory lets a reader see a write request half
 * applied, which TDB2 on disk does not.
 */
class ConnectionGraphStoreFusekiContractTest : PodGraphStoresContractTest() {

  private val repository = fusekiRepository()

  private val pods = ConcurrentHashMap.newKeySet<String>()

  override val stores: PodGraphStores = object : PodGraphStores {
    override fun forPod(pod: PodRef): PodGraphStore? = if (pod.name in pods) storeOf(pod) else null

    override fun create(pod: PodRef) {
      pods.add(pod.name)
    }

    override fun drop(pod: PodRef) {
      repository.connection.use { conn ->
        val graphs = conn.contextIDs.use { ids ->
          ids.filterIsInstance<IRI>().filter { ContextPathRules.isContextOf("${pod.uri}/", it.stringValue()) }
        }
        // `clear()` without a context clears every graph of the store.
        if (graphs.isNotEmpty()) conn.clear(*graphs.toTypedArray())
      }
      pods.remove(pod.name)
    }
  }

  private fun storeOf(pod: PodRef): PodGraphStore = object : ConnectionGraphStore(pod) {
    override fun <T> withConnection(block: (RepositoryConnection) -> T): T = repository.connection.use(block)
  }

  override fun mintPod(): PodRef {
    val name = "kit-${UUID.randomUUID()}"
    return PodRef(uri = URI("https://pods.test/$name"), name = name, owner = "https://id.test/owner")
  }

  override fun registerPod(pod: PodRef) = Unit

  @AfterEach
  fun shutDown() {
    repository.shutDown()
  }

  @Test
  fun `a commit asks the store once per 500 statements it checks, and once to write`() {
    val pod = mintPod()
    val asked = AtomicInteger()
    val store = object : ConnectionGraphStore(pod) {
      override fun <T> withConnection(block: (RepositoryConnection) -> T): T =
        repository.connection.use { block(counting(it, asked)) }
    }
    val context = mainContext(pod)
    fun statements(text: String) = (0 until 1000).map { i ->
      values.createStatement(iri("${pod.uri}/r$i"), name, literal("$text $i"), context)
    }
    store.commit(GraphChange.Delta(context, added = statements("first"), removed = emptyList()))
    asked.set(0)

    val receipt = store.commit(GraphChange.Delta(context, added = statements("second"), removed = statements("first")))

    assertEquals(1000, receipt.added.size)
    assertEquals(1000, receipt.removed.size)
    // 2000 statements checked in four queries, then the commit's one request.
    assertTrue(asked.get() <= 5, "the store was asked ${asked.get()} times")
  }

  @Test
  fun `a commit finds a literal the store holds in another lexical form of the same value`() {
    val pod = mintPod()
    val store = storeOf(pod)
    val context = mainContext(pod)
    val subject = iri("${pod.uri}/event")
    // TDB2 keeps `"01"^^xsd:integer` as `"1"^^xsd:integer`.
    val count = values.createStatement(subject, name, values.createLiteral("01", XSD.INTEGER), context)
    store.commit(GraphChange.Delta(context, added = listOf(count), removed = emptyList()))
    assertEquals(
      listOf(values.createLiteral("1", XSD.INTEGER)),
      store.resource(subject, GraphScope.Contexts(listOf(context))).map { it.`object` },
    )

    assertFalse(store.commit(GraphChange.Delta(context, added = listOf(count), removed = emptyList())).changed)
    assertEquals(1, store.commit(GraphChange.Delta(context, added = emptyList(), removed = listOf(count))).removed.size)
    assertTrue(store.resource(subject, GraphScope.Contexts(listOf(context))).isEmpty())
  }

  @Test
  fun `a commit that rewrites a literal in another lexical form of its value keeps the value`() {
    val pod = mintPod()
    val store = storeOf(pod)
    val context = mainContext(pod)
    val subject = iri("${pod.uri}/event")
    fun count(lexical: String) = values.createStatement(subject, name, values.createLiteral(lexical, XSD.INTEGER), context)
    store.commit(GraphChange.Delta(context, added = listOf(count("1")), removed = emptyList()))

    // What a resource write sends when the client spells the value it read back differently: TDB2
    // matches both to the one statement it holds.
    val receipt = store.commit(GraphChange.Delta(context, added = listOf(count("01")), removed = listOf(count("1"))))

    assertEquals(setOf(count("01")), receipt.added.toSet())
    assertEquals(setOf(count("1")), receipt.removed.toSet())
    assertEquals(
      listOf(values.createLiteral("1", XSD.INTEGER)),
      store.resource(subject, GraphScope.Contexts(listOf(context))).map { it.`object` },
    )
  }

  @Test
  fun `a store reads and commits through a wrapper that reads within other contexts`() {
    val pod = mintPod()
    // RDF4J's wrapper makes its read contexts the default graph of a query it prepares.
    val store = object : ConnectionGraphStore(pod) {
      override fun <T> withConnection(block: (RepositoryConnection) -> T): T =
        ContextAwareConnection(repository, repository.connection).apply { setReadContexts(iri("urn:store:metadata")) }.use(block)
    }
    val context = mainContext(pod)
    val scope = GraphScope.Contexts(listOf(context))
    val subject = iri("${pod.uri}/event")
    val title = values.createStatement(subject, name, literal("Summer party"), context)
    store.commit(GraphChange.Delta(context, added = listOf(title), removed = emptyList()))

    assertEquals(setOf(title), store.resource(subject, scope).toSet())
    assertTrue(store.exists(subject, types = null, scope))
    assertEquals(setOf(title), store.commit(GraphChange.Delta(context, added = emptyList(), removed = listOf(title))).removed.toSet())
    store.commit(GraphChange.Delta(context, added = listOf(title), removed = emptyList()))
    assertEquals(setOf(title), store.commit(GraphChange.DropContext(context)).removed.toSet())
    assertTrue(storeOf(pod).resource(subject, scope).isEmpty())
  }

  @Test
  fun `the PodConnections adapter reads a pod's named graphs for every context`() {
    val pod = mintPod()
    val context = mainContext(pod)
    val subject = iri("${pod.uri}/event")
    val title = values.createStatement(subject, name, literal("Summer party"), context)
    val type = values.createStatement(subject, RDF.TYPE, iri("https://schema.org/Event"), context)
    storeOf(pod).commit(GraphChange.Delta(context, added = listOf(title, type), removed = emptyList()))
    @Suppress("DEPRECATION")
    val adapter = PodConnectionsGraphStores(
      object : PodConnections {
        override fun <T> withConnection(pod: PodRef, block: (RepositoryConnection) -> T): T = repository.connection.use(block)
      },
    ).forPod(pod)

    for (scope in listOf(GraphScope.AllContexts, GraphScope.Contexts(listOf(context)))) {
      assertEquals(setOf(title, type), adapter.resource(subject, scope).toSet(), "$scope")
      assertTrue(adapter.exists(subject, types = null, scope), "$scope")
      assertTrue(adapter.exists(subject, types = setOf(iri("https://schema.org/Event")), scope), "$scope")
      assertFalse(adapter.exists(subject, types = setOf(iri("https://schema.org/Place")), scope), "$scope")
    }
  }

  private val values = SimpleValueFactory.getInstance()

  private val name = iri("https://schema.org/name")

  private fun mainContext(pod: PodRef): IRI = iri("${pod.uri}/${SempodsUriBuilder.CONTEXT_PATH_PREFIX}main")

  /**
   * [conn], counting in [asked] each call that RDF4J's SPARQL client sends to the store. A query
   * goes when it is evaluated, which the graph store does once per query it prepares.
   */
  private fun counting(conn: RepositoryConnection, asked: AtomicInteger): RepositoryConnection =
    Proxy.newProxyInstance(javaClass.classLoader, arrayOf(RepositoryConnection::class.java)) { _, method, args ->
      if (method.name in requests) asked.incrementAndGet()
      try {
        method.invoke(conn, *(args ?: emptyArray()))
      } catch (e: InvocationTargetException) {
        throw e.targetException
      }
    } as RepositoryConnection

  private val requests = setOf(
    "hasStatement", "getStatements", "getContextIDs", "size", "export",
    "prepareQuery", "prepareTupleQuery", "prepareGraphQuery", "prepareBooleanQuery", "prepareUpdate", "commit",
  )

  companion object {
    private lateinit var fuseki: FusekiServer
    private lateinit var directory: Path

    /** A quad-mode client of the shared dataset, as a deployment builds one. */
    fun fusekiRepository(): SPARQLRepository {
      val dataset = fuseki.datasetURL("/pods")
      return SPARQLRepository("$dataset/query", "$dataset/update").apply {
        enableQuadMode(true)
        init()
      }
    }

    @JvmStatic
    @BeforeAll
    fun startFuseki() {
      directory = Files.createTempDirectory("fuseki-tdb2")
      fuseki = FusekiServer.create()
        .port(0)
        .loopback(true)
        .add("/pods", TDB2Factory.connectDataset(directory.toString()), true)
        .build()
        .start()
      val seed = fusekiRepository()
      try {
        seed.connection.use { conn ->
          val subject = iri("urn:store:pods")
          conn.add(subject, iri("urn:store:count"), literal(0))
          conn.add(subject, iri("urn:store:count"), literal(0), iri("urn:store:metadata"))
        }
      } finally {
        seed.shutDown()
      }
    }

    @JvmStatic
    @AfterAll
    @OptIn(ExperimentalPathApi::class)
    fun stopFuseki() {
      fuseki.stop()
      directory.deleteRecursively()
    }
  }
}
