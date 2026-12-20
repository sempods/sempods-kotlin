package org.sempods.pods.store.impls.rdf4j

import org.apache.jena.fuseki.main.FusekiServer
import org.apache.jena.tdb2.TDB2Factory
import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.impl.SimpleValueFactory
import org.eclipse.rdf4j.model.vocabulary.RDF
import org.eclipse.rdf4j.model.vocabulary.XSD
import org.eclipse.rdf4j.model.util.Values.iri
import org.eclipse.rdf4j.model.util.Values.literal
import org.eclipse.rdf4j.repository.DelegatingRepositoryConnection
import org.eclipse.rdf4j.repository.RepositoryConnection
import org.eclipse.rdf4j.repository.contextaware.ContextAwareConnection
import org.eclipse.rdf4j.repository.sparql.SPARQLRepository
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.sempods.SempodsUriBuilder
import org.sempods.pods.store.spi.GraphChange
import org.sempods.pods.store.spi.GraphScope
import org.sempods.query.impls.connections.PodConnectionsGraphStores
import org.sempods.query.spi.PodConnections
import org.sempods.spec.PodRef
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The graph store contract against [ConnectionGraphStore] over a SPARQL 1.1 Protocol store, reached
 * the way a deployment reaches a remote one: RDF4J's [SPARQLRepository] in quad mode, against Apache
 * Jena Fuseki over a TDB2 dataset that holds every pod, both in this JVM. Its default graph is not
 * the union of the named graphs.
 *
 * TDB2 keeps the dataset in a directory: TDB2 in memory lets a reader see a write request half
 * applied, which TDB2 on disk does not.
 */
class ConnectionGraphStoreFusekiContractTest : SharedRepositoryContractTest(fusekiRepository()) {

  @Test
  fun `an apply asks the store once per 500 statements it checks, and once to write`() {
    val pod = mintPod()
    val asked = AtomicInteger()
    val store = storeOf(pod) { counting(it, asked) }
    val context = mainContext(pod)
    fun statements(text: String) = (0 until 1000).map { i ->
      values.createStatement(iri("${pod.uri}/r$i"), name, literal("$text $i"), context)
    }
    store.applyNext(GraphChange.Delta(context, added = statements("first"), removed = emptyList()))
    val next = store.next()
    asked.set(0)

    val receipt = assertNotNull(store.apply(next, GraphChange.Delta(context, added = statements("second"), removed = statements("first"))))

    assertEquals(1000, receipt.added.size)
    assertEquals(1000, receipt.removed.size)
    // 2000 statements checked in four queries, the sequence read once, then the apply's one request.
    assertTrue(asked.get() <= 6, "the store was asked ${asked.get()} times")
  }

  @Test
  fun `an apply finds a literal the store holds in another lexical form of the same value`() {
    val pod = mintPod()
    val store = storeOf(pod)
    val context = mainContext(pod)
    val subject = iri("${pod.uri}/event")
    // TDB2 keeps `"01"^^xsd:integer` as `"1"^^xsd:integer`.
    val count = values.createStatement(subject, name, values.createLiteral("01", XSD.INTEGER), context)
    store.applyNext(GraphChange.Delta(context, added = listOf(count), removed = emptyList()))
    assertEquals(
      listOf(values.createLiteral("1", XSD.INTEGER)),
      store.resource(subject, GraphScope.Contexts(listOf(context))).map { it.`object` },
    )

    assertFalse(store.applyNext(GraphChange.Delta(context, added = listOf(count), removed = emptyList())).changed)
    assertEquals(1, store.applyNext(GraphChange.Delta(context, added = emptyList(), removed = listOf(count))).removed.size)
    assertTrue(store.resource(subject, GraphScope.Contexts(listOf(context))).isEmpty())
  }

  @Test
  fun `an apply that rewrites a literal in another lexical form of its value keeps the value`() {
    val pod = mintPod()
    val store = storeOf(pod)
    val context = mainContext(pod)
    val scope = GraphScope.Contexts(listOf(context))
    // TDB2 matches each to the `1` it holds; RDF4J cannot read the second as an integer at all.
    listOf("01", " 1 ").forEachIndexed { i, lexical ->
      val subject = iri("${pod.uri}/event$i")
      fun count(lexical: String) = values.createStatement(subject, name, values.createLiteral(lexical, XSD.INTEGER), context)
      store.applyNext(GraphChange.Delta(context, added = listOf(count("1")), removed = emptyList()))

      // What a resource write sends when the client spells the value it read back differently.
      val receipt = store.applyNext(GraphChange.Delta(context, added = listOf(count(lexical)), removed = listOf(count("1"))))

      assertEquals(setOf(count(lexical)), receipt.added.toSet(), "'$lexical'")
      assertEquals(setOf(count("1")), receipt.removed.toSet(), "'$lexical'")
      assertEquals(listOf(values.createLiteral("1", XSD.INTEGER)), store.resource(subject, scope).map { it.`object` }, "'$lexical'")
    }
  }

