package org.sempods.pods.grants

import org.sempods.pods.oauth.serviceclients.ServiceClientRegistrationId

/**
 * Who receives the grants [PodGrantsFacade.replaceGrants] writes. [R] is what the replace can answer,
 * so each recipient's conflict rule shows in the type.
 */
internal sealed interface GrantRecipient<out R : GrantReplacement> {

  /**
   * An app acting for [webId], also known by [aliases]. **No version:** the later of two writes
   * stands, and the consent flow writes one at a time (`PodConsentLeases`). May include `public-read`.
   *
   * @param adds whether the selection is added to what the app holds, as a named consent does
   *   (`SPS-AUTH-078`), instead of replacing it (`SPS-AUTH-077`).
   * @param sharedWith the person's other WebIDs, where the decision holds under each of them: the app
   *   then holds the same grants under all (`SPS-AUTH-052`).
   * @param narrowed URIs the pod knows the person by, but this sign-in did not name. A replacement
   *   takes away there what it does not select, and gives nothing.
   */
  data class Delegation(
    val clientId: String,
    val webId: String,
    val aliases: Collection<String>,
    val adds: Boolean = false,
    val sharedWith: Set<String> = emptySet(),
    val narrowed: Set<String> = emptySet(),
  ) : GrantRecipient<GrantReplacement.Replaced>

  /**
   * A service client acting as itself. **Optimistic:** writes only at [expectedVersion]
   * (`PodServiceClientDbo.grantsVersion`), else [GrantReplacement.Conflict]; a registration
   * re-created under [clientId] is [GrantReplacement.NotFound]. Context grants only.
   */
  data class Service(
    val registrationId: ServiceClientRegistrationId,
    val clientId: String,
    val expectedVersion: Long,
  ) : GrantRecipient<GrantReplacement>
}

/** What [PodGrantsFacade.replaceGrants] did. Only [Replaced] wrote anything. */
internal sealed interface GrantReplacement {

  /** The selection stands; [granted] is all the recipient holds after the check that follows the write. */
  data class Replaced(val granted: Set<String>) : GrantReplacement

  /** The grants changed since the version the replace was prepared at. */
  data object Conflict : GrantReplacement

  /** The registration is gone, or was replaced by one under the same `clientId`. */
  data object NotFound : GrantReplacement
}
