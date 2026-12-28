package org.sempods.pods.oauth.flows

import com.google.inject.Inject
import io.github.oshai.kotlinlogging.KotlinLogging
import org.sempods.auth.ConsentBinding
import org.sempods.auth.ConsentTransactionStore
import org.sempods.auth.PersonIdentity
import org.sempods.auth.core.OAuthErrorCode
import org.sempods.auth.core.OAuthErrorDelivery
import org.sempods.auth.core.OAuthErrors
import org.sempods.auth.core.Redirectable
import org.sempods.pods.HostedPod
import org.sempods.pods.grants.GrantReach
import org.sempods.pods.grants.GrantRecipient
import org.sempods.pods.grants.PUBLIC_READ_SCOPE
import org.sempods.pods.grants.PodGrantHolders
import org.sempods.pods.grants.PodGrantsFacade
import org.sempods.pods.grants.PodScopeValidator
import org.sempods.pods.oauth.DynamicClientStore
import org.sempods.pods.oauth.PodConsentDecisionStore
import org.sempods.pods.oauth.PodConsentLeases
import org.sempods.pods.oauth.PodRefreshTokenStore
import org.sempods.pods.oauth.PrivilegedAuthorityRows
import org.sempods.pods.oauth.PodSignOut
import org.sempods.pods.oauth.SessionPrincipal

/**
 * What a pod does with the consent dialog coming back: decide whether this submission may be acted
 * on at all, write what the person chose, and finish the authorization it belongs to.
 *
 * **Every decision here is the pod's, and none of them is HTTP.** The endpoint binds the form and
 * renders the [PodConsentResult] this hands back.
 *
 * An ordinary submission replaces the app's grants, and clearing the last one ends the authorization
 * ([endAuthorization]). A named one adds to them and removes nothing (`SPS-AUTH-077`, `SPS-AUTH-078`).
 * Where either lets the app manage more than before, its earlier connections end
 * ([endEarlierConnections]).
 *
 * One submission for an app on a pod is decided at a time ([PodConsentLeases]).
 *
 * **It answers the screen that was rendered.** The client, redirect, `state`, PKCE challenge and
 * offered rows are read from the screen's transaction ([ConsentBinding]). A form
 * naming another request is [PodConsentRefusal.FORM_MISMATCH], and a selection the dialog could not
 * have produced is [PodConsentRefusal.SELECTION_REFUSED]. Neither writes anything, and neither is
 * redirected to the client (`SPS-AUTH-076`). What each submission is answered
 * is tabled in `sempods-server/docs/auth/oauth.md` §"Authorize flow (overview)".
 */
