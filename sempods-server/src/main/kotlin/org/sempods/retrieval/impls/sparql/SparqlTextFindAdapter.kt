package org.sempods.retrieval.impls.sparql

import com.google.inject.Inject
import org.sempods.query.SparqlQueryService
import org.sempods.query.SparqlSandbox
import org.sempods.retrieval.FindAdapter
import org.sempods.retrieval.FindRequest
import org.sempods.retrieval.FindSandbox
import org.eclipse.rdf4j.model.Model
import org.eclipse.rdf4j.model.impl.LinkedHashModel

/**
 * The PoC `find` engine: pure SPARQL substring match over literals, no new infrastructure.
 * Self-scopes by reading `sandbox.effectiveScope()` (the optional caller context downscope, else the
 * readable ceiling) as the query's scope, so the store enforces the visible contexts for this adapter.
 *
 * Known limitation (accepted for the PoC): `CONTAINS` over all literals is a full scan — no
 * index, no ranking, no semantic recall. A vector / OpenSearch engine replaces it later behind
 * the same [FindAdapter] contract, in a sibling `impls` package.
 */
class SparqlTextFindAdapter @Inject constructor(
  private val sparqlQueryService: SparqlQueryService,
) : FindAdapter {

  /** It matches on the pod's own store, in the same scope as the expansion. */
  override val selfScoped: Boolean get() = true

  override fun find(request: FindRequest, sandbox: FindSandbox): Model {
    if (request.tokens.isEmpty()) return LinkedHashModel()
    // Fail-closed: an empty effective scope (downscope onto only unreadable/unknown contexts) must
    // match nothing, and no store is asked for it — see FindSandbox.matchesNothing.
    if (sandbox.matchesNothing()) return LinkedHashModel()
    val query = FindQueryBuilder.textMatch(request)
    return sparqlQueryService.executeSelectToQuadModel(
      pod = sandbox.credentials.pod,
      query = query.sparql,
      scope = SparqlSandbox.scope(sandbox.effectiveScope()),
      bindings = query.bindings,
    )
  }
}
