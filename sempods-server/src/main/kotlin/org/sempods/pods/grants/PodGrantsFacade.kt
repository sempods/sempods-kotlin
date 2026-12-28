package org.sempods.pods.grants

import com.google.inject.Inject
import io.github.oshai.kotlinlogging.KotlinLogging
import org.sempods.commons.identity.WebIdUriDeriver
import org.sempods.commons.logging.LogSafeText
import org.sempods.pods.HostedPod
import org.sempods.pods.PodId
import org.sempods.pods.contexts.persist.PodContextsDao
import org.sempods.pods.grants.persist.PodGrantDbo
import org.sempods.pods.grants.persist.PodGrantsDao
import org.sempods.pods.grants.persist.PodWebIdGrantDbo
import org.sempods.pods.grants.persist.PodWebIdGrantsDao
import org.sempods.pods.mongo.persist.objectId
import org.sempods.pods.mongo.persist.toPodId
import org.sempods.pods.oauth.PodRefreshTokenStore
import org.sempods.pods.oauth.serviceclients.PodServiceClientStore

/**
 * Single entry point for reading and mutating grants on a pod.
 *
 * Grants have two recipients ([GrantRecipient]): an app acting for a person, whose grants live in
 * `grants` ([PodGrantsDao]), and a service client acting as itself, whose grants live on its
 * registration row. [replaceGrants] writes both, each under its own conflict rule, and
 * [PodContextPermissionResolver.resolve] reads both. They stay apart: the context-deletion sweep
 * over `grants` re-derives every row from a person's authority, which a service's grants do not
 * come from, and a registration's grants share one document with the rest of its state, so one
 * update changes both. The rest of this class is about the first.
 *
 * ## The two levels, and why they can drift
 *
 * `SPS-GRANT-013` (sempods-spec) defines authorization as an intersection, taken per permission
 * and over reach (`SPS-GRANT-028`, [GrantReach]):
 *
 * ```
 * granted = selected ∩ user_grants
 * ```
 *
 * The *user level* ([PodWebIdGrantsDao]) says what a person may do on this pod. The *app level*
 * ([PodGrantsDao]) says what an app may do on their behalf, and is **derived** from the user level
 * once, at consent time. The request path
 * ([PodContextPermissionResolver.resolve]) then reads the app level alone.
 *
 * That derivation is why every owner-level write has to funnel through here. Narrowing or removing
 * a user-level grant does not by itself reach an app that already consented — its derived rows
 * would keep authorizing the revoked access indefinitely. This facade owns the cascade that
 * re-derives them.
 *
 * ## Why revocation recomputes instead of the request path intersecting
 *
 * Re-intersecting on every request would be the obvious fix and is the wrong one. A request
 * carries a single identity URI (the token's `sub`), while a user-level grant may have been
 * written under an equivalent one, so the intersection would drop legitimate access. It would also
 * put a second grant-store round-trip on the hot path of every authenticated request.
 *
 * Revocation is rare and knows the full picture, so the intersection is re-applied there instead:
 * [cascadeToAppGrants] recomputes [resolveUserGrants] and narrows every app-level grant it no longer
 * backs to what it still does ([narrow]). A plain string match against the revoked grant would not
 * do: an app holding `<root>/child#write` derived from the person's `<root>#write**` has to lose it
 * when `<root>#write**` goes, and an app holding `<root>#write**` keeps `<root>#write` where the
 * person still holds that.
 *
 * Delegations are kept as grants with their reach, never expanded into the contexts they reach, so
 * a context created *after* consent is reached by the request path live and the cascade only has to
 * reason about the grants as stored.
 */
