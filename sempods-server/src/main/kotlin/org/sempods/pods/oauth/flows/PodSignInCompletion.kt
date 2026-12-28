package org.sempods.pods.oauth.flows

import com.google.inject.Inject
import io.github.oshai.kotlinlogging.KotlinLogging
import org.sempods.auth.PendingLogin
import org.sempods.auth.PodIdentityProvider
import org.sempods.auth.PodLoginStateStore
import org.sempods.auth.core.BrowserSignIn
import org.sempods.auth.core.OAuthErrorCode
import org.sempods.auth.core.OAuthErrors
import org.sempods.auth.core.OAuthSyntax
import org.sempods.pods.HostedPod
import org.sempods.pods.oauth.PodTokenIssuer
import org.sempods.pods.oauth.SessionPrincipal
import java.io.IOException
import java.time.Instant

/**
 * Completes a sign-in [PodSignIn] parked: the id-server's answer at `oidc/callback`, turned into a
 * session and the request it resumes.
 *
 * What a callback is refused for is `BrowserSignIn`'s; how a failure reaches the client and the
 * session are the pod's. The parked request is then re-entered, and re-validated from scratch — it
 * may have waited fifteen minutes, and the pod's clients and grants can have moved in that time.
 */
class PodSignInCompletion @Inject internal constructor(
  private val loginStateStore: PodLoginStateStore,
  private val identityProvider: PodIdentityProvider,
  private val podTokenIssuer: PodTokenIssuer,
  private val podAuthorizeFlow: PodAuthorizeFlow,
  private val podServiceConsentFlow: PodServiceConsentFlow,
) {

  internal fun complete(pod: HostedPod, callback: BrowserSignIn.Callback): PodSignInResult {
    val done = loginStateStore.signIn.complete(identityProvider.callbackUri(pod.name), callback) {
      identityProvider.relyingPartyOrNull(pod.name)
    } ?: return PodSignInResult.IdentityProviderUnavailable
    val (pending, verified) = when (done) {
      is BrowserSignIn.Completion.Refused -> {
        if (done.reason != BrowserSignIn.Refusal.UNKNOWN_STATE) {
          logger.warn {
            "[oauth/authorize] login callback rejected: ${done.reason} (pod='${pod.name}', clientId='${done.payload?.clientId}')"
          }
        }
        return PodSignInResult.Refused(done.reason)
      }

      is BrowserSignIn.Completion.Failed -> return failed(pod, done)
      is BrowserSignIn.Completion.SignedIn -> done
    }
    logger.info {
      "[oauth/authorize] login completed: pod='${pod.name}', clientId='${pending.clientId}', " +
          "webId='${verified.webId}'"
    }
    // Remembered on this pod's own origin, so the next authorization needs no round trip and
    // `prompt=none` has something to answer with. One instant for both: the session's `auth_time`
    // and the principal this request runs under describe the same sign-in, and two `Instant.now()`
    // calls would date it twice.
    val authTime = Instant.now()
    val aliases = identityProvider.aliasesOf(verified)
    val sessionToken = podTokenIssuer.issueSession(
      pod.name, verified.webId, aliases, authTime, PodTokenIssuer.SESSION_TTL_SECONDS,
    )
    val principal = SessionPrincipal(verified.webId, aliases, authTime)
    return PodSignInResult.SignedIn(sessionToken, resume(pod, pending, principal))
  }

  /**
   * The provider's own verdict, translated for this pod's client; a callback with nothing in it as
   * `server_error`, so a client does not record a decision that was never made; an `IOException`
   * anywhere in the cause chain as `temporarily_unavailable`, which a client may retry.
   */
  private fun failed(pod: HostedPod, done: BrowserSignIn.Completion.Failed<PendingLogin>): PodSignInResult.Failed {
    val providerError = done.providerError
    val (error, description) = when {
      providerError != null -> OAuthErrors.fromUpstream(providerError, done.providerErrorDescription).let { it.code to it.description }
      done.cause == null -> OAuthErrorCode.SERVER_ERROR to "no authorization code"
      generateSequence(done.cause as Throwable?) { it.cause }.any { it is IOException } ->
        OAuthErrorCode.TEMPORARILY_UNAVAILABLE to "login failed"
      else -> OAuthErrorCode.SERVER_ERROR to "login failed"
    }
    logger.warn(done.cause) {
      "[oauth/authorize-audit] outcome=login_failed pod='${pod.name}' client_id='${done.payload.clientId}' " +
          "error='${providerError ?: "(none)"}' answered='${error.code}'"
    }
    return PodSignInResult.Failed(done.payload, error, description)
  }

  private fun resume(pod: HostedPod, pending: PendingLogin, session: SessionPrincipal): PodSignInResumed =
    if (pending.serviceConsent) {
      PodSignInResumed.ServiceConsent(
        podServiceConsentFlow.open(
          pod = pod,
          request = PodServiceConsentRequest(
            clientId = pending.clientId,
            redirectUri = pending.redirectUri,
            state = pending.clientState,
            authority = pending.serviceAuthority,
          ),
          session = session,
        ),
      )
    } else {
      PodSignInResumed.Authorize(
        podAuthorizeFlow.authorize(
          pod = pod,
          request = PodAuthorizeRequest(
            clientId = pending.clientId,
            redirectUri = pending.redirectUri,
            state = pending.clientState,
            // What the flow wrote when it parked the request, after reading it: nothing to refuse.
            terms = PodAuthorizeTerms.Read(
              responseType = setOf("code"),
              codeChallenge = pending.codeChallenge,
              codeChallengeMethod = pending.codeChallengeMethod,
              prompt = OAuthSyntax.parsePrompt(pending.prompt),
              scopes = OAuthSyntax.parseScope(pending.scope),
              details = pending.requestedGrants?.let(PodAuthorizationDetails::Requested),
            ),
          ),
          session = session,
        ),
      )
    }

  private companion object {
    private val logger = KotlinLogging.logger {}
  }
}

/** What a callback came to. */
internal sealed interface PodSignInResult {

  /** The callback is not this pod's sign-in's answer. Nothing was exchanged. */
  data class Refused(val refusal: BrowserSignIn.Refusal) : PodSignInResult

  /** The id-server could not be discovered. The sign-in and its pin are left in place for a retry. */
  data object IdentityProviderUnavailable : PodSignInResult

  /**
   * The sign-in failed, to be reported where [pending] was validated. [description] may carry the
   * provider's own text, which [OAuthErrors.fromUpstream] holds to RFC 6749 §4.1.2.1's character set.
   */
  data class Failed(val pending: PendingLogin, val error: OAuthErrorCode, val description: String) : PodSignInResult

  /** Signed in: the session token to remember, and what the resumed request answered. */
  data class SignedIn(val sessionToken: String, val resumed: PodSignInResumed) : PodSignInResult
}

/** The request a sign-in resumed, as its own flow answered it. */
internal sealed interface PodSignInResumed {
  data class Authorize(val result: PodAuthorizeResult) : PodSignInResumed
  data class ServiceConsent(val result: PodServiceConsentResult) : PodSignInResumed
}
