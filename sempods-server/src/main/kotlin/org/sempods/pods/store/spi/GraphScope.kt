package org.sempods.pods.store.spi

import org.eclipse.rdf4j.model.IRI

/**
 * Which of a pod's contexts a read sees. The pod layer derives it from what the caller may read; the
 * store maps it onto its own graphs and reads nothing outside the pod
 * ([`SPS-SPARQL-007`](https://github.com/sempods/sempods-spec/blob/main/spec/core/sparql.md#SPS-SPARQL-007)).
 *
 * No scope is empty. A caller who may read no context is answered before a store is asked
 * ([`SPS-SPARQL-010`](https://github.com/sempods/sempods-spec/blob/main/spec/core/sparql.md#SPS-SPARQL-010)),
 * so [Contexts] refuses an empty set.
 */
sealed interface GraphScope {

  /**
   * Every context of the pod. A query's own `FROM` and `FROM NAMED` narrow it, and never reach past
   * the pod.
   */
  data object AllContexts : GraphScope

  /**
   * These contexts and no other: their union is the default graph, and each of them is a named
   * graph. A context the pod does not hold reads nothing. A query's own `FROM` and `FROM NAMED` do
   * not widen it
   * ([`SPS-SPARQL-008`](https://github.com/sempods/sempods-spec/blob/main/spec/core/sparql.md#SPS-SPARQL-008)).
   */
  class Contexts(contexts: Collection<IRI>) : GraphScope {

    val contexts: Set<IRI> = contexts.toSet()

    init {
      require(this.contexts.isNotEmpty()) { "a scope names at least one context; answer an empty one before asking a store" }
    }

    override fun equals(other: Any?): Boolean = other is Contexts && other.contexts == contexts

    override fun hashCode(): Int = contexts.hashCode()

    override fun toString(): String = "Contexts($contexts)"
  }
}
