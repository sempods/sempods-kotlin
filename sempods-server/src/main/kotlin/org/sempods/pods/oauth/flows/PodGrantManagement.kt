package org.sempods.pods.oauth.flows

import com.google.inject.Inject
import io.github.oshai.kotlinlogging.KotlinLogging
import org.sempods.commons.identity.WebIdUriDeriver
import org.sempods.commons.logging.LogSafeText
import org.sempods.pods.HostedPod
import org.sempods.pods.grants.ContextHolderCounts
import org.sempods.pods.grants.ContextHolders
import org.sempods.pods.grants.GRANTS_MANAGE_SCOPE
import org.sempods.pods.grants.PersonHolder
import org.sempods.pods.grants.GrantReach
import org.sempods.pods.grants.ScopePermission
import org.sempods.pods.oauth.PrivilegedAuthorityRows
import org.sempods.pods.grants.GrantHoldersSnapshot
import org.sempods.pods.grants.GrantRecipient
import org.sempods.pods.grants.GrantReplacement
import org.sempods.pods.grants.ManageReach
import org.sempods.pods.grants.PodGrantHolders
import org.sempods.pods.grants.PodManageReach
import org.sempods.pods.grants.PodGrantsFacade
import org.sempods.pods.grants.ReachingGrant
import org.sempods.pods.grants.SempodsCredentials
import org.sempods.pods.oauth.DynamicClientStore
import org.sempods.pods.oauth.PodRefreshTokenStore
import org.sempods.pods.oauth.PrivilegedAuthority
import org.sempods.pods.oauth.serviceclients.PodServiceClientStore

/**
 * The grants on each context as a manager sees them, the withdrawal of one direct grant on one
 * context, setting the grants a person holds on one, and revoking an app entirely. What each does
 * on the wire is `sempods-server/docs/auth/service-clients.md` §"Managing grants".
 *
 * Two managers are let in ([GrantManager]):
 * - **A `manage` grant** ([PodManageReach]): an application the owner, or another person, delegated
 *   `{pod}/_system/contexts#manage` or `manage` on a subtree to, or a service holding one. It lists,
 *   withdraws and sets only grants anchored within its reach, and the operation's context must lie
 *   within it, whether the context exists or not. An application sets a person's grants, as the
 *   consent for `manage` says it may; a service sets none
 *   ([PodGrantManagementDenial.SERVICE_SETS_NONE]). Neither ever widens an application's
 *   delegation: what a person gains reaches their apps only through their own consent.
 * - **The management authority** ([GRANTS_MANAGE_SCOPE]), which only a service's registration
 *   carries ([PodOwnerAuthority]), checked against the pod's current owner on every call. It sees
 *   every grant and sets a person's.
 *
 * **Only a direct grant is withdrawn on a context.** One reaching it from an ancestor's subtree
 * grant (`read**`, `write**`, `manage`) is refused with that ancestor named
 * ([PodGrantManagementRefusal.INHERITED]), since withdrawing it here would mean withdrawing it on
 * every context it covers.
 */
