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
 * The pod's journal decides every write, and the store applies the decided records in their order
 * (`write-through.md` §"The commit"): the pod layer reads, decides and stages a [GraphChange] in its
 * write block, which no other write to the pod enters, asks the store what it changes ([net]),
 * decides it as record *n*, and has the store [apply] it. The store keeps its state between the
 * block's read and its apply only in that sense; it holds no transaction across them.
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
   * The sequence of the last record of the pod's journal this store applied, or `null` where it
   * applied none: a new store, or one whose statements no journal wrote. The store keeps it with its
   * statements: once [apply] returns, the change and this sequence survive a crash of the machine
   * together, so the journal may delete the records up to it.
   */
  fun applied(): Long?

  /**
   * What [change] would change in this store now, without changing it: the statements of a
   * [GraphChange.Delta]'s `added` it does not hold and those of its `removed` it holds, or every
   * statement of a [GraphChange.DropContext]'s context. Net against the store, as [apply] counts.
   */
  fun net(change: GraphChange): CommitReceipt

  /**
   * Applies record [sequence] of the pod's journal, [change] or none for a record that changes no
   * statement, and moves [applied] to it, both in one atomic step (invariants R3 and R4): a reader
   * sees the state before or after it, never one in between
   * ([RFC 5789 §2](https://www.rfc-editor.org/rfc/rfc5789#section-2)), and every read that starts
   * after it returns sees its change.
   *
   * The store applies a record only on top of the one before it, record 0 on a store that applied
   * none. A record at or below [applied] is a late apply: it changes nothing and answers `null`. A
   * record further on fails, since the ones between are missing.
   *
   * Answers what it changed, net against the store as [net] counts. A store that matches literals by
   * value counts only as far as [CommitReceipt] says.
   */
  fun apply(sequence: Long, change: GraphChange?): CommitReceipt?
}
