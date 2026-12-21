package org.sempods.pods.store.impls.nativestore

import io.github.oshai.kotlinlogging.KotlinLogging
import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.repository.Repository
import org.eclipse.rdf4j.repository.RepositoryConnection
import org.eclipse.rdf4j.repository.sail.SailRepository
import org.eclipse.rdf4j.sail.nativerdf.NativeStore
import org.sempods.SempodsUriBuilder
import org.sempods.pods.contexts.ContextPathRules
import org.sempods.pods.store.impls.nativestore.NativeGraphStoreConfig.Partition
import org.sempods.pods.store.impls.rdf4j.ConnectionGraphStore
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.pods.store.spi.PodGraphStores
import org.sempods.spec.PodRef
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Properties
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.listDirectoryEntries

/**
 * [PodGraphStores] over RDF4J's NativeStore, in [NativeGraphStoreConfig.dataDirectory]. Each pod's
 * store is a [ConnectionGraphStore]: its contexts are graphs under `{pod}/_system/contexts/`, and
 * the sequence it applied is in [ConnectionGraphStore.journalGraph].
 *
 * The partition decides which pods share a store:
 * - [Partition.PER_POD]: a store per pod, in `pods/{pod name}/`. [create] makes it, [forPod]
 *   answers `null` where it is not there, and [drop] deletes it. A store unused for
 *   [NativeGraphStoreConfig.idleTimeout] is closed and opens again on its next use.
 * - [Partition.SHARED]: one store for every pod, in `shared/`. [forPod] answers a store for any pod,
 *   [create] does nothing, and [drop] clears the pod's contexts and its sequence.
 *
 * The data directory records its partition in `sempods-graph-store.properties` on the first start,
 * and a start with another partition fails. Each store keeps the indexes `spoc,posc,cspo`.
 *
 * [close] closes every store. One process opens a data directory at a time: NativeStore locks it.
 */
class NativeGraphStores(config: NativeGraphStoreConfig) : PodGraphStores, AutoCloseable {

  private val partition: Partitioned

  init {
    val data = config.dataDirectory.toAbsolutePath()
    Files.createDirectories(data)
    recordPartition(data, config.partition)
    val stores = data.resolve(config.partition.directory)
    partition = when (config.partition) {
      Partition.PER_POD -> PerPod(stores, config)
      Partition.SHARED -> Shared(stores, config)
    }
    logger.info { "Graph stores: NativeStore, ${config.partition.key}, in $data" }
  }

  override fun forPod(pod: PodRef): PodGraphStore? = partition.forPod(pod)

  override fun create(pod: PodRef) = partition.create(pod)

  override fun drop(pod: PodRef) = partition.drop(pod)

  override fun close() = partition.close()

  private sealed interface Partitioned : PodGraphStores, AutoCloseable

  /** A store per pod, each in a directory of its own below [root]. */
  private class PerPod(private val root: Path, private val config: NativeGraphStoreConfig) : Partitioned {

    private val directories = ConcurrentHashMap<String, PodDirectory>()

    private val idleCloser = Executors.newSingleThreadScheduledExecutor(
      Thread.ofPlatform().daemon().name("native-graph-store-idle").factory(),
    )

    init {
      Files.createDirectories(root)
      // What a drop that stopped half way left behind.
      root.listDirectoryEntries("$DROPPED*").forEach { deleteTree(it) }
      val period = minOf(config.idleTimeout.toMillis(), IDLE_CHECK_MAX_MILLIS).coerceAtLeast(1)
      idleCloser.scheduleWithFixedDelay(::closeIdle, period, period, TimeUnit.MILLISECONDS)
    }

    override fun forPod(pod: PodRef): PodGraphStore? {
      val name = checkedName(pod)
      val directory = directories[name] ?: run {
        if (!Files.isDirectory(root.resolve(name))) return null
        directories.computeIfAbsent(name, ::directoryOf)
      }
      return storeOf(pod, directory)
    }

    override fun create(pod: PodRef) {
      val name = checkedName(pod)
      Files.createDirectories(root.resolve(name))
      directories.computeIfAbsent(name, ::directoryOf).use { }
    }

    override fun drop(pod: PodRef) {
      val name = checkedName(pod)
      directories.remove(name)?.drop()
      val directory = root.resolve(name)
      if (!Files.exists(directory)) return
      // Moved aside first, so a stop in the middle of the deletion leaves no half store under the
      // pod's name: the next start deletes what is left.
      val dropped = root.resolve("$DROPPED$name-${UUID.randomUUID()}")
      Files.move(directory, dropped, StandardCopyOption.ATOMIC_MOVE)
      // A read that opened the store between the first removal and the move.
      directories.remove(name)?.drop()
      deleteTree(dropped)
    }

    override fun close() {
      idleCloser.shutdownNow()
      directories.values.forEach(PodDirectory::drop)
      directories.clear()
    }

    private fun directoryOf(name: String) = PodDirectory(root.resolve(name), config.forceSync)

    private fun storeOf(pod: PodRef, directory: PodDirectory): PodGraphStore = object : ConnectionGraphStore(pod) {
      override fun <T> withConnection(block: (RepositoryConnection) -> T): T = directory.use(block)
    }

