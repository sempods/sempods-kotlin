package org.sempods.pods

import org.eclipse.rdf4j.model.Model
import org.sempods.pods.store.spi.PodGraphStore
import java.net.URI

/**
 * Per-pod RDF store: the reads of [PodGraphStore], and the resource-level writes below. Each pod
 * gets its own [PodRepository] instance.
 *
 * Both writes and reads go against the in-memory store ([InMemoryPodRepository]); MongoDB holds the
 * per-context backup the store is rebuilt from, written as a side effect of each committed write.
 * See `write-through.md`.
 */
interface PodRepository : PodGraphStore {

  /**
   * Runs [block] while no other write to this pod can run, so that reading a resource, deciding and
   * writing it back is one step. Writes made inside [block] do not wait for themselves.
   *
   * Every write that computes the new state of a resource from a read of it needs this. Two such
   * writes computed from the same read would otherwise each drop what the other changed, and two
   * conditional writes could both pass a precondition that only one may.
   */
  fun <T> exclusively(block: () -> T): T

  /** Write a resource model. Returns true if the store was modified (an isomorphic write is a no-op). */
  fun putResource(uri: URI, model: Model): Boolean

  /** Remove all outgoing statements of a resource in a given context. Returns true if modified. */
  fun removeFromContext(uri: URI, context: URI): Boolean

  /** Remove an entire context from all resources in this pod. Returns true if modified. */
  fun removeContext(context: URI): Boolean

  /** Fully delete a resource. Returns true if modified. */
  fun deleteResource(uri: URI): Boolean
}
