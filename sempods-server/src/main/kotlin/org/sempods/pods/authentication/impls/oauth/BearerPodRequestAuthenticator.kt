package org.sempods.pods.authentication.impls.oauth

import com.google.inject.Inject
import io.github.oshai.kotlinlogging.KotlinLogging
import org.sempods.SempodsConfig
import org.sempods.SempodsUriBuilder
import org.sempods.mcp.core.BearerChallenge
import org.sempods.pods.authentication.spi.PodApiRequest
import org.sempods.pods.authentication.spi.PodRequestAuthentication
import org.sempods.pods.authentication.spi.PodRequestAuthenticator
import org.sempods.pods.grants.PodAuthorizer
import org.sempods.pods.grants.SempodsCredentials
import org.sempods.pods.mongo.persist.PodDao
import org.sempods.pods.mongo.persist.PodDbo
import org.sempods.pods.mongo.persist.podId
import org.sempods.pods.mongo.persist.toRef
import org.sempods.pods.oauth.PodConsentDecisionStore
import org.sempods.pods.oauth.PodSignOut
import org.sempods.pods.oauth.spi.PodAccessToken
import org.sempods.pods.oauth.spi.PodRequestVerifier
import org.sempods.pods.oauth.spi.PodResourceRequest
import org.sempods.pods.oauth.spi.PodTokenAuthentication
import org.sempods.pods.oauth.spi.PodTokenRejection
import org.sempods.spec.PodRef
import java.net.URI

/**
 * This server's [PodRequestAuthenticator]: the pod from its registry, and a bearer this server
 * issued.
 *
 * Two collaborators, and the split between them is the point: [PodRequestVerifier] decides whether
 * the credential is good (protocol), and [PodAuthorizer] decides what a verified caller may reach
 * (policy). Between the two sit the checks that read a store, which the verifier does not:
 * [PodSignOut], whether the person behind a verified credential has signed out since it was issued,
 * and [PodConsentDecisionStore.connectionStands], whether a consent has ended its connection.
 *
 * - **No bearer** → an anonymous caller, resolved by [PodAuthorizer.anonymous].
 * - **Valid bearer** → [PodAuthorizer.authorize].
 * - **Invalid, expired, ended, signed-out or wrong-pod bearer** → [PodRequestAuthentication.Unauthenticated]
 *   with the pod's RFC 6750 challenge. A failed attempt is never downgraded to anonymous.
 *
 * The routes that exist for this server's bearer only — registration, service clients, the AI
 * routes — read the same steps through [verify] and [authorize] and answer the cases
 * differently; see `org.sempods.api.PodBearerRoutes`.
 */
class BearerPodRequestAuthenticator @Inject internal constructor(
  private val config: SempodsConfig,
  private val podDao: PodDao,
  private val sempodsUriBuilder: SempodsUriBuilder,
  private val podRequestVerifier: PodRequestVerifier,
  private val podAuthorizer: PodAuthorizer,
  private val podSignOut: PodSignOut,
  private val consentDecisionStore: PodConsentDecisionStore,
) : PodRequestAuthenticator {

  override fun authenticate(pod: String, request: PodApiRequest): PodRequestAuthentication {
    val podDbo = podDao.fetchByName(pod) ?: return PodRequestAuthentication.PodNotFound
    val podRef = podDbo.toRef(sempodsUriBuilder)
    return when (val outcome = verify(podDbo, podRef, request)) {
      PodTokenAuthentication.NoToken -> PodRequestAuthentication.Authenticated(podAuthorizer.anonymous(podRef))
      is PodTokenAuthentication.Verified ->
        PodRequestAuthentication.Authenticated(authorize(podRef, outcome.token))
      is PodTokenAuthentication.Rejected -> PodRequestAuthentication.Unauthenticated(challenge(podRef.name))
    }
  }

  /**
   * [PodRequestVerifier.verify], and a verified token refused as an invalid one where its person has
   * signed out of the pod since it was issued, or its connection was ended by a consent that widened
   * the app's administration (`SPS-AUTH-082`) — a 401, so a client refreshes, finds its family
   * revoked and starts again.
   *
   * The pod comes as the row this request just read, because [PodSignOut] is asked for the id on it
   * rather than for a name to resolve — see its KDoc.
   */
  internal fun verify(podDbo: PodDbo, podRef: PodRef, request: PodApiRequest): PodTokenAuthentication =
    when (val outcome = podRequestVerifier.verify(resourceRequest(request), podRef)) {
      is PodTokenAuthentication.Verified ->
        if (podSignOut.accessTokenStands(podDbo.podId(), outcome.token) && connectionStands(podDbo, outcome.token)) outcome
        else PodTokenAuthentication.Rejected(PodTokenRejection.invalidToken)

      else -> outcome
    }

  private fun connectionStands(podDbo: PodDbo, token: PodAccessToken): Boolean {
    val webId = token.sub?.takeUnless { token.isServiceClient } ?: return true
    return consentDecisionStore.connectionStands(podDbo.podId(), token.clientId, webId, token.consentGeneration)
  }

  /** What a verified token becomes: the credentials [PodAuthorizer] resolves for it. */
  internal fun authorize(podRef: PodRef, token: PodAccessToken): SempodsCredentials =
    podAuthorizer.authorize(podRef, token)

  /**
   * The pod's RFC 6750 `WWW-Authenticate: Bearer` challenge. Its `resource_metadata` is
   * `{pod}/.well-known/oauth-protected-resource` (`SPS-AUTH-064`), so a client finds the
   * authorization server without out-of-band config.
   *
   * The MCP endpoint sends it too; `docs/mcp/authentication.md` §"Bearer challenge format" says
   * how that deviates from `SPS-MCP-009`.
   */
  override fun challenge(pod: String): String = challenge(pod, BearerChallenge.INVALID_TOKEN)

  /** [challenge] with the RFC 6750 error code a route refuses with, `insufficient_scope` for one. */
  internal fun challenge(podName: String, error: String): String {
    val podBaseUrl = "${config.apiBaseUrl}$podName"
    return BearerChallenge.forResource(
      realm = podName,
      resource = podBaseUrl,
      resourceMetadataUrl = "$podBaseUrl/.well-known/oauth-protected-resource",
      error = error,
    )
  }

  /**
   * [request] as [PodRequestVerifier] takes it, addressed by [SempodsConfig.apiBaseUrl]. Path and
   * query stay encoded as the client sent them — `%3B` and `%C3%A4` reach the verifier as `%3B`
   * and `%C3%A4`.
   */
  private fun resourceRequest(request: PodApiRequest): PodResourceRequest =
    PodResourceRequest(
      method = request.method,
      target = URI(config.apiBaseUrl + request.path + request.query?.let { "?$it" }.orEmpty()),
      headers = request.headers,
    )

  private companion object {
    private val logger = KotlinLogging.logger {}
  }
}