class PodConsentFlow @Inject internal constructor(
  private val codes: PodAuthorizationCodes,
  private val dynamicClientStore: DynamicClientStore,
  private val podGrantsFacade: PodGrantsFacade,
  private val consentDecisionStore: PodConsentDecisionStore,
  private val consentTransactionStore: ConsentTransactionStore,
  private val podSignOut: PodSignOut,
  private val appHoldings: PodAppHoldings,
  private val holders: PodGrantHolders,
  private val consentSelection: ConsentSelection,
  private val disconnection: PodAppDisconnection,
  private val refreshTokenStore: PodRefreshTokenStore,
  private val consentLeases: PodConsentLeases,
) {

  internal fun submit(
    pod: HostedPod,
    form: PodConsentForm,
    session: SessionPrincipal?,
  ): PodConsentResult {
    // Two questions, two answers. The session says *who* is submitting; the transaction says
    // *which screen* this is, and that it has not been submitted before. Neither alone is enough:
    // a session-derived token would be the same on every screen the session outlives (so a stale
    // page could be replayed over a narrower consent), and a transaction alone could be lifted out of a
    // page and spent from another browser.
    //
    // Both come first, ahead of the client: the screen's transaction is where the request it
    // answers is recorded.
    if (session == null) return PodConsentResult.Refused(PodConsentRefusal.SESSION_EXPIRED)
    val presented = form.csrf?.trim()?.takeIf { it.isNotBlank() }
    val transaction = presented?.let { consentTransactionStore.consume(it) }
    if (transaction == null || transaction.pod != pod.name || transaction.webId != session.webId) {
      logger.warn {
        // On the normalised value: a form posting `csrf=` never reaches the store, so it is
        // absent rather than spent.
        "[oauth/consent] rejected: consent token ${if (presented == null) "absent" else "unknown, spent or not this session's"} " +
            "(pod='${pod.name}')"
      }
      return PodConsentResult.Refused(PodConsentRefusal.FORM_EXPIRED)
    }
    val request = ConsentRequest.of(transaction.binding, form)
      ?: return PodConsentResult.Refused(PodConsentRefusal.FORM_MISMATCH).also {
        logger.warn {
          "[oauth/consent] rejected: the form names another request than its screen was rendered for " +
              "(pod='${pod.name}', clientId='${transaction.binding?.clientId}')"
        }
      }
    val clientState = request.state

    // Same split as `/authorize`: a consent form submitted after the registration was cleared is
    // not a malformed `client_id`, and telling the person it is sends them looking for a typo.
    // Asked again of a bound request too, because the registration can go while the page is open.
    val clients = PodClientDirectory.of(pod.id, dynamicClientStore)
    val normalizedClientId = when (val client = clients.identify(request.clientId)) {
      is PodClientIdentity.Known -> client.clientId
      PodClientIdentity.Unregistered -> return PodConsentResult.Refused(PodConsentRefusal.UNREGISTERED_CLIENT)
      PodClientIdentity.Malformed -> return PodConsentResult.Refused(PodConsentRefusal.MALFORMED_CLIENT_ID)
    }

    val normalizedRedirectUri = request.redirectUri
      ?: return PodConsentResult.Refused(PodConsentRefusal.MISSING_REDIRECT_URI)

    val redirectTarget = OAuthErrors.redirectTargetFor(clients, normalizedClientId, normalizedRedirectUri)
      ?: return PodConsentResult.Refused(PodConsentRefusal.REDIRECT_URI_NOT_ALLOWED)

    val identity = PersonIdentity(webId = session.webId, alsoKnownAs = session.alsoKnownAs)

    // Ahead of the check below, which refuses a page rendered before this app was disconnected. That
    // check keeps an old page from writing grants back; a sign-out writes none, and refusing it would
    // leave the person signed in with no way out on the page in front of them.
    if (form.action?.trim() == SIGN_OUT_ACTION) {
      podSignOut.signOut(pod.id, pod.name, identity.allUris)
      return PodConsentResult.SignedOut(
        OAuthErrorDelivery.Redirect(redirectTarget, OAuthErrorCode.ACCESS_DENIED, "signed out", clientState),
      )
    }

    // Leaving writes nothing either, so a stale page may leave too. `access_denied`, like the other
    // two ways out; the description `cancelled` tells the app the person left.
    if (form.action?.trim() == CANCEL_ACTION) {
      logger.info { "[oauth/consent] Cancelled: pod='${pod.name}', clientId='$normalizedClientId'" }
      return failed(redirectTarget, OAuthErrorCode.ACCESS_DENIED, "cancelled", clientState)
    }

    return consentLeases.holding(pod.id, normalizedClientId) {
      decide(pod, form, transaction, request, normalizedClientId, redirectTarget, identity, session)
    } ?: failed(
      redirectTarget, OAuthErrorCode.TEMPORARILY_UNAVAILABLE,
      "another decision about this app is being saved; please re-authorize", clientState,
    )
  }

  /** What the submission changes. Runs while no other submission for this app does. */
  private fun decide(
    pod: HostedPod,
    form: PodConsentForm,
    transaction: ConsentTransactionStore.Transaction,
    request: ConsentRequest,
    normalizedClientId: String,
    redirectTarget: Redirectable,
    identity: PersonIdentity,
    session: SessionPrincipal,
  ): PodConsentResult {
    val clientState = request.state
    // What this screen put to the person: the named actions below are answered differently on a
    // privileged screen and on a named one, which offer neither of them.
    val offeredPrivileged = transaction.offeredFeatureScopes
    val named = transaction.binding?.requestedGrants != null
    fun selectionRefused(why: String): PodConsentResult {
      logger.warn { "[oauth/consent] rejected: $why (pod='${pod.name}', clientId='$normalizedClientId')" }
      return PodConsentResult.Refused(PodConsentRefusal.SELECTION_REFUSED)
    }

    // Single-use stops this page being posted twice; it says nothing about a *second* page opened
    // before the app was disconnected, which would submit its own older selection as the
    // authoritative new state and hand back everything the person just removed. So a page carries
    // what stood when it was rendered, and one from before a disconnect is refused.
    //
    // Only that case. Screens are allowed to coexist on purpose — `ConsentTransactionStore` says
    // why, and `two sign-ins running at once in one browser both complete` pins it — so a page
    // that is merely older than the current answer, on an authorization that still holds
    // something, submits as it always did. A page that would resurrect a disconnected app does
    // not.
    //
    // Asked as the count of endings rather than as a moved generation, because the generation moves
    // for things that remove nothing — a privileged consent, a forced review — and an ordinary page open
    // beside one of those has lost nothing and must still submit.
    val standingDecision = consentDecisionStore.find(pod.id, normalizedClientId, listOf(identity.webId))
    // Read once: the disconnect below asks the same question, and two reads could disagree. Over
    // every URI that names the person, as the grants listing groups them: an authority approved
    // under a WebID linked to this sign-in's is theirs too, and the disconnect ends it.
    val personUris = holders.personUris(pod, identity.allUris)
    val holdsAnything = appHoldings.holdsAnything(pod.id, normalizedClientId, personUris)
    if (transaction.disconnects != (standingDecision?.disconnects ?: 0L)) {
      logger.info {
        "[oauth/consent] rejected: page rendered before the app was disconnected (pod='${pod.name}', " +
            "clientId='$normalizedClientId', renderedAfter=${transaction.disconnects}, " +
            "standing=${standingDecision?.disconnects ?: 0L})"
      }
      return PodConsentResult.Refused(PodConsentRefusal.FORM_EXPIRED)
    }

    // Before anything is created. The form can carry a context the person typed, and choosing to
    // remove an app's access is not the moment to build one for it — they asked for the opposite of
    // an authorization. The empty-submission route to the same place is further down, because it
    // can only be recognised once the selection has been read.
    if (form.action?.trim() == DISCONNECT_ACTION) {
      // Not from a privileged screen or a named one. Neither renders a way out — ending an
      // authorization it is not about is not one click's worth of decision — and every other field
      // this form could carry across from another screen is refused below. This is the destructive one.
      if (offeredPrivileged.isNotEmpty() || named) return selectionRefused("this screen does not end an app's access")
      return endAuthorization(
        pod, normalizedClientId, identity, personUris, redirectTarget, clientState, holdsAnything,
        answer = OAuthErrorCode.ACCESS_DENIED,
      )
    }

    val isOwner = podGrantsFacade.isPodOwner(pod, identity.allUris)

    val rawSubmitted = ConsentSelection.postedScopes(form.scopes)

    // ── A privileged feature scope is the whole of its own screen ─────────
    // The transaction identifies the screen even when the person submits no scopes.
    val submittedPrivileged = rawSubmitted.intersect(PodScopeValidator.privilegedFeatureScopes)
    if (!offeredPrivileged.containsAll(submittedPrivileged)) {
      return selectionRefused("privileged scopes this screen did not offer: ${submittedPrivileged.sorted().joinToString(" ")}")
    }
    if (offeredPrivileged.isNotEmpty()) {
      return privilegedAuthority(
        pod = pod,
        clientId = normalizedClientId,
        identity = identity,
        form = form,
        request = request,
        target = redirectTarget,
        state = clientState,
        session = session,
        offered = offeredPrivileged,
        submitted = submittedPrivileged,
        rawSubmitted = rawSubmitted,
        isOwner = isOwner,
        consentText = transaction.consentText ?: PrivilegedAuthorityRows.FIRST_CONSENT,
      )
    }

    var ended = emptySet<String>()
    fun issue(persistedScopes: Set<String>): PodConsentResult {
      // **The answer is written after the grants, and a run dying between them leaves the safe
      // half.** What survives is the selection the person just made, under the answer that stood
      // before it — so a narrowing takes effect, and the durability question keeps its previous
      // answer rather than acquiring one nobody gave. Writing the answer first inverts exactly that:
      // the old, wider grants would stand under a *new* generation, the narrowing silently lost and
      // the credentials it was meant to end still rotating.
      //
      // The pair this order can leave — grants with no answer beside them, on a first consent — is
      // harmless since a code carrying no generation is refused at the exchange: nothing redeems,
      // auto-grant needs a decision it does not have, and the next visit renders this dialog again.
      //
      // Where the app now manages more, this ends the connections that began since
      // [endEarlierConnections] too: a silent code between the two would otherwise act with grants
      // approved after it.
      val decision = recordDecision(pod, normalizedClientId, identity, form.durable, ended)
      val publicRead = PUBLIC_READ_SCOPE in persistedScopes

      logger.info {
        "[oauth/consent] Grants saved: pod='${pod.name}', clientId='$normalizedClientId', " +
            "webId='${identity.webId}', scopes=${persistedScopes.size}, public_read=$publicRead, " +
            "durable=${form.durable}, generation=${decision.generation}"
      }

      // Slim access token: context permissions are resolved server-side from the grant just
      // persisted, so only feature scopes (e.g. `public-read`) travel in the token.
      val tokenFeatureScopes = if (publicRead) setOf(PUBLIC_READ_SCOPE) else emptySet()

      return codes.issue(
        pod = pod,
        clientId = normalizedClientId,
        webId = identity.webId,
        scopes = tokenFeatureScopes,
        target = redirectTarget,
        state = clientState,
        codeChallenge = request.codeChallenge,
        codeChallengeMethod = request.codeChallengeMethod,
        via = PodCodeIssuance.CONSENT,
        consentGeneration = decision.generation,
        session = session,
      ).asResult()
    }

    // One set of grants for the person: given under every WebID this sign-in names (`SPS-AUTH-052`).
    // One it does not name, that an earlier consent recorded, only loses what the person cleared: its
    // link may have been removed since, so nothing new is given there.
    val recipient = GrantRecipient.Delegation(
      clientId = normalizedClientId,
      webId = identity.webId,
      aliases = identity.allUris,
      adds = named,
      sharedWith = identity.webIds - identity.webId,
      narrowed = personUris - identity.webIds,
    )

    // ── The grant selection, which every consent dialog shares ────────────
    // A screen that did not say what `manage**` lets the app do with others' access posts none: the
    // app's `manage**` gives access, without asking each time.
    val manageExplained = transaction.manageExplained
    val offer = transaction.binding
      // Creation asks the owner question again: the screen offered it to whoever owned the pod then.
      ?.let {
        ConsentSelection.Offer(it.offeredGrants, it.publicReadOffered, it.contextCreationOffered && isOwner, manageExplained)
      }
      // A screen an older node rendered bound no rows (`ConsentTransactionStore`, rollout): what it
      // posts is taken as offered, [ConsentSelection.apply] still drops what the person cannot
      // delegate, and only an owner creates contexts. It never showed a grant on the namespace.
      ?: ConsentSelection.Offer(
        grants = rawSubmitted - GrantReach(pod.baseUrl).namespaceGrants,
        publicRead = true,
        contextCreation = isOwner,
        manage = manageExplained,
      )
    val submission = ConsentSelection.Submission(rawSubmitted, form.newContexts, form.newContextScopes)
    val selection = when (val parsed = consentSelection.parse(pod, submission, offer)) {
      // `consent_required` for both: nothing the app asked for was given to it (`SPS-GRANT-014`).
      ConsentSelection.Parsed.Empty -> return if (named) {
        failed(redirectTarget, OAuthErrorCode.CONSENT_REQUIRED, "no access was approved", clientState)
      } else {
        endAuthorization(
          pod, normalizedClientId, identity, personUris, redirectTarget, clientState, holdsAnything,
          answer = OAuthErrorCode.CONSENT_REQUIRED,
        )
      }
      ConsentSelection.Parsed.Refused -> return PodConsentResult.Refused(PodConsentRefusal.SELECTION_REFUSED)
      is ConsentSelection.Parsed.Selection -> parsed
    }

    // Refuse an unusable selection before writing it.
    val kept = if (named) podGrantsFacade.appGrants(pod.id, normalizedClientId, identity.webIds) else emptySet()
    if (selection.scopes == setOf(PUBLIC_READ_SCOPE) && selection.pending.all { it.permissions.isEmpty() } &&
      !consentSelection.hasAccess(pod, kept + selection.scopes)
    ) {
      return failed(
        redirectTarget, OAuthErrorCode.CONSENT_REQUIRED,
        "pod has no public-read contexts and no per-context scopes were selected", clientState,
      )
    }

    // An ordinary selection revokes the grants the person cleared. The facade checks again
    // after writing in case the person lost the right to delegate a selection meanwhile.
    var chosen = emptySet<String>()
    val applied = consentSelection.apply(
      pod = pod,
      selection = selection,
      recipient = recipient,
      approverUris = identity.allUris,
      approver = identity.webId,
      beforeWrite = { grants ->
        chosen = grants
        ended = managingMore(pod, normalizedClientId, identity, personUris, after = kept + grants)
        if (ended.isNotEmpty()) endEarlierConnections(pod, normalizedClientId, ended)
      },
    )
    // No replacement: nothing ticked is still the person's to delegate.
    val persistedScopes = applied.replacement?.granted.orEmpty()

    // What an app held before a named consent is no answer to it: one of the additions has to stand.
    if (!consentSelection.hasAccess(pod, persistedScopes) || persistedScopes.none(chosen::contains)) {
      // Recoverable: the person's authority changed while they were deciding, before the write or
      // during it. `consent_required`: nobody refused anything, the basis moved.
      logger.warn {
        "[oauth/consent] Selection void — owner-level access changed during consent: " +
            "pod='${pod.name}', clientId='$normalizedClientId', webId='${identity.webId}', " +
            "created=${applied.created}"
      }
      // In the ordinary dialog the person confirmed that the app keeps only this, so it loses the rest,
      // as with an empty selection (`SPS-AUTH-077`). A named one leaves what the app held.
      if (!named && holdsAnything) disconnect(pod, normalizedClientId, identity, personUris)
      return failed(
        redirectTarget, OAuthErrorCode.CONSENT_REQUIRED,
        "granted access changed while consenting; please re-authorize" +
            if (applied.created.isEmpty()) "" else "; the contexts created stay, private and without grants",
        clientState,
      )
    }

    return issue(persistedScopes)
  }

  /**
   * The URIs whose connections end once the app holds [after]: every one of the person's where it
   * manages more than under any of them (`SPS-AUTH-082`). Where one of them has it all, only the
   * WebIDs that gain it now, such as one linked since.
   */
  private fun managingMore(
    pod: HostedPod,
    clientId: String,
    identity: PersonIdentity,
    personUris: Set<String>,
    after: Set<String>,
  ): Set<String> {
    fun widens(webIds: Collection<String>) =
      podGrantsFacade.widensAdministration(pod, before = podGrantsFacade.appGrants(pod.id, clientId, webIds), after = after)
    return if (widens(personUris)) personUris else identity.webIds.filterTo(mutableSetOf()) { widens(listOf(it)) }
  }

  /**
   * Ends every connection this app holds under [webIds], because it is about to manage more there than
   * it did (`SPS-AUTH-082`). A connection acts with the app's current grants, so an earlier one would
   * gain what is approved here, on a device the person may have forgotten.
   *
   * **Before the grants are written**, so no earlier token acts with them. An exchange already under
   * way finds the moved mark when it checks after its write (`SPS-AUTH-063`).
   */
  private fun endEarlierConnections(pod: HostedPod, clientId: String, webIds: Set<String>) {
    webIds.forEach { consentDecisionStore.endConnections(pod.id, clientId, it) }
    val revoked = refreshTokenStore.revokeForUser(
      pod.id, clientId, webIds, reason = PodRefreshTokenStore.RevocationReason.ADMINISTRATION_WIDENED,
    )
    logger.info {
      "[oauth/consent] The app is given more to manage, so its earlier connections end: pod='${pod.name}', " +
          "clientId='$clientId', revokedRows=$revoked"
    }
  }

  /**
   * What a privileged dialog's submission is worth.
   *
   * **It writes no grant.** The code carries the feature scope alone, and the app's standing grants
   * stay as they were — which is why this sits ahead of every path below that reads an empty
   * selection as a disconnect.
   *
   * The decision is still recorded, because a code carrying no generation is refused at the
   * exchange — but it answers nothing about how long this app stays connected. The screen has no
   * lifetime control. `PodConsentDecisionStore.recordWithoutLifetime` preserves the existing answer.
   *
   * @param offered what the screen put to the person, which the refusals name. [submitted] is what
   *   came back of it, and an empty one is the person saying no.
   */
  private fun privilegedAuthority(
    pod: HostedPod,
    clientId: String,
    identity: PersonIdentity,
    form: PodConsentForm,
    request: ConsentRequest,
    target: Redirectable,
    state: String?,
    session: SessionPrincipal,
    offered: Set<String>,
    submitted: Set<String>,
    rawSubmitted: Set<String>,
    isOwner: Boolean,
    consentText: Int,
  ): PodConsentResult {
    // Authority first, then what the submission is shaped like, then what it says. The screen was
    // rendered for an owner; a session that stopped being one in between decides nothing here.
    val asked = offered.sorted().joinToString(" ")
    if (!isOwner) {
      return failed(target, OAuthErrorCode.INVALID_SCOPE, "'$asked' is the pod owner's to grant", state)
    }
    // A privileged authority selects no data and creates no context. The request that opened this screen
    // was refused if it asked for both, and a submission that asks for both is refused here.
    if (rawSubmitted != submitted || !form.newContexts.isNullOrEmpty() || !form.newContextScopes.isNullOrEmpty()) {
      logger.warn { "[oauth/consent] rejected: '$asked' beside access to data (pod='${pod.name}', clientId='$clientId')" }
      return PodConsentResult.Refused(PodConsentRefusal.SELECTION_REFUSED)
    }
    if (form.durable) {
      logger.warn { "[oauth/consent] rejected: '$asked' does not renew (pod='${pod.name}', clientId='$clientId')" }
      return PodConsentResult.Refused(PodConsentRefusal.SELECTION_REFUSED)
    }
    if (submitted.isEmpty()) {
      logger.info {
        "[oauth/consent] Privileged authority declined: pod='${pod.name}', clientId='$clientId', " +
            "webId='${identity.webId}'"
      }
      return failed(target, OAuthErrorCode.ACCESS_DENIED, "'$asked' declined", state)
    }

    val decision = recordDecisionWithoutLifetime(pod, clientId, identity)
    logger.info {
      "[oauth/consent] Privileged authority granted: pod='${pod.name}', clientId='$clientId', " +
          "webId='${identity.webId}', scopes='${submitted.sorted().joinToString(" ")}', " +
          "generation=${decision.generation}"
    }
    return codes.issue(
      pod = pod,
      clientId = clientId,
      webId = identity.webId,
      scopes = submitted,
      target = target,
      state = state,
      codeChallenge = request.codeChallenge,
      codeChallengeMethod = request.codeChallengeMethod,
      via = PodCodeIssuance.MANAGEMENT,
      consentGeneration = decision.generation,
      // Recorded here because here is where it is still known. `PodClientRegistration` asks
      // `isOwner` again against this set, an hour later and with no browser in front of it.
      subjectUris = identity.allUris.toSet(),
      consentText = consentText,
      session = session,
    ).asResult()
  }

  /**
   * An explicit disconnect or removal of the last grant ends any existing authorization. The client
   * receives [answer]: `access_denied` where the person took the app's access away by name, and
   * `consent_required` where a confirmed selection leaves the app nothing.
   */
  private fun endAuthorization(
    pod: HostedPod,
    clientId: String,
    identity: PersonIdentity,
    personUris: Set<String>,
    target: Redirectable,
    state: String?,
    holdsAnything: Boolean,
    answer: OAuthErrorCode,
  ): PodConsentResult =
    if (holdsAnything) {
      disconnectApp(pod, clientId, identity, personUris, target, state, answer)
    } else {
      failed(target, answer, "no scopes selected", state)
    }

  /**
   * Write the answer under every URI that names this person, and hand back the one for the URI they
   * are signed in as.
   *
   * One document per URI rather than one per person, because that is how the rows this sits beside
   * are keyed — and because the alternative is worse than the duplication: a code issued while an
   * alias was the session identity carries that alias's generation, and only a document of its own
   * can move when the person answers again under their canonical WebID. Without that, the older
   * code would still compare equal and redeem against a consent that has been replaced.
   *
   * @param ended the URIs whose earlier connections the answer ends ([PodConsentDecisionStore.record]).
   */
  private fun recordDecision(
    pod: HostedPod,
    clientId: String,
    identity: PersonIdentity,
    durable: Boolean,
    ended: Set<String>,
  ): PodConsentDecisionStore.Decision {
    val forSubject = consentDecisionStore.record(pod.id, clientId, identity.webId, durable, endsEarlier = identity.webId in ended)
    identity.allUris.filterNot { it == identity.webId }.forEach { alias ->
      consentDecisionStore.record(pod.id, clientId, alias, durable, endsEarlier = alias in ended)
    }
    return forSubject
  }

  /**
   * [recordDecision] for a dialog that put no lifetime question to the person.
   *
   * Written under every URI that names them for the same reason the other one is.
   */
  private fun recordDecisionWithoutLifetime(
    pod: HostedPod,
    clientId: String,
    identity: PersonIdentity,
  ): PodConsentDecisionStore.Decision {
    val forSubject = consentDecisionStore.recordWithoutLifetime(pod.id, clientId, identity.webId)
    identity.allUris.filterNot { it == identity.webId }.forEach { alias ->
      consentDecisionStore.recordWithoutLifetime(pod.id, clientId, alias)
    }
    return forSubject
  }

  /**
   * End what this app holds for this person ([PodAppDisconnection]), under every URI that names
   * them, [personUris]: `holdsAnything` counted an authorization made under any of them too.
   */
  private fun disconnectApp(
    pod: HostedPod,
    clientId: String,
    identity: PersonIdentity,
    personUris: Set<String>,
    target: Redirectable,
    state: String?,
    answer: OAuthErrorCode,
  ): PodConsentResult {
    disconnect(pod, clientId, identity, personUris)
    return failed(target, answer, "app disconnected", state)
  }

  private fun disconnect(pod: HostedPod, clientId: String, identity: PersonIdentity, personUris: Set<String>) {
    val ended = disconnection.disconnect(pod, clientId, identity.webId, personUris)
    logger.info {
      "[oauth/consent] App disconnected: pod='${pod.name}', clientId='$clientId', " +
          "webId='${identity.webId}', revokedRows=${ended.revokedRows}, generation=${ended.generation}"
    }
  }

  /** This route's answer to whatever minting a code said. */
  private fun PodCodeResult.asResult(): PodConsentResult = when (this) {
    is PodCodeResult.Minted -> PodConsentResult.Code(code, target, state)
    is PodCodeResult.Refused -> PodConsentResult.Error(delivery)
  }

  /** An error at the client's own address — the rule [OAuthErrorDelivery] states. */
  private fun failed(
    target: Redirectable,
    error: OAuthErrorCode,
    description: String,
    state: String?,
  ): PodConsentResult =
    PodConsentResult.Error(OAuthErrorDelivery.Redirect(target, error, description, state))

  private companion object {
    private val logger = KotlinLogging.logger {}

    /** The form's named way out, as the submit button sends it. */
    private const val DISCONNECT_ACTION = "disconnect"

    /** The form's sign-out: it ends everything the person holds on the pod. */
    private const val SIGN_OUT_ACTION = "signout"

    /** The form's way back to the app, which changes nothing. */
    private const val CANCEL_ACTION = "cancel"
  }
}

