package org.sempods.pods

import com.google.inject.Inject
import org.bson.types.ObjectId
import org.sempods.commons.jaxrs.errors.ApiErrors
import org.sempods.commons.jaxrs.errors.ApiException
import org.sempods.SempodsFacade
import org.sempods.SempodsUriBuilder
import org.sempods.pods.contexts.ContextRemovalInProgressException
import org.sempods.pods.contexts.persist.PodContextDbo
import org.sempods.pods.contexts.persist.PodContextsDao
import org.sempods.pods.grants.PodGrantsFacade
import org.sempods.pods.media.persist.PodMediaDao
import org.sempods.pods.mongo.persist.PodDao
import org.sempods.pods.mongo.persist.PodDbo
import org.sempods.pods.mongo.persist.objectId
import org.sempods.pods.mongo.persist.toPodId
import org.sempods.pods.mongo.persist.toHostedPod
import org.sempods.pods.mongo.persist.toRef
import org.sempods.pods.store.spi.GraphChange
import org.sempods.pods.store.spi.GraphScope
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.pods.store.spi.PodGraphStores
import org.sempods.rdf.toIri
import org.sempods.spec.PodRef
import java.net.URI
import java.time.Instant
import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Model
import org.eclipse.rdf4j.model.Value
import org.eclipse.rdf4j.model.impl.LinkedHashModel
import org.eclipse.rdf4j.model.impl.SimpleValueFactory
import io.github.oshai.kotlinlogging.KotlinLogging

/**
 * Business logic orchestration for pod resource operations.
 *
 * The pod server's own way in: endpoints call this directly, with no service abstraction in front
 * of it. A consumer outside the process arrives over HTTP instead.
 *
 * Resources are read from and written to the store [PodGraphStores.forPod] hands out for the pod.
 * A write runs in the pod's write block ([writeBlock]): it reads what it changes in one context,
 * stages the net [GraphChange.Delta] against that read, and commits it (`write-through.md`
 * §"The write block").
 *
 * See docs/architecture/module-layering.md.
 */
