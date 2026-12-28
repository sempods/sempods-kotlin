package org.sempods.pods.oauth.flows

import com.google.inject.Inject
import io.github.oshai.kotlinlogging.KotlinLogging
import org.sempods.commons.logging.LogSafeText
import org.sempods.pods.HostedPod
import org.sempods.pods.PodFacade
import org.sempods.pods.contexts.ContextPathRules
import org.sempods.pods.contexts.ContextRemovalInProgressException
import org.sempods.pods.contexts.ContextUriResolution
import org.sempods.pods.grants.GrantReach
import org.sempods.pods.grants.GrantRecipient
import org.sempods.pods.grants.GrantReplacement
import org.sempods.pods.grants.PUBLIC_READ_SCOPE
import org.sempods.pods.grants.PodContextPermissionResolver
import org.sempods.pods.grants.PodGrantsFacade
import org.sempods.pods.grants.ScopePermission
import org.sempods.pods.grants.ScopeValidationResult
import java.net.URI

/**
 * A consent dialog's grant selection, for any recipient: the rows it offers, which were ticked, which
 * contexts to create, and the replace that makes the selection the recipient's grants.
 *
 * **A submission the dialog could not have produced is refused whole, before anything is written.**
 * Dropping the odd row instead would not be harmless: the replace is complete, so a row that
 * silently fell out takes a grant with it that the person never saw go.
 *
 * **Contexts are created before the grants are replaced**, and stay when the replace is refused
 * afterwards: private, owner-only, with no grant. [Applied.created] names them, so the answer can say
 * which exist now and that no access changed. There is no transaction and no automatic deletion.
 */
