package org.sempods.pods.oauth.flows

import java.net.URI
import org.sempods.auth.ConsentBinding
import org.sempods.pods.oauth.ConnectionTerms


/**
 * What this authorization made of this person, this client and this pod — everything the consent
 * dialog shows, decided. The presentation around it is `PodAuthorizeResponses`'.
 *
 * @param clientName what to call the client — its registered name where it has one, its `client_id`
 *   otherwise, so the dialog never shows a blank.
 * @param clientUri where the client says it lives, and [logoUri] its logo; `null` where it named
 *   none or named one `ClientMetadataUri` refuses.
 * @param binding the request this screen answers and what it offers, as its [csrfToken] records it.
 *   The template renders the `public-read` box and context creation from here, so the page cannot
 *   offer what the submission would refuse.
 * @param csrfToken this screen's one-time ticket — see where it is issued.
 * @param sessionTerms how long a connection lives when the person leaves the durability box
 *   unticked, [durableTerms] when they tick it. Both come from the store that will enforce them, so
 *   the dialog cannot state a term the deployment does not keep.
 * @param disconnectAvailable whether this app holds anything for this person — whether the way out
 *   is worth offering.
 * @param privilegedFeatures the privileged feature scopes this request asked for, in the order the
 *   dialog shows them — empty on an ordinary authorization. Each is offered unticked: a person
 *   approves a capability like managing the pod's service clients by choosing it, never by leaving a box
 *   as it was found.
 * @param lifetimeAvailable whether the dialog carries the lifetime control at all. False wherever
 *   [privilegedFeatures] is non-empty, so that ticking an ordinary box cannot turn an hour-long
 *   authority into a renewable one; [sessionTerms] and [durableTerms] then have nothing to state.
 * @param manageGivesAccess whether a `manage` this dialog delegates lets the app give others access
 *   ([PodGrantManagement.setPerson]): only where this pod serves the grant routes
 *   (`:sempods-pod-management`). Without them the dialog says nothing about others' access.
 */
internal data class PodConsentScreen(
  val podName: String,
  val podBaseUrl: String,
  val clientId: String,
  val clientName: String,
  val clientUri: String?,
  val logoUri: String?,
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
  val privilegedFeatures: List<String>,
  val lifetimeAvailable: Boolean,
  val manageGivesAccess: Boolean,
)

/**
 * One context in the dialog: a choice of data access on it, and a separate box for `manage`, which
 * reads and writes nothing.
 *
 * **The property names are the template's.** `templates/grant-selection.html` reads `ctx.uri`,
 * `ctx.relativePath`, `ctx.options`, `ctx.noAccess`, `ctx.manageOffered`, `ctx.manageGranted`,
 * `ctx.reachedVia` and `ctx.wholePod` by reflection, so renaming one here fails at render time and
 * not at compile time.
 *
 * @param options the choices of data access this row offers, beside no access; empty where it
 *   offers none, as on the context namespace's row.
 * @param manageOffered whether the row has a `manage` box, and [manageGranted] whether it is ticked.
 * @param reachedVia the relative path of an ancestor this recipient holds a subtree grant on, or
 *   `every context` for the context namespace; `null` otherwise. Shown as a note without a control:
 *   the grant it describes is the ancestor's.
 * @param wholePod whether this is the row of the context namespace, whose `manage` reaches every
 *   context of the pod.
 */
internal data class PodConsentContext(
  val uri: String,
  val relativePath: String,
  val label: String,
  val options: List<GrantOption>,
  val manageOffered: Boolean,
  val manageGranted: Boolean,
  val reachedVia: String? = null,
  val wholePod: Boolean = false,
) {

  /** Whether no choice of data access is preset: the recipient holds none anchored here. */
  val noAccess: Boolean get() = options.none { it.selected }

  /** Every grant this row can post: those of each choice of data access, and `manage` where it has the box. */
  val offeredGrants: Set<String>
    get() = ConsentSelection.postedScopes(options.map { it.value }) + listOfNotNull("$uri#manage".takeIf { manageOffered })

  companion object {
    /** [uri]'s path after the pod name segment: `…/alice/public/tasks` is `public/tasks`. */
    fun relativePathOf(uri: String): String = (URI(uri).path?.trimStart('/') ?: uri).let { it.substringAfter('/', it) }
  }
}

/**
 * One choice of data access on a row: [value] is what it posts, one grant or two separated by a
 * space ([DataChoice]), and [selected] whether the recipient holds exactly that now.
 */
internal data class GrantOption(val value: String, val label: String, val selected: Boolean)
