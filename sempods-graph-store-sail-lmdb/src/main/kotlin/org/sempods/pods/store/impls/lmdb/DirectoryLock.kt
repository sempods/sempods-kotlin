package org.sempods.pods.store.impls.lmdb

import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * What keeps a data directory with one [LmdbGraphStores] at a time, until [close].
 *
 * A lock on [FILE] keeps other processes out. On Linux and macOS a process loses it once it closes
 * any channel on the file, so a second instance in this process is refused by [heldHere], before it
 * opens the file.
 */
internal class DirectoryLock private constructor(
  private val directory: Path,
  private val channel: FileChannel,
) : AutoCloseable {

  private val closed = AtomicBoolean()

  /** Frees the directory. A second call does nothing: the directory may be another instance's by then. */
  override fun close() {
    if (!closed.compareAndSet(false, true)) return
    try {
      channel.close()
    } finally {
      heldHere.remove(directory)
    }
  }

  companion object {

    /** The file in the data directory that its instance locks. */
    const val FILE = "sempods-graph-store.lock"

    /** The directories this process holds, each by its real path. */
    private val heldHere = ConcurrentHashMap.newKeySet<Path>()

    /** Locks [data], or fails with an [IllegalStateException] where another instance holds it. */
    fun on(data: Path): DirectoryLock {
      val directory = data.toRealPath()
      check(heldHere.add(directory)) { "$data is in use: another graph store instance of this process holds it" }
      try {
        val file = directory.resolve(FILE)
        val channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        try {
          checkNotNull(channel.tryLock()) { "$data is in use: another process holds $file" }
        } catch (e: Exception) {
          channel.close()
          throw e
        }
        return DirectoryLock(directory, channel)
      } catch (e: Exception) {
        heldHere.remove(directory)
        throw e
      }
    }
  }
}
