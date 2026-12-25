package org.sempods.pods.store.impls.lmdb

import io.github.oshai.kotlinlogging.KotlinLogging
import org.eclipse.rdf4j.model.Literal
import org.eclipse.rdf4j.model.impl.SimpleValueFactory
import org.eclipse.rdf4j.repository.Repository
import org.eclipse.rdf4j.repository.RepositoryConnection
import org.eclipse.rdf4j.repository.sail.SailRepository
import org.eclipse.rdf4j.sail.lmdb.LmdbStore
import org.eclipse.rdf4j.sail.lmdb.config.LmdbStoreConfig
import org.sempods.SempodsUriBuilder
import org.sempods.commons.lifecycle.AsyncWork
import org.sempods.commons.lifecycle.ScheduledTask
import org.sempods.pods.store.impls.lmdb.LmdbGraphStoreConfig.Partition
import org.sempods.pods.store.impls.rdf4j.ConnectionGraphStore
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.pods.store.spi.PodGraphStores
import org.sempods.spec.PodRef
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.listDirectoryEntries

/**
 * [PodGraphStores] over RDF4J's LmdbStore, in [LmdbGraphStoreConfig.dataDirectory]. Each pod's store
 * is a [ConnectionGraphStore]. The [Partition] decides which pods share an LmdbStore:
 * - [Partition.PER_POD]: [create] makes the pod's, [forPod] answers `null` where it is not there, and
 *   [drop] deletes it. [work] closes one unused for [LmdbGraphStoreConfig.idleTimeout], and opening
 *   one closes the longest unused beyond [LmdbGraphStoreConfig.maxOpenStores]. A closed store opens
 *   again on its next use.
 * - [Partition.SHARED]: [forPod] answers a store for any pod, [create] does nothing, and [drop]
 *   clears the pod's contexts and its sequence.
 *
 * With [LmdbGraphStoreConfig.forceSync], a commit is on disk when [PodGraphStore.apply] returns, while
 * other connections still read, as [ConnectionGraphStore] requires. RDF4J marks LmdbStore
 * experimental.
 *
 * One instance holds a data directory at a time: it locks `sempods-graph-store.lock` there from its
 * start until [close], and a second start on the directory fails while the lock is held. [close]
 * closes every store, and a use of one after it fails.
 */
class LmdbGraphStores(config: LmdbGraphStoreConfig, work: AsyncWork) : PodGraphStores, AutoCloseable {

  private val lock: DirectoryLock

  private val partition: Partitioned

  init {
    val data = config.dataDirectory.toAbsolutePath()
    createDataDirectory(data)
    // Before anything is read or moved: a second instance would drop directories the first serves.
    lock = DirectoryLock.on(data)
    try {
      val stores = storesDirectory(data, config.partition)
      partition = when (config.partition) {
        Partition.PER_POD -> PerPod(stores, config, work)
        Partition.SHARED -> Shared(stores, config)
      }
    } catch (e: Exception) {
      lock.close()
      throw e
    }
    logger.info { "Graph stores: LmdbStore, ${config.partition}, in $data" }
  }

  override fun forPod(pod: PodRef): PodGraphStore? = partition.forPod(pod)

  override fun create(pod: PodRef) = partition.create(pod)

  override fun drop(pod: PodRef) = partition.drop(pod)

  /** Closes every store, within ten seconds for the uses under way. */
  override fun close() = close(CLOSE_WAIT)

  /**
   * Closes every store. The uses under way get [timeout] in all to end. One that runs on is cut off:
   * a read fails, and a write is not applied, which the pod's journal makes up for on the next start.
   * Cutting off a large read can take RDF4J some seconds more.
   */
  fun close(timeout: Duration) {
    try {
      partition.close(timeout)
    } finally {
      lock.close()
    }
  }

  private sealed interface Partitioned : PodGraphStores {

    /** As [LmdbGraphStores.close]. */
    fun close(timeout: Duration)
  }

  /** A store per pod, each in a directory of its own below [root]. */
  private class PerPod(private val root: Path, private val config: LmdbGraphStoreConfig, work: AsyncWork) : Partitioned {

    private val directories = ConcurrentHashMap<String, StoreDirectory>()

    /** Set before [close] ends the [directories], so one added after that opens no store. */
    @Volatile
    private var closed = false

    private val idleCloser: ScheduledTask

    init {
      // What a drop that stopped half way left behind. It serves no pod, so the start does not
      // depend on its removal.
      root.listDirectoryEntries("$DROPPED*").forEach { left ->
        try {
          deleteTree(left)
        } catch (e: Exception) {
          logger.warn(e) { "Deleting $left, left by a dropped pod, failed; the next start tries again" }
        }
      }
      val period = minOf(config.idleTimeout, IDLE_CHECK_MAX)
      idleCloser = work.scheduleEvery("lmdb-idle-stores", period, period, ::closeIdle)
    }

    override fun forPod(pod: PodRef): PodGraphStore? {
      val name = checkedName(pod)
      // One step, so a drop's second removal meets every entry made before its directory was moved.
      val directory = directories[name]
        ?: directories.compute(name) { _, held -> held ?: if (isDirectory(root.resolve(name))) directoryOf(name) else null }
        ?: return null
      return LmdbGraphStore(pod, directory)
    }

