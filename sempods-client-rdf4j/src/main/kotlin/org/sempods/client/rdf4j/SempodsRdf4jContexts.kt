package org.sempods.client.rdf4j

import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Model
import org.eclipse.rdf4j.model.impl.LinkedHashModel
import org.eclipse.rdf4j.model.impl.SimpleValueFactory
import org.eclipse.rdf4j.model.vocabulary.SD
import org.eclipse.rdf4j.rio.RDFFormat
import org.eclipse.rdf4j.rio.RDFHandler
import org.eclipse.rdf4j.rio.helpers.StatementCollector
import org.sempods.client.SempodsBodyReader
import org.sempods.client.SempodsContextCreate
import org.sempods.client.SempodsGraphFormat
import org.sempods.client.SempodsPodContexts
import org.sempods.client.SempodsResponse
import java.io.IOException

/**
 * [SempodsPodContexts] with a [Model] for the registry's answers — the catalogue, one context's
 * description, the description a creation or a replacement answers with — and for everything in
 * one context.
 *
 * ```java
 * Model catalogue = rdf.contexts().listModel().getBody();
 * Model tasks = rdf.contexts().create(tasksIri, SempodsContextCreate.fields().withLabel("Tasks")).getBody();
 * ```
 *
 * **Every read asks for N-Quads**, which a registry serves as a resource route does (SPS-CTX-031), so a
 * statement keeps the context the pod put it in. A body that does not parse as N-Quads is a
 * [org.sempods.client.SempodsDecodingException] with the answer's status and headers.
 *
 * **An export is read while it arrives** ([SempodsPodContexts.export]), into a handler or into a model,
 * and every statement carries the exported context: the query answers triples. What the handler throws,
 * and an `IOException` of the connection, reach the caller as they are; a body that does not parse is a
 * decoding failure, after the statements before it were handed on.
 *
 * Addresses, answers, entity tags and the resend are [SempodsPodContexts]'. Removing a context answers
 * no graph, so it stays there.
 */
class SempodsRdf4jContexts private constructor(
  private val core: SempodsPodContexts,
) {

  /**
   * The IRIs of the contexts the session sees: what the catalogue names with `sd:namedGraph`
   * (SPS-CTX-033), in the order the pod wrote them and without repeats.
   *
   * A pod the server does not know answers `404`, whose body is null here as it is for every read of
   * this group ([SempodsResponse]) — no catalogue rather than a failure. What each context *is*, and
   * what this session may do with it, is in [listModel]'s graph; this is the membership alone.
   */
  @JvmOverloads
  @Throws(IOException::class)
  fun listIris(ifNoneMatch: String? = null): SempodsResponse<List<IRI>> =
    listModel(ifNoneMatch).map { catalogue ->
      catalogue.filter { it.predicate == SD.NAMED_GRAPH_PROPERTY }
        .mapNotNull { it.`object` as? IRI }
        .distinct()
    }

  /** The catalogue of the contexts the session sees, unchanged from [ifNoneMatch] with `304`. */
  @JvmOverloads
  @Throws(IOException::class)
  fun listModel(ifNoneMatch: String? = null): SempodsResponse<Model> {
    val answer = core.listBytes(SempodsGraphFormat.N_QUADS, ifNoneMatch)
    return answer.map { Rdf4jCodec.readNQuads(it, answer.url) }
  }

  /** What the registry holds for [contextUri] (SPS-CTX-024). */
  @JvmOverloads
  @Throws(IOException::class)
  fun getModel(contextUri: String, ifNoneMatch: String? = null): SempodsResponse<Model> {
    val answer = core.getBytes(contextUri, SempodsGraphFormat.N_QUADS, ifNoneMatch)
    return answer.map { Rdf4jCodec.readNQuads(it, answer.url) }
  }

  /**
   * Creates the context [contextUri] and reads the description the pod answers with: `201`, or `412`
   * without a model for one that was there already ([SempodsPodContexts.create]).
   */
  @JvmOverloads
  @Throws(IOException::class)
  fun create(
    contextUri: String,
    body: SempodsContextCreate = SempodsContextCreate.fields(),
  ): SempodsResponse<Model> {
    val answer = core.create(contextUri, body, SempodsGraphFormat.N_QUADS)
    return answer.map { Rdf4jCodec.readNQuads(it, answer.url) }
  }

  /**
   * Replaces the label, description and visibility of [contextUri] with those of [body], under
   * [ifMatch], and reads the description the pod answers with: `200`, or `412` without a model where
   * [ifMatch] does not hold ([SempodsPodContexts.replace]).
   *
   * A tag for [ifMatch] comes from [getModel], which reads N-Quads as this call does.
   */
  @Throws(IOException::class)
  fun replace(contextUri: String, body: SempodsContextCreate, ifMatch: String): SempodsResponse<Model> {
    val answer = core.replace(contextUri, body, ifMatch, SempodsGraphFormat.N_QUADS)
    return answer.map { Rdf4jCodec.readNQuads(it, answer.url) }
  }

  /** Everything the session may read in [contextUri], handed to [handler] as it arrives; the body is the number of statements. */
  @Throws(IOException::class)
  fun export(contextUri: String, handler: RDFHandler): SempodsResponse<Long> {
    val context = values.createIRI(contextUri)
    val reader = SempodsBodyReader { body -> readStatements(body, RDFFormat.NQUADS, contextUri, handler, context) }
    return core.export(contextUri, reader).map { it.countOrThrow() }
  }

  /** The same export as a model: the whole context in memory, with no limit on its size. */
  @Throws(IOException::class)
  fun exportModel(contextUri: String): SempodsResponse<Model> {
    val model = LinkedHashModel()
    return export(contextUri, StatementCollector(model)).map { model }
  }

  internal companion object {

    @JvmSynthetic
    internal fun of(core: SempodsPodContexts): SempodsRdf4jContexts = SempodsRdf4jContexts(core)

    private val values: SimpleValueFactory = SimpleValueFactory.getInstance()
  }
}