/**
 * The authorization request a consent submission answers.
 *
 * Read from the screen's transaction where it was bound there, and from the form only where it was
 * not — a transaction an older node wrote, accepted during a rollout (`ConsentTransactionStore`).
 */
private data class ConsentRequest(
  val clientId: String?,
  val redirectUri: String?,
  val state: String?,
  val codeChallenge: String?,
  val codeChallengeMethod: String?,
) {
  companion object {

    /**
     * @return the bound request, or `null` where the form names a different one or the screen was a
     *   service consent's. The form no longer renders these fields, so a value there was put in by
     *   hand; one that agrees is harmless.
     */
    fun of(binding: ConsentBinding?, form: PodConsentForm): ConsentRequest? {
      if (binding?.service != null) return null
      val postedGrants = (form.details as? PodAuthorizationDetails.Requested)?.grants
      if (form.details != null && (postedGrants == null || postedGrants != binding?.requestedGrants)) return null
      val posted = ConsentRequest(
        clientId = form.clientId?.trim()?.takeIf { it.isNotBlank() },
        redirectUri = form.redirectUri?.trim()?.takeIf { it.isNotBlank() },
        state = suppliedState(form.state),
        codeChallenge = form.codeChallenge?.trim()?.takeIf { it.isNotBlank() },
        codeChallengeMethod = form.codeChallengeMethod?.trim()?.takeIf { it.isNotBlank() },
      )
      if (binding == null) return posted
      val bound = with(binding) { ConsentRequest(clientId, redirectUri, state, codeChallenge, codeChallengeMethod) }
      // Field by field, since a field the form leaves out agrees with anything.
      val pairs = listOf(
        posted.clientId to bound.clientId,
        posted.redirectUri to bound.redirectUri,
        posted.state to bound.state,
        posted.codeChallenge to bound.codeChallenge,
        posted.codeChallengeMethod to bound.codeChallengeMethod,
      )
      return bound.takeIf { pairs.all { (sent, kept) -> sent == null || sent == kept } }
    }
  }
}

