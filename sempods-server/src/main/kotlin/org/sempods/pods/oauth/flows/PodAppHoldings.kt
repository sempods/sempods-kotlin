package org.sempods.pods.oauth.flows

import com.google.inject.Inject
import org.sempods.pods.HostedPod
import org.sempods.pods.PodId
import org.sempods.pods.grants.GrantReach
import org.sempods.pods.grants.PodContextPermissionResolver
import org.sempods.pods.grants.PodGrantsFacade
import org.sempods.pods.oauth.PodManagementAuthorityStore
import org.sempods.pods.oauth.PodRefreshTokenStore

/**
 * Whether an app holds anything for a person — the question that decides both whether the consent
 * dialog offers a disconnect and whether taking it means anything — and, for a manager revoking it,
 * what that is ([holding]).
 *
 * Its grants, and a management authority that still stands: one approved on its own writes no
 * grant, and a disconnect is what withdraws it before its hour is up. A caller that knows the
 * person only from grants asks [personUris] for the URIs such an authority adds.
 */
class PodAppHoldings @Inject internal constructor(
  private val podGrantsFacade: PodGrantsFacade,
  private val managementAuthorities: PodManagementAuthorityStore,
  private val refreshTokenStore: PodRefreshTokenStore,
  private val podContextPermissionResolver: PodContextPermissionResolver,
) {

  /** Asked over [webIds], every URI that names the person — a disconnect ends what any of them holds. */
  internal fun holdsAnything(pod: PodId, clientId: String, webIds: Collection<String>): Boolean =
    podGrantsFacade.appGrants(pod, clientId, webIds).isNotEmpty() ||
      managementAuthorities.standsFor(pod, clientId, webIds)

  /**
   * [webIds], and every other URI a management authority of [clientId] recognised that person by.
   * A disconnect over them ends an authority approved under a linked WebID that no grant names.
   */
  internal fun personUris(pod: PodId, clientId: String, webIds: Set<String>): Set<String> =
    webIds + managementAuthorities.recognisedUris(pod, clientId, webIds)

  /** What [clientId] holds on [pod] for the person [webIds] name, each part where it is anchored. */
  internal fun holding(pod: HostedPod, clientId: String, webIds: Collection<String>): AppHolding {
    val grants = podGrantsFacade.appGrants(pod.id, clientId, webIds)
    val contextGrants = podContextPermissionResolver.parse(grants, pod.baseUrl)
    val namespace = GrantReach(pod.baseUrl).namespace
    val anchors = contextGrants.mapTo(mutableSetOf()) { it.contextUri }
    if (managementAuthorities.standsFor(pod.id, clientId, webIds)) anchors += namespace
    if (anchors.isEmpty() &&
      (contextGrants.size < grants.size || refreshTokenStore.holdsStandingFamily(pod.id, clientId, webIds))
    ) {
      anchors += namespace
    }
    return AppHolding(grants = grants, anchors = anchors)
  }
}

/**
 * What an app holds for one person, each part where a manager's reach has to cover it to end it.
 *
 * @property grants every grant, as stored: what a revocation records it removed.
 * @property anchors the context each context grant is anchored at, and the context namespace for a
 *   management authority that stands, since it manages the whole pod. A feature scope such as
 *   `public-read` and a refresh-token family that still stands belong to no context: they end with
 *   the rest, and where nothing else is anchored, they are anchored at the namespace. Empty for an
 *   app that holds nothing.
 */
internal data class AppHolding(val grants: Set<String>, val anchors: Set<String>)
