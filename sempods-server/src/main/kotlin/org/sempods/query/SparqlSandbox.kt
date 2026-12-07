package org.sempods.query

import org.sempods.pods.store.spi.GraphScope
import org.sempods.rdf.toIri
import java.net.URI

object SparqlSandbox {

  /**
   * `true` means the caller is authenticated/anonymous but has no readable contexts. No store is
   * asked then: the caller answers with an empty result first
   * ([`SPS-SPARQL-010`](https://github.com/sempods/sempods-spec/blob/main/spec/core/sparql.md#SPS-SPARQL-010)).
   */
  fun matchesNothing(restrictedContexts: Set<URI>?): Boolean = restrictedContexts?.isEmpty() == true

  /**
   * The scope a read of [restrictedContexts] has: every context of the pod for `null`, those
   * contexts otherwise. An empty set has no scope and must be answered by [matchesNothing] first.
   */
  fun scope(restrictedContexts: Set<URI>?): GraphScope {
    restrictedContexts ?: return GraphScope.AllContexts
    require(restrictedContexts.isNotEmpty()) {
      "empty restrictedContexts must be short-circuited before a store is asked"
    }
    return GraphScope.Contexts(restrictedContexts.map(URI::toIri))
  }
}
