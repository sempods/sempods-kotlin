package org.sempods.auth

import com.google.inject.Inject
import com.mongodb.client.MongoDatabase
import org.sempods.SempodsCollections
import org.sempods.auth.core.OneTimeStore
import org.sempods.commons.mongo.getStringSet
import org.sempods.commons.mongo.putNotNull
import org.sempods.commons.mongo.putStrings
import java.time.Duration

/**
 * One consent screen, once.
 *
 * The token this mints is what the consent form carries, and it does two jobs that a value derived
 * from the session cannot:
 *
 * - **It is single-use.** A consent submission changes durable state — `PodGrantsFacade.replaceGrants`
 *   updates the grants covered by that screen. A form that could be posted twice can
 *   therefore restore a selection the person has since narrowed: consent to A and B, later
 *   re-consent to A alone, then resubmit the old page and B is back, with a fresh authorization
 *   code to go with it.
 * - **Several can coexist.** Two sign-ins on one pod mint two sessions, and the second cookie
 *   replaces the first — so a token *tied to the session* stops matching the page that was
 *   rendered under the earlier one. A per-screen token does not care.
 *
 * Both were lost for one commit when the session's `jti` stood in for this: the session is who,
 * not which screen. It answers the first question and this answers the second, which is why the
 * consent POST checks both — a token lifted out of a page is worthless without the cookie it was
 * rendered beside.
 *
 * Coexisting screens are also why a page carries the consent it was rendered under. Single-use
 * stops the *same* page being posted twice; it does nothing about a second page opened before the
 * person disconnected the app or narrowed it, which would otherwise write its own older selection
 * back on submission. What it was rendered under is compared with what stands.
 *
 * **The screen also carries its request.** A token issued with a [ConsentBinding] holds the authorization
 * request the page answers and the grants its rows offered, and the submission reads both from here.
 * A form cannot then redirect the answer to another client, drop the PKCE challenge, or tick a row
 * or a permission the person was never shown.
 *
 * The same store holds the service consent's screens ([ConsentBinding.service]), under the same rules.
 *
 * A transaction without a [ConsentBinding] was written by an older node during a rollout. The submission
 * then reads the request from the form. The rule and how long it holds are in `sempods-server/docs/auth/operations.md`
 * §"Consent and grant updates"; the next minor release removes it with the two unbound [issue]
 * overloads.
 */
class ConsentTransactionStore @Inject internal constructor(db: MongoDatabase) {

  /**
   * @param webId whose consent screen this is. Compared against the session presenting it, so a
   *   token that travelled to another browser cannot be spent there.
   * @param offeredFeatureScopes the privileged feature scopes this screen put to the person, empty
   *   on a data or namespace dialog. Declining a privileged scope leaves existing grants intact.
   * @param disconnects how many times this app's access had been ended when the screen was
   *   rendered. The submission compares it with the count standing now: a page from before an
   *   ending would hand back what the person removed, and a page that is merely older than some
   *   other answer would not.
   * @param binding the request and the rows this screen answers; `null` on a transaction an older
   *   node wrote.
   * @param consentText the version of the privileged consent text this screen rendered, which the
   *   authority the person approves records; `null` on an ordinary screen and on one an older node
   *   rendered.
   * @param manageExplained whether the screen said what a `manage**` box lets the app do with others'
   *   access, and whether it asks first, as every delegated screen does since this was recorded. A
   *   screen without it posts no `manage**`, on a row or on a context it creates: it is refused like a
   *   grant the screen did not offer, and authorization starts again.
   */
  data class Transaction @JvmOverloads constructor(
    val pod: String,
    val webId: String,
    val consentGeneration: Long?,
    val offeredFeatureScopes: Set<String>,
    val disconnects: Long,
    val binding: ConsentBinding? = null,
    val consentText: Int? = null,
    val manageExplained: Boolean = false,
  )