/**
 * The consent dialog's form as the browser posted it — untrimmed, unvalidated, any of it absent.
 *
 * @param clientId the request fields — this, [redirectUri], [state], [codeChallenge] and
 *   [codeChallengeMethod] — are what a page rendered by an older node carries. A bound screen does
 *   not render them, and one posted anyway must agree with the binding.
 * @param durable whether the person chose the longer connection. Older forms post a checkbox.
 * @param action the submit button's own name, or `null` for the ordinary save.
 * @param details the `authorization_details` posted, under the same rule as the request fields.
 */
internal data class PodConsentForm(
  val clientId: String?,
  val redirectUri: String?,
  val state: String?,
  val codeChallenge: String?,
  val codeChallengeMethod: String?,
  val csrf: String?,
  val scopes: List<String>?,
  val newContexts: List<String>?,
  val newContextScopes: List<String>?,
  val durable: Boolean,
  val action: String?,
  val details: PodAuthorizationDetails? = null,
)

/**
 * What a consent submission answers.
 *
 * [Error] carries a [Redirectable] and [Refused] does not — [OAuthErrorDelivery]'s rule as a type,
 * the split [PodAuthorizeResult] makes too.
 */
internal sealed interface PodConsentResult {

  /** A code was minted. [target] is where it goes; the adapter assembles the address. */
  data class Code(val code: String, val target: Redirectable, val state: String?) : PodConsentResult