class PodGrantManagement @Inject internal constructor(
  private val ownerAuthority: PodOwnerAuthority,
  private val manageReach: PodManageReach,
  private val holders: PodGrantHolders,
  private val podGrantsFacade: PodGrantsFacade,
  private val serviceClients: PodServiceClientStore,
  private val dynamicClients: DynamicClientStore,
  private val webIdUriDeriver: WebIdUriDeriver,
  private val appHoldings: PodAppHoldings,
  private val refreshTokenStore: PodRefreshTokenStore,
  private val disconnection: PodAppDisconnection,
) {

  /** How many people, owner's apps and services reach each registered context within the manager's reach. */
  internal fun counts(pod: HostedPod, caller: SempodsCredentials): PodGrantManagementResult<List<ContextHolderCounts>> =
    authorized(pod, caller, target = null) { manager -> PodGrantManagementResult.Done(holders.snapshot(pod, within = manager::covers).counts()) }

  /** Who holds grants reaching [contextUri], grouped, with the names `dyn:` apps registered under. */
  internal fun holders(pod: HostedPod, caller: SempodsCredentials, contextUri: String): PodGrantManagementResult<ContextHolders> =
    authorized(pod, caller, contextUri) { manager ->
      namedSnapshot(pod, manager).on(contextUri)?.let { PodGrantManagementResult.Done(it) }
        ?: PodGrantManagementResult.Refused(PodGrantManagementRefusal.UNKNOWN_CONTEXT)
    }

  /** [PodGrantHolders.snapshot] with the names `dyn:` apps registered under, as a listing shows them to [manager]. */
  private fun namedSnapshot(pod: HostedPod, manager: GrantManager): GrantHoldersSnapshot {
    // `containsKey`, because `getOrPut` asks again for a stored `null`: an app with no name.
    val names = HashMap<String, String?>()
    return holders.snapshot(pod, within = manager::covers, appName = { clientId ->
      if (names.containsKey(clientId)) names[clientId]
      else dynamicClients.registrationOf(pod.id, clientId)?.clientName?.takeIf { it.isNotBlank() }.also { names[clientId] = it }
    })
  }

  /**
   * Withdraws [webId]'s direct grants on [contextUri], with the delegations they back
   * ([PodGrantsFacade.withdrawWebIdGrantsOn]); [webId] may be any URI the person is known by.
   *
   * | The person | Withdrawn |
   * |---|---|
   * | holds a direct grant there | their grants anchored there, under every WebID they hold them under |
   * | holds only an inherited one, and delegated there or below it what that does not back | that, narrowed to what it backs, with `before` empty |
   * | holds only an inherited one otherwise | nothing: [PodGrantManagementRefusal.INHERITED] |
   * | holds none reaching there, and delegated directly there | what of their delegations there and below nothing backs ([PodGrantsFacade.narrowDelegationsOn]) |
   * | holds none, and delegated only from an ancestor | nothing: [PodGrantManagementRefusal.INHERITED] |
   * | holds nothing reaching there, and delegated below it what nothing backs | that, with `before` empty; otherwise [PodGrantManagementRefusal.NOT_HELD] |
   *
   * The rows with `before` empty are what makes sending a withdrawal again finish one that was
   * interrupted after it took the person's grants: the delegations those grants backed are narrowed
   * then. They are also what `SPS-GRANT-015` asks for the delegations of a former owner, which
   * nothing backs.
   *
   * A grant reaching the context from an ancestor outside a manager's reach is not the manager's to
   * see: for that manager the person holds nothing there. Narrowing still keeps what such a grant
   * backs, since it narrows against everything the person holds.
   */
  internal fun withdrawPerson(
    pod: HostedPod,
    caller: SempodsCredentials,
    contextUri: String,
    webId: String,
  ): PodGrantManagementResult<GrantChange<Unit>> = authorized(pod, caller, contextUri) { manager ->
    val snapshot = holders.snapshot(pod, within = manager::covers)
    val context = snapshot.on(contextUri)
      ?: return@authorized PodGrantManagementResult.Refused(PodGrantManagementRefusal.UNKNOWN_CONTEXT)
    val spellings = webIdUriDeriver.derivableAliases(webId) + webId
    val person = context.people.firstOrNull { it.uris.any(spellings::contains) }
    if (person == null) {
      val known = snapshot.personKnownBy(spellings)
        ?: return@authorized PodGrantManagementResult.Refused(PodGrantManagementRefusal.NOT_HELD)
      return@authorized narrowedOr(pod, known, contextUri, PodGrantManagementResult.Refused(PodGrantManagementRefusal.NOT_HELD))
    }
    val delegated = person.delegations.flatMap { it.grants }
    val withdrawn = when {
      person.grants.any { it.inheritedFrom == null } -> directOrRefused(person.grants, contextUri) {
        podGrantsFacade.withdrawWebIdGrantsOn(pod, person.grantWebIds, person.uris, contextUri)
      }
      // Their direct grants here may be what an interrupted withdrawal took: the delegations they
      // backed are narrowed to what the inherited grant still backs.
      person.grants.isNotEmpty() -> narrowedOr(
        pod,
        person.uris,
        contextUri,
        PodGrantManagementResult.Refused(PodGrantManagementRefusal.INHERITED, ancestors(person.grants)),
      )
      else -> directOrRefused(delegated, contextUri) { podGrantsFacade.narrowDelegationsOn(pod, person.uris, contextUri) }
    }
    if (withdrawn is PodGrantManagementResult.Done) {
      logger.info {
        "[grants/withdraw] A person's grants withdrawn: pod='${pod.name}', webId='${LogSafeText.of(person.webId)}', " +
            "context='$contextUri', by='${LogSafeText.of(manager.actor)}'"
      }
    }
    withdrawn
  }

  /**
   * Narrows what the person known by [subjectUris] delegated at and below [contextUri] to what they
   * still hold ([PodGrantsFacade.narrowDelegationsOn]), with `before` empty; [refusal] where that
   * ended nothing.
   */
  private fun narrowedOr(
    pod: HostedPod,
    subjectUris: Set<String>,
    contextUri: String,
    refusal: PodGrantManagementResult.Refused,
  ): PodGrantManagementResult<GrantChange<Unit>> =
    if (podGrantsFacade.narrowDelegationsOn(pod, subjectUris, contextUri).deletedAppGrants > 0) {
      PodGrantManagementResult.Done(GrantChange(before = emptySet(), value = Unit))
    } else {
      refusal
    }

  /**
   * Makes [permissions] the direct grants of the person [webId] names on [contextUri], and answers
   * their entry as [holders] lists it. [webId] may be any URI the person is known by; a person who
   * holds none yet is written under [webId] as given.
   *
   * An application's `manage` sets within its reach, as the consent for `manage` tells the person
   * it may; a service's is refused with [PodGrantManagementDenial.SERVICE_SETS_NONE]. The authority
   * needs approval under [PrivilegedAuthorityRows.GRANTS_CONSENT], which says it shares the owner's
   * data; one approved under the first text is refused with
   * [PodOwnerAuthorityRefusal.CONSENT_OUTDATED]. The owner holds no WebID grants on their own pod
   * and is refused ([PodGrantManagementRefusal.OWNER]). On the context namespace a person is given
   * `manage` alone, on every context ([PodGrantManagementRefusal.NAMESPACE]). A grant reaching the
   * context from an ancestor's subtree grant stays as it is. Narrowing ends what the person's apps no
   * longer have behind them; widening gives an app nothing ([PodGrantsFacade.setWebIdGrantsOn]).
   */
  internal fun setPerson(
    pod: HostedPod,
    caller: SempodsCredentials,
    contextUri: String,
    webId: String,
    permissions: Set<ScopePermission>,
  ): PodGrantManagementResult<GrantChange<PersonHolder>> =
    authorized(pod, caller, contextUri, PrivilegedAuthorityRows.GRANTS_CONSENT) { manager ->
      if (manager is GrantManager.Delegate && manager.service) {
        return@authorized PodGrantManagementResult.Denied(PodGrantManagementDenial.SERVICE_SETS_NONE)
      }
      require(permissions.isNotEmpty()) { "withdrawing is withdrawPerson's" }
      val snapshot = holders.snapshot(pod)
      val context = snapshot.on(contextUri)
        ?: return@authorized PodGrantManagementResult.Refused(PodGrantManagementRefusal.UNKNOWN_CONTEXT)
      if (contextUri == GrantReach(pod.baseUrl).namespace && permissions != setOf(ScopePermission.manage)) {
        return@authorized PodGrantManagementResult.Refused(PodGrantManagementRefusal.NAMESPACE)
      }
      val spellings = webIdUriDeriver.derivableAliases(webId) + webId
      if (spellings.any { it in snapshot.ownerUris }) {
        return@authorized PodGrantManagementResult.Refused(PodGrantManagementRefusal.OWNER)
      }
      val person = context.people.firstOrNull { it.uris.any(spellings::contains) }
      val writeAs = person?.grantWebIds?.minOrNull() ?: webId
      // Every URI they were known by before: narrowing can end the delegation that linked [webId]
      // to the WebID their grants are stored under, and they are found again by that one.
      val known = person?.uris.orEmpty() + spellings + webIdUriDeriver.derivableAliases(writeAs) + writeAs
      val before = podGrantsFacade.setWebIdGrantsOn(
        pod = pod,
        webIds = person?.grantWebIds.orEmpty(),
        writeAs = writeAs,
        subjectUris = known,
        contextUri = contextUri,
        grants = permissions.mapTo(mutableSetOf()) { "$contextUri#${it.value}" },
        grantedBy = manager.actor,
      )
      val after = namedSnapshot(pod, manager).on(contextUri)?.people?.firstOrNull { it.uris.any(known::contains) }
        ?: return@authorized PodGrantManagementResult.Refused(PodGrantManagementRefusal.UNKNOWN_CONTEXT)
      PodGrantManagementResult.Done(GrantChange(before = before, value = after))
    }

  /**
   * Withdraws what the owner delegated to [clientId] on [contextUri]; for an owner's console, its
   * own delegation as well.
   */
  internal fun withdrawOwnerApp(
    pod: HostedPod,
    caller: SempodsCredentials,
    contextUri: String,
    clientId: String,
  ): PodGrantManagementResult<GrantChange<Unit>> = authorized(pod, caller, contextUri) { manager ->
    val snapshot = holders.snapshot(pod, within = manager::covers)
    val context = snapshot.on(contextUri)
      ?: return@authorized PodGrantManagementResult.Refused(PodGrantManagementRefusal.UNKNOWN_CONTEXT)
    val app = context.ownerApps.firstOrNull { it.clientId == clientId }
      ?: return@authorized PodGrantManagementResult.Refused(PodGrantManagementRefusal.NOT_HELD)
    directOrRefused(app.grants, contextUri) {
      podGrantsFacade.withdrawDelegationsOn(pod, snapshot.ownerUris, contextUri, clientId)
    }
  }

  /**
   * Withdraws what the person [webId] names delegated to [clientId] on [contextUri]: one entry of
   * their `delegations` as [holders] lists them. [webId] may be any URI the person is known by.
   *
   * The person's own grants stay, and so do their delegations to other apps and what another person
   * delegated to the same [clientId]: two people signing in to one app are two delegations, each
   * listed under its person. The owner is no person here; the owner's apps are [withdrawOwnerApp]'s.
   */
  internal fun withdrawDelegation(
    pod: HostedPod,
    caller: SempodsCredentials,
    contextUri: String,
    webId: String,
    clientId: String,
  ): PodGrantManagementResult<GrantChange<Unit>> = authorized(pod, caller, contextUri) { manager ->
    val context = holders.snapshot(pod, within = manager::covers).on(contextUri)
      ?: return@authorized PodGrantManagementResult.Refused(PodGrantManagementRefusal.UNKNOWN_CONTEXT)
    val spellings = webIdUriDeriver.derivableAliases(webId) + webId
    val person = context.people.firstOrNull { it.uris.any(spellings::contains) }
      ?: return@authorized PodGrantManagementResult.Refused(PodGrantManagementRefusal.NOT_HELD)
    val app = person.delegations.firstOrNull { it.clientId == clientId }
      ?: return@authorized PodGrantManagementResult.Refused(PodGrantManagementRefusal.NOT_HELD)
    val withdrawn = directOrRefused(app.grants, contextUri) {
      podGrantsFacade.withdrawDelegationsOn(pod, person.uris, contextUri, clientId)
    }
    if (withdrawn is PodGrantManagementResult.Done) {
      logger.info {
        "[grants/withdraw] A person's delegation withdrawn: pod='${pod.name}', webId='${LogSafeText.of(person.webId)}', " +
            "clientId='${LogSafeText.of(clientId)}', context='$contextUri', by='${LogSafeText.of(manager.actor)}'"
      }
    }
    withdrawn
  }

  /**
   * Revokes the owner's app [clientId] entirely ([PodAppDisconnection]): what the owner delegated to
   * it on every context, its refresh-token families and the consent that stood, so it asks for
   * consent again to come back. Who may is [revokeApp]'s.
   */
  internal fun revokeOwnerApp(
    pod: HostedPod,
    caller: SempodsCredentials,
    clientId: String,
  ): PodGrantManagementResult<GrantChange<Unit>> = authorized(pod, caller, target = null) { manager ->
    val snapshot = holders.snapshot(pod)
    revokeApp(pod, manager, clientId, webId = pod.owner, uris = holderUris(pod, snapshot, clientId, snapshot.ownerUris))
  }

  /**
   * Revokes the app [clientId] entirely for the person [webId] names, as [revokeOwnerApp] does for
   * the owner. Their own grants stay, and so do their other apps and what another person delegated
   * to [clientId]. [webId] may be any URI the person is known by. The owner is no person here
   * ([PodGrantManagementRefusal.NOT_HELD]): the owner's apps are [revokeOwnerApp]'s.
   */
  internal fun revokeDelegatedApp(
    pod: HostedPod,
    caller: SempodsCredentials,
    webId: String,
    clientId: String,
  ): PodGrantManagementResult<GrantChange<Unit>> = authorized(pod, caller, target = null) { manager ->
    val snapshot = holders.snapshot(pod)
    val spellings = webIdUriDeriver.derivableAliases(webId) + webId
    if (spellings.any { it in holderUris(pod, snapshot, clientId, snapshot.ownerUris) }) {
      return@authorized PodGrantManagementResult.Refused(PodGrantManagementRefusal.NOT_HELD)
    }
    // A person holding no grant is not in the snapshot, and their app may still hold a family.
    val person = snapshot.heldPerson(spellings)
    revokeApp(
      pod,
      manager,
      clientId,
      webId = person?.webId ?: webId,
      uris = holderUris(pod, snapshot, clientId, person?.uris ?: spellings),
    )
  }

  /**
   * Every URI that names the holder [known] starts from, to [clientId]: their twins, the people the
   * grant rows link to them, and the WebIDs a management authority of [clientId] recognised them
   * by. An authority approved on its own writes no grant, so only its row links a WebID it was
   * approved under; a delegation that WebID made before it was linked belongs to the holder too.
   *
   * [revokeApp] reads, checks, records and disconnects over this one set, so what it checks is what
   * it removes.
   */
  private fun holderUris(pod: HostedPod, snapshot: GrantHoldersSnapshot, clientId: String, known: Set<String>): Set<String> {
    var uris = known
    while (true) {
      val linked = appHoldings.personUris(pod.id, clientId, uris)
        .flatMapTo(mutableSetOf()) { webIdUriDeriver.derivableAliases(it) + it }
      val grown = linked + snapshot.urisOfPeopleKnownBy(linked)
      if (grown == uris) return uris
      uris = grown
    }
  }

  /**
   * Disconnects [clientId] from the holder [uris] name, where [manager] reaches every grant the app
   * holds for them on the pod. A refresh-token family is anchored at no context, so it goes only
   * with every grant behind it:
   *
   * | The manager | What the app holds | Answer |
   * |---|---|---|
   * | `manage` on the context namespace, or the authority | a grant, a refresh-token family or a management authority | revoked |
   * | narrower | grants, each anchored within its reach | revoked |
   * | narrower | grants, one of them anchored outside its reach | [PodGrantManagementDenial.NOT_EVERY_GRANT] |
   * | narrower | no grant anchored within its reach | [PodGrantManagementRefusal.NOT_HELD] |
   * | either | nothing | [PodGrantManagementRefusal.NOT_HELD] |
   *
   * The grants are the rows the disconnect removes, read over [uris] and [webId]. `before` is every
   * one of them.
   */
  private fun revokeApp(
    pod: HostedPod,
    manager: GrantManager,
    clientId: String,
    webId: String,
    uris: Set<String>,
  ): PodGrantManagementResult<GrantChange<Unit>> {
    val grants = holders.appGrants(pod, clientId, uris + webId)
    if (!manager.covers(GrantReach(pod.baseUrl).namespace)) {
      if (grants.none { manager.covers(it.contextUri) }) {
        return PodGrantManagementResult.Refused(PodGrantManagementRefusal.NOT_HELD)
      }
      if (!grants.all { manager.covers(it.contextUri) }) {
        return PodGrantManagementResult.Denied(PodGrantManagementDenial.NOT_EVERY_GRANT)
      }
    } else if (
      grants.isEmpty() &&
      !appHoldings.holdsAnything(pod.id, clientId, uris) &&
      refreshTokenStore.liveFamilies(pod.id, clientId, uris).isEmpty()
    ) {
      return PodGrantManagementResult.Refused(PodGrantManagementRefusal.NOT_HELD)
    }
    val ended = disconnection.disconnect(pod, clientId, webId, uris, grantedBy = manager.actor)
    logger.info {
      "[grants/revoke] An app revoked: pod='${pod.name}', clientId='${LogSafeText.of(clientId)}', " +
          "webId='${LogSafeText.of(webId)}', revokedRows=${ended.revokedRows}, by='${LogSafeText.of(manager.actor)}'"
    }
    return PodGrantManagementResult.Done(GrantChange(before = grants.mapTo(sortedSetOf()) { it.raw }, value = Unit))
  }

  /**
   * Withdraws [clientId]'s direct grants on [contextUri], if its grants are still at
   * [expectedVersion]: the same conditional write as replacing them
   * ([PodServiceClientManagement.replaceGrants]), with the rest of its grants kept. A caller that
   * names no version is refused with [PodGrantManagementRefusal.VERSION_REQUIRED], after the
   * authority check: a bearer without one learns that first.
   */
  internal fun withdrawService(
    pod: HostedPod,
    caller: SempodsCredentials,
    contextUri: String,
    clientId: String,
    expectedVersion: Long?,
  ): PodGrantManagementResult<GrantChange<Unit>> = authorized(pod, caller, contextUri) { manager ->
    expectedVersion ?: return@authorized PodGrantManagementResult.Refused(PodGrantManagementRefusal.VERSION_REQUIRED)
    val snapshot = holders.snapshot(pod, within = manager::covers)
    val context = snapshot.on(contextUri)
      ?: return@authorized PodGrantManagementResult.Refused(PodGrantManagementRefusal.UNKNOWN_CONTEXT)
    // A service the manager does not see is answered as one that holds nothing here, whatever
    // version is named: its grants version would tell that it exists.
    val registration = serviceClients.find(pod.id, clientId)?.takeIf { snapshot.seesService(clientId) }
      ?: return@authorized PodGrantManagementResult.Refused(PodGrantManagementRefusal.NOT_HELD)
    // The precondition next, as RFC 9110 §13.2.2 orders it: a caller holding a stale version
    // learns that before anything about what the grants are now.
    if (registration.grantsVersion != expectedVersion) {
      return@authorized PodGrantManagementResult.Refused(PodGrantManagementRefusal.VERSION_MISMATCH)
    }
    val service = context.services.firstOrNull { it.clientId == clientId }
      ?: return@authorized PodGrantManagementResult.Refused(PodGrantManagementRefusal.NOT_HELD)
    if (service.grants.none { it.inheritedFrom == null }) {
      return@authorized PodGrantManagementResult.Refused(PodGrantManagementRefusal.INHERITED, ancestors(service.grants))
    }
    val anchored = podGrantsFacade.anchoredAt(contextUri).toSet()
    val kept = registration.scopes - anchored
    val recipient = GrantRecipient.Service(registration.id, clientId, expectedVersion)
    when (podGrantsFacade.replaceGrants(pod, recipient, kept, grantedBy = manager.actor)) {
      is GrantReplacement.Replaced -> {
        logger.info {
          "[grants/withdraw] A service's grants withdrawn: pod='${pod.name}', clientId='${LogSafeText.of(clientId)}', " +
              "context='$contextUri', by='${LogSafeText.of(manager.actor)}'"
        }
        PodGrantManagementResult.Done(GrantChange(before = registration.scopes.intersect(anchored), value = Unit))
      }
      GrantReplacement.Conflict -> PodGrantManagementResult.Refused(PodGrantManagementRefusal.VERSION_MISMATCH)
      GrantReplacement.NotFound -> PodGrantManagementResult.Refused(PodGrantManagementRefusal.NOT_HELD)
    }
  }

  /**
   * Runs [withdraw] where [grants] hold a direct one, and answers those anchored at [contextUri] as
   * what was there before; otherwise refuses with the ancestors they come from.
   */
  private inline fun directOrRefused(
    grants: List<ReachingGrant>,
    contextUri: String,
    withdraw: () -> Unit,
  ): PodGrantManagementResult<GrantChange<Unit>> {
    val direct = grants.filter { it.inheritedFrom == null }
    if (direct.isNotEmpty()) {
      withdraw()
      return PodGrantManagementResult.Done(GrantChange(before = direct.mapTo(mutableSetOf()) { "$contextUri#${it.permission.value}" }, value = Unit))
    }
    return PodGrantManagementResult.Refused(PodGrantManagementRefusal.INHERITED, ancestors(grants))
  }

  private fun ancestors(grants: List<ReachingGrant>): List<String> =
    grants.mapNotNull { it.inheritedFrom }.distinct().sorted()

  /**
   * Runs [operation] for the manager [caller] is ([GrantManager]), on [target], the context or the
   * context namespace the operation is on; `null` for one on every context.
   *
   * A bearer carrying [GRANTS_MANAGE_SCOPE] is asked about the authority alone, approved under
   * [consent] or a later text ([PodOwnerAuthority]). Any other is asked about its `manage` grants
   * ([PodManageReach]): none at all, or none reaching [target], is
   * [PodGrantManagementResult.Denied], whether [target] is registered or not (`SPS-CORE-018`).
   */
  private inline fun <T> authorized(
    pod: HostedPod,
    caller: SempodsCredentials,
    target: String?,
    consent: Int = PrivilegedAuthorityRows.FIRST_CONSENT,
    operation: (GrantManager) -> PodGrantManagementResult<T>,
  ): PodGrantManagementResult<T> {
    if (GRANTS_MANAGE_SCOPE in caller.oauthScopes) {
      return when (val check = ownerAuthority.check(pod, caller, GRANTS_MANAGE_SCOPE, consent)) {
        is PodOwnerAuthorityCheck.Standing -> operation(GrantManager.Authority(check.authority))
        is PodOwnerAuthorityCheck.Refused -> PodGrantManagementResult.Unauthorized(check.reason)
      }
    }
    val reach = manageReach.of(pod, caller)
    val actor = caller.tokenSub ?: caller.oauthClientId
    return when {
      !reach.any || actor == null -> PodGrantManagementResult.Denied(PodGrantManagementDenial.NO_MANAGE)
      target != null && !reach.covers(target) -> PodGrantManagementResult.Denied(PodGrantManagementDenial.OUT_OF_REACH)
      else -> operation(GrantManager.Delegate(reach, actor, service = caller.serviceClient))
    }
  }

  private companion object {
    private val logger = KotlinLogging.logger {}
  }
}

