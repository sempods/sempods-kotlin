package org.sempods.pods.store.impls.lmdb

import org.eclipse.rdf4j.model.util.Values
import org.sempods.SempodsUriBuilder
import org.sempods.commons.lifecycle.ServiceLifecycle
import org.sempods.commons.lifecycle.VirtualThreadAsyncWork
import org.sempods.pods.store.spi.GraphChange
import org.sempods.pods.store.spi.GraphScope
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.pods.store.spi.SparqlRead
import org.sempods.spec.PodRef
import java.net.URI
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

private val work = VirtualThreadAsyncWork(ServiceLifecycle())

/** Stores over [config], outside a server. */
internal fun storesIn(config: LmdbGraphStoreConfig) = LmdbGraphStores(config, work)

/** A pod named [name], by default a new one with a name the pod server accepts. */
internal fun podRef(name: String = "pod-${UUID.randomUUID().toString().take(8)}") =
  PodRef(uri = URI("https://pods.test/$name"), name = name, owner = "https://id.test/owner")

/** Gives each resource of [pod] in [names], by its path below the pod, a `schema:name` in one context. */
internal fun naming(pod: PodRef, names: Map<String, String>) = GraphChange.Delta(
  Values.iri("${pod.uri}/${SempodsUriBuilder.CONTEXT_PATH_PREFIX}main"),
  added = names.map { (path, name) ->
    Values.getValueFactory().createStatement(Values.iri("${pod.uri}/$path"), Values.iri("https://schema.org/name"), Values.literal(name))
  },
  removed = emptyList(),
)

/** A read of every statement of a pod that has its first row and holds the store open, until [finish]. */
internal class OpenRead(store: PodGraphStore) {

  private val goOn = CountDownLatch(1)
  private val rows = CompletableFuture<Int>()

  init {
    val reading = CountDownLatch(1)
    thread(isDaemon = true) {
      try {
        val query = SparqlRead("SELECT * WHERE { GRAPH ?g { ?s ?p ?o } }", Duration.ofMinutes(5))
        rows.complete(
          store.select(query, GraphScope.AllContexts) { result ->
            result.next()
            reading.countDown()
            goOn.await()
            1 + result.count()
          },
        )
      } catch (e: Throwable) {
        rows.completeExceptionally(e)
        reading.countDown()
      }
    }
    check(reading.await(30, TimeUnit.SECONDS) && !rows.isDone) { "the read did not start" }
  }

  /** Reads on to the end and answers how many rows there were; fails as the read does. */
  fun finish(): Int {
    goOn.countDown()
    return rows.get(30, TimeUnit.SECONDS)
  }
}

/** Runs the `main` of [program] in a JVM of its own, on this one's class path. What it prints goes to [output]. */
internal fun startJava(program: Class<*>, vararg args: String, output: Path): Process {
  val child = ProcessBuilder(
    ProcessHandle.current().info().command().get(),
    "-Djava.io.tmpdir=${System.getProperty("java.io.tmpdir")}",
    program.name,
    *args,
  ).redirectErrorStream(true).redirectOutput(output.toFile())
  child.environment()["CLASSPATH"] = System.getProperty("java.class.path")
  return child.start()
}