class PodGrantsFacade @Inject constructor(
  private val podWebIdGrantsDao: PodWebIdGrantsDao,
  private val podGrantsDao: PodGrantsDao,
  private val podContextsDao: PodContextsDao,
  private val podServiceClientStore: PodServiceClientStore,
  private val podScopeValidator: PodScopeValidator,
  private val podContextPermissionResolver: PodContextPermissionResolver,
  private val refreshTokenStore: PodRefreshTokenStore,
  private val webIdUriDeriver: WebIdUriDeriver,
) {

  /**
   * What this app may exercise for [webIds] on [pod] — the app level, read as it stands.
   *
   * Here rather than at each caller, because the row it reads is this module's and a caller that
   * reaches [PodGrantsDao] for it has made the document format a contract nobody declared
   * (`docs/architecture/module-layering.md` §"Module Boundaries"). The OAuth paths ask it three
   * times: whether an app still holds anything at all, and — twice, on either side of a rotation —
   * whether a refresh may still mint.
   *
   * Deliberately *not* intersected with the user level. The request path does not intersect either
   * ([PodContextPermissionResolver.resolve]), and the reason is the same: a request
   * carries one identity URI while a user-level grant may have been written under an equivalent
   * one. Revocation recomputes instead, which is what [cascadeToAppGrants] is for.
   */
  internal fun appGrants(pod: PodId, appId: String, webIds: Collection<String>): Set<String> =
    podGrantsDao.fetchGrantStrings(pod.objectId(), appId, webIds.toList())

  /** [appGrants], apart for each of [webIds] the app holds a grant under. */
  internal fun appGrantsByUri(pod: PodId, appId: String, webIds: Collection<String>): Map<String, Set<String>> =
    podGrantsDao.fetchGrantStringsByWebId(pod.objectId(), appId, webIds)

  /** The grants on contexts and on the namespace among [grants], as stored; `public-read` is none. */
  internal fun contextGrants(pod: HostedPod, grants: Collection<String>): Set<String> =
    podContextPermissionResolver.parse(grants, pod.baseUrl).mapTo(linkedSetOf()) { it.raw }

  /** Whether each of [wanted] is backed whole by one of [held] ([GrantReach.backs]). Context grants only. */
  internal fun covers(pod: HostedPod, held: Collection<String>, wanted: Collection<String>): Boolean {
    val reach = GrantReach(pod.baseUrl)
    val standing = podContextPermissionResolver.parse(held, pod.baseUrl)
    return podContextPermissionResolver.parse(wanted, pod.baseUrl).all { reach.backs(standing, it) }
  }

  /**
   * Whether [after] administers anything [before] did not. Judged over reach, contexts that do not
   * exist yet included, so `manage**` on the namespace widens one on every registered context
   * (`SPS-AUTH-082`).
   */
  internal fun widensAdministration(pod: HostedPod, before: Collection<String>, after: Collection<String>): Boolean {
    val administers = podContextPermissionResolver.parse(after, pod.baseUrl).filter { it.permission.administers }
    return !covers(pod, before, administers.map { it.raw })
  }

  /**
   * [webIds], plus every URI [webId]'s rows for [appId] were consented under
   * ([PodGrantDbo.subjectUris]). A check of whether those rows are still backed judges them over
   * this set, as [cascadeToAppGrants] does: a later sign-in that does not assert an equivalence
   * again has not withdrawn it (`SPS-OIDC-017`).
   */
  internal fun consentedSubjectUris(pod: PodId, appId: String, webId: String, webIds: Collection<String>): Set<String> =
    podGrantsDao.fetchGrantsForSubject(pod.objectId(), listOf(webId))
      .filter { it.appId == appId && it.webId == webId }
      .flatMapTo(webIds.toMutableSet()) { it.subjectUris ?: listOf(it.webId) }

  /**
   * Records [subjectUris] as URIs [webId]'s rows for [appId] were consented under, beside the ones
   * they already name. For an equivalent identity a sign-in names for the first time: a later
   * sign-in that omits it has not withdrawn it (`SPS-OIDC-017`), and [consentedSubjectUris] knows
   * only what was recorded.
   */
  internal fun recordConsentedSubjectUris(pod: PodId, appId: String, webId: String, subjectUris: Collection<String>) =
    podGrantsDao.addSubjectUris(pod.objectId(), appId, webId, subjectUris)

  // ── user level: what a person may do on this pod ────────────────────────────

  /**
   * What a person holds on [pod] — the `user_grants` side of the intersection — as grants with
   * their reach.
   *
   * - Pod owner: everything (`SPS-GRANT-011`), written as `read**` and `manage**` on the context
   *   namespace and `write**` on every registered context, since the namespace anchors no `write**`.
   *   That is all a delegation can be intersected with: one that writes is anchored at a context,
   *   and the consent creates a context before it delegates on it.
   * - Everyone else: their owner-level grants from `webIdGrants`, as given. Their reach is applied
   *   where they are intersected ([delegatable], [narrow]), so a grant reaches a context registered
   *   after it.
   *
   * Pass **every** URI the person is known by (`identity.allUris` at consent time; the union of
   * `webId` and [PodGrantDbo.subjectUris] during revocation) — a grant made under one identity URI
   * must still resolve when they appear under an equivalent one.
   */
  internal fun resolveUserGrants(
    pod: HostedPod,
    webIds: Collection<String>,
  ): Set<String> {
    val podBaseUrl = pod.baseUrl
    val storedPodId = pod.id.objectId()
    if (isPodOwner(pod, webIds)) {
      val writes = podContextsDao.fetchByPod(storedPodId).map { "${it.contextUri}#${ScopePermission.writeSubtree.value}" }
      return GrantReach(podBaseUrl).namespaceGrants + writes
    }

    // Keep only well-formed context grants — a malformed or foreign string in the store must not
    // surface into the person's delegatable set.
    return podContextPermissionResolver.parse(podWebIdGrantsDao.fetchGrantStrings(storedPodId, webIds), podBaseUrl)
      .mapTo(mutableSetOf()) { it.raw }
  }

  /**
   * What of [wanted] a person holding [held] ([resolveUserGrants]) can delegate, per permission and
   * reach (`SPS-GRANT-013`, `SPS-GRANT-028`): `notes#read**` and `notes#write**` from someone holding
   * `notes#write` and `notes#read**` is `notes#read**` and `notes#write`. Anything in [wanted] that
   * is not a context grant is left out.
   */
  internal fun delegatable(pod: HostedPod, held: Set<String>, wanted: Collection<String>): Set<String> {
    val reach = GrantReach(pod.baseUrl)
    return reach.intersect(
      podContextPermissionResolver.parse(held, pod.baseUrl),
      podContextPermissionResolver.parse(wanted, pod.baseUrl),
    ).mapTo(mutableSetOf()) { it.raw }
  }

  /**
   * [grants] narrowed to what a person holding [held] still backs (`SPS-GRANT-015`). A grant one of
   * [held] includes stays as it is. Any other is replaced by its intersection with [held], which can
   * be narrower or empty: `notes#write**` becomes `notes#write` for a person who holds `notes#write`
   * and `notes#read**`, and nothing for one who holds `notes#read**` alone. Never anything wider
   * (`SPS-GRANT-019`). What is not a context grant, such as `public-read`, is not a candidate and
   * stays.
   *
   * A grant anchored below what another one narrows to stays: `family/trip#read**` beside the
   * `family#read**` left of a wider one, since it outlives the deletion of `family`.
   */
  internal fun narrow(pod: HostedPod, held: Set<String>, grants: Collection<String>): Narrowing =
    narrow(pod, podContextPermissionResolver.parse(held, pod.baseUrl), grants)

  /** [narrow] over [held] parsed already, for a cascade narrowing every app against the same person. */
  private fun narrow(pod: HostedPod, held: List<ScopeValidationResult.Context>, grants: Collection<String>): Narrowing {
    val reach = GrantReach(pod.baseUrl)
    val dropped = mutableSetOf<String>()
    val added = mutableListOf<ScopeValidationResult.Context>()
    grants.forEach { raw ->
      val grant = podContextPermissionResolver.parse(listOf(raw), pod.baseUrl).singleOrNull() ?: return@forEach
      if (reach.backs(held, grant)) return@forEach
      dropped += raw
      added += reach.intersect(held, listOf(grant))
    }
    val kept = grants.toSet() - dropped
    return Narrowing(kept = kept, dropped = dropped, added = added.mapTo(mutableSetOf()) { it.raw } - kept)
  }

  /**
   * Whether any of [webIds] is the pod owner. The single source of this check — the owner branch
   * of [resolveUserGrants] and every caller-side owner decision must agree, or a cascade would
   * strip grants the owner implicitly still holds.
   */
  internal fun isPodOwner(pod: HostedPod, webIds: Collection<String>): Boolean =
    pod.owner in webIds

  /**
   * Whether [subject] is the pod owner, over the pair of spellings one address has
   * ([WebIdUriDeriver.derivableAliases]).
   *
   * The form a **request** asks in: a token carries one identity URI, and the twins are all this
   * server can derive from it. A browser session asks the other form instead and passes
   * `PersonIdentity.allUris`, which also covers the profile-linked aliases only the identity
   * service knows.
   */
  internal fun isPodOwner(pod: HostedPod, subject: String): Boolean =
    isPodOwner(pod, webIdUriDeriver.derivableAliases(subject))

  /**
   * Grants [grants] to [webId] on top of what they already hold.
   *
   * Deliberately does **not** cascade: widening a person's authority never widens an app
   * retroactively. The app level is `requested ∩ user_grants` fixed at consent, so a newly granted
   * context reaches an app only when the user delegates it in a fresh consent. Adding a cascade
   * here would silently hand apps access the user never delegated.
   */
  internal fun addWebIdGrants(
    pod: HostedPod,
    webId: String,
    grants: Collection<String>,
    grantedBy: String?,
  ) {
    podWebIdGrantsDao.addGrants(
      podId = pod.id.objectId(),
      webId = webId,
      grants = grants,
      grantedBy = grantedBy,
    )
  }

  /**
   * Makes [grants] the authoritative owner-level set for [webId], cascading what it removes.
   *
   * Writes against exactly [webId] — a replace states "this URI now holds this set", so the caller
   * picks the key. The cascade that follows still spans the derivable aliases.
   */
  internal fun replaceWebIdGrants(
    pod: HostedPod,
    webId: String,
    grants: Collection<String>,
    grantedBy: String?,
  ): GrantCascadeResult = mutateWebIdGrants(pod, webId) { _ ->
    podWebIdGrantsDao.replaceGrants(
      podId = pod.id.objectId(),
      webId = webId,
      grants = grants,
      grantedBy = grantedBy,
    )
  }

  /**
   * Removes exactly [grants] from [webId]'s owner-level set, cascading into derived app grants.
   *
   * Sweeps every derivable alias, not just the URI as given: in both identity namespaces the
   * dereferenceable WebID and its URN twin (`{idBaseUrl}/e/<hash>` ↔ `urn:sempods:e:<hash>`,
   * likewise for `oidc`) provably denote the same subject, and a revocation that missed the twin
   * would leave the access it was meant to remove in place.
   */
  internal fun revokeWebIdGrants(
    pod: HostedPod,
    webId: String,
    grants: Collection<String>,
  ): GrantCascadeResult {
    return mutateWebIdGrants(pod, webId) { aliases ->
      aliases.sumOf { alias -> podWebIdGrantsDao.deleteGrants(pod.id.objectId(), alias, grants) }
    }
  }

  /** Removes every owner-level grant [webId] holds, across derivable aliases, and cascades. */
  internal fun revokeAllWebIdGrants(pod: HostedPod, webId: String): GrantCascadeResult {
    return mutateWebIdGrants(pod, webId) { aliases ->
      aliases.sumOf { alias -> podWebIdGrantsDao.deleteByWebId(pod.id.objectId(), alias) }
    }
  }

  // ── the owner's withdrawals: one direct grant on one context ─────────────────

  /**
   * Withdraws every grant one person holds anchored at [contextUri] — under each of [webIds] and
   * their derivable aliases — and then cascades once into the apps acting for them, over
   * [subjectUris], every URI the person is known by, on [contextUri] and below it. A subtree grant
   * on an ancestor is not anchored here and stays.
   *
   * **All the grants first, one cascade after.** WebIDs linked by consent records, A with B and B
   * with C, are one person. Withdrawn and cascaded one WebID at a time, a delegation naming A and B
   * would survive: B still backs it when A's cascade runs, and C's cascade no longer sees it.
   *
   * **Repaired by sending the withdrawal again.** A run that dies after the grants are deleted and
   * before the cascade leaves the person holding no grant there. The route then narrows their
   * delegations at and below the context ([narrowDelegationsOn]), which is this cascade.
   */
  internal fun withdrawWebIdGrantsOn(
    pod: HostedPod,
    webIds: Collection<String>,
    subjectUris: Set<String>,
    contextUri: String,
  ): GrantCascadeResult {
    val aliases = webIds.flatMapTo(mutableSetOf()) { webIdUriDeriver.derivableAliases(it) + it }
    val anchored = anchoredAt(contextUri)
    val revokedUserGrants = aliases.sumOf { podWebIdGrantsDao.deleteGrants(pod.id.objectId(), it, anchored) }
    val result = cascadeToAppGrants(pod, aliases + subjectUris, isCandidateContext = atOrBelow(pod, contextUri))
    logger.info {
      "[grants/withdraw] pod='${pod.name}', context='$contextUri', webIds=${webIds.size}, " +
          "revokedUserGrants=$revokedUserGrants, deletedAppGrants=${result.deletedAppGrants}, " +
          "apps=${result.affectedApps.sorted()}, revokedRefreshTokens=${result.revokedRefreshTokens}"
    }
    return result
  }

  /**
   * Makes [grants] the grants one person holds anchored at [contextUri], and returns what they held
   * there before. [webIds] are the WebIDs the person holds grants under, and [writeAs] the one a new
   * grant is written under: one they hold grants under already, so a person keeps one key.
   *
   * What is dropped goes from every alias. The cascade into the apps acting for them, over
   * [subjectUris] on [contextUri] and below it, runs once the whole set is written, so a delegation
   * the new set still backs stays: `read` and `write` replaced by `read` keep a `read` delegation. What is added widens no app: an
   * app reaches a grant the person gained only when they delegate it in a fresh consent
   * ([addWebIdGrants]). Removals run before additions, so a run that dies in between under-grants,
   * and the cascade runs every time, so sending the same set again repairs one that died before it.
   */
  internal fun setWebIdGrantsOn(
    pod: HostedPod,
    webIds: Collection<String>,
    writeAs: String,
    subjectUris: Set<String>,
    contextUri: String,
    grants: Set<String>,
    grantedBy: String,
  ): Set<String> {
    require(grants.all { it in anchoredAt(contextUri) }) { "grants anchored at '$contextUri' only" }
    val aliases = (webIds + writeAs).flatMapTo(mutableSetOf()) { webIdUriDeriver.derivableAliases(it) + it }
    val before = podWebIdGrantsDao.fetchGrantStrings(pod.id.objectId(), aliases).intersect(anchoredAt(contextUri).toSet())
    val dropped = before - grants
    if (dropped.isNotEmpty()) aliases.forEach { podWebIdGrantsDao.deleteGrants(pod.id.objectId(), it, dropped) }
    val added = grants - before
    if (added.isNotEmpty()) podWebIdGrantsDao.addGrants(pod.id.objectId(), writeAs, added, grantedBy)
    cascadeToAppGrants(pod, aliases + subjectUris, isCandidateContext = atOrBelow(pod, contextUri))
    logger.info {
      "[grants/set] pod='${pod.name}', context='$contextUri', webId='${LogSafeText.of(writeAs)}', " +
          "before=${before.size}, after=${grants.size}, by='$grantedBy'"
    }
    return before
  }

  /**
   * Narrows what the person known by [subjectUris] delegated at [contextUri] and below it to what
   * they still hold there ([narrow]): the cascade of [withdrawWebIdGrantsOn] without a grant of
   * theirs to withdraw first. For a person whose grants an interrupted withdrawal already took, and
   * for a former owner, whose delegations nothing backs any more (`SPS-GRANT-015`).
   */
  internal fun narrowDelegationsOn(pod: HostedPod, subjectUris: Set<String>, contextUri: String): GrantCascadeResult {
    val aliases = subjectUris.flatMapTo(mutableSetOf()) { webIdUriDeriver.derivableAliases(it) + it }
    val result = cascadeToAppGrants(pod, aliases, isCandidateContext = atOrBelow(pod, contextUri))
    if (result.deletedAppGrants > 0) {
      logger.info {
        "[grants/withdraw] Unbacked delegations narrowed: pod='${pod.name}', context='$contextUri', " +
            "apps=${result.affectedApps.sorted()}, deletedAppGrants=${result.deletedAppGrants}, " +
            "revokedRefreshTokens=${result.revokedRefreshTokens}"
      }
    }
    return result
  }

  /**
   * Withdraws what the person known by [subjectUris] delegated to [clientId] anchored at
   * [contextUri]. Nothing cascades, since nothing rests on a delegation, and nothing else is
   * touched: the person's own grants, their other apps, and another person's delegation to
   * [clientId] stay.
   *
   * Where an app is left holding nothing for the person, its refresh tokens end too, named before
   * the emptiness is asked, as [revokeEmptiedFamilies] names them: a consent restoring the grants
   * in between keeps the family it starts. An app keeping another grant, `public-read` included,
   * keeps its session.
   */
  internal fun withdrawDelegationsOn(
    pod: HostedPod,
    subjectUris: Set<String>,
    contextUri: String,
    clientId: String,
  ): GrantCascadeResult {
    val storedPodId = pod.id.objectId()
    val anchored = anchoredAt(contextUri)
    val connections = podGrantsDao.fetchGrantsForSubject(storedPodId, subjectUris)
      .filter { it.appId == clientId }
      .map { it.appId to it.webId }
      .distinct()
    var deletedAppGrants = 0L
    var revokedRefreshTokens = 0L
    val affectedApps = mutableSetOf<String>()
    connections.forEach { (appId, webId) ->
      val deleted = podGrantsDao.deleteGrants(storedPodId, appId, webId, anchored)
      if (deleted == 0L) return@forEach
      deletedAppGrants += deleted
      affectedApps += appId
      val standing = refreshTokenStore.liveTokens(pod.id, appId, listOf(webId))
      if (standing.isNotEmpty() && podGrantsDao.fetchGrantStrings(storedPodId, appId, listOf(webId)).isEmpty()) {
        revokedRefreshTokens += refreshTokenStore.revokeTokens(standing)
      }
    }
    if (deletedAppGrants > 0) {
      logger.info {
        "[grants/withdraw] Delegations withdrawn: pod='${pod.name}', context='$contextUri', " +
            "apps=${affectedApps.sorted()}, deletedAppGrants=$deletedAppGrants, revokedRefreshTokens=$revokedRefreshTokens"
      }
    }
    return GrantCascadeResult(deletedAppGrants, revokedRefreshTokens, affectedApps)
  }

  /** Every URI the pod owner is known by here: the stored WebID and its derivable twin. */
  internal fun ownerUris(pod: HostedPod): Set<String> = webIdUriDeriver.derivableAliases(pod.owner) + pod.owner

  /** Every grant string anchored at [contextUri]: one per permission. */
  internal fun anchoredAt(contextUri: String): List<String> =
    ScopePermission.entries.map { "$contextUri#${it.value}" }

  // ── recipient level: what an app or a service may do ─────────────────────────

  /**
   * Makes [selection] the recipient's grants, or adds it to them where the recipient says so
   * ([GrantRecipient.Delegation.adds]). [grantedBy] is the deciding person's WebID. [GrantRecipient]
   * states each recipient's conflict rule.
   *
   * **Checks again after writing**, because a revocation or context deletion can land between the
   * caller's read and this write, and its cascade then finds nothing to sweep. With no transaction
   * (standalone Mongo), both sides write first and check second, so one always sees the other.
   * [GrantReplacement.Replaced.granted] is what the recipient holds after that check.
   *
   * - A delegation is re-derived from the person's authority ([cascadeToAppGrants]), for the app it
   *   is given to alone. That is all the race can leave unbacked: the revocation's own cascade has
   *   swept the person's other apps already. A delegation to another app that nothing backs, such as
   *   a former owner's, is not this consent's to end, as it is not a disconnect's
   *   ([removeDelegations]) or a change's on another context ([atOrBelow]).
   * - Both drop grants anchored at a context no longer registered ([unanchored]): a subtree grant
   *   above a deleted context still reaches its IRI, so the authority alone would keep them. For a
   *   service, the drop is bound to the registration, not its version, so a write landing in
   *   between cannot keep a deleted context's grant alive. A context deleted and re-created within
   *   that gap loses its new grant. The deletion's side of the check is [revokeAnchoredAfterRemoval].
   */
  internal fun <R : GrantReplacement> replaceGrants(
    pod: HostedPod,
    recipient: GrantRecipient<R>,
    selection: Set<String>,
    grantedBy: String,
  ): R {
    val replacement: GrantReplacement = when (recipient) {
      is GrantRecipient.Delegation -> replaceDelegated(pod, recipient, selection, grantedBy)
      is GrantRecipient.Service -> replaceForService(pod, recipient, selection, grantedBy)
    }
    // A delegation binds [R] to `Replaced`, a service to `GrantReplacement`.
    @Suppress("UNCHECKED_CAST")
    return replacement as R
  }

  /**
   * Removes every delegation [clientId] holds on [pod] under [webIds], and nothing of another app's:
   * what a disconnect ends. Unlike [replaceGrants] with nothing selected, it re-derives no
   * delegation. Nothing of this app's is left to re-derive, and another app's delegations are not a
   * disconnect's to narrow, even where nothing backs them any longer, as after a change of owner.
   */
  internal fun removeDelegations(pod: HostedPod, clientId: String, webIds: Collection<String>): Long =
    podGrantsDao.deleteForApp(pod.id.objectId(), clientId, webIds)

  /**
   * [PodGrantDbo.subjectUris] are the recipient's aliases, the consenting identity's full URI set;
   * they are what lets a later owner-level revocation find these rows when the owner-level grant was
   * written under an alias.
   *
   * **A known gap.** A withdrawal landing after [GrantRecipient.Delegation.joined] was read is undone
   * under the WebIDs it is written to. That needs two WebIDs linked since the app's last consent.
   * Closing it needs grant writes serialized per pod
   * ([#523](https://github.com/sempods/sempods-kotlin/issues/523)).
   */
  private fun replaceDelegated(
    pod: HostedPod,
    recipient: GrantRecipient.Delegation,
    selection: Set<String>,
    grantedBy: String,
  ): GrantReplacement.Replaced {
    val storedPodId = pod.id.objectId()
    val webIds = recipient.alsoUnder + recipient.webId
    // Added row by row, never as a replace with the held grants copied in: a withdrawal landing
    // beside this must stand.
    if (recipient.adds) {
      webIds.forEach { webId ->
        val grants = selection + recipient.joined[webId].orEmpty()
        podGrantsDao.addGrants(storedPodId, recipient.clientId, webId, grants, recipient.aliases, grantedBy)
        // A row that stood already keeps the URIs it was consented under, and gains this sign-in's.
        podGrantsDao.addSubjectUris(storedPodId, recipient.clientId, webId, recipient.aliases)
      }
    } else {
      podGrantsDao.deleteAllBut(storedPodId, recipient.clientId, recipient.narrowed, selection)
      webIds.forEach { webId ->
        podGrantsDao.replaceGrants(
          podId = storedPodId,
          appId = recipient.clientId,
          webId = webId,
          grants = selection,
          subjectUris = recipient.aliases,
          grantedBy = grantedBy,
        )
      }
    }

    val cascade = cascadeToAppGrants(
      pod,
      recipient.aliases.toSet() + webIdUriDeriver.derivableAliases(recipient.webId),
      isCandidateApp = { it == recipient.clientId },
    )
    // Re-read rather than subtract where the cascade changed anything: it reports counts, and the
    // caller needs the exact surviving set to decide whether issuing a token still makes sense.
    val stored = if (cascade.deletedAppGrants == 0L && !recipient.adds) {
      selection
    } else {
      podGrantsDao.fetchGrantStrings(storedPodId, recipient.clientId, listOf(recipient.webId))
    }
    // A context deleted while the page was open: a subtree grant above it still backs a grant
    // anchored there, so the cascade keeps it, and a context created at that IRI later would
    // inherit it. The deletion's own sweep is the other half of this check (`SPS-GRANT-017`).
    val unanchored = unanchored(pod, stored)
    if (unanchored.isNotEmpty()) {
      webIds.forEach { podGrantsDao.deleteGrants(storedPodId, recipient.clientId, it, unanchored) }
      logger.warn {
        "[grants/consent] A context deletion raced this delegation — dropped its grants: " +
            "pod='${pod.name}', clientId='${recipient.clientId}', webId='${recipient.webId}', dropped=${unanchored.sorted()}"
      }
    }
    if (cascade.deletedAppGrants > 0) {
      logger.warn {
        "[grants/consent] Owner-level change raced this delegation — dropped unbacked grants: " +
            "pod='${pod.name}', clientId='${recipient.clientId}', webId='${recipient.webId}', " +
            "requested=${selection.size}, surviving=${(stored - unanchored).size}"
      }
    }
    return GrantReplacement.Replaced(stored - unanchored)
  }

  /**
   * Those context grants among [grants] anchored at no context registered on [pod]: what a context
   * deletion that raced their write left behind. A `read**` or `manage**` on the context namespace is
   * anchored at no context and is never among them: no deletion can take it away. What is not a
   * context grant, such as `public-read`, is not either.
   */
  internal fun unanchored(pod: HostedPod, grants: Collection<String>): Set<String> {
    val namespace = GrantReach(pod.baseUrl).namespace
    val anchors = grants.associateWith { grant ->
      (podScopeValidator.validate(grant, pod.baseUrl) as? ScopeValidationResult.Context)?.contextUri
    }.filterValues { it != null && it != namespace }
    if (anchors.isEmpty()) return emptySet()
    val registered = podContextsDao.fetchByPod(pod.id.objectId()).mapTo(mutableSetOf()) { it.contextUri }
    return anchors.filterValues { it !in registered }.keys
  }

  private fun replaceForService(
    pod: HostedPod,
    recipient: GrantRecipient.Service,
    selection: Set<String>,
    grantedBy: String,
  ): GrantReplacement {
    val written = podServiceClientStore.replaceScopes(
      pod = pod,
      clientId = recipient.clientId,
      expected = recipient.registrationId,
      expectedVersion = recipient.expectedVersion,
      scopes = selection,
      changedBy = grantedBy,
    )
    when (written) {
      PodServiceClientStore.ScopeReplacement.Replaced -> Unit
      PodServiceClientStore.ScopeReplacement.Conflict -> return GrantReplacement.Conflict
      PodServiceClientStore.ScopeReplacement.NotFound -> return GrantReplacement.NotFound
    }

    val lost = unanchored(pod, selection)
    if (lost.isEmpty()) return GrantReplacement.Replaced(selection)

    podServiceClientStore.dropScopes(pod.id, recipient.clientId, recipient.registrationId, lost)
    logger.warn {
      "[grants/service] A context deletion raced this replace — dropped its grants: " +
          "pod='${pod.name}', clientId='${recipient.clientId}', dropped=${lost.sorted()}"
    }
    return GrantReplacement.Replaced(selection - lost)
  }

  // ── context lifecycle ───────────────────────────────────────────────────────

  /**
   * Strips the service-client grants anchored at [contextUri], moving each changed registration's
   * version; answers how many registrations lost one.
   */
  private fun revokeServiceClientScopes(pod: HostedPod, contextUri: String): Long =
    podServiceClientStore.revokeByContextScope(pod = pod.id, contextUri = contextUri)

  /**
   * Drops the delegations and service-client grants anchored at [contextUri] once its registry row
   * is gone: the half of [replaceGrants]'s check on the deletion's side. A replace landing after
   * [revokeContextGrants] swept and before the row went still saw the context registered, so one of
   * the two has to look again after its own write. A connection this leaves holding nothing loses
   * its session, as in [revokeContextGrants], whose note on reading the pairs first holds here too.
   * Answers what it dropped.
   */
  internal fun revokeAnchoredAfterRemoval(pod: HostedPod, contextUri: String): GrantCascadeResult {
    val storedPodId = pod.id.objectId()
    val delegatedHere = podGrantsDao.fetchByContext(podId = storedPodId, contextUri = contextUri)
      .map { it.appId to it.webId }
      .toSet()
    val delegated = podGrantsDao.deleteByContext(podId = storedPodId, contextUri = contextUri)
    val services = revokeServiceClientScopes(pod, contextUri)
    if (delegated > 0 || services > 0) {
      logger.warn {
        "[grants/context] A consent raced the deletion of '$contextUri' — dropped its grants: " +
            "pod='${pod.name}', delegatedGrants=$delegated, serviceRegistrations=$services"
      }
    }
    val orphaned = revokeEmptiedFamilies(pod, delegatedHere)
    return GrantCascadeResult(
      deletedAppGrants = delegated,
      revokedRefreshTokens = orphaned.revokedRefreshTokens,
      affectedApps = orphaned.affectedApps,
    )
  }

  /**
   * Revokes everything anchored at [contextUri] when the context itself is being deleted:
   * app-delegated grants, owner-level WebID grants, and static service-client registrations.
   *
   * **A refresh family is never revoked for naming the context, only for being left with nothing.**
   * A refresh row carries feature scopes only — both insert paths intersect against
   * [PodScopeValidator.featureScopes] — and the refresh exchange intersects again before issuing,
   * so a family holds no authority over a context to lose. What closes the
   * re-create-with-same-URI window is the grant deletion below: permissions are resolved per
   * request from these rows, so a context recreated under the same URI inherits nothing. Sweeping
   * families by the scope string would end the sessions of apps that still hold other grants, and
   * end them over a string that authorizes none of it.
   *
   * What does end a family here is the same condition [sweepUnbackedAppGrants] applies — the app
   * is left holding nothing — and it needs a pass of its own, because a pair whose *last* grant
   * named the deleted context never reaches that one: its rows are gone before the recompute
   * reads them. Keyed on the family's own `webId`, exactly as the refresh exchange keys its
   * `currentGrants` check, so the proactive answer and the lazy one cannot disagree.
   *
   * **That pass is the one step here that reads before the deletes, and the one that may be lost
   * to a retry.** Its candidates are the pairs holding a grant anchored at [contextUri], captured
   * ahead of the delete that removes them — the only moment they are visible. Deriving them
   * afterwards would mean scanning the pod's live families instead, and `replaceGrants` is a
   * delete followed by inserts, so such a scan would sooner or later catch an unrelated
   * re-consent mid-replacement and irreversibly revoke a connection it was in the middle of
   * renewing. Narrowing to this deletion's own subjects is what keeps that impossible; the price
   * is that a run dying between the delete and the revocation leaves a family standing. That
   * price is payable only here, and only because this is the one step with a backstop: the
   * refresh exchange refuses a token whose app has no grants and ends the family itself.
   *
   * The exact-string sweep alone is **not** sufficient, and this is easy to get wrong. Context
   * deletion does not cascade into sub-contexts — `R/sub` survives with its own data — but
   * deleting `R` does remove the subtree grants anchored there, such as `R#write**`, and with them
   * the person's authority over that whole subtree. App-delegated rows derived from such a root
   * name the *descendants* (`R/sub#write`), so no string match reaches them and they would keep
   * authorizing writes to a context that still exists. Hence the same recompute as [revokeWebIdGrants] runs afterwards,
   * for every subject whose owner-level authority this deletion touched.
   *
   * The pod owner is unaffected by that recompute: their authority over every context is implicit,
   * so their delegations on `R/sub` survive.
   *
   * **Retryable**, with the one exception named above. Every other step derives what it needs from
   * `(pod, pod.id, contextUri)` and the rows that are still in the store, and every step is a no-op once
   * it has run — so an attempt that dies part-way (a failing service-client update, a process kill)
   * is repaired by calling this again with the same arguments. Nothing else is carried in memory
   * between the deletes and the sweep; that would be exactly the state a retry could no longer
   * reconstruct. The sweep runs
   * before [org.sempods.pods.ContextRemoval] touches data or the registry row, so a
   * failure here also leaves the caller's own retry path intact.
   */
  internal fun revokeContextGrants(pod: HostedPod, contextUri: String): GrantCascadeResult {
    val storedPodId = pod.id.objectId()
    // Read first, because the delete below is what makes these unfindable — see the note above on
    // why the candidates are this deletion's own subjects and not the pod's live connections.
    val delegatedHere = podGrantsDao.fetchByContext(podId = storedPodId, contextUri = contextUri)
      .map { it.appId to it.webId }
      .toSet()
    val deletedAppGrants = podGrantsDao.deleteByContext(podId = storedPodId, contextUri = contextUri)
    // Owner-level, app-independent WebID grants cascade the same way as the app-delegated
    // grants above — no grant outlives its context.
    podWebIdGrantsDao.deleteByContext(podId = storedPodId, contextUri = contextUri)
    // Static service clients are revoked like grants: scopes anchored at the deleted context are
    // stripped — otherwise the client secret could keep minting tokens for the deleted root
    // (manage descendants, recreate the root). Unlike a refresh row, a registration's context
    // scopes *are* the authority the resolver reads.
    val strippedClients = revokeServiceClientScopes(pod, contextUri)
    if (strippedClients > 0) {
      logger.info {
        "Revoked the scopes $strippedClients service-client registration(s) held on deleted context $contextUri"
      }
    }

    // Second pass: sweep the app grants that were *derived* from an authority this deletion just
    // removed but that name a surviving descendant. Recomputed from scratch, never from state
    // captured before the deletes — see the retry note above.
    val derived = sweepSubtreeAppGrants(pod, contextUri)

    // Third pass, and the reason it is a pass rather than a line inside the second: the pairs it
    // is for have no rows left for the recompute to group.
    val orphaned = revokeEmptiedFamilies(pod, delegatedHere)

    return GrantCascadeResult(
      deletedAppGrants = deletedAppGrants + derived.deletedAppGrants,
      revokedRefreshTokens = derived.revokedRefreshTokens + orphaned.revokedRefreshTokens,
      affectedApps = derived.affectedApps + orphaned.affectedApps,
    )
  }

  /**
   * Revokes the families of those [candidates] that now hold no grant at all.
   *
   * [candidates] are `(appId, webId)` pairs that held a grant on the context being deleted, read
   * before it was removed. Both halves are load-bearing: the first keeps every connection this
   * deletion did not touch out of reach, and the second is asked afterwards, so a pair that lost
   * one grant and kept others is left alone. Idempotent — a second run finds the same pairs
   * holding the same nothing and re-revokes rows that are already revoked, which is a no-op.
   *
   * **Named before the emptiness is asked, and revoked by name — one row at a time.** Reading
   * grants and then revoking *everything* the pair holds is two moments with a gap, and a
   * re-consent for one of these very pairs can complete inside it. Naming the rows first closes it,
   * and the rows are named rather than their families because a family id keeps selecting: a refresh
   * succeeding in the gap rotates a successor into a family this pass listed, and reaching it would
   * mean revoking a token already handed to a client — the failure this whole shape exists to
   * avoid. Whether that successor may live is not this pass's question, and it is not answered by
   * the rotation having succeeded: that refresh read its grants before this deletion wrote. It is
   * answered where it can be, by the refresh exchange asking the grants once more after inserting
   * the successor. What is left is narrow and benign: a re-consent restoring grants without any
   * rotation loses the rows it was replacing, which is what its own exchange would have done.
   *
   * What it revokes was functionally dead already: the refresh exchange refuses a token whose app
   * has no grants, so nothing could have been minted from it. This is about the two cascades
   * giving one answer, not about closing a hole.
   */
  private fun revokeEmptiedFamilies(
    pod: HostedPod,
    candidates: Set<Pair<String, String>>,
  ): GrantCascadeResult {
    var revokedRefreshTokens = 0L
    val affectedApps = mutableSetOf<String>()
    val storedPodId = pod.id.objectId()
    candidates.forEach { (appId, webId) ->
      val standing = refreshTokenStore.liveTokens(pod.id, appId, listOf(webId))
      if (standing.isEmpty()) return@forEach
      if (podGrantsDao.fetchGrantStrings(storedPodId, appId, listOf(webId)).isNotEmpty()) return@forEach
      revokedRefreshTokens += refreshTokenStore.revokeTokens(standing)
      affectedApps += appId
    }
    if (revokedRefreshTokens > 0) {
      logger.info {
        "[grants/revoke] Families the context deletion left without any grant revoked: pod.id='$pod.id', " +
            "revokedRefreshTokens=$revokedRefreshTokens, apps=${affectedApps.sorted()}"
      }
    }
    return GrantCascadeResult(
      deletedAppGrants = 0,
      revokedRefreshTokens = revokedRefreshTokens,
      affectedApps = affectedApps,
    )
  }

  // ── internals ───────────────────────────────────────────────────────────────

  /**
   * Applies an owner-level mutation and then re-derives the app level.
   *
   * The ordering is not incidental. The user-level write happens **first** so the recompute reads
   * the state the caller just established — recomputing beforehand would let a concurrent second
   * revocation resurrect grants into the result. There are no Mongo transactions here (standalone
   * node), so a crash between the two steps leaves the app level stale, which is precisely the
   * pre-existing situation and is repaired by simply running the mutation again.
   */
  private fun mutateWebIdGrants(
    pod: HostedPod,
    webId: String,
    mutation: (aliases: Set<String>) -> Long,
  ): GrantCascadeResult {
    val aliases = webIdUriDeriver.derivableAliases(webId)
    val revokedUserGrants = mutation(aliases)
    val result = cascadeToAppGrants(pod, aliases)
    if (revokedUserGrants > 0 || result.deletedAppGrants > 0) {
      logger.info {
        "[grants/revoke] pod='${pod.name}', webId='$webId', revokedUserGrants=$revokedUserGrants, " +
            "deletedAppGrants=${result.deletedAppGrants}, apps=${result.affectedApps.sorted()}, " +
            "revokedRefreshTokens=${result.revokedRefreshTokens}"
      }
    }
    return result
  }

  /**
   * Narrows every app-level grant of the subject identified by [targetUris] to what the recomputed
   * user level still backs, through [sweepUnbackedAppGrants], which states what is a candidate and
   * when a session ends.
   *
   * The person is the URIs every one of their rows recorded, whichever apps [isCandidateApp] keeps:
   * a WebID that only another app's consent linked still names them, and still backs what they gave.
   */
  private fun cascadeToAppGrants(
    pod: HostedPod,
    targetUris: Set<String>,
    isCandidateContext: (contextUri: String) -> Boolean = { true },
    isCandidateApp: (appId: String) -> Boolean = { true },
  ): GrantCascadeResult {
    val rows = podGrantsDao.fetchGrantsForSubject(pod.id.objectId(), targetUris)
    if (rows.isEmpty()) return GrantCascadeResult.empty

    // The subject's full URI set: what the revocation started from, plus every URI the app rows
    // recorded at consent time. Legacy rows carry no set and contribute their primary WebID only.
    val subjectUris = buildSet {
      addAll(targetUris)
      rows.forEach { row ->
        add(row.webId)
        row.subjectUris?.let(::addAll)
      }
    }
    return sweepUnbackedAppGrants(pod, rows, subjectUris, isCandidateContext, isCandidateApp)
  }

  /**
   * Delegations anchored at [contextUri] or below it: all that a change to the grants anchored there
   * can stop backing. A grant anchored above it is backed only by one anchored above it too. A
   * delegation elsewhere that nothing backs, such as a former owner's, is not this change's to end.
   */
  private fun atOrBelow(pod: HostedPod, contextUri: String): (String) -> Boolean {
    val reach = GrantReach(pod.baseUrl)
    return { anchor -> reach.covers(contextUri, anchor) }
  }

  /**
   * Re-derives the app level for every subject holding grants inside [root]'s subtree, deleting
   * what the current user level no longer backs.
   *
   * This is the context-deletion counterpart of [cascadeToAppGrants], and it deliberately takes
   * **no** caller-supplied state: everything it needs is recomputed from `(pod, root)` plus rows
   * that are still in the store. That is what makes [revokeContextGrants] retryable — an earlier
   * attempt that died after removing the owner-level rows but before the sweep leaves no
   * bookkeeping behind, so a repair pass has to be able to find the work on its own.
   *
   * Candidates are the delegations anchored at [root] or below it, by the [GrantReach] rule the
   * resource layer enforces — deleting `R` can only ever have removed authority over `R`'s subtree,
   * so nothing anchored outside it may be touched. Rows in the subtree that are still backed (a
   * descendant grant, or the pod owner's implicit authority over contexts that remain registered)
   * survive, narrowed where only part of them is.
   */
  private fun sweepSubtreeAppGrants(pod: HostedPod, root: String): GrantCascadeResult {
    val rows = podGrantsDao.fetchGrantsByPod(pod.id.objectId())
    if (rows.isEmpty()) return GrantCascadeResult.empty

    return rows.groupBy { it.webId }.entries.fold(GrantCascadeResult.empty) { acc, (webId, subjectRows) ->
      val subjectUris = buildSet {
        add(webId)
        addAll(webIdUriDeriver.derivableAliases(webId))
        subjectRows.forEach { row -> row.subjectUris?.let(::addAll) }
      }
      acc + sweepUnbackedAppGrants(pod, subjectRows, subjectUris, isCandidateContext = atOrBelow(pod, root))
    }
  }

  /**
   * Shared core: recompute [subjectUris]' user level and narrow the context grants among [rows] it
   * no longer backs ([narrow]), optionally only those anchored where [isCandidateContext] says and
   * held by an app [isCandidateApp] keeps.
   *
   * Only *context* grants are candidates. `grants` also holds the genuine OAuth feature
   * scope `public-read`, which never appears in [resolveUserGrants]; sweeping by "not in the
   * recomputed set" alone would delete it, and if it were the app's last remaining row the refresh
   * exchange would read that as a full revocation and force a re-consent. Narrowing one context
   * grant must not end a session.
   *
   * A narrowed grant is written beside the others under the row's own `grantedBy` and subject URIs:
   * it is what is left of the same consent. It is written **before** the wider grant it replaces is
   * deleted: a run that dies in between leaves the app what it held before the change, and running
   * the cascade again, as sending the change again does, derives the same narrower grant from the
   * wider one and finishes. Deleting first would lose the narrower grant for good, since nothing
   * left would derive it.
   *
   * **Checked again after writing**, as [replaceGrants] is: a change to the person's grants landing
   * between the read of [resolveUserGrants] and the writes would find, in its own cascade, nothing of
   * what was just written. Where the person's grants changed meanwhile, the sweep runs again over
   * the rows as they are, so a withdrawal in that gap takes the narrower grants too.
   *
   * **A known gap.** The narrower grant is derived from the rows as read. A consent for the same app
   * and person landing between that read and the write, and dropping the context, gets it back.
   * Asking afterwards whether the wider grant still exists would not help: the consent may have
   * chosen the narrower grant too, and the check would delete it. Closing the gap needs grant writes
   * serialized per pod ([#523](https://github.com/sempods/sempods-kotlin/issues/523)).
   *
   * After the writes the gap is already closed: access tokens carry no context permissions, so
   * the very next request resolves the reduced set. The refresh-token revocation that follows is
   * for determinism in the full-revocation case only — a surviving family can never re-hydrate
   * context grants (the stored `scopes` hold feature scopes), it would merely keep issuing
   * access tokens that no longer authorize anything. "Full" is measured over *all* remaining
   * grants, feature scopes included: an app left holding only `public-read` keeps its session.
   */
  private fun sweepUnbackedAppGrants(
    pod: HostedPod,
    rows: List<PodGrantDbo>,
    subjectUris: Set<String>,
    isCandidateContext: (contextUri: String) -> Boolean = { true },
    isCandidateApp: (appId: String) -> Boolean = { true },
  ): GrantCascadeResult {
    val podBaseUrl = pod.baseUrl
    val stillGranted = resolveUserGrants(pod, subjectUris)
    val backing = podContextPermissionResolver.parse(stillGranted, podBaseUrl)

    var deletedAppGrants = 0L
    var revokedRefreshTokens = 0L
    val affectedApps = mutableSetOf<String>()
    val storedPodId = pod.id.objectId()
    var wroteNarrower = false

    rows.filter { isCandidateApp(it.appId) }.groupBy { it.appId to it.webId }.forEach { (key, appRows) ->
      val (appId, appWebId) = key
      val candidates = appRows
        .filter { row ->
          (podScopeValidator.validate(row.scope, podBaseUrl) as? ScopeValidationResult.Context)
            ?.let { isCandidateContext(it.contextUri) } == true
        }
      val narrowing = narrow(pod, backing, candidates.map { it.scope })
      if (narrowing.dropped.isEmpty()) return@forEach

      val held = appRows.map { it.scope }.toSet()
      val added = narrowing.added - held
      if (added.isNotEmpty()) {
        val origin = candidates.first { it.scope in narrowing.dropped }
        podGrantsDao.addGrants(
          podId = storedPodId,
          appId = appId,
          webId = appWebId,
          grants = added,
          subjectUris = origin.subjectUris,
          grantedBy = origin.grantedBy,
        )
        wroteNarrower = true
      }
      deletedAppGrants += podGrantsDao.deleteGrants(
        podId = storedPodId,
        appId = appId,
        webId = appWebId,
        grants = narrowing.dropped,
      )
      affectedApps += appId

      // Kill the session only when *nothing at all* is left for this app — including feature
      // scopes like `public-read`, which are not context grants and were never sweep candidates.
      // Deciding on the context grants alone would revoke the family of an app that still holds
      // public-read, reintroducing through the token path exactly the session-killer the
      // context-only sweep above avoids. The condition mirrors `PodAuthEndpoint`'s refresh
      // exchange, which forces re-consent on `currentGrants.isEmpty()` over the same full set, so
      // the proactive revocation and the lazy one cannot disagree.
      val remainingGrants = held - narrowing.dropped + added
      if (remainingGrants.isEmpty()) {
        revokedRefreshTokens += refreshTokenStore.revokeForUser(
          pod = pod.id,
          clientId = appId,
          webId = appWebId,
          reason = PodRefreshTokenStore.RevocationReason.WITHDRAWN_GRANT,
        )
      }
    }

    val swept = GrantCascadeResult(
      deletedAppGrants = deletedAppGrants,
      revokedRefreshTokens = revokedRefreshTokens,
      affectedApps = affectedApps,
    )
    if (!wroteNarrower || resolveUserGrants(pod, subjectUris) == stillGranted) return swept
    val rowsNow = podGrantsDao.fetchGrantsForSubject(storedPodId, subjectUris)
    return swept + sweepUnbackedAppGrants(pod, rowsNow, subjectUris, isCandidateContext, isCandidateApp)
  }

  companion object {
    private val logger = KotlinLogging.logger {}
  }
}

/**
 * What [PodGrantsFacade.narrow] made of a set of grants: [kept] as they were, [dropped] because what
 * the person holds no longer includes them, and [added] — the part of a dropped grant the person
 * still backs, none of it in [kept].
 */
internal data class Narrowing(val kept: Set<String>, val dropped: Set<String>, val added: Set<String>) {

  /** The grants after narrowing. */
  val result: Set<String> get() = kept + added
}

/** What a grant mutation revoked downstream. Reported for logging and owner-facing feedback. */
internal data class GrantCascadeResult(
  val deletedAppGrants: Long,
  val revokedRefreshTokens: Long,
  /** Client IDs that lost at least one grant. */
  val affectedApps: Set<String>,
) {

  operator fun plus(other: GrantCascadeResult): GrantCascadeResult = GrantCascadeResult(
    deletedAppGrants = deletedAppGrants + other.deletedAppGrants,
    revokedRefreshTokens = revokedRefreshTokens + other.revokedRefreshTokens,
    affectedApps = affectedApps + other.affectedApps,
  )

  companion object {
    val empty = GrantCascadeResult(
      deletedAppGrants = 0L,
      revokedRefreshTokens = 0L,
      affectedApps = emptySet(),
    )
  }
}
