@file:Suppress("DEPRECATION")

package org.sempods.query.impls.connections

import com.google.inject.Inject
import org.eclipse.rdf4j.repository.RepositoryConnection
import org.sempods.pods.store.impls.rdf4j.ConnectionGraphStore
import org.sempods.pods.store.impls.rdf4j.ConnectionGraphStore.WholeConnection
import org.sempods.pods.store.spi.CommitReceipt
import org.sempods.pods.store.spi.GraphChange
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.pods.store.spi.PodGraphStores
import org.sempods.query.spi.PodConnections
import org.sempods.spec.PodRef

/**
 * [PodGraphStores] over a deployment's [PodConnections]: each read runs on the connection it hands
 * out for the pod. That connection exposes the pod's statements and no other pod's, so
 * [org.sempods.pods.store.spi.GraphScope.AllContexts] reads all of it, as a read without a `Dataset`
 * did before. [forPod] never answers `null`: the first read reports a pod the deployment does not
 * hold, as [PodConnections.withConnection] says.
 *
 * [PodConnections] serves reads only, so a [GraphChange.Delta] fails and resource writes answer
 * `500`. A [GraphChange.DropContext], [create] and [drop] leave the deployment's store alone, as the
 * server did before this adapter: a context or a pod is deleted from the registry, and its
 * statements in the deployment's store are the deployment's business. A deployment that writes
 * resources binds a [PodGraphStores] of its own.
 *
 * A deployment that still binds [PodConnections] binds this as its [PodGraphStores].
 */
@Deprecated(
  message = "Bind a PodGraphStores of your own. This adapter goes together with PodConnections; see docs/migration/0.4.md.",
)
class PodConnectionsGraphStores @Inject constructor(
  private val podConnections: PodConnections,
) : PodGraphStores {

  override fun forPod(pod: PodRef): PodGraphStore = object : ConnectionGraphStore(WholeConnection) {
    override fun <T> withConnection(block: (RepositoryConnection) -> T): T = podConnections.withConnection(pod, block)

    /** A context's removal leaves the deployment's statements alone; a delta fails. */
    override fun net(change: GraphChange): CommitReceipt = when (change) {
      is GraphChange.DropContext -> CommitReceipt.unchanged()
      is GraphChange.Delta -> throw UnsupportedOperationException(
        "PodConnections serves reads only; bind a PodGraphStores of your own to write pod resources (docs/migration/0.4.md)",
      )
    }
  }

  override fun create(pod: PodRef) = Unit

  override fun drop(pod: PodRef) = Unit
}
