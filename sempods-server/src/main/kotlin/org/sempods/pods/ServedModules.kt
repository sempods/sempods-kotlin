package org.sempods.pods

import com.google.inject.Inject
import org.sempods.pods.contexts.ContextManagementInstalled
import org.sempods.pods.grants.CONTEXTS_MANAGE_SCOPE
import org.sempods.pods.grants.EffectiveContextPermissions
import org.sempods.pods.grants.GRANTS_MANAGE_SCOPE
import org.sempods.pods.grants.OFFLINE_ACCESS_SCOPE
import org.sempods.pods.grants.PodManagementInstalled
import org.sempods.pods.grants.PodScopeValidator
import org.sempods.pods.grants.SERVICE_CLIENTS_MANAGE_SCOPE
import java.util.Optional

/**
 * Which optional modules this deployment installs, and what the server offers because of it. Every
 * place that advertises, grants or checks a privileged scope asks here, so nothing promises a route
 * no module serves.
 *
 * - [contextLifecycle]: `:sempods-context-management` serves context creation and deletion. Without
 *   it [CONTEXTS_MANAGE_SCOPE] is not offered, and the registry reports no `manage` ([shown];
 *   sempods-spec `docs/proposals/context-contract.md` §"Caller access summary"). A `#manage` grant
 *   keeps covering writes and sub-contexts: that is the grant model's, not the module's.
 * - [podManagement]: `:sempods-pod-management` serves the owner's grant and service-client routes.
 *   Without it [SERVICE_CLIENTS_MANAGE_SCOPE] and [GRANTS_MANAGE_SCOPE] are not offered, and no
 *   service holds a lasting authority to manage the pod: [serviceManagementScopes] is empty.
 *
 * The scopes stay known to [PodScopeValidator] either way, so a token carrying one is still read as
 * a privileged one and reaches no data.
 */
internal class ServedModules(
  val contextLifecycle: Boolean,
  val podManagement: Boolean,
) {

  @Inject
  constructor(
    contextManagement: Optional<ContextManagementInstalled>,
    podManagement: Optional<PodManagementInstalled>,
  ) : this(contextLifecycle = contextManagement.isPresent, podManagement = podManagement.isPresent)

  /** The privileged scopes an authorization request may name here ([PodScopeValidator.requestablePrivilegedScopes]). */
  val requestablePrivilegedScopes: Set<String> = PodScopeValidator.requestablePrivilegedScopes.filterTo(linkedSetOf(), ::served)

  /**
   * What a service's lasting management authority carries here ([PodScopeValidator.serviceManagementScopes]):
   * nothing without [podManagement]. A service holds the part of it its owner approved
   * ([managementScopes]).
   */
  val serviceManagementScopes: Set<String> =
    if (podManagement) PodScopeValidator.serviceManagementScopes.filterTo(linkedSetOf(), ::served) else emptySet()

  /** Every privileged scope that authorizes something here, requested or held as an authority. */
  val servedPrivilegedScopes: Set<String> = requestablePrivilegedScopes + serviceManagementScopes

  /**
   * `scopes_supported` (RFC 9728 §2, RFC 8414 §2): everything a request may name. A privileged
   * scope no request may name is absent; it reaches a service only inside its management authority,
   * which `sempods_service_management_scopes` advertises.
   */
  val scopesSupported: List<String> = PodScopeValidator.featureScopes.filter {
    it !in PodScopeValidator.privilegedFeatureScopes || it in requestablePrivilegedScopes
  } + OFFLINE_ACCESS_SCOPE

  /**
   * What a management authority approved for [approved] carries here: the part this deployment
   * serves. An authority approved before a module was installed gains nothing from it.
   */
  fun managementScopes(approved: Set<String>): Set<String> = approved.intersect(serviceManagementScopes)

  /**
   * What the registry tells a caller it may do, in every representation: [effective] as resolved,
   * without `manage` where no lifecycle is served. Read, write and the grant's source stay, so a
   * `#manage` grant still shows the contexts it writes.
   */
  fun shown(effective: EffectiveContextPermissions): EffectiveContextPermissions =
    if (contextLifecycle) {
      effective
    } else {
      effective.copy(byContext = effective.byContext.mapValues { (_, entry) -> entry.copy(permissions = entry.permissions - "manage") })
    }

  /** Whether the module that gives [scope] a meaning is installed. */
  private fun served(scope: String): Boolean = when (scope) {
    CONTEXTS_MANAGE_SCOPE -> contextLifecycle
    SERVICE_CLIENTS_MANAGE_SCOPE, GRANTS_MANAGE_SCOPE -> podManagement
    else -> true
  }
}