internal class ConsentSelection @Inject constructor(
  private val podFacade: PodFacade,
  private val podGrantsFacade: PodGrantsFacade,
  private val permissionResolver: PodContextPermissionResolver,
) {

  /**
   * An ordinary dialog's rows: one per registered context the person reaches. A grant on the context
   * namespace is no row's: the page names it apart from them.
   *
   * A row offers what the person can delegate on it whole ([GrantReach.backs]), and what the
   * recipient holds anchored there now, which is what it is preset to. Never from a request: the
   * person always decides their own data topology.
   *
   * Writing what the recipient cannot read ([DataChoice.readable]) is offered only where the person
   * can delegate no more reading with it, or the recipient holds such a choice already. Someone with
   * `read` and `write**` is offered `read` with `write**`, and not `write**` alone.
   *
   * A row a subtree grant of the recipient reaches from above names that anchor in
   * [PodConsentContext.reachedVia]. Its own choice stays the grant anchored there: the recipient
   * reaches the row through the ancestor either way, and changing the ancestor's row changes that.
   */
  fun rows(pod: HostedPod, userGrants: Set<String>, existingGrants: Set<String>): List<PodConsentContext> {
    val reach = GrantReach(pod.baseUrl)
    val held = permissionResolver.parse(userGrants, pod.baseUrl)
    val existing = permissionResolver.parse(existingGrants - reach.namespaceGrants, pod.baseUrl)

    fun delegatable(wanted: List<ScopeValidationResult.Context>): Boolean = wanted.all { reach.backs(held, it) }

    fun offered(choice: DataChoice, selected: DataChoice?, uri: String): Boolean = when {
      choice == selected -> true
      !delegatable(choice.grants(uri)) -> false
      else -> choice.readable == choice || (selected != null && selected.readable != selected) ||
        !delegatable(choice.readable.grants(uri))
    }

    val contextUris = podFacade.getContexts(pod.name).map { it.toString() }
      .distinct()
      .filter { uri -> held.any { reach.reaches(it, uri) } }
      .sorted()

    return contextUris.map { uri ->
      val anchoredHere = existing.filter { it.contextUri == uri }.mapTo(mutableSetOf()) { it.permission }
      val selected = DataChoice.of(anchoredHere)
      val manage = GrantReach.grant(uri, ScopePermission.manageSubtree)
      PodConsentContext(
        uri = uri,
        relativePath = path(reach, uri),
        options = DataChoice.entries
          .filter { choice -> offered(choice, selected, uri) }
          .map { choice -> GrantOption(value = choice.value(uri), choice = choice, selected = choice == selected) },
        manageOffered = manage.permission in anchoredHere || delegatable(listOf(manage)),
        manageGranted = manage.permission in anchoredHere,
        // The nearest anchor, where several nest: it is the row a person changes to take this one.
        reachedVia = reach.subtreeAnchorAbove(existing, uri)?.let { path(reach, it) },
      )
    }
  }

  /**
   * A named dialog's rows: one per context [offered] is anchored at. The namespace is no row's
   * ([namespaceChoices]).
   *
   * A row's choices are what the recipient can end up with there: what it holds, and more where
   * [offered] allows it, down to the narrowest. None gives up what the recipient holds, which a named
   * consent never takes away. Each posts what it takes of [offered] and nothing else.
   *
   * Preset to what the recipient holds there now, so the person picks every addition.
   *
   * @param offered what the request names and the person can delegate, anchored at registered contexts.
   */
  fun additions(pod: HostedPod, offered: Set<String>, existingGrants: Set<String>): List<PodConsentContext> {
    val reach = GrantReach(pod.baseUrl)
    val existing = permissionResolver.parse(existingGrants - reach.namespaceGrants, pod.baseUrl)
    return permissionResolver.parse(offered - reach.namespaceGrants, pod.baseUrl)
      .groupBy { it.contextUri }.toSortedMap()
      .map { (uri, additions) ->
        val heldHere = existing.filter { it.contextUri == uri }
        val selected = DataChoice.of(heldHere.mapTo(mutableSetOf()) { it.permission })
        fun possible(choice: DataChoice) = choice.grants(uri).all { reach.backs(heldHere + additions, it) }
        fun keepsHeld(choice: DataChoice) = selected?.grants(uri).orEmpty().all { reach.backs(choice.grants(uri), it) }
        val options = DataChoice.entries
          .filter { it == selected || (possible(it) && keepsHeld(it) && (it.readable == it || !possible(it.readable))) }
          .map { choice ->
            val taken = reach.intersect(additions, choice.grants(uri)).joinToString(" ") { it.raw }
            GrantOption(value = taken, choice = choice, selected = choice == selected)
          }
        val manage = GrantReach.grant(uri, ScopePermission.manageSubtree)
        PodConsentContext(
          uri = uri,
          relativePath = path(reach, uri),
          // Nothing to choose where the request names `manage**` alone.
          options = if (options.all { it.value.isEmpty() }) emptyList() else options,
          manageOffered = reach.backs(additions, manage),
          manageGranted = reach.backs(heldHere, manage),
          reachedVia = reach.subtreeAnchorAbove(existing, uri)?.let { path(reach, it) },
        )
      }
  }

  /** The grants on the namespace among [offered], each a decision of its own (`SPS-AUTH-080`). */
  fun namespaceChoices(pod: HostedPod, offered: Set<String>, existingGrants: Set<String>): List<NamespaceChoice> {
    val reach = GrantReach(pod.baseUrl)
    return reach.namespaceGrants.filter(offered::contains)
      .map { NamespaceChoice(grant = it, manages = it == reach.manageAll, granted = it in existingGrants) }
  }

  /** What the recipient holds, one entry per anchor, the namespace first. `public-read` is none. */
  fun held(pod: HostedPod, existingGrants: Set<String>): List<HeldAccess> {
    val reach = GrantReach(pod.baseUrl)
    return permissionResolver.parse(existingGrants, pod.baseUrl)
      .groupBy({ it.contextUri }, { it.permission }).toSortedMap()
      .map { (anchor, permissions) ->
        HeldAccess(
          name = path(reach, anchor).takeUnless { anchor == reach.namespace },
          choice = DataChoice.of(permissions.toSet()),
          manages = permissions.any { it.administers },
        )
      }
  }

  private fun path(reach: GrantReach, uri: String): String =
    if (uri.startsWith(reach.namespace + "/")) uri.removePrefix(reach.namespace + "/") else uri.removePrefix(reach.podBase)

  /**
   * What the dialog put to the person.
   *
   * @param grants every grant it could post, those of its context rows
   *   ([PodConsentContext.offeredGrants]) among them: a permission a row did not offer is as foreign
   *   as a row it did not render.
   * @param publicRead whether it rendered the `public-read` box.
   * @param contextCreation whether it let the person create contexts.
   * @param manage whether a `manage**` it posts counts as offered, on a row or on a context it creates:
   *   not where the dialog did not say what `manage**` does with others' access.
   */
  data class Offer(
    val grants: Set<String>,
    val publicRead: Boolean,
    val contextCreation: Boolean,
    val manage: Boolean = true,
  ) {

    /** Whether [scope] is one of the grants this dialog offered. */
    fun offers(scope: String): Boolean = when {
      scope == PUBLIC_READ_SCOPE -> publicRead
      !manage && isManage(scope) -> false
      else -> scope in grants
    }

    /** Whether a `<context>#<permission>` field, a row's or a context's to create, administers. */
    fun isManage(field: String): Boolean =
      ScopePermission.of(field.substringAfterLast('#', missingDelimiterValue = ""))?.administers == true
  }

  /**
   * The selection as posted.
   *
   * @param scopes the posted `scope` values, one grant each ([postedScopes]).
   * @param newContexts the `new_context` fields: relative paths, untrimmed.
   * @param newContextScopes the `new_context_scope` fields, untrimmed, as
   *   `<relative-path>#<permission>`: a context that does not exist yet has no IRI to name. One
   *   field can name two, separated by a space, as a choice of data access does.
   */
  data class Submission(
    val scopes: Set<String>,
    val newContexts: List<String>?,
    val newContextScopes: List<String>?,
  )

  /** A context to create, with the permissions ticked on it. */
  data class PendingContext(val uri: URI, val permissions: Set<ScopePermission>)

  /** What [parse] made of a submission. */
  sealed interface Parsed {

    /** Nothing ticked anywhere: the empty confirmation. Pending contexts without a box ticked are not built. */
    data object Empty : Parsed

    /** The dialog could not have produced this, or not any more. Nothing was written; the log says why. */
    data object Refused : Parsed

    /**
     * @param scopes the ticked existing rows, `public-read` among them where ticked.
     * @param pending the contexts to create.
     */
    data class Selection(val scopes: Set<String>, val pending: List<PendingContext>) : Parsed
  }

  /** A public-only authorization needs a public context at the time of the decision (SPS-GRANT-014). */
  fun hasAccess(pod: HostedPod, grants: Set<String>): Boolean =
    grants.isNotEmpty() && (grants != setOf(PUBLIC_READ_SCOPE) || podFacade.getPublicContexts(pod.name).isNotEmpty())

  /**
   * @param replacement what [PodGrantsFacade.replaceGrants] answered; `null` where no ticked row
   *   survived the resolution, and nothing was replaced. That is the same race as a replacement
   *   whose `granted` comes back empty.
   * @param created the contexts this call created, in the order they were posted.
   */
  data class Applied<R : GrantReplacement>(val replacement: R?, val created: List<URI>)

  /** Checks the submission against [offer] and the context rules, and writes nothing. */
  fun parse(pod: HostedPod, submission: Submission, offer: Offer): Parsed {
    val scopes = submission.scopes
    val newContexts = submission.newContexts.orEmpty()
      .map { ContextPathRules.normalize(it) }
      .filter { it.isNotBlank() }
      .distinct()
    val newContextScopes = postedScopes(submission.newContextScopes)

    val unoffered = scopes.filterNot(offer::offers) + newContextScopes.filter { !offer.manage && offer.isManage(it) }
    if (unoffered.isNotEmpty()) {
      logger.warn {
        "[oauth/consent] rejected: grants this dialog did not offer (pod='${pod.name}', " +
            "rows=${LogSafeText.of(unoffered.sorted().joinToString(" "))})"
      }
      return Parsed.Refused
    }

    // Nothing ticked is the empty confirmation, and it is answerable before any context is checked:
    // a pending context with no permission ticked would be built for an authorization that is not
    // happening.
    if (scopes.isEmpty() && newContextScopes.isEmpty()) return Parsed.Empty

    if (newContexts.isNotEmpty() && !offer.contextCreation) {
      return refusedContext(pod, newContexts.first(), "this dialog does not create contexts")
    }

    val resolved = mutableMapOf<String, URI>()
    for (relativePath in newContexts) {
      ContextPathRules.rejectionReason(relativePath)?.let { return refusedContext(pod, relativePath, it) }
      // The builder the management route uses, so the two cannot disagree about what a path maps
      // to. Concatenating instead once persisted `…/_system/contexts/foo#bar`: unaddressable, and
      // ambiguous against the `<iri>#<permission>` grammar.
      val uri = when (val resolution = ContextPathRules.resolve(pod.baseUrl, relativePath)) {
        is ContextUriResolution.Rejected -> return refusedContext(pod, relativePath, resolution.reason)
        is ContextUriResolution.Resolved -> resolution.uri
      }
      resolved[relativePath] = uri
    }
    // The dialog offers an existing context as a row, never as one to create. One that exists now
    // was created by somebody else while the page was open. Asked after the rules, which cost no read.
    resolved.entries.firstOrNull { (_, uri) -> podFacade.contextExists(pod, uri) }?.let { (relativePath, _) ->
      return refusedContext(pod, relativePath, "the context exists already")
    }

    val permissions = mutableMapOf<String, MutableSet<ScopePermission>>()
    for (raw in newContextScopes) {
      val relativePath = ContextPathRules.normalize(raw.substringBeforeLast('#', missingDelimiterValue = ""))
      val permission = ScopePermission.of(raw.substringAfterLast('#', missingDelimiterValue = ""))
      if (permission == null || relativePath !in resolved) {
        return refusedContext(pod, relativePath, "not a permission on a context this submission creates")
      }
      permissions.getOrPut(relativePath) { mutableSetOf() } += permission
    }

    // A pending context nobody ticked a box on is still created: the person added it to the list.
    val pending = resolved.map { (path, uri) -> PendingContext(uri, permissions[path].orEmpty()) }
    return Parsed.Selection(scopes, pending)
  }

  /**
   * Creates the pending contexts, then writes the selection as [recipient]'s grants, or adds it to
   * them ([GrantRecipient.Delegation.adds]).
   *
   * The selection is intersected with what [approverUris] may delegate once the contexts exist, per
   * permission and reach (`SPS-GRANT-013`, `SPS-GRANT-028`), and stored with its reach. What the
   * person lost while the page was open drops out or narrows here, as do the permissions on a
   * pending context somebody else created in the meantime, or whose IRI a removal still holds. A row
   * whose context was deleted meanwhile drops whole, before the intersection. All are races, and the
   * rest of the submission stands.
   *
   * @param approverUris every URI that names the person deciding, and [approver] the one they are
   *   signed in as: the contexts' creator and the grants' `grantedBy`.
   * @param beforeWrite called with the grants about to be written, once they are settled.
   */
  fun <R : GrantReplacement> apply(
    pod: HostedPod,
    selection: Parsed.Selection,
    recipient: GrantRecipient<R>,
    approverUris: Collection<String>,
    approver: String,
    beforeWrite: (grants: Set<String>) -> Unit = {},
  ): Applied<R> {
    val created = selection.pending.mapNotNull { context ->
      // Private and owner-only: the owner is the creator, and nothing else is granted here but the
      // ticked rows below.
      val isNew = try {
        podFacade.createContext(pod = pod, contextUri = context.uri, createdBy = approver)
      } catch (_: ContextRemovalInProgressException) {
        // A removal of the IRI is still running: the context is not there to create, and the row
        // drops like one somebody else created meanwhile.
        false
      }
      logger.info { "[oauth/consent] Context created: pod='${pod.name}', context='${context.uri}', new=$isNew" }
      context.uri.takeIf { isNew }
    }
    // Only on what this call created. A context that appeared since [parse] is somebody else's,
    // and the person never saw it as a row.
    val pendingScopes = selection.pending.filter { it.uri in created }.flatMap { context ->
      context.permissions.map { "${context.uri}#${it.value}" }
    }
    // A row whose context is gone drops before the intersection. Intersected, a subtree row would
    // narrow to a sub-context that survived, which the person chose only as part of the deleted
    // one, and which a delegation anchored there would not have kept either (`SPS-GRANT-017`).
    val gone = podGrantsFacade.unanchored(pod, selection.scopes)
    if (gone.isNotEmpty()) {
      logger.info { "[oauth/consent] Rows whose context was deleted while the page was open: pod='${pod.name}', dropped=${gone.sorted()}" }
    }
    val rows = selection.scopes - gone
    val held = podGrantsFacade.resolveUserGrants(pod, approverUris)
    val chosen = podGrantsFacade.delegatable(pod, held, rows + pendingScopes) +
        rows.filter { it == PUBLIC_READ_SCOPE }
    if (chosen.isEmpty()) return Applied(null, created)
    beforeWrite(chosen)
    val replacement = podGrantsFacade.replaceGrants(pod, recipient, chosen, grantedBy = approver)
    return Applied(replacement, created)
  }

  private fun refusedContext(pod: HostedPod, relativePath: String, reason: String): Parsed.Refused {
    logger.warn {
      "[oauth/consent] rejected: a context to create (pod='${pod.name}', " +
          "path='${LogSafeText.of(relativePath)}') — ${LogSafeText.of(reason)}"
    }
    return Parsed.Refused
  }

  companion object {
    private val logger = KotlinLogging.logger {}

    /** Selects a service consent's separate screen for the namespace grant. */
    const val MANAGE_AREAS = "manage-areas"

    /**
     * The grants a form posted under one field name, one each: a choice of data access posts two in
     * one value, separated by a space. Trimmed and without blanks, so a choice of no access posts
     * nothing.
     */
    fun postedScopes(values: List<String>?): Set<String> =
      values.orEmpty().flatMap { it.split(' ', '\t', '\n') }.map { it.trim() }.filterTo(linkedSetOf()) { it.isNotBlank() }
  }
}