  private val transactions = OneTimeStore(
    db = db,
    collectionName = SempodsCollections.OAUTH_CONSENT_TRANSACTIONS,
    // Long enough to read the screen and type a context name; short enough that an abandoned tab
    // stops being actionable. Matches the window the parked `/authorize` request already has.
    ttl = Duration.ofMinutes(15),
    write = {
      // A node with the old form contract would interpret durable=0 as true, and one from before
      // named consents would replace the app's grants with a named screen's additions. Each finds no
      // pod under the name it reads and rejects the screen as expired.
      put(
        when {
          it.binding == null -> "pod"
          it.binding.requestedGrants != null -> "namedConsentPod"
          else -> "consentPod"
        },
        it.pod,
      )
      put("webId", it.webId)
      putNotNull("consentGeneration", it.consentGeneration)
      putStrings("offeredFeatureScopes", it.offeredFeatureScopes)
      putNotNull("disconnects", it.disconnects.takeIf { count -> count > 0 })
      putNotNull("consentText", it.consentText)
      if (it.manageExplained) put("manageExplained", true)
      it.binding?.let { binding ->
        put("clientId", binding.clientId)
        putNotNull("redirectUri", binding.redirectUri)
        putNotNull("state", binding.state)
        putNotNull("codeChallenge", binding.codeChallenge)
        putNotNull("codeChallengeMethod", binding.codeChallengeMethod)
        if (binding.manageAreas) put("manageAreas", true)
        putStrings("requestedGrants", binding.requestedGrants)
        putStrings("offeredGrants", binding.offeredGrants)
        put("publicReadOffered", binding.publicReadOffered)
        put("contextCreationOffered", binding.contextCreationOffered)
        // A management screen under a field of its own, which a node from before it does not read:
        // one would take the screen for a context consent and replace the grants with none.
        binding.service?.let { service ->
          put(if (service.management) "serviceManagementRegistrationId" else "serviceRegistrationId", service.registrationId)
          put("serviceGrantsVersion", service.grantsVersion)
          putStrings("serviceManagementScopes", service.managementScopes)
        }
      }
    },
    read = {
      Transaction(
        pod = getString("namedConsentPod") ?: getString("consentPod") ?: getString("pod") ?: return@OneTimeStore null,
        webId = getString("webId") ?: return@OneTimeStore null,
        consentGeneration = get("consentGeneration", Number::class.java)?.toLong(),
        // Absent on a screen rendered before this field existed, and on every ordinary one since:
        // the empty set is what both mean.
        offeredFeatureScopes = getStringSet("offeredFeatureScopes"),
        // Absent means none, which is what a screen rendered before this field existed also means:
        // it compares equal to a document that has never recorded an ending.
        disconnects = get("disconnects", Number::class.java)?.toLong() ?: 0L,
        consentText = get("consentText", Number::class.java)?.toInt(),
        // Absent on a screen rendered before the dialog said it, and on every service consent.
        manageExplained = getBoolean("manageExplained") ?: false,
        // Absent on a transaction an older node wrote; see the class comment for how long that is
        // accepted.
        binding = getString("clientId")?.let { clientId ->
          val managementRegistrationId = getString("serviceManagementRegistrationId")
          val service = (managementRegistrationId ?: getString("serviceRegistrationId"))?.let { registrationId ->
            ConsentServiceRecipient(
              registrationId = registrationId,
              grantsVersion = get("serviceGrantsVersion", Number::class.java)?.toLong() ?: return@OneTimeStore null,
              management = managementRegistrationId != null,
              // Absent on a management screen an older node rendered, which then grants nothing.
              managementScopes = getStringSet("serviceManagementScopes"),
            )
          }
          ConsentBinding(
            clientId = clientId,
            // A delegated screen always has one; only a service consent may go without.
            redirectUri = getString("redirectUri") ?: if (service == null) return@OneTimeStore null else null,
            state = getString("state"),
            codeChallenge = getString("codeChallenge"),
            codeChallengeMethod = getString("codeChallengeMethod"),
            // Absent on a screen a node before 0.4 rendered, which recorded its rows without their
            // permissions: a submission ticking one of them is refused. Data access on a context it
            // creates still applies; `manage**` there is refused ([Transaction.manageExplained],
            // `operations.md`).
            offeredGrants = getStringSet("offeredGrants"),
            publicReadOffered = getBoolean("publicReadOffered") ?: false,
            contextCreationOffered = getBoolean("contextCreationOffered") ?: false,
            service = service,
            manageAreas = getBoolean("manageAreas") ?: false,
            requestedGrants = getStringSet("requestedGrants").takeIf { it.isNotEmpty() },
          )
        },
      )
    },
  )

  /**
   * @param consentGeneration what this app's authorization stood at when the page was rendered, or
   *   null where nothing was recorded. Compared on submission.
   * @return the token to put in the form.
   */
  @Deprecated("Unbound: accepted until #341 removes it. Issue with a ConsentBinding.")
  fun issue(pod: String, webId: String, consentGeneration: Long? = null): String =
    transactions.issue(Transaction(pod, webId, consentGeneration, emptySet(), disconnects = 0))

  /**
   * The same, for a screen that puts a privileged feature scope to the person.
   *
   * An overload rather than a fourth parameter on the form above, which would replace the JVM
   * descriptor that form has always had — this module is published.
   *
   * @param offeredFeatureScopes see [Transaction.offeredFeatureScopes].
   * @param disconnects see [Transaction.disconnects].
   */
  @Deprecated("Unbound: accepted until #341 removes it. Issue with a ConsentBinding.")
  fun issue(
    pod: String,
    webId: String,
    consentGeneration: Long?,
    offeredFeatureScopes: Set<String>,
    disconnects: Long = 0,
  ): String = transactions.issue(
    Transaction(pod, webId, consentGeneration, offeredFeatureScopes, disconnects),
  )

  /**
   * A screen bound to the request it answers and the rows it offers — the form `/authorize` uses.
   *
   * @param binding see [Transaction.binding].
   * @param consentText see [Transaction.consentText].
   * @param manageExplained see [Transaction.manageExplained].
   */
  @JvmOverloads
  fun issue(
    pod: String,
    webId: String,
    consentGeneration: Long?,
    offeredFeatureScopes: Set<String>,
    disconnects: Long,
    binding: ConsentBinding,
    consentText: Int? = null,
    manageExplained: Boolean = false,
  ): String = transactions.issue(
    Transaction(pod, webId, consentGeneration, offeredFeatureScopes, disconnects, binding, consentText, manageExplained),
  )

  /** The screen behind the token, spent in the same operation. */
  fun consume(token: String): Transaction? = transactions.consume(token)
}