/** Who manages grants on one call, as [PodGrantManagement] let them in. */
internal sealed interface GrantManager {

  /** Who a change is recorded as made by: a WebID, or a service's client identifier. */
  val actor: String

  /** Whether a grant anchored at [anchor], a context or the context namespace, is this manager's to list and withdraw. */
  fun covers(anchor: String): Boolean

  /** The management authority a service holds for the pod's current owner: every grant. */
  class Authority(val authority: PrivilegedAuthority) : GrantManager {
    override val actor: String get() = authority.webId

    override fun covers(anchor: String): Boolean = true
  }

  /**
   * A caller holding `manage`: the grants anchored within [reach]. [actor] is the person it acts
   * for, or the service; [service] tells a service acting as itself.
   */
  class Delegate(private val reach: ManageReach, override val actor: String, val service: Boolean) : GrantManager {
    override fun covers(anchor: String): Boolean = reach.covers(anchor)
  }
}

/** What a change answers: [value] after it, and the grants anchored at the context [before] it. */
internal data class GrantChange<out T>(val before: Set<String>, val value: T)

/** What a grant-management operation answers. */
internal sealed interface PodGrantManagementResult<out T> {
  data class Done<T>(val value: T) : PodGrantManagementResult<T>

  /** [inheritedFrom] names the ancestors of an [PodGrantManagementRefusal.INHERITED] grant. */
  data class Refused(
    val reason: PodGrantManagementRefusal,
    val inheritedFrom: List<String> = emptyList(),
  ) : PodGrantManagementResult<Nothing>