    override fun create(pod: PodRef) {
      val name = checkedName(pod)
      checkOpen()
      Files.createDirectories(root.resolve(name))
      directories.computeIfAbsent(name, ::directoryOf).use { }
    }

    override fun drop(pod: PodRef) {
      val name = checkedName(pod)
      checkOpen()
      directories.remove(name)?.end(DROP_WAIT)
      val directory = root.resolve(name)
      // Only where it is known to be gone: a deletion that answers while the store is still there
      // lets the pod's journal and registry row go without it.
      if (!isDirectory(directory)) return
      // Moved aside first, so a stop in the middle of the deletion leaves no half store under the
      // pod's name: the next start deletes what is left.
      val dropped = root.resolve("$DROPPED$name-${UUID.randomUUID()}")
      Files.move(directory, dropped, StandardCopyOption.ATOMIC_MOVE)
      // A read that opened the store between the first removal and the move.
      directories.remove(name)?.end(DROP_WAIT)
      deleteTree(dropped)
    }

    override fun close(timeout: Duration) {
      closed = true
      idleCloser.cancel()
      val deadline = System.nanoTime() + timeout.toNanos()
      // The entries stay, so a store handed out late refuses its use rather than opening again.
      directories.values.forEach { it.end(Duration.ofNanos(deadline - System.nanoTime())) }
    }

    private fun checkOpen() = check(!closed) { "the graph stores in $root are closed" }

    private fun directoryOf(name: String): StoreDirectory {
      val path = root.resolve(name)
      return StoreDirectory(path) {
        checkOpen()
        // A directory that is gone is not made again: [create] makes it.
        check(Files.isDirectory(path)) { "the store in $path is gone" }
        makeRoom()
        lmdbRepository(path, config) {
          setTripleDBSize(POD_MAP_BYTES)
          setValueDBSize(POD_MAP_BYTES)
          setMapGrowthReadDrainTimeoutMillis(POD_GROWTH_WAIT.toMillis())
          setValueCacheSize(POD_VALUE_CACHE)
        }
      }
    }

    /** Before a store opens: closes the longest unused, until there is room for it or the rest are in use. */
    private fun makeRoom() {
      val now = System.nanoTime()
      // Read once: a use meanwhile moves `lastUse`, and the order with it.
      val byLastUse = directories.values.filter { it.isOpen }.map { it to it.lastUse - now }.sortedBy { (_, age) -> age }
      for ((directory) in byLastUse) {
        if (directories.values.count { it.isOpen } < config.maxOpenStores) return
        closeUnused(directory, since = now)
      }
    }

    private fun closeIdle() {
      val idleSince = System.nanoTime() - config.idleTimeout.toNanos()
      directories.values.forEach { closeUnused(it, idleSince) }
    }

    private fun closeUnused(directory: StoreDirectory, since: Long) {
      try {
        directory.closeIfUnusedSince(since)
      } catch (e: Exception) {
        logger.warn(e) { "Closing the unused store in ${directory.path} failed" }
      }
    }

    /** [pod]'s name, which names its directory: a pod name has no character a path would read. */
    private fun checkedName(pod: PodRef): String = pod.name.also(SempodsUriBuilder::checkPodName)
  }

  /** One store in [path] for every pod. */
  private class Shared(path: Path, config: LmdbGraphStoreConfig) : Partitioned {

    private val directory = StoreDirectory(path) {
      lmdbRepository(path, config) {
        setAutoGrow(false)
        setTripleDBSize(config.sharedTripleMapBytes)
        setValueDBSize(config.sharedValueMapBytes)
      }
    }

    init {
      // Opened now, so a store that does not open fails the start.
      directory.use { }
    }

    override fun forPod(pod: PodRef): ConnectionGraphStore = LmdbGraphStore(pod, directory)

    override fun create(pod: PodRef) = Unit

    override fun drop(pod: PodRef) = forPod(pod).clearPod()

    override fun close(timeout: Duration) = directory.end(timeout)
  }

  /** [pod]'s store, in [directory]. */
  private class LmdbGraphStore(pod: PodRef, private val directory: StoreDirectory) : ConnectionGraphStore(pod) {

    override fun <T> withConnection(block: (RepositoryConnection) -> T): T = directory.use(block)

    /** LmdbStore holds a language tag in lower case, and every other literal as written. */
    override fun stored(literal: Literal): Literal {
      val tag = literal.language.orElse(null) ?: return literal
      val held = tag.lowercase()
      return if (held == tag) literal else values.createLiteral(literal.label, held, literal.baseDirection)
    }
  }

  /**
   * The LmdbStore in [path], opened by [openStore] on its first use. A use holds it open:
   * [closeIfUnusedSince] skips a store in use, and [end] waits for its uses.
   */
  private class StoreDirectory(val path: Path, private val openStore: () -> Repository) {

    /** Read by each use, written to close the store. */
    private val uses = ReentrantReadWriteLock()

    /** Written, as [ended] is, under this object's monitor. */
    @Volatile
    private var repository: Repository? = null