  @Test
  fun `an apply that removes a literal beside one the store holds apart keeps the one it holds`() {
    val pod = mintPod()
    val store = storeOf(pod)
    val context = mainContext(pod)
    val scope = GraphScope.Contexts(listOf(context))
    val subject = iri("${pod.uri}/event")
    // Equal in value, and two statements in TDB2.
    val integer = values.createStatement(subject, name, values.createLiteral("1", XSD.INTEGER), context)
    val decimal = values.createStatement(subject, name, values.createLiteral("1.0", XSD.DECIMAL), context)
    store.applyNext(GraphChange.Delta(context, added = listOf(integer, decimal), removed = emptyList()))
    assertEquals(2, store.resource(subject, scope).size)

    val receipt = store.applyNext(GraphChange.Delta(context, added = listOf(integer), removed = listOf(decimal)))

    assertEquals(setOf(decimal), receipt.removed.toSet())
    // The exception CommitReceipt names: the store cannot say the integer was not what it matched.
    assertEquals(setOf(integer), receipt.added.toSet())
    assertEquals(setOf(integer), store.resource(subject, scope).toSet())
  }

  @Test
  fun `an apply refuses a language tag that SPARQL text cannot write`() {
    val pod = mintPod()
    val store = storeOf(pod)
    val context = mainContext(pod)
    val scope = GraphScope.Contexts(listOf(context))
    val subject = iri("${pod.uri}/event")
    val held = values.createStatement(subject, name, iri("${pod.uri}/held"), context)
    store.applyNext(GraphChange.Delta(context, added = listOf(held), removed = emptyList()))
    // A tag that ends its row in the apply's check, and adds a row the store holds.
    val tag = "en) (0 <$subject> <$name> <${pod.uri}/held>"
    val title = values.createStatement(subject, name, values.createLiteral("Summer party", tag), context)

    assertFailsWith<IllegalArgumentException> {
      store.applyNext(GraphChange.Delta(context, added = listOf(title), removed = emptyList()))
    }
    assertEquals(setOf(held), store.resource(subject, scope).toSet())
  }

  @Test
  fun `a store reads and removes a statement whose IRI SPARQL writes and RFC 3987 does not`() {
    val pod = mintPod()
    val store = storeOf(pod)
    val context = mainContext(pod)
    val scope = GraphScope.Contexts(listOf(context))
    // RFC 3987 takes `[` only around an IP address. Stored before the server checked the IRIs it writes.
    val subject = values.createIRI("${pod.uri}/items[1]")
    val legacy = values.createStatement(subject, name, literal("First"), context)
    repository.connection.use { it.add(legacy) }

    assertEquals(setOf(legacy), store.resource(subject, scope).toSet())
    assertEquals(setOf(legacy), store.applyNext(GraphChange.Delta(context, added = emptyList(), removed = listOf(legacy))).removed.toSet())
    assertTrue(store.resource(subject, scope).isEmpty())
  }

  @Test
  fun `a store reads and writes through a wrapper that reads within other contexts`() {
    val pod = mintPod()
    // RDF4J's wrapper makes its read contexts the default graph of a query it prepares.
    val store = storeOf(pod) { ContextAwareConnection(repository, it).apply { setReadContexts(iri("urn:store:metadata")) } }
    val context = mainContext(pod)
    val scope = GraphScope.Contexts(listOf(context))
    val subject = iri("${pod.uri}/event")
    val title = values.createStatement(subject, name, literal("Summer party"), context)
    store.applyNext(GraphChange.Delta(context, added = listOf(title), removed = emptyList()))

    assertEquals(setOf(title), store.resource(subject, scope).toSet())
    assertTrue(store.exists(subject, types = null, scope))
    assertEquals(setOf(title), store.applyNext(GraphChange.Delta(context, added = emptyList(), removed = listOf(title))).removed.toSet())
    store.applyNext(GraphChange.Delta(context, added = listOf(title), removed = emptyList()))
    assertEquals(setOf(title), store.applyNext(GraphChange.DropContext(context)).removed.toSet())
    assertTrue(storeOf(pod).resource(subject, scope).isEmpty())
  }

