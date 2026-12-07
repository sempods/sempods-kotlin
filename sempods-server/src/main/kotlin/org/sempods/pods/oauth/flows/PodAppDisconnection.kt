package org.sempods.pods.oauth.flows

import com.google.inject.Inject
import org.sempods.pods.HostedPod
import org.sempods.pods.grants.GrantRecipient
import org.sempods.pods.grants.PodGrantsFacade
import org.sempods.pods.oauth.PodConsentDecisionStore
import org.sempods.pods.oauth.PodRefreshTokenStore

/**
 * Ends what one app holds for one person on a pod: its grants on every context, its refresh-token
 * families, and the consent that stood. Moving the decision's generation also ends outstanding codes
 * and management authorities, and the count of endings refuses a consent page rendered before. The
 * app asks for consent again to come back.
 *
 * The consent page's "Remove access" ([PodConsentFlow]) and a manager's revocation
 * ([PodGrantManagement.revokeOwnerApp], [PodGrantManagement.revokeDelegatedApp]) are this one
 * operation, so what the two end cannot drift apart.
 */
internal class PodAppDisconnection @Inject constructor(
  private val podGrantsFacade: PodGrantsFacade,
  private val consentDecisionStore: PodConsentDecisionStore,
  private val refreshTokenStore: PodRefreshTokenStore,
) {

  /**
   * Disconnects [clientId] from the person [uris] name, [webId] among them.
   *
   * Every row is keyed by whichever URI authenticated, so each step runs once per URI: an
   * authorization made under an alias is one this person holds too (`SPS-AUTH-061`).
   *
   * @param webId the URI whose consent decision the answer reports.
   * @param grantedBy who the change is recorded as made by: the person, or the manager revoking.
   */
  fun disconnect(
    pod: HostedPod,
    clientId: String,
    webId: String,
    uris: Collection<String>,
    grantedBy: String,
  ): Disconnection {
    val every = (listOf(webId) + uris).distinct()
    every.forEach { uri ->
      podGrantsFacade.replaceGrants(
        pod = pod,
        recipient = GrantRecipient.Delegation(clientId = clientId, webId = uri, aliases = every),
        selection = emptySet(),
        grantedBy = grantedBy,
      )
    }
    val decision = consentDecisionStore.recordDisconnect(pod.id, clientId, webId)
    every.filterNot { it == webId }.forEach { alias -> consentDecisionStore.recordDisconnect(pod.id, clientId, alias) }
    val revoked = refreshTokenStore.revokeForUser(pod.id, clientId, every, reason = PodRefreshTokenStore.RevocationReason.DISCONNECT)
    return Disconnection(generation = decision.generation, revokedRows = revoked)
  }

  /** What a disconnect left: the consent generation [webId]'s decision now stands at, and how many refresh rows it revoked. */
  internal data class Disconnection(val generation: Long, val revokedRows: Long)
}
