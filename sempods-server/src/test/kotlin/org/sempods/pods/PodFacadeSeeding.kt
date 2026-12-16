package org.sempods.pods

import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Model
import org.sempods.SempodsFacade
import org.sempods.pods.contexts.persist.PodContextsDao
import org.sempods.sempodsInjector
import org.sempods.spec.PodRef
import java.net.URI

/**
 * Writes [model] as [resourceUri]'s statements in each context the model names: one write per
 * context, through [PodFacade.patchResource], as a client's `PUT` per context would. The resource's
 * statements in other contexts stay as they are. A context not yet registered is registered first,
 * since a write that adds statements needs one.
 *
 * @return whether any of the writes changed the store.
 */
internal fun PodFacade.seedResource(pod: PodRef, resourceUri: URI, model: Model): Boolean =
  model.contexts().map { context ->
    registerTestContexts(pod.name, URI((context as IRI).stringValue()))
    patchResource(
      pod = pod,
      resourceUri = resourceUri,
      contextUri = URI((context as IRI).stringValue()),
      replacementModel = model.filter(null, null, null, context),
    )
  }.any { it }

/**
 * Registers [contexts] on [podName] straight in the registry, wherever their IRIs live: a write that
 * adds statements needs a registered context ([PodFacade.patchResource]).
 */
internal fun registerTestContexts(podName: String, vararg contexts: URI) {
  val podId = checkNotNull(sempodsInjector.getInstance(SempodsFacade::class.java).getPodId(podName)) { "no pod $podName" }
  val registry = sempodsInjector.getInstance(PodContextsDao::class.java)
  contexts.forEach { registry.create(podId, it.toString(), label = null, description = null, createdBy = "test") }
}