/**
 * The data access a consent row can give on its context, each a set of grants anchored there. One
 * choice per combination of reading and writing, each on the context alone, on its sub-contexts too,
 * or not at all, so a row can be preset to whatever a recipient holds.
 *
 * `WRITE…` is what the dialog calls "Read and edit": writing with the grant to read what is written.
 * `BLIND…` writes where the recipient does not read, which narrowing or a grant given directly can
 * leave (`SPS-GRANT-009`, `SPS-GRANT-015`).
 */
internal enum class DataChoice(val permissions: List<ScopePermission>) {
  READ(listOf(ScopePermission.read)),
  READ_SUBTREE(listOf(ScopePermission.readSubtree)),
  WRITE(listOf(ScopePermission.read, ScopePermission.write)),
  WRITE_READ_SUBTREE(listOf(ScopePermission.readSubtree, ScopePermission.write)),
  WRITE_SUBTREE(listOf(ScopePermission.readSubtree, ScopePermission.writeSubtree)),
  WRITE_BLIND_SUBTREE(listOf(ScopePermission.read, ScopePermission.writeSubtree)),
  BLIND(listOf(ScopePermission.write)),
  BLIND_SUBTREE(listOf(ScopePermission.writeSubtree)),
  ;

  /** This choice with the next step of the reading it lacks: itself, unless it writes further than it reads. */
  val readable: DataChoice
    get() = when (this) {
      BLIND -> WRITE
      BLIND_SUBTREE -> WRITE_BLIND_SUBTREE
      WRITE_BLIND_SUBTREE -> WRITE_SUBTREE
      else -> this
    }

  /** Whether it writes at all. */
  val writes: Boolean get() = permissions.any { it.writes }

  val suffixes: String get() = permissions.joinToString(" ") { it.value }

  /** The grants on [contextUri]. */
  fun grants(contextUri: String): List<ScopeValidationResult.Context> = permissions.map { GrantReach.grant(contextUri, it) }

  /** What the row posts: the grants on [contextUri], separated by a space. */
  fun value(contextUri: String): String = grants(contextUri).joinToString(" ") { it.raw }

  companion object {

    /** The choice that [held], the permissions anchored on one context, amount to; `null` where none reaches data. */
    fun of(held: Set<ScopePermission>): DataChoice? {
      val widest = setOfNotNull(
        ScopePermission.readSubtree.takeIf(held::contains) ?: ScopePermission.read.takeIf(held::contains),
        ScopePermission.writeSubtree.takeIf(held::contains) ?: ScopePermission.write.takeIf(held::contains),
      )
      return entries.firstOrNull { it.permissions.toSet() == widest }
    }

    /** What a context the owner creates in the dialog can be given: they can always add the reading. */
    val forNewContext: List<DataChoice> = entries.filter { it.readable == it }
  }
}