    private fun closeIdle() {
      val idleSince = System.nanoTime() - config.idleTimeout.toNanos()
      directories.values.forEach { directory ->
        try {
          directory.closeIfUnusedSince(idleSince)
        } catch (e: Exception) {
          logger.warn(e) { "Closing the idle store in ${directory.path} failed" }
        }
      }
    }

    /** [pod]'s name, which names its directory: a pod name has no character a path would read. */
    private fun checkedName(pod: PodRef): String = pod.name.also(SempodsUriBuilder::checkPodName)
  }

  /**
   * A pod's store in [path], opened on its first use. A use holds it open; [closeIfUnusedSince] and
   * [drop] wait for none and close it only between uses.
   */
  private class PodDirectory(val path: Path, private val forceSync: Boolean) {

    private val lock = ReentrantReadWriteLock()

    @Volatile
    private var repository: Repository? = null

    @Volatile
    private var lastUse: Long = System.nanoTime()

    @Volatile
    private var dropped = false

    fun <T> use(block: (RepositoryConnection) -> T): T = lock.read {
      check(!dropped) { "the store in $path was dropped" }
      lastUse = System.nanoTime()
      try {
        open().connection.use(block)
      } finally {
        lastUse = System.nanoTime()
      }
    }

    fun closeIfUnusedSince(since: Long) {
      if (repository == null || lastUse - since > 0 || !lock.writeLock().tryLock()) return
      try {
        if (lastUse - since <= 0) close()
      } finally {
        lock.writeLock().unlock()
      }
    }

    fun drop() = lock.write {
      dropped = true
      close()
    }

    /** The store, opened here. A directory that is gone is not made again: [create] makes it. */
    private fun open(): Repository = repository ?: synchronized(this) {
      repository ?: run {
        check(Files.isDirectory(path)) { "the store in $path is gone" }
        logger.debug { "Opening the store in $path" }
        nativeRepository(path, forceSync).also { repository = it }
      }
    }

    private fun close() = synchronized(this) {
      repository?.let {
        logger.debug { "Closing the store in $path" }
        it.shutDown()
      }
      repository = null
    }
  }

  /** One store in [path] for every pod. */
  private class Shared(path: Path, config: NativeGraphStoreConfig) : Partitioned {

    private val repository = nativeRepository(Files.createDirectories(path), config.forceSync)

    override fun forPod(pod: PodRef): PodGraphStore = object : ConnectionGraphStore(pod) {
      override fun <T> withConnection(block: (RepositoryConnection) -> T): T = repository.connection.use(block)
    }

    override fun create(pod: PodRef) = Unit

    override fun drop(pod: PodRef) {
      repository.connection.use { conn ->
        val journal = ConnectionGraphStore.journalGraph(pod)
        val graphs = conn.contextIDs.use { ids ->
          ids.filterIsInstance<IRI>().filter { it == journal || ContextPathRules.isContextOf("${pod.uri}/", it.stringValue()) }
        }
        // `clear()` without a graph clears the whole store.
        if (graphs.isNotEmpty()) conn.clear(*graphs.toTypedArray())
      }
    }

    override fun close() = repository.shutDown()
  }

  private companion object {

    private val logger = KotlinLogging.logger {}

    /** The file in the data directory that records its partition. */
    const val PARTITION_FILE = "sempods-graph-store.properties"

    /** What a dropped pod's directory is renamed to start with: no pod name starts with a dot. */
    const val DROPPED = ".dropped-"

    /** The longest the idle closer waits between two looks, whatever the idle timeout. */
    const val IDLE_CHECK_MAX_MILLIS = 60_000L

    /** `cspo` reads and clears a context without scanning the store. */
    const val INDEXES = "spoc,posc,cspo"

    fun nativeRepository(path: Path, forceSync: Boolean): Repository =
      SailRepository(NativeStore(path.toFile(), INDEXES).apply { setForceSync(forceSync) }).apply { init() }

    /** Writes [partition] to a new data directory, and fails where [data] records another. */
    fun recordPartition(data: Path, partition: Partition) {
      val file = data.resolve(PARTITION_FILE)
      if (Files.exists(file)) {
        val recorded = Properties().apply { Files.newInputStream(file).use(::load) }.getProperty(PARTITION_KEY)
        check(recorded == partition.key) {
          "$data holds stores partitioned '$recorded', and this server is configured '${partition.key}'. " +
            "Changing the partition moves every pod to a new data directory."
        }
        return
      }
      val held = Partition.entries.map { data.resolve(it.directory) }.filter(Files::exists)
      check(held.isEmpty()) { "$data holds stores in $held but does not record their partition in $PARTITION_FILE" }
      val written = Files.createTempFile(data, PARTITION_FILE, ".tmp")
      Files.newOutputStream(written).use { out ->
        Properties().apply { setProperty(PARTITION_KEY, partition.key) }.store(out, "How the sempods graph stores in this directory are partitioned")
      }
      Files.move(written, file, StandardCopyOption.ATOMIC_MOVE)
    }

    const val PARTITION_KEY = "partition"

    @OptIn(ExperimentalPathApi::class)
    fun deleteTree(path: Path) = path.deleteRecursively()
  }
}
