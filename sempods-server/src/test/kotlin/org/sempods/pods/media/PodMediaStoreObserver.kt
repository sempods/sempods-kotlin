package org.sempods.pods.media

import org.sempods.commons.trace.TraceContextHolder
import org.sempods.pods.PodId
import java.io.InputStream
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/**
 * The [PodMediaStore] the suite binds: [real], with a [PodMediaStoreTestImpl] in its place for the
 * trace that asks for one.
 *
 * Written out rather than a [org.sempods.commons.guice.GuiceAppTestProxy]: the store throws its
 * implementation's own checked exceptions, such as a `NoSuchFileException` from [open], and a JDK
 * proxy hands those on only wrapped in an `UndeclaredThrowableException`.
 */
class PodMediaStoreObserver(private val real: PodMediaStore) : PodMediaStore {

  private val testImpls = ConcurrentHashMap<String, PodMediaStoreTestImpl>()

  /** Runs [block] with a fresh [PodMediaStoreTestImpl] storing this trace's media. */
  fun <R> observeWithTestImpl(block: (delegate: PodMediaStoreTestImpl) -> R): R =
    TraceContextHolder.withInherited { bound ->
      val testImpl = PodMediaStoreTestImpl(real)
      check(testImpls.putIfAbsent(bound.traceId, testImpl) == null) { "Trace '${bound.traceId}' already observes the media store" }
      try {
        block(testImpl)
      } finally {
        testImpls.remove(bound.traceId, testImpl)
      }
    }

  override fun put(ref: PodMediaRef, contentType: String, source: Path) = current().put(ref, contentType, source)

  override fun open(ref: PodMediaRef): InputStream = current().open(ref)

  override fun delete(ref: PodMediaRef) = current().delete(ref)

  override fun exists(ref: PodMediaRef): Boolean = current().exists(ref)

  override fun <T> iterate(podId: PodId?, after: String?, consume: (Sequence<MediaEntry>) -> T): T =
    current().iterate(podId, after, consume)

  private fun current(): PodMediaStore = TraceContextHolder.getTraceId()?.let(testImpls::get) ?: real
}
