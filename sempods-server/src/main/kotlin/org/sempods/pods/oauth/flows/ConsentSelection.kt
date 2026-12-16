package org.sempods.pods.oauth.flows

import com.google.inject.Inject
import io.github.oshai.kotlinlogging.KotlinLogging
import org.sempods.auth.core.OAuthErrorCode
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
   * The rows a dialog lists: every registered context a grant of [userGrants] reaches, with one
   * choice of data access and a separate box for `manage`; and first a row for the context namespace
   * where [userGrants] manage every context of the pod, as the owner does. A context that is not
   * registered gets no row: a delegation anchored there is dropped when it is stored
   * ([PodGrantsFacade.unanchored]).
   *
   * A row offers what the person can delegate on it whole ([GrantReach.backs]), and what the
   * recipient holds anchored there now, which is what it is preset to. Never from a request: the
   * person always decides their own data topology.
   *
   * A row a subtree grant of the recipient reaches from above names that anchor in
   * [PodConsentContext.reachedVia]. Its own choice stays the grant anchored there: the recipient
   * reaches the row through the ancestor either way, and changing the ancestor's row changes that.
   */
  fun rows(pod: HostedPod, userGrants: Set<String>, existingGrants: Set<String>): List<PodConsentContext> {
    val reach = GrantReach(pod.baseUrl)
    val held = permissionResolver.parse(userGrants, pod.baseUrl)
    val existing = permissionResolver.parse(existingGrants, pod.baseUrl)

    fun delegatable(wanted: List<ScopeValidationResult.Context>): Boolean = wanted.all { reach.backs(held, it) }

    val wholePod = GrantReach.grant(reach.namespace, ScopePermission.manage)
      .takeIf { delegatable(listOf(it)) }
      ?.let {
        PodConsentContext(
          uri = reach.namespace,
          relativePath = PodConsentContext.relativePathOf(reach.namespace),
          label = "Every context",
          options = emptyList(),
          manageOffered = true,
          manageGranted = existing.any { grant -> grant.contextUri == reach.namespace },
          wholePod = true,
        )
      }

    val contextUris = podFacade.getContexts(pod.name).map { it.toString() }
      .distinct()
      .filter { uri -> held.any { reach.reaches(it, uri) } }
      .sorted()

    val rows = contextUris.map { uri ->
      val relativePath = PodConsentContext.relativePathOf(uri)
      val anchoredHere = existing.filter { it.contextUri == uri }.mapTo(mutableSetOf()) { it.permission }
      val selected = DataChoice.of(anchoredHere)
      val manage = GrantReach.grant(uri, ScopePermission.manage)
      PodConsentContext(
        uri = uri,
        relativePath = relativePath,
        label = relativePath.trimEnd('/').substringAfterLast('/'),
        options = DataChoice.entries
          .filter { choice -> choice == selected || delegatable(choice.grants(uri)) }
          .map { choice -> GrantOption(value = choice.value(uri), label = choice.label, selected = choice == selected) },
        manageOffered = ScopePermission.manage in anchoredHere || delegatable(listOf(manage)),
        manageGranted = ScopePermission.manage in anchoredHere,
        // The nearest anchor, where several nest: it is the row a person changes to take this one.
        reachedVia = reach.subtreeAnchorAbove(existing, uri)
          ?.let { anchor -> if (anchor == reach.namespace) EVERY_CONTEXT else PodConsentContext.relativePathOf(anchor) },
      )
    }
    return listOfNotNull(wholePod) + rows
  }

  /**
   * What the dialog put to the person.
   *
   * @param grants every grant its context rows could post ([PodConsentContext.offeredGrants]): a
   *   permission a row did not offer is as foreign as a row it did not render.
   * @param publicRead whether it rendered the `public-read` box.
   * @param contextCreation whether it let the person create contexts.
   * @param manage whether a `manage` it posts counts as offered, on a row or on a context it creates:
   *   not where the dialog did not say what `manage` does with others' access.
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

    /** Whether a `<context>#<permission>` field, a row's or a context's to create, names `manage`. */
    fun isManage(field: String): Boolean =
      ScopePermission.of(field.substringAfterLast('#', missingDelimiterValue = "")) == ScopePermission.manage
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

    /** The dialog could not have produced this. Nothing was written. */
    data class Refused(val error: OAuthErrorCode, val description: String) : Parsed

    /**
     * @param scopes the ticked existing rows, `public-read` among them where ticked.
     * @param pending the contexts to create.
     */
    data class Selection(val scopes: Set<String>, val pending: List<PendingContext>) : Parsed {
      val publicRead: Boolean get() = PUBLIC_READ_SCOPE in scopes
    }
  }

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
      return Parsed.Refused(OAuthErrorCode.INVALID_SCOPE, "a grant this dialog did not offer")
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
   * Creates the pending contexts, then replaces [recipient]'s grants with the selection.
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
   */
  fun <R : GrantReplacement> apply(
    pod: HostedPod,
    selection: Parsed.Selection,
    recipient: GrantRecipient<R>,
    approverUris: Collection<String>,
    approver: String,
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
    val replacement = podGrantsFacade.replaceGrants(pod, recipient, chosen, grantedBy = approver)
    return Applied(replacement, created)
  }

  private fun refusedContext(pod: HostedPod, relativePath: String, reason: String): Parsed.Refused {
    logger.warn {
      "[oauth/consent] rejected: a context to create (pod='${pod.name}', " +
          "path='${LogSafeText.of(relativePath)}') — ${LogSafeText.of(reason)}"
    }
    // The reason stays in the log: it can quote the path, and the path is the person's own input.
    return Parsed.Refused(OAuthErrorCode.INVALID_REQUEST, "a context to create was refused")
  }

  companion object {
    private val logger = KotlinLogging.logger {}

    /** What a row names that a subtree grant on the context namespace reaches it from. */
    private const val EVERY_CONTEXT = "every context"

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
 * The data access a consent row can give on its context, each a set of grants anchored there: read,
 * or read and write, on the context alone or on its sub-contexts too, and write on the context with
 * read on what is below it, which is what narrowing `write**` can leave (`SPS-GRANT-015`).
 */
internal enum class DataChoice(val permissions: List<ScopePermission>, val label: String) {
  READ(listOf(ScopePermission.read), "Read"),
  READ_SUBTREE(listOf(ScopePermission.readSubtree), "Read, sub-contexts too"),
  WRITE(listOf(ScopePermission.write), "Read and write"),
  WRITE_READ_SUBTREE(listOf(ScopePermission.write, ScopePermission.readSubtree), "Read and write, sub-contexts read only"),
  WRITE_SUBTREE(listOf(ScopePermission.writeSubtree), "Read and write, sub-contexts too"),
  ;

  /** The grants on [contextUri]. */
  fun grants(contextUri: String): List<ScopeValidationResult.Context> = permissions.map { GrantReach.grant(contextUri, it) }

  /** What the row posts: the grants on [contextUri], separated by a space. */
  fun value(contextUri: String): String = grants(contextUri).joinToString(" ") { it.raw }

  companion object {

    /** The choice that [held], the data permissions anchored on one context, amount to; `null` for none. */
    fun of(held: Set<ScopePermission>): DataChoice? = when {
      ScopePermission.writeSubtree in held -> WRITE_SUBTREE
      ScopePermission.write in held && ScopePermission.readSubtree in held -> WRITE_READ_SUBTREE
      ScopePermission.write in held -> WRITE
      ScopePermission.readSubtree in held -> READ_SUBTREE
      ScopePermission.read in held -> READ
      else -> null
    }
  }
}