  /** The bearer carries [GRANTS_MANAGE_SCOPE] and holds no owner authority for it. */
  data class Unauthorized(val reason: PodOwnerAuthorityRefusal) : PodGrantManagementResult<Nothing>

  /** The bearer carries no [GRANTS_MANAGE_SCOPE], and its `manage` grants do not cover the operation. */
  data class Denied(val reason: PodGrantManagementDenial) : PodGrantManagementResult<Nothing>
}

/** Why a caller without the management authority may not run a grant-management operation. The adapter words each one. */
internal enum class PodGrantManagementDenial {

  /** The caller holds no `manage` grant that still stands ([PodManageReach]), or carries no identity to record a change under. */
  NO_MANAGE,

  /** None of the caller's `manage` grants reaches the context, or the context namespace, the operation is on. */
  OUT_OF_REACH,

  /** Revoking an app entirely where one of the grants it holds lies outside the caller's reach; the caller withdraws it per context. */
  NOT_EVERY_GRANT,

  /**
   * Setting a person's grants as a service holding `manage`. Its `manage` came from provisioning or
   * the owner's grants, with no consent saying it may give others access, so the set is a change
   * that needs the owner's approval; a service, with no person behind it, is answered `403` for it.
   */
  SERVICE_SETS_NONE,
}

/** Why a grant-management operation the bearer was authorized for did nothing. The adapter words each one. */
internal enum class PodGrantManagementRefusal {

  /** No context registered at that IRI on this pod, nor the context namespace. */
  UNKNOWN_CONTEXT,

  /** A permission other than `manage` alone set on the context namespace, which takes no other. */
  NAMESPACE,

  /** The person named is the pod's owner, who holds no WebID grants on their own pod. */
  OWNER,

  /** The holder named reaches nothing on that context, or is no holder of that kind. */
  NOT_HELD,

  /** The holder reaches the context only through an ancestor's subtree grant (`read**`, `write**`, `manage`). */
  INHERITED,

  /** A service's grants are no longer at the version `If-Match` names. */
  VERSION_MISMATCH,

  /** A service's grants were to be withdrawn without a version to hold them to, or with one that is no version. */
  VERSION_REQUIRED,
}
