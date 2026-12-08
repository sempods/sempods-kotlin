package org.sempods.pods

import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Model
import org.sempods.spec.PodRef
import java.net.URI

/**
 * Writes [model] as [resourceUri]'s statements in each context the model names: one write per
 * context, through [PodFacade.patchResource], as a client's `PUT` per context would. The resource's
 * statements in other contexts stay as they are.
 *
 * @return whether any of the writes changed the store.
 */
internal fun PodFacade.seedResource(pod: PodRef, resourceUri: URI, model: Model): Boolean =
  model.contexts().map { context ->
    patchResource(
      pod = pod,
      resourceUri = resourceUri,
      contextUri = URI((context as IRI).stringValue()),
      replacementModel = model.filter(null, null, null, context),
    )
  }.any { it }
