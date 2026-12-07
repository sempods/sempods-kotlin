package org.sempods.query.spi

import org.eclipse.rdf4j.repository.RepositoryConnection
import org.sempods.spec.PodRef

/**
 * A connection to a pod's RDF store, for a deployment that keeps its pods' statements in an RDF4J
 * repository of its own. [org.sempods.pods.store.spi.PodGraphStores] replaces it; a deployment that
 * still binds this one binds [org.sempods.query.impls.connections.PodConnectionsGraphStores] over it.
 *
 * The connection exposes [pod]'s statements and no other pod's, in their contexts. That is the pod
 * boundary: a read without a scope of contexts reads everything the connection exposes. A scope
 * narrows the read to contexts within the pod as a `Dataset`, and the store applies it the way
 * RDF4J's own stores do. Reads only.
 */
@Deprecated(
  message = "Bind org.sempods.pods.store.spi.PodGraphStores instead; see docs/migration/0.4.md.",
)
interface PodConnections {

  /**
   * Run [block] with a connection to [pod]'s store, and close the connection when it returns.
   * [block] only reads. An implementation that holds no store for [pod] throws the `ApiException`
   * of [org.sempods.commons.jaxrs.errors.ApiErrors.throwNotFoundError]: this server answers `404`.
   * Any other exception is a `500`.
   */
  fun <T> withConnection(pod: PodRef, block: (RepositoryConnection) -> T): T
}