  /** An OAuth error, delivered the way [OAuthErrorDelivery] says it may be. */
  data class Error(val delivery: OAuthErrorDelivery) : PodConsentResult

  /** The same, and the person's session on this pod ends with it. */
  data class SignedOut(val delivery: OAuthErrorDelivery) : PodConsentResult

  /** A refusal that is not an OAuth error document — see [PodConsentRefusal]. */
  data class Refused(val reason: PodConsentRefusal) : PodConsentResult
}

/**
 * Why a consent submission was refused without an OAuth error document: four by the ordering rule
 * at the top of [PodAuthorizeFlow.authorize], and four because this form cannot be acted on. All but
 * the selection are asked before those, since the request they check is read from the form's screen.
 *
 * The reason is named and the sentence is not — [PodAuthorizeRefusal] says why, and
 * [MALFORMED_CLIENT_ID] is where the two routes differ.
 */
internal enum class PodConsentRefusal {
  MISSING_REDIRECT_URI,
  UNREGISTERED_CLIENT,
  MALFORMED_CLIENT_ID,
  REDIRECT_URI_NOT_ALLOWED,

  /** No session cookie, or one whose person has signed out since. */
  SESSION_EXPIRED,

  /** The one-time ticket is absent, spent, another session's, or from before a disconnect. */
  FORM_EXPIRED,

  /**
   * The form names another client, redirect, `state`, PKCE challenge, challenge method or
   * `authorization_details` than its screen was rendered for, or the screen was a service consent's.
   * Not redirected: neither client is the one this answer is owed to. The ticket is spent and nothing
   * is written.
   */
  FORM_MISMATCH,

  /** The form posts something its screen did not offer, or cannot offer any more. Nothing is written. */
  SELECTION_REFUSED,
}
