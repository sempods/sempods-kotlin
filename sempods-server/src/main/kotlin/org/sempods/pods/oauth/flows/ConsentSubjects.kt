package org.sempods.pods.oauth.flows

import org.sempods.auth.PersonIdentity
import org.sempods.pods.HostedPod
import org.sempods.pods.grants.GrantRecipient
import org.sempods.pods.grants.PodGrantsFacade

/**
 * Which of a person's URIs a consent about [clientId] reaches, and what it does to each. The dialog
 * and its submission both ask here, so the dialog says what the submission will do.
 *
 * | A consent | Reaches |
 * |---|---|
 * | gives grants and the lifetime answer | the WebIDs this sign-in names ([PersonIdentity.webIds]) |
 * | takes grants away, ends connections, spends earlier codes | every URI the pod knows the person by ([known]) |
 *
 * The two differ where an earlier sign-in named a WebID and this one does not (`SPS-OIDC-017`). Its
 * link may have been removed since, so nothing new is given there.
 *
 * Reads the stored grants once, when it is made. A submission makes its own.
 *
 * @param known every URI that names the person, as [org.sempods.pods.grants.PodGrantHolders.personUris]
 *   answers them.
 * @param named whether the consent adds what the request names, instead of replacing what the app holds.
 */
internal class ConsentSubjects(
  private val podGrantsFacade: PodGrantsFacade,
  private val pod: HostedPod,
  private val clientId: String,
  private val identity: PersonIdentity,
  val known: Set<String>,
  private val named: Boolean,
) {

  private val held: Map<String, Set<String>> = podGrantsFacade.appGrantsByUri(pod.id, clientId, known)

  /**
   * What the app holds as this consent sees it: what a named one keeps, and what an ordinary one
   * replaces.
   */
  val existing: Set<String> = under(if (named) identity.webIds else known)

  /** Whom [PodGrantsFacade.replaceGrants] writes the selection for. */
  val recipient = GrantRecipient.Delegation(
    clientId = clientId,
    webId = identity.webId,
    aliases = identity.allUris,
    adds = named,
    alsoUnder = identity.webIds - identity.webId,
    joined = if (named) identity.webIds.associateWith { existing - under(setOf(it)) } else emptyMap(),
    narrowed = known - identity.webIds,
  )

  /** What the app holds under each of the sign-in's WebIDs once [selection] is confirmed. */
  fun after(selection: Set<String>): Set<String> = if (named) existing + selection else selection

  /**
   * The URIs whose connections end once [selection] is confirmed: all of them where the app then
   * manages more than under any (`SPS-AUTH-082`). Where it holds that under one of them already, only
   * the WebIDs that gain it, such as one linked since the app's last consent.
   */
  fun ending(selection: Set<String>): Set<String> {
    val after = after(selection)
    fun widens(uris: Set<String>) = podGrantsFacade.widensAdministration(pod, before = under(uris), after = after)
    return if (widens(known)) known else identity.webIds.filterTo(mutableSetOf()) { widens(setOf(it)) }
  }

  /**
   * Whether confirming [preset], the dialog as it opens, ends a connection because the app holds
   * different grants under the person's WebIDs. A URI it holds no grant under does not count: a
   * connection there reaches no data.
   */
  fun joiningEndsConnection(preset: Set<String>): Boolean =
    ending(preset).any { under(setOf(it)).isNotEmpty() }

  private fun under(uris: Set<String>): Set<String> = uris.flatMapTo(mutableSetOf()) { held[it].orEmpty() }
}
