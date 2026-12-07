package org.sempods.pods.store.spi

import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Model
import org.eclipse.rdf4j.query.GraphQueryResult
import org.eclipse.rdf4j.query.TupleQueryResult

/**
 * One pod's statements, as the pod layer reads them. [PodGraphStores] hands it out.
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
 */
interface PodGraphStore {

  /** The statements with [subject] as their subject in [scope]; empty when there are none. */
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
}
