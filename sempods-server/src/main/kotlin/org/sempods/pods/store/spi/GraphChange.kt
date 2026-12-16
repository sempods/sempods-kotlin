package org.sempods.pods.store.spi

import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Literal
import org.eclipse.rdf4j.model.Model
import org.eclipse.rdf4j.model.Statement
import org.eclipse.rdf4j.model.impl.LinkedHashModel
import org.eclipse.rdf4j.model.impl.SimpleValueFactory

/**
 * What one [PodGraphStore.commit] changes, in one context: no write spans contexts
 * ([`SPS-CRUD-013`](https://github.com/sempods/sempods-spec/blob/main/spec/core/lod-crud.md#SPS-CRUD-013)).
 * Deleting a resource in all its contexts is [PodGraphStores.drop]'s business when a pod goes, never
 * a change.
 */
sealed interface GraphChange {

  /** The context this change is confined to. */
  val context: IRI

  /**
   * Statements [added] to [context] and [removed] from it. The pod layer computes both against the
   * state its write block read at the head, so the delta is net: nothing in [added] is held yet,
   * everything in [removed] is, and no statement is in both.
   *
   * Both hold statements of [context] alone: each statement passed in has [context] or no context,
   * and is held here in [context]. Every subject is an IRI. Every object [added] is an IRI or a
   * literal (`write-through.md` §"Resource boundary"); one [removed] may be another term, a blank node
   * say, so a value stored before that rule can still go. Both are read-only, so what was checked
   * here holds in every backend.
   */
  class Delta(
    override val context: IRI,
    added: Collection<Statement>,
    removed: Collection<Statement>,
  ) : GraphChange {

    val added: Model = inContext(added).also { model ->
      require(model.all { it.`object` is IRI || it.`object` is Literal }) {
        "a delta adds a value that is neither an IRI nor a literal; pod data is IRI- and literal-valued"
      }
    }.unmodifiable()

    val removed: Model = inContext(removed).unmodifiable()

    init {
      require(this.added.none { it in this.removed }) { "a statement is both added to and removed from $context" }
    }

    /** Whether this delta changes nothing. */
    fun isEmpty(): Boolean = added.isEmpty() && removed.isEmpty()

    private fun inContext(statements: Collection<Statement>): Model = statements.mapTo(LinkedHashModel()) { st ->
      require(st.context == null || st.context == context) {
        "a delta of $context carries a statement of ${st.context}"
      }
      require(st.subject is IRI) { "a delta carries a statement about a blank node; a resource is named by an IRI" }
      values.createStatement(st.subject, st.predicate, st.`object`, context)
    }

    override fun toString(): String = "Delta($context, +${added.size}, -${removed.size})"
  }

  /** Every statement in [context] goes. The context's registry row is the pod layer's. */
  data class DropContext(override val context: IRI) : GraphChange

  private companion object {
    val values: SimpleValueFactory = SimpleValueFactory.getInstance()
  }
}

/**
 * What a [PodGraphStore.commit] changed: the statements it added and the ones it removed, each in
 * its context. Net, so a statement the store already held is not in [added], and one it did not
 * hold is not in [removed]. Both are read-only.
 *
 * A store that matches a literal by its value, as TDB2 does, and cannot say which statement it
 * matched names each statement as the change wrote it. Its [added] may then name a literal it held
 * already, beside the removal of another literal of that subject and predicate, or two spellings
 * of one value that it holds as one. A commit that only spells a value another way counts as a
 * change. `ConnectionGraphStore` over SPARQL text is such a store.
 *
 * An empty receipt is a commit that changed nothing. The change sequence that names a commit
 * arrives with the pod's journal ([#143](https://github.com/sempods/sempods-kotlin/issues/143)).
 */
class CommitReceipt internal constructor(added: Model, removed: Model, copy: Boolean) {

  /** A receipt of copies of [added] and [removed]. */
  constructor(added: Model, removed: Model) : this(added, removed, copy = true)

  val added: Model = if (copy) LinkedHashModel(added).unmodifiable() else added.unmodifiable()

  val removed: Model = if (copy) LinkedHashModel(removed).unmodifiable() else removed.unmodifiable()

  /** Whether the commit changed the store. */
  val changed: Boolean get() = added.isNotEmpty() || removed.isNotEmpty()

  override fun toString(): String = "CommitReceipt(+${added.size}, -${removed.size})"

  companion object {

    /** A commit that changed nothing. */
    @JvmStatic
    fun unchanged(): CommitReceipt = CommitReceipt(LinkedHashModel(), LinkedHashModel())

    /**
     * A receipt that keeps [added] and [removed] as read-only views rather than copying them, so a
     * large commit does not hold its statements twice. The caller hands both over and changes
     * neither afterwards.
     */
    internal fun taking(added: Model, removed: Model): CommitReceipt = CommitReceipt(added, removed, copy = false)
  }
}
