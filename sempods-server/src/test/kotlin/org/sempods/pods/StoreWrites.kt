package org.sempods.pods

import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Model
import org.eclipse.rdf4j.model.impl.LinkedHashModel
import org.sempods.pods.store.spi.GraphChange
import org.sempods.pods.store.spi.GraphScope
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.rdf.toIri
import java.net.URI

/*
 * Whole-resource writes for tests that set a store up, each made of commits of one context: the
 * seam has no write that spans contexts.
 */

/**
 * Makes [model] the statements of [uri] in this store: one commit per context that [model] names or
 * the store holds the resource in, each the delta against what the store holds there.
 *
 * @return whether any commit changed the store.
 */
internal fun PodGraphStore.writeResource(uri: URI, model: Model): Boolean {
  val subject = uri.toIri()
  val current = resource(subject, GraphScope.AllContexts)
  val contexts = (current.contexts() + model.contexts()).filterIsInstance<IRI>().toSet()
  return contexts.map { context ->
    val now = current.filter(subject, null, null, context)
    val target = model.filter(subject, null, null, context)
    commit(
      GraphChange.Delta(
        context = context,
        added = target.filterNot { now.contains(it.subject, it.predicate, it.`object`, context) },
        removed = now.filterNot { target.contains(it.subject, it.predicate, it.`object`, context) },
      ),
    ).changed
  }.any { it }
}

/** Removes [uri]'s statements in [context]: one commit. */
internal fun PodGraphStore.removeFromContext(uri: URI, context: URI): Boolean {
  val contextIri = context.toIri()
  val current = resource(uri.toIri(), GraphScope.Contexts(listOf(contextIri)))
  return commit(GraphChange.Delta(contextIri, added = emptyList(), removed = current)).changed
}

/** Removes [uri] from every context it has: one commit per context. */
internal fun PodGraphStore.deleteResource(uri: URI): Boolean = writeResource(uri, LinkedHashModel())

/** Drops [context]: one commit. */
internal fun PodGraphStore.dropContext(context: URI): Boolean = commit(GraphChange.DropContext(context.toIri())).changed