class PodFacade @Inject internal constructor(
  private val sempodsFacade: SempodsFacade,
  private val podGraphStores: PodGraphStores,
  private val podDao: PodDao,
  private val podContextsDao: PodContextsDao,
  private val podGrantsFacade: PodGrantsFacade,
  private val podMediaDao: PodMediaDao,
  private val sempodsUriBuilder: SempodsUriBuilder,
  private val writeBlocks: PodWriteBlocks,
  private val removalFaults: ContextRemovalFaults,
) {

  // -- store access --

  /** [pod]'s store, or `404` where this deployment holds none. */
  private fun store(pod: PodRef): PodGraphStore =
    podGraphStores.forPod(pod) ?: throw ApiErrors.throwNotFoundError("pod", pod.name)

  /**
   * Runs [block] as [pod]'s write block: no other write to the pod runs until it returns
   * ([PodWriteBlocks]). Read the state a write decides on, check its preconditions and write it in
   * the same block; a tag the response echoes is read in it too, after the write.
   */
  internal fun <T> writeBlock(pod: PodRef, block: () -> T): T = writeBlocks.run(pod.name, block)

  /**
   * Commits the delta that turns [current] into [target], both [subject]'s statements in [context],
   * and moves the pod's `lastModifiedAt` when the store changed. Called inside [pod]'s write block,
   * with [current] read in it.
   *
   * What the write adds must keep the resource boundary ([ResourceBoundary]); what it removes need
   * not, so a statement stored before a rule can always be removed.
   */
  private fun write(pod: PodRef, subject: IRI, context: IRI, current: Model, target: Model): Boolean {
    val delta = netDelta(context, current = current, target = target)
    ResourceBoundary.requireWithinBoundary(subject, delta.added)
    if (delta.isEmpty()) return false
    requireWritableContext(pod, context, adding = !delta.added.isEmpty())
    return commit(pod, delta)
  }

  /**
   * Fails with `409` while [context] is being removed, and, for a write [adding] statements, where
   * it is not registered. Asked inside the write block, where [removeContext] sets its mark too, so
   * a write the request's own check let through either commits before the mark or meets it here.
   * A write that only removes statements reaches a context that was never registered, so data
   * stored outside the registry can still go.
   */
  private fun requireWritableContext(pod: PodRef, context: IRI, adding: Boolean) {
    val podId = sempodsFacade.getPodId(pod.name) ?: throw ApiErrors.throwNotFoundError("pod", pod.name)
    val uri = context.stringValue()
    val row = requireNotBeingRemoved(podId, URI(uri))
    if (row != null || !adding) return
    throw ApiException(
      statusCode = 409,
      errorId = CONTEXT_NOT_REGISTERED,
      errorMessage = "the context <$uri> is not registered",
    )
  }

  /** [context]'s registry row of [podId], marked or not; fails with `409` while a removal holds it. */
  private fun requireNotBeingRemoved(podId: ObjectId, context: URI): PodContextDbo? =
    podContextsDao.fetchRow(podId, context.toString())?.also {
      if (it.removingSince != null) throw ContextRemovalInProgressException(context)
    }

  /** Commits [change] to [pod]'s store and moves the pod's `lastModifiedAt` when the store changed. */
  private fun commit(pod: PodRef, change: GraphChange): Boolean {
    val changed = store(pod).commit(change).changed
    if (changed) {
      podDao.updateLastModifiedAt(pod.name)
    }
    return changed
  }

  // -- resource operations --

  /**
   * The resource's statements in [contexts], or in every context it has for `null`; `null` when it
   * has none there. A read that may see no context does not reach the store.
   */
  internal fun getResource(pod: PodRef, resourceUri: URI, contexts: Collection<URI>? = null): Model? {
    val scope = readScope(contexts) ?: return null
    return store(pod).resource(resourceUri.toIri(), scope).takeUnless { it.isEmpty() }
  }

  /** The scope of a read of [contexts], every context for `null`; `null` for a read of none. */
  private fun readScope(contexts: Collection<URI>?): GraphScope? = when {
    contexts == null -> GraphScope.AllContexts
    contexts.isEmpty() -> null
    else -> GraphScope.Contexts(contexts.map { it.toIri() })
  }

  /** [subject]'s statements in [context]; empty when it has none there. */
  private fun resourceIn(pod: PodRef, subject: IRI, context: IRI): Model =
    store(pod).resource(subject, GraphScope.Contexts(listOf(context)))

  /** Removes every statement of the resource in [contextUri]. Returns true if modified. */
  internal fun deleteFromContext(
    pod: PodRef,
    resourceUri: URI,
    contextUri: URI,
  ): Boolean = writeBlock(pod) {
    val subject = resourceUri.toIri()
    val context = contextUri.toIri()
    write(pod, subject, context, current = resourceIn(pod, subject, context), target = LinkedHashModel())
  }

  /**
   * Cascade-deletes a context: marks its registry row as being removed, drops the matching
   * `<contextUri>#read|write|manage` grants, ends the refresh families of the apps that deletion
   * leaves holding nothing, pulls the context out of every media assignment naming it, strips the
   * context from every RDF resource (resources with no remaining statements are deleted), and
   * removes the [PodContextDbo] registry row. `false` where no row exists, marked or not.
   *
   * **The whole removal runs in the pod's write block** ([PodWriteBlocks]), the mark included. No
   * write to the pod and no other removal of a context of it runs meanwhile, so a write either
   * commits before the mark or meets it ([requireWritableContext]). The row is chosen before the
   * call waits for the block, and marked by its id: a second removal of the same context waits
   * until this one is done and then finds that row gone, and a context created again under the IRI
   * meanwhile stays. A row still marked is this removal's to finish.
   *
   * **The mark comes first and the row goes last**, so a removal that stops between two steps can
   * be resumed: every step is safe to repeat, and a second call, or [resumeContextRemovals] at the
   * next start, runs them all again on the marked row. While the mark stands the context reads as
   * gone to every registry lookup, a creation under its IRI fails with
   * [ContextRemovalInProgressException], and so does every write to its statements. Once the drop
   * is decided, the row notes it ([PodContextDbo.statementsRemovedAt]), and a resumed removal skips
   * the drop, so the journal holds one record of it (R7). A stop between the drop and that note
   * leaves a second record, which removes nothing.
   *
   * The media half is a registry write and nothing more: the bytes stay, and a media left with no
   * assignment at all becomes a candidate for the sweep after its grace period
   * ([org.sempods.pods.media.PodMediaFacade.sweepUnreferenced]). Deleting them here would make an
   * accidental context deletion unrecoverable.
   *
   * Order matters for security: tokens and grants are killed *before* the data so a stale
   * session cannot snipe in between (the revocation half lives in
   * [PodGrantsFacade.revokeContextGrants], which documents that ordering and the reach). What
   * closes the re-create-with-same-URI window is the grant deletion, not a token sweep: a refresh
   * row carries feature scopes only and permissions are resolved per request, so no family holds
   * authority over a context to lose. Access tokens are self-contained and expire naturally; the
   * live context-existence check at the write endpoint blocks them meanwhile.
   *
   * Does NOT cascade into sub-contexts. `R/sub` is a separate context with its own
   * grants and resources; deleting `R` leaves them intact. Subtree *authority* however cannot
   * live on past its root: deleting `R` removes the subtree grants anchored there (`R#write**`,
   * `R#manage`, …), and [PodGrantsFacade.revokeContextGrants] then re-derives the app level so
   * delegations that were only backed by them — including ones naming a surviving descendant — go
   * with them.
   */
  internal fun removeContext(podName: String, context: URI): Boolean {
    // The row this call removes is the one there now, before it waits for the block: a removal
    // queued behind another finds its row gone, and a context created again meanwhile stays.
    val podId = podDao.fetchByName(podName)?.id ?: throw ApiErrors.throwNotFoundError("pod", podName)
    val rowId = podContextsDao.fetchRow(podId, context.toString())?.id ?: return false
    return writeBlocks.run(podName) {
      val podDbo = podDao.fetchById(podId)?.takeIf { it.name == podName } ?: return@run false
      val row = podContextsDao.markRemoving(rowId, now = Instant.now()) ?: return@run false
      logger.info { "Removing context $context from pod $podName" }
      remove(podDbo, row)
      true
    }
  }

  /**
   * Resumes every context removal a stop left marked ([removeContext]), on every pod this process
   * serves, and answers how many failed again. A failed removal is logged and stays marked, and the
   * others still run: a removal that dies of an [Error], out of memory on a huge context say, is
   * caught too.
   *
   * Each row is resumed by its id, in its pod's write block: a removal another caller finished
   * meanwhile, and a context created again under the IRI since, are no longer that row and stay.
   */
  internal fun resumeContextRemovals(): Int = podContextsDao.fetchRemoving().count { row ->
    val rowId = checkNotNull(row.id)
    try {
      val podName = podDao.fetchById(row.podId)?.name ?: run {
        // The pod went, and its deletion stopped before its contexts did.
        podContextsDao.deleteMarked(rowId)
        return@count false
      }
      writeBlocks.run(podName) {
        val podDbo = podDao.fetchById(row.podId)?.takeIf { it.name == podName } ?: return@run
        val marked = podContextsDao.fetchMarked(rowId) ?: return@run
        logger.info { "Resuming the removal of context ${marked.contextUri} from pod $podName, begun at ${marked.removingSince}" }
        remove(podDbo, marked)
      }
      false
    } catch (e: Throwable) {
      logger.error(e) { "The removal of context ${row.contextUri} of pod ${row.podId} failed again" }
      true
    }
  }

  /** [removeContext]'s steps after the mark, for the marked [row] of [podDbo], in the pod's write block. */
  private fun remove(podDbo: PodDbo, row: PodContextDbo) {
    val podId = row.podId
    val rowId = checkNotNull(row.id)
    val contextUri = row.contextUri
    val context = URI(contextUri)
    val hosted = podDbo.toHostedPod(sempodsUriBuilder)
    removalFaults.after(ContextRemovalStep.MARKED, context)

    podGrantsFacade.revokeContextGrants(hosted, contextUri)
    removalFaults.after(ContextRemovalStep.GRANTS_REVOKED, context)
    // Media are not RDF and do not go with the statements: pull the context out of every assignment
    // that names it, which stamps the ones it leaves with no context at all as sweep candidates.
    // The DAO directly rather than `PodMediaFacade` — this touches no byte, and the facade exists
    // only on a deployment that configured a store (`docs/media.md` §"The seam").
    val mediaUnassigned = podMediaDao.removeContextFromAll(podId = podId, context = contextUri, now = Instant.now())
    if (mediaUnassigned > 0) {
      logger.info { "Removed context $context from $mediaUnassigned media assignment(s) of pod ${podDbo.name}" }
    }
    removalFaults.after(ContextRemovalStep.MEDIA_UNASSIGNED, context)
    if (row.statementsRemovedAt == null) {
      commit(podDbo.toRef(sempodsUriBuilder), GraphChange.DropContext(context.toIri()))
      podContextsDao.markStatementsRemoved(rowId, now = Instant.now())
    }
    removalFaults.after(ContextRemovalStep.STATEMENTS_REMOVED, context)
    // Again after the mark: a grant write writes, then asks the registry
    // (`PodGrantsFacade.replaceGrants`), which reads a marked row as gone, so one of the two sees
    // the other.
    podGrantsFacade.revokeAnchoredAfterRemoval(hosted, contextUri)
    removalFaults.after(ContextRemovalStep.LATE_GRANTS_REVOKED, context)
    podContextsDao.deleteMarked(rowId)

    // TODO: the data side of this removal is evented via the change dispatch (stripped statements
    //   arrive as `removed` with their graph), but the context lifecycle itself is not: the registry
    //   delete above plus the grant/service-client revocations, and likewise
    //   `createContext` / `setContextPublic` / `replaceContext`, emit no change event. When audit or a context-scoped
    //   ChangeStream needs it, emit a `ContextChange` event from here — see the note on
    //   `PodChangeSet`. Give it the row's id, so a consumer recognises the second, empty
    //   `ContextRemoved` record a stop between the drop and its note leaves.
  }

  /**
   * This implementation's storage key for [podName], or null if there is no such pod.
   *
   * Here so that a caller holding a [org.sempods.spec.PodRef] — which deliberately carries no
   * storage key — can still reach the DAOs, without every endpoint injecting `SempodsFacade` for
   * one lookup. Backed by that facade's process-local cache, so this is not a round trip per
   * request.
   */
  internal fun getPodId(podName: String): ObjectId? = sempodsFacade.getPodId(podName)

  /**
   * Single source of truth for a pod's public contexts: the [isPublic][org.sempods.pods.contexts.persist.PodContextDbo.isPublic]
   * flagged rows in the context registry. Replaces a former hardcoded allowlist — anonymous reads,
   * `public-read` consent and the metadata counts all derive from this. Unknown pod → empty (no
   * throw; callers default to "no public contexts").
   */
  internal fun getPublicContexts(podName: String): Set<URI> {
    val podId = sempodsFacade.getPodId(podName) ?: return emptySet()
    return podContextsDao.fetchByPod(podId, public = true)
      .map { URI(it.contextUri) }
      .toSet()
  }

  /**
   * All registered contexts of a pod (public and private), straight from the context
   * registry. Authoritative source for "where does a pod's data actually sit" — used by
   * an application's `<app-root>` discovery scan, which must see contexts regardless of any
   * app-side pointer. Unknown pod → empty (no throw).
   */
  /** Whether [contextUri] is registered on [pod], answered from the unique index. */
  internal fun contextExists(pod: HostedPod, contextUri: URI): Boolean =
    podContextsDao.exists(pod.id.objectId(), contextUri.toString())

  internal fun getContexts(podName: String): Set<URI> {
    val podId = sempodsFacade.getPodId(podName) ?: return emptySet()
    return podContextsDao.fetchByPod(podId)
      .map { URI(it.contextUri) }
      .toSet()
  }

  /**
   * Registers [contextUri] as a context row for [podName], for a system-driven creation: `createdBy`
   * stays null (account provisioning, programmatic seeds). Idempotent — returns `false` if the row
   * already exists, and throws [ContextRemovalInProgressException] while a removal holds the IRI. The
   * lifecycle route takes [registerContext] instead, which records its caller.
   */
  internal fun createContext(
    podName: String,
    contextUri: URI,
    public: Boolean,
    label: String?,
    description: String?,
  ): Boolean {
    val podId = sempodsFacade.getPodId(podName)
      ?: throw ApiErrors.throwNotFoundError("pod", podName)
    return register(podId, podName, contextUri, createdBy = null, public = public, label = label, description = description)
  }

  /**
   * The same, for a caller that already holds the pod and knows who is creating the context.
   *
   * [HostedPod] rather than a name: resolving a name goes through the process-local name-to-id
   * cache — see that type's KDoc.
   */
  internal fun createContext(
    pod: HostedPod,
    contextUri: URI,
    createdBy: String?,
  ): Boolean =
    register(pod.id.objectId(), pod.name, contextUri, createdBy, public = false, label = null, description = null)

  /**
   * The lifecycle route's creation (`SPS-CTX-015`): the row it wrote, or `null` where one already
   * existed — by the time this ran, or by a concurrent insert. A removal in progress throws
   * [ContextRemovalInProgressException]. Through [requireInPodNamespace] like
   * every other producer, which the route used to skip by writing the row itself.
   */
  internal fun registerContext(
    podName: String,
    contextUri: URI,
    label: String?,
    description: String?,
    public: Boolean,
    createdBy: String,
  ): PodContextDbo? {
    val podId = sempodsFacade.getPodId(podName)
      ?: throw ApiErrors.throwNotFoundError("pod", podName)
    return insert(podId, podName, contextUri, createdBy, public = public, label = label, description = description)
  }

  /** The registry row for [contextUri], or `null` where [podName] registers none. */
  internal fun findContext(podName: String, contextUri: URI): PodContextDbo? {
    val podId = sempodsFacade.getPodId(podName) ?: return null
    return podContextsDao.fetchByContextUri(podId = podId, contextUri = contextUri.toString())
  }

  private fun register(
    podId: ObjectId,
    podName: String,
    contextUri: URI,
    createdBy: String?,
    public: Boolean,
    label: String?,
    description: String?,
  ): Boolean = insert(podId, podName, contextUri, createdBy, public, label, description) != null

  private fun insert(
    podId: ObjectId,
    podName: String,
    contextUri: URI,
    createdBy: String?,
    public: Boolean,
    label: String?,
    description: String?,
  ): PodContextDbo? {
    // Throws for a URI outside the pod's namespace. `ConsentSelection` and the lifecycle route reach
    // here only with a URI `ContextPathRules.resolve` built from the pod's own base, so the check
    // cannot fire for them; it guards every other caller.
    requireInPodNamespace(podName = podName, contextUri = contextUri)
    return podContextsDao.create(
      podId = podId,
      contextUri = contextUri.toString(),
      label = label,
      description = description,
      createdBy = createdBy,
      isPublic = public,
    ) ?: run {
      // The row there may be one a removal marked: the context is not there to be found.
      requireNotBeingRemoved(podId, contextUri)
      null
    }
  }

  /**
   * Backs the admin provisioning path in `AdminPodsEndpoint`, its only caller: flips the public flag of
   * an existing context row. Returns `false` when pod or row is unknown.
   */
  internal fun setContextPublic(podName: String, contextUri: URI, public: Boolean): Boolean {
    val podId = sempodsFacade.getPodId(podName) ?: return false
    return podContextsDao.setPublic(podId = podId, contextUri = contextUri.toString(), isPublic = public)
  }

  /**
   * Gives the registered context [current] the label, description and visibility of a `PUT`, and
   * leaves its statements and the grants anchored at it alone. The row as stored, or `null` where it
   * is no longer [current] ([PodContextsDao.replace]).
   *
   * A context made private is private from the next request that reaches the pod: every read path
   * asks the registry per request ([getPublicContexts]). An anonymous `find` result is marked
   * `Cache-Control: public`, so a shared cache in front of the pod may still serve one it stored
   * before.
   */
  internal fun replaceContext(current: PodContextDbo, label: String?, description: String?, public: Boolean): PodContextDbo? =
    podContextsDao.replace(current = current, label = label, description = description, isPublic = public)

  /**
   * Defense-in-depth for write paths that persist a context URI: rejects URIs
   * outside the pod's namespace, carrying a fragment, or refused by [IriSyntax]. The HTTP endpoint
   * runs the same checks during input normalisation; this guards programmatic
   * callers so a bug or future code path cannot register an out-of-pod URI as
   * (public) context — which would silently widen anonymous-read scope.
   */
  private fun requireInPodNamespace(podName: String, contextUri: URI) {
    val podBaseUrl = sempodsUriBuilder.buildResourceUri(podName, "").toString()
    if (!contextUri.toString().startsWith(podBaseUrl)) {
      throw ApiErrors.throwInvalidParameterError(
        parameterName = "contextUri",
        message = "context must be inside pod namespace ($podBaseUrl)",
      )
    }
    if (contextUri.fragment != null) {
      throw ApiErrors.throwInvalidParameterError(
        parameterName = "contextUri",
        message = "context URI must not contain fragment",
      )
    }
    IriSyntax.rejectionReason(contextUri.toString())?.let { reason ->
      throw ApiErrors.throwInvalidParameterError(parameterName = "contextUri", message = reason)
    }
  }

  // -- endpoint-facing operations --

  /**
   * Replace all outgoing statements of a resource within a specific context.
   * Statements in other contexts are preserved.
   * The [replacementModel] contains the complete desired state for the context; its statements
   * about other subjects are left out, and an empty one removes the resource from the context.
   */
  internal fun patchResource(
    pod: PodRef,
    resourceUri: URI,
    contextUri: URI,
    replacementModel: Model,
  ): Boolean = writeBlock(pod) {
    val subject = resourceUri.toIri()
    val context = contextUri.toIri()
    val target = replacementModel.asSequence()
      .filter { it.subject == subject }
      .mapTo(LinkedHashModel()) { values.createStatement(subject, it.predicate, it.`object`, context) }
    write(pod, subject, context, current = resourceIn(pod, subject, context), target = target)
  }

  /**
   * Load the statements of a resource within a specific context.
   * Returns an empty model if the resource does not exist.
   */
  internal fun loadResourceStatementsInContext(
    pod: PodRef,
    resourceUri: URI,
    contextUri: URI,
  ): Model = resourceIn(pod, resourceUri.toIri(), contextUri.toIri())

  // -- LOD-CRUD System layer: slot-granular operations --

  /**
   * Outcome of [addSlotValue] — distinguishes the two RDF set-semantics cases the
   * System-layer HTTP `POST` needs to translate to `201 Created` vs. `200 OK`.
   */
  enum class SlotAddOutcome { CREATED, ALREADY_PRESENT }

  /**
   * Return the slot model — all statements `(subject, predicate, *)` filtered by [contexts]
   * if provided, otherwise across every context the resource exists in. Caller-side context
   * filtering (readable contexts intersect with `?context=` parameter) happens upstream.
   *
   * Returns an empty model if the resource does not exist or has no matching statements.
   */
  internal fun getSlot(
    pod: PodRef,
    subjectUri: URI,
    predicateUri: URI,
    contexts: Collection<URI>?,
  ): Model {
    val scope = readScope(contexts) ?: return LinkedHashModel()
    val predicate = predicateUri.toIri()
    return store(pod).resource(subjectUri.toIri(), scope).filterTo(LinkedHashModel()) { it.predicate == predicate }
  }

  /** The slot `(subject, predicate)` in [context] alone. */
  private fun slotIn(pod: PodRef, subject: IRI, predicate: IRI, context: IRI): Model =
    resourceIn(pod, subject, context).filterTo(LinkedHashModel()) { it.predicate == predicate }

  /**
   * Replace all statements `(subject, predicate, *)` in [contextUri] with [newSlotStatements].
   * Other predicates of the subject in this context AND every statement of the subject in
   * other contexts remain untouched. Returns `true` if the store was modified.
   */
  internal fun replaceSlot(
    pod: PodRef,
    subjectUri: URI,
    predicateUri: URI,
    contextUri: URI,
    newSlotStatements: Collection<Value>,
  ): Boolean = writeBlock(pod) {
    val subject = subjectUri.toIri()
    val predicate = predicateUri.toIri()
    val context = contextUri.toIri()
    val target = newSlotStatements.mapTo(LinkedHashModel()) { values.createStatement(subject, predicate, it, context) }
    write(pod, subject, context, current = slotIn(pod, subject, predicate, context), target = target)
  }

  /**
   * Add one value to the slot `(subject, predicate)` in [contextUri]. Idempotent: if the
   * exact statement already exists, returns [SlotAddOutcome.ALREADY_PRESENT] and does not
   * touch the store (RDF set semantics; see sempods-spec `spec/core/lod-crud.md` §5 §"Acknowledged deviations" 3).
   * The same where the store answers that the commit changed nothing, as a store that normalises a
   * value it already holds in another spelling does.
   */
  internal fun addSlotValue(
    pod: PodRef,
    subjectUri: URI,
    predicateUri: URI,
    contextUri: URI,
    value: Value,
  ): SlotAddOutcome = writeBlock(pod) {
    val subject = subjectUri.toIri()
    val predicate = predicateUri.toIri()
    val context = contextUri.toIri()
    val current = slotIn(pod, subject, predicate, context)
    val target = LinkedHashModel(current).apply { add(subject, predicate, value, context) }
    if (write(pod, subject, context, current = current, target = target)) SlotAddOutcome.CREATED else SlotAddOutcome.ALREADY_PRESENT
  }

  /**
   * Remove exactly the triple `(subject, predicate, target)` in [contextUri]. Only IRI
   * targets are addressable from the System layer's edge URL. Returns `true` if the edge
   * existed and was removed; `false` if it was already absent. Both outcomes are success
   * for the HTTP and MCP callers — they map to `outcome=removed|already_absent` (HTTP:
   * `200 OK` with that outcome in the JSON body per RFC 9110 §9.3.5; MCP: the tool
   * result's `outcome` field), never `404`.
   */
  internal fun removeSlotEdge(
    pod: PodRef,
    subjectUri: URI,
    predicateUri: URI,
    contextUri: URI,
    targetIri: IRI,
  ): Boolean = writeBlock(pod) {
    val subject = subjectUri.toIri()
    val predicate = predicateUri.toIri()
    val context = contextUri.toIri()
    val current = slotIn(pod, subject, predicate, context)
    val target = LinkedHashModel(current).apply { remove(subject, predicate, targetIri, context) }
    write(pod, subject, context, current = current, target = target)
  }

  /**
   * Remove every statement `(subject, predicate, *)` in [contextUri]. Other predicates of the
   * subject and statements in other contexts remain untouched. Returns `true` if anything was
   * removed; `false` if the slot was already empty. Both outcomes are success for the HTTP
   * and MCP callers — they map to `204` / `outcome=cleared|already_empty`, never `404`.
   */
  internal fun clearSlot(
    pod: PodRef,
    subjectUri: URI,
    predicateUri: URI,
    contextUri: URI,
  ): Boolean = writeBlock(pod) {
    val subject = subjectUri.toIri()
    val context = contextUri.toIri()
    val current = slotIn(pod, subject, predicateUri.toIri(), context)
    write(pod, subject, context, current = current, target = LinkedHashModel())
  }

  companion object {
    /** The error code of a write that adds statements to a context the pod does not register. */
    private const val CONTEXT_NOT_REGISTERED = "pod.context.not-registered"

    private val logger = KotlinLogging.logger {}
    private val values = SimpleValueFactory.getInstance()
  }
}

/**
 * The net [GraphChange.Delta] that turns [current] into [target], both statements of [context]: what
 * [target] holds and [current] does not is added, what [current] holds and [target] does not is
 * removed.
 */
internal fun netDelta(context: IRI, current: Model, target: Model): GraphChange.Delta = GraphChange.Delta(
  context = context,
  added = target.filterNot { current.contains(it.subject, it.predicate, it.`object`, context) },
  removed = current.filterNot { target.contains(it.subject, it.predicate, it.`object`, context) },
)
