package org.sempods.pods.oauth.flows

import org.sempods.auth.ConsentBinding
import org.sempods.pods.grants.GrantReach
import org.sempods.pods.grants.ScopePermission
import org.sempods.pods.oauth.ConnectionTerms

/**
 * What this authorization made of this person, this client and this pod — everything the consent
 * dialog shows, decided. The presentation around it is `PodAuthorizeResponses`'.
 *
 * @param clientName what to call the client — its registered name where it has one, its `client_id`
 *   otherwise, so the dialog never shows a blank.
 * @param binding the request this screen answers and what it offers, as its [csrfToken] records it.
 *   The template renders the `public-read` box and context creation from here, so the page cannot
 *   offer what the submission would refuse.
 * @param csrfToken this screen's one-time ticket — see where it is issued.
 * @param sessionTerms the shorter connection lifetime, [durableTerms] the longer one.
 *   Both come from the store that will enforce them, so
 *   the dialog cannot state a term the deployment does not keep.
 * @param disconnectAvailable whether this app holds anything for this person — whether the way out
 *   is worth offering.
 * @param joiningEndsConnections whether confirming the dialog as it opens lets the app manage more
 *   under one of the person's linked WebIDs, because it holds different grants under each. That ends
 *   the connections there ([ConsentSubjects.ending]).
 * @param privilegedFeatures the privileged feature scopes this request asked for, in the order the
 *   dialog shows them — empty on an ordinary authorization. Each is offered unticked: a person
 *   approves a capability like managing the pod's service clients by choosing it, never by leaving a box
 *   as it was found.
 * @param managesAll whether this app already holds `manage**` on the context namespace for the
 *   person, and [readsAll] whether it holds `read**` there. An ordinary dialog shows each as
 *   a ticked box, which the person can clear.
 * @param contextLifecycle whether this pod serves context creation, changes and deletion.
 * @param durableSuggested whether the longer duration comes from the request and no previous choice.
 * @param manageGivesAccess whether a `manage**` this dialog delegates lets the app give others access
 *   ([PodGrantManagement.setPerson]): only where this pod serves the grant routes
 *   (`:sempods-pod-management`). Without them the dialog says nothing about others' access.
 * @param namespaceChoices what a named dialog offers on the context namespace. [heldAccess] and
 *   [publicReadHeld] are what the app holds already, which that dialog lists and leaves alone. All
 *   empty on any other.
 */
internal data class PodConsentScreen(
  val podName: String,
  val podBaseUrl: String,
  val clientId: String,
  val clientName: String,
  val binding: ConsentBinding,
  val csrfToken: String,
  val webId: String,
  val contexts: List<PodConsentContext>,
  val isOwner: Boolean,
  val publicContexts: List<String>,
  val publicReadPreselected: Boolean,
  val durablePreselected: Boolean,
  val sessionTerms: ConnectionTerms,
  val durableTerms: ConnectionTerms,
  val disconnectAvailable: Boolean,
  val joiningEndsConnections: Boolean,
  val privilegedFeatures: List<String>,
  val manageGivesAccess: Boolean,
  val contextLifecycle: Boolean,
  val managesAll: Boolean,
  val readsAll: Boolean,
  val durableSuggested: Boolean,
  val namespaceChoices: List<NamespaceChoice> = emptyList(),
  val heldAccess: List<HeldAccess> = emptyList(),
  val publicReadHeld: Boolean = false,
) {
  /** Whether the request named its grants: what this dialog posts is added to what the app holds. */
  val named: Boolean get() = binding.requestedGrants != null

  /** Data and namespace grants start ordinary connections. Privileged scopes last one hour. */
  val lifetimeAvailable: Boolean get() = privilegedFeatures.isEmpty()
}

/** A grant on the context namespace a named dialog offers. [granted] is whether the app holds it now. */
internal data class NamespaceChoice(val grant: String, val manages: Boolean, val granted: Boolean)

/**
 * What an app holds at one anchor: [name] is the context's path, `null` for the namespace, which stands
 * for every context.
 */
internal data class HeldAccess(val name: String?, val choice: DataChoice?, val manages: Boolean)

/**
 * One context in the dialog: a choice of data access on it, and a separate box for `manage**`, which
 * reads and writes nothing.
 *
 * [reachedVia] names an ancestor whose grant also reaches this area. Only the ancestor can
 * change that grant.
 */
internal data class PodConsentContext(
  val uri: String,
  val relativePath: String,
  val options: List<GrantOption>,
  val manageOffered: Boolean,
  val manageGranted: Boolean,
  val reachedVia: String? = null,
) {

  /** Whether no choice of data access is preset: the recipient holds none anchored here. */
  val noAccess: Boolean get() = options.none { it.selected }

  /** Whether a choice writes, and [writesUnread] whether one writes what the recipient cannot read. */
  val writes: Boolean get() = options.any { it.choice.writes }
  val writesUnread: Boolean get() = options.any { it.choice.readable != it.choice }

  /** What the management box posts. */
  val manageGrant: String get() = GrantReach.grant(uri, ScopePermission.manageSubtree).raw

  /** Every grant this row can post: those of each choice of data access, and `manage**` where it has the box. */
  val offeredGrants: Set<String>
    get() = ConsentSelection.postedScopes(options.map { it.value }) + listOfNotNull(manageGrant.takeIf { manageOffered })
}

/**
 * One choice of data access on a row: [value] is what it posts, one grant or two separated by a
 * space ([DataChoice]), and [selected] whether the recipient holds exactly that now. A named dialog's
 * choice posts nothing where the recipient holds it and the request does not name it.
 */
internal data class GrantOption(val value: String, val choice: DataChoice, val selected: Boolean)
