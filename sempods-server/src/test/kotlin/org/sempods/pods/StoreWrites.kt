package org.sempods.pods

import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Model
import org.eclipse.rdf4j.model.impl.LinkedHashModel
import org.sempods.pods.store.spi.CommitReceipt
import org.sempods.pods.store.spi.GraphChange
import org.sempods.pods.store.spi.GraphScope
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.rdf.toIri
import java.net.URI

/*
 * Whole-resource writes for tests that set a store up, each made of writes of one context: the
 * seam has no write that spans contexts.
 */

/**
 * Writes [change] as the pod layer would: through the pod's journal on the in-memory store
 * ([InMemoryPodRepository.write]), as the record after the last one applied on any other store.
 */
internal fun PodGraphStore.write(change: GraphChange): CommitReceipt = when (this) {
  is InMemoryPodRepository -> write(change)
  else -> applyNext(change)
}

/** Applies [change] as the record after the one this store applied last. */
internal fun PodGraphStore.applyNext(change: GraphChange?): CommitReceipt =
  checkNotNull(apply((applied() ?: -1) + 1, change)) { "a record after the last one applied is applied" }

/**
 * Makes [model] the statements of [uri] in this store: one write per context that [model] names or
 * the store holds the resource in, each the delta against what the store holds there.
 *
 * @return whether any write changed the store.
 */
internal fun PodGraphStore.writeResource(uri: URI, model: Model): Boolean {
  val subject = uri.toIri()
  val current = resource(subject, GraphScope.AllContexts)
  val contexts = (current.contexts() + model.contexts()).filterIsInstance<IRI>().toSet()
  return contexts.map { context ->
    val delta = netDelta(
      context,
      current = current.filter(subject, null, null, context),
      target = model.filter(subject, null, null, context),
    )
    write(delta).changed
  }.any { it }
}

/** Removes [uri]'s statements in [context]: one write. */
internal fun PodGraphStore.removeFromContext(uri: URI, context: URI): Boolean {
  val contextIri = context.toIri()
  val current = resource(uri.toIri(), GraphScope.Contexts(listOf(contextIri)))
  return write(GraphChange.Delta(contextIri, added = emptyList(), removed = current)).changed
}

/** Removes [uri] from every context it has: one write per context. */
internal fun PodGraphStore.deleteResource(uri: URI): Boolean = writeResource(uri, LinkedHashModel())

/** Drops [context]: one write. */
internal fun PodGraphStore.dropContext(context: URI): Boolean = write(GraphChange.DropContext(context.toIri())).changed