  @Test
  fun `the PodConnections adapter reads a pod's named graphs for every context`() {
    val pod = mintPod()
    val context = mainContext(pod)
    val subject = iri("${pod.uri}/event")
    val title = values.createStatement(subject, name, literal("Summer party"), context)
    val type = values.createStatement(subject, RDF.TYPE, iri("https://schema.org/Event"), context)
    storeOf(pod).applyNext(GraphChange.Delta(context, added = listOf(title, type), removed = emptyList()))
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
   * [conn] behind a wrapper that names it as its delegate, counting in [asked] each call that RDF4J's
   * SPARQL client sends to the store. A query goes when it is evaluated, which the graph store does
   * once per query it prepares.
   */
  @Test
  fun `an apply that adds two spellings of one value names both, and the store holds one`() {
    val pod = mintPod()
    val store = storeOf(pod)
    val context = mainContext(pod)
    val subject = iri("${pod.uri}/event")
    fun count(lexical: String) = values.createStatement(subject, name, values.createLiteral(lexical, XSD.INTEGER), context)

    val receipt = store.applyNext(GraphChange.Delta(context, added = listOf(count("1"), count("01")), removed = emptyList()))

    // The count CommitReceipt allows a store that matches literals by value.
    assertEquals(setOf(count("1"), count("01")), receipt.added.toSet())
    assertEquals(listOf(values.createLiteral("1", XSD.INTEGER)), store.resource(subject, GraphScope.Contexts(listOf(context))).map { it.`object` })
  }

  @Test
  fun `exists asks the store for one statement of the subject, or of one of its types`() {
    val pod = mintPod()
    val context = mainContext(pod)
    val subject = iri("${pod.uri}/event")
    val types = (0 until 50).map { values.createStatement(subject, RDF.TYPE, iri("https://schema.org/T$it"), context) } +
      values.createStatement(subject, RDF.TYPE, iri("https://schema.org/Event"), context)
    val names = (0 until 50).map { values.createStatement(subject, name, literal("name $it"), context) }
    storeOf(pod).applyNext(GraphChange.Delta(context, added = types + names, removed = emptyList()))
    val queries = mutableListOf<String>()
    val store = storeOf(pod) { conn ->
      Proxy.newProxyInstance(javaClass.classLoader, arrayOf(RepositoryConnection::class.java, DelegatingRepositoryConnection::class.java)) { _, method, args ->
        if (method.name == "getDelegate") return@newProxyInstance conn
        if (method.name == "prepareTupleQuery") queries += args[1] as String
        try {
          method.invoke(conn, *(args ?: emptyArray()))
        } catch (e: InvocationTargetException) {
          throw e.targetException
        }
      } as RepositoryConnection
    }

    val scope = GraphScope.Contexts(listOf(context))
    assertTrue(store.exists(subject, types = null, scope))
    assertFalse(store.exists(iri("${pod.uri}/nothing"), types = null, scope))
    assertTrue(store.exists(subject, types = setOf(iri("https://schema.org/Thing"), iri("https://schema.org/Event")), scope))
    assertFalse(store.exists(subject, types = setOf(iri("https://schema.org/Place")), scope))

    assertEquals(4, queries.size, queries.toString())
    assertTrue(queries.all { it.trimEnd().endsWith("LIMIT 1") }, "each asks for one row: $queries")
    // An empty set of types matches nothing, and asks nothing.
    assertFalse(store.exists(subject, types = emptySet(), scope))
    assertEquals(4, queries.size, queries.toString())
  }

  private fun counting(conn: RepositoryConnection, asked: AtomicInteger): RepositoryConnection =
    Proxy.newProxyInstance(
      javaClass.classLoader,
      arrayOf(RepositoryConnection::class.java, DelegatingRepositoryConnection::class.java),
    ) { _, method, args ->
      if (method.name == "getDelegate") return@newProxyInstance conn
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
    fun startFuseki(@TempDir directory: Path) {
      fuseki = FusekiServer.create()
        .port(0)
        .loopback(true)
        .add("/pods", TDB2Factory.connectDataset(directory.toString()), true)
        .build()
        .start()
    }

    @JvmStatic
    @AfterAll
    fun stopFuseki() {
      fuseki.stop()
    }
  }
}
