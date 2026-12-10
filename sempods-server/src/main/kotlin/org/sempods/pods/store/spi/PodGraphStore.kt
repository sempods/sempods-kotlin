package org.sempods.pods.store.spi

import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Model
import org.eclipse.rdf4j.query.GraphQueryResult
import org.eclipse.rdf4j.query.TupleQueryResult

/**
 * One pod's statements, as the pod layer reads and writes them. [PodGraphStores] hands it out.
 *
 * Every read names its scope, and the store keeps it inside the pod: a store that holds many pods
 * maps the pod's contexts onto its own graphs and bounds the scope by that mapping, so it never has
 * to infer the pod from anything else. A read sees context IRIs only — `GRAPH ?g` binds the pod's
 * contexts, and `GRAPH <c>` sees all of a context however the store keeps it.
 *
 * A resource is its own-subject statements, and blank nodes are forbidden
 * ([org.sempods.pods.ResourceBoundary]), so the resource reads below need no closure. Statements
 * keep their context.
 *
 * The SPARQL reads hand their result to a block and close it when the block returns; the block must
 * not keep it.
 *
 * Writes are [commit]s, and the pod layer runs one at a time per pod: it reads, decides and stages
 * a [GraphChange] in its write block, which no other write to the pod enters (`write-through.md`
 * §"The write block"). The store keeps its state between the block's read and its commit only in
 * that sense; it holds no transaction across them.
 */
interface PodGraphStore {

  /**
   * The statements with [subject] as their subject in [scope], each in its context; empty when there
   * are none. A statement held in two contexts is there twice.
   */
  fun resource(subject: IRI, scope: GraphScope): Model

  /**
   * Whether [subject] has a statement in [scope] and, when [types] is given, an `rdf:type` among
   * them in that scope. An empty [types] matches nothing.
   */
  fun exists(subject: IRI, types: Set<IRI>?, scope: GraphScope): Boolean

  /** The subjects of the statements in [context] whose object is [target], `rdf:type` left out. */
  fun referencing(target: IRI, context: IRI): Set<IRI>

  /** Runs a `SELECT` and hands its result to [result]. */
  fun <T> select(query: SparqlRead, scope: GraphScope, result: (TupleQueryResult) -> T): T

  /** Runs an `ASK`. */
  fun ask(query: SparqlRead, scope: GraphScope): Boolean

  /** Runs a `CONSTRUCT` or `DESCRIBE` and hands its statements to [result]. */
  fun <T> construct(query: SparqlRead, scope: GraphScope, result: (GraphQueryResult) -> T): T

  /**
   * Applies [change] and answers what it changed. A reader sees the state before the commit or the
   * state after it, never one in between
   * ([RFC 5789 §2](https://www.rfc-editor.org/rfc/rfc5789#section-2)), and every read that starts
   * after the commit returns sees its change.
   *
   * A store that finds a statement of a [GraphChange.Delta] already there or already gone answers
   * with what it actually changed: the receipt is net against the store, whatever the delta said.
   * A store that matches literals by value counts only as far as [CommitReceipt] says.
   */
  fun commit(change: GraphChange): CommitReceipt
}