    private var ended = false

    @Volatile
    var lastUse: Long = System.nanoTime()
      private set

    val isOpen: Boolean get() = repository != null

    fun <T> use(block: (RepositoryConnection) -> T): T = uses.read {
      try {
        connect().use(block)
      } finally {
        lastUse = System.nanoTime()
      }
    }

    fun closeIfUnusedSince(since: Long) {
      if (!uses.writeLock().tryLock()) return
      try {
        if (lastUse - since <= 0) shutDown()
      } finally {
        uses.writeLock().unlock()
      }
    }

    /**
     * Closes the store for good: a use after it fails. The uses under way get [timeout] to end, and
     * RDF4J then cancels what they still run.
     */
    fun end(timeout: Duration) {
      synchronized(this) { ended = true }
      val over = uses.writeLock().tryLock(timeout.toNanos(), TimeUnit.NANOSECONDS)
      try {
        if (!over) logger.warn { "The store in $path is still in use after the time it had to end, and closes now" }
        shutDown()
      } finally {
        if (over) uses.writeLock().unlock()
      }
    }

    /**
     * A connection to the store, opened here if it is not. Never while [shutDown] runs: RDF4J opens a
     * repository again that is asked for a connection after its shutdown.
     */
    private fun connect(): RepositoryConnection = synchronized(this) {
      check(!ended) { "the store in $path was dropped, or the server is stopping" }
      val open = repository ?: run {
        logger.debug { "Opening the store in $path" }
        openStore().also { repository = it }
      }
      open.connection
    }

    private fun shutDown() = synchronized(this) {
      repository?.let {
        logger.debug { "Closing the store in $path" }
        it.shutDown()
      }
      repository = null
    }
  }

  private companion object {

    private val logger = KotlinLogging.logger {}

    /** What a dropped pod's directory is renamed to start with: no pod name starts with a dot. */
    const val DROPPED = ".dropped-"

    /** The longest the idle closer waits between two looks, whatever the idle timeout. */
    val IDLE_CHECK_MAX: Duration = Duration.ofMinutes(1)

    /** What [close] without a timeout gives the uses under way. */
    val CLOSE_WAIT: Duration = Duration.ofSeconds(10)

    /** What a drop gives the reads of the pod under way. It holds the pod's write block meanwhile. */
    val DROP_WAIT: Duration = Duration.ofSeconds(5)

    /** `cspo` reads and clears a context without scanning the store. */
    const val INDEXES = "spoc,posc,cspo"

    /**
     * The values a pod's own store caches. RDF4J sizes the cache for one store per JVM, by default up
     * to a sixteenth of the heap; this is the least it takes on a small heap.
     */
    const val POD_VALUE_CACHE = 4 * 1024

    /**
     * The size each of the two maps of a pod's own store starts with, 1 GiB. A map is address space:
     * the file takes what the store holds. RDF4J starts at 10 MiB, and growing a map stops every
     * access to the store until its reads are over.
     */
    const val POD_MAP_BYTES = 1L shl 30

    /** How long a pod's store that must grow waits for its reads, before it cuts them off. */
    val POD_GROWTH_WAIT: Duration = Duration.ofSeconds(5)

    val values: SimpleValueFactory = SimpleValueFactory.getInstance()

    /** The store in [path], opened with what every store shares and what [settings] adds. */
    fun lmdbRepository(path: Path, config: LmdbGraphStoreConfig, settings: LmdbStoreConfig.() -> Unit): Repository {
      val all = LmdbStoreConfig().setTripleIndexes(INDEXES).setForceSync(config.forceSync).apply(settings)
      return SailRepository(LmdbStore(path.toFile(), all)).apply { init() }
    }

    /**
     * Makes [data] where it is not there, open to the server's own account alone: the files in it hold
     * every pod's statements. A directory that is there keeps its permissions.
     */
    fun createDataDirectory(data: Path) {
      data.parent?.let(Files::createDirectories)
      if ("posix" in data.fileSystem.supportedFileAttributeViews()) {
        Files.createDirectories(data, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
      } else {
        Files.createDirectories(data)
      }
    }

    /**
     * The directory of [partition]'s stores below [data], made on the first start. Its name records
     * the partition: this fails where [data] holds another's.
     */
    fun storesDirectory(data: Path, partition: Partition): Path {
      val other = Partition.entries.firstOrNull { it != partition && isDirectory(data.resolve(it.directory)) }
      check(other == null) {
        "$data holds stores partitioned $other, and this server is configured $partition. " +
          "Changing the partition moves every pod to a new data directory."
      }
      return Files.createDirectories(data.resolve(partition.directory))
    }

    @OptIn(ExperimentalPathApi::class)
    fun deleteTree(path: Path) = path.deleteRecursively()

    /**
     * Whether [path] is a directory, `false` only where nothing is there. `Files.isDirectory` also
     * answers `false` where it cannot look, such as a parent the process may not search; this throws.
     */
    fun isDirectory(path: Path): Boolean = try {
      Files.readAttributes(path, BasicFileAttributes::class.java).isDirectory
    } catch (e: NoSuchFileException) {
      false
    }
  }
}
