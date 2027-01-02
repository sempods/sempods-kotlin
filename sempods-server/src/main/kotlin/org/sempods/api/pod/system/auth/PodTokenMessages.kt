package org.sempods.api.pod.system.auth

import com.nimbusds.oauth2.sdk.AuthorizationCodeGrant
import com.nimbusds.oauth2.sdk.ErrorObject
import com.nimbusds.oauth2.sdk.GrantType
import com.nimbusds.oauth2.sdk.ParseException
import com.nimbusds.oauth2.sdk.RefreshTokenGrant
import com.nimbusds.jwt.SignedJWT
import com.nimbusds.oauth2.sdk.auth.ClientSecretBasic
import com.nimbusds.oauth2.sdk.auth.JWTAuthentication
import jakarta.ws.rs.core.MultivaluedMap
import org.sempods.auth.core.OAuthErrorCode
import org.sempods.pods.oauth.flows.PodAuthorizationDetails
import org.sempods.pods.oauth.flows.PodTokenResult

/**
 * Reading a token request (RFC 6749 §4.1.3, §4.4.2, §6).
 *
 * The grammar is the SDK's: `AuthorizationCodeGrant` and `RefreshTokenGrant` decide what each
 * grant's parameters must look like — a `code_verifier` RFC 7636 §4.1 allows, a `redirect_uri`
 * that is a URI — and `ClientSecretBasic` reads HTTP Basic as RFC 6749 §2.3.1 encodes it. A
 * refusal carries the SDK's own sentence. Three rules stay this pod's:
 *
 *  - **A parameter the route reads is sent once** (RFC 6749 §3.1), checked before anything is
 *    read. One it does not read may repeat, since it is ignored anyway.
 *  - **Three grants.** `GrantType` names the grant; the pod parses only those it offers, and
 *    answers every other `unsupported_grant_type`.
 *  - **A client authenticates with HTTP Basic for `client_credentials` alone, and with a client
 *    assertion on every grant.** A code exchange or refresh without an assertion is a public
 *    client's, naming itself in the form, whatever the header says.
 *
 * Not `TokenRequest.parse`, which carries a profile of its own where these three are: it refuses
 * any repeated parameter, read or not; it reads `client_secret_post` credentials from the form, a
 * method this pod does not offer; it turns a Basic header on a code exchange into a confidential
 * client; and it validates `resource`, which the pod does not read.
 *
 * What a parameter *means* — whether `client_id` names a client, what `scope` narrows to — is the
 * exchange's, so those two pass on as text. `authorization_details` passes on as the grants it names
 * ([PodAuthorizationDetailsMessages]); whether those are the token's is the exchange's too.
 */
internal object PodTokenMessages {

  /** @param podBaseUrl what `authorization_details` is read against; ends in `/`. */
  fun read(form: MultivaluedMap<String, String>, authorization: String?, podBaseUrl: String): PodTokenRead {
    val repeated = TOKEN_PARAMETERS.filterTo(sortedSetOf()) { (form[it]?.size ?: 0) > 1 }
    if (repeated.isNotEmpty()) {
      return refused(OAuthErrorCode.INVALID_REQUEST, "${repeated.joinToString(", ")} included more than once")
    }

    val params = project(form)
    val grantType = params["grant_type"]?.single()
      // RFC 6749 §5.2: a missing parameter is `invalid_request`, and `grant_type` is no exception.
      ?: return refused(OAuthErrorCode.INVALID_REQUEST, "missing grant_type")
    val details = PodAuthorizationDetailsMessages.read(params["authorization_details"]?.single(), podBaseUrl, emptyAllowed = true)
    val grants = when (details) {
      null -> null
      is PodAuthorizationDetails.Requested -> details.grants
      is PodAuthorizationDetails.Malformed -> return refused(OAuthErrorCode.INVALID_AUTHORIZATION_DETAILS, details.description)
    }

    return try {
      when (GrantType.parse(grantType)) {
        GrantType.AUTHORIZATION_CODE -> assertionFault(params, authorization) ?: AuthorizationCodeGrant.parse(params).let { grant ->
          PodTokenRead.AuthorizationCode(
            code = grant.authorizationCode.value,
            redirectUri = grant.redirectionURI?.toString(),
            clientId = clientId(params),
            codeVerifier = grant.codeVerifier?.value,
            grants = grants,
            clientAssertion = params["client_assertion"]?.single(),
          )
        }

        GrantType.REFRESH_TOKEN -> assertionFault(params, authorization) ?: PodTokenRead.Refresh(
          refreshToken = RefreshTokenGrant.parse(params).refreshToken.value,
          clientId = clientId(params),
          scope = params["scope"]?.single(),
          grants = grants,
          clientAssertion = params["client_assertion"]?.single(),
        )

        GrantType.CLIENT_CREDENTIALS -> assertionFault(params, authorization) ?: clientCredentials(params, authorization, grants)

        else -> refused(
          OAuthErrorCode.UNSUPPORTED_GRANT_TYPE,
          "only authorization_code, refresh_token and client_credentials are supported",
        )
      }
    } catch (e: ParseException) {
      // Held to RFC 6749 §5.2's character set, as at `/authorize`: the sentence is the SDK's, and
      // whether it quotes the request is too.
      refused(
        e.errorObject?.code?.let(OAuthErrorCode::of) ?: OAuthErrorCode.INVALID_REQUEST,
        ErrorObject.removeIllegalChars(e.errorObject?.description ?: e.message ?: "malformed token request"),
      )
    }
  }

  /** A `client_credentials` request, authenticated by HTTP Basic or by the assertion [assertionFault] passed. */
  private fun clientCredentials(
    params: Map<String, List<String>>,
    authorization: String?,
    grants: Set<String>?,
  ): PodTokenRead {
    val scope = params["scope"]?.single()
    val assertion = params["client_assertion"]?.single()
    if (assertion != null) {
      return PodTokenRead.ClientAssertion(
        clientId = checkNotNull(clientId(params)), assertion = assertion, scope = scope, grants = grants,
      )
    }
    val basic = basicCredentials(authorization)
      ?: return PodTokenRead.Refused(PodTokenResult.ClientAuthenticationRequired("HTTP Basic authentication or a client assertion required"))
    return PodTokenRead.ClientCredentials(
      clientId = basic.clientID.value, secret = basic.clientSecret.value, scope = scope, grants = grants,
    )
  }

  /**
   * What is wrong with the shape of a request's client assertion (`private_key_jwt`, RFC 7523
   * §2.2), or `null` where it carries a well-formed one or none.
   *
   * A request authenticates one way (RFC 6749 §2.3). An `Authorization` header beside an assertion
   * is refused whatever it holds, so a request cannot leave the pod to choose which of two
   * credentials it meant.
   *
   * Only the shape is read here. Whether the assertion verifies is `DidWebClientAuthentication`'s,
   * and every answer about the JWT itself is `invalid_client` (RFC 7521 §4.2.1), the verifier's as
   * well as this one's.
   */
  private fun assertionFault(params: Map<String, List<String>>, authorization: String?): PodTokenRead.Refused? {
    val assertion = params["client_assertion"]?.single()
    val assertionType = params["client_assertion_type"]?.single()
    if (assertion == null && assertionType == null) return null
    if (!authorization.isNullOrBlank()) {
      return refused(OAuthErrorCode.INVALID_REQUEST, "a client authenticates one way: HTTP Basic or a client assertion, not both")
    }
    if (assertion == null) return refused(OAuthErrorCode.INVALID_REQUEST, "client_assertion_type without client_assertion")
    if (assertionType == null) return refused(OAuthErrorCode.INVALID_REQUEST, "client_assertion without client_assertion_type")
    if (assertionType != JWTAuthentication.CLIENT_ASSERTION_TYPE) {
      return refused(OAuthErrorCode.INVALID_CLIENT, "client_assertion_type must be ${JWTAuthentication.CLIENT_ASSERTION_TYPE}")
    }
    if (clientId(params) == null) return refused(OAuthErrorCode.INVALID_CLIENT, "client_assertion is not a JWT naming its subject")
    return null
  }

  /**
   * The client a request names: its `client_id`, which is optional beside an assertion (RFC 7521
   * §4.2), or the assertion's subject. Where both are sent, the verifier holds them to each other.
   */
  private fun clientId(params: Map<String, List<String>>): String? =
    params["client_id"]?.single() ?: params["client_assertion"]?.single()?.let(::assertionSubject)

  /**
   * The client a `client_credentials` request names, read the way [read] reads it — so that the
   * budget a request is counted against is the client it then authenticates as: the Basic
   * username, or the assertion's subject. Neither verified, and neither needs to be to tell one
   * caller's budget from another's. A form `client_id` beside an assertion is not read here: it
   * has to agree with the subject anyway, and reading it would give a caller a second name to vary.
   */
  fun clientCredentialsClientId(authorization: String?, clientAssertion: String?): String? =
    basicClientId(authorization) ?: clientAssertion?.let(::assertionSubject)

  /** The client id an HTTP Basic header names, read the way [read] reads it. */
  fun basicClientId(authorization: String?): String? = basicCredentials(authorization)?.clientID?.value

  /**
   * The client a code exchange or refresh names, read the way [read] reads it and unverified: the
   * form's `client_id`, or the subject of the client assertion sent without one.
   */
  fun delegatedClientId(clientId: String?, clientAssertion: String?): String? =
    clientId?.trim()?.takeIf { it.isNotBlank() } ?: clientAssertion?.let(::assertionSubject)

  /** The `sub` of [assertion], unverified; `null` for anything that is not a JWT carrying one. */
  private fun assertionSubject(assertion: String): String? = try {
    SignedJWT.parse(assertion.trim()).jwtClaimsSet.subject?.takeIf { it.isNotBlank() }
  } catch (_: java.text.ParseException) {
    null
  }

  /**
   * `null` for anything that is not a Basic pair. The SDK throws more than its `ParseException`
   * here: a blank client id fails the identifier's constructor.
   */
  private fun basicCredentials(authorization: String?): ClientSecretBasic? {
    if (authorization.isNullOrBlank()) return null
    return try {
      ClientSecretBasic.parse(authorization)
    } catch (_: ParseException) {
      null
    } catch (_: RuntimeException) {
      null
    }
  }

  /**
   * The parameters [read] reads, each once. A blank one is absent, and a value is trimmed — except
   * `code_verifier`, whose RFC 7636 alphabet has no whitespace to trim.
   */
  private fun project(form: MultivaluedMap<String, String>): Map<String, List<String>> =
    TOKEN_PARAMETERS.mapNotNull { name ->
      val value = form.getFirst(name)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
      name to listOf(if (name == "code_verifier") value else value.trim())
    }.toMap()

  private fun refused(code: OAuthErrorCode, description: String) =
    PodTokenRead.Refused(PodTokenResult.Refused(code, description))

  /** The parameters `/token` reads, across its three grants. */
  private val TOKEN_PARAMETERS = setOf(
    "grant_type", "code", "redirect_uri", "client_id", "code_verifier", "refresh_token", "scope",
    "client_assertion_type", "client_assertion", "authorization_details",
  )
}

/**
 * A token request, read or refused. `grants` is what its `authorization_details` name, `null` where it
 * sent none. `clientAssertion` is the JWT a code exchange or refresh authenticates its client with, as
 * sent, `null` for a public client's.
 */
internal sealed interface PodTokenRead {

  data class AuthorizationCode(
    val code: String,
    val redirectUri: String?,
    val clientId: String?,
    val codeVerifier: String?,
    val grants: Set<String>? = null,
    val clientAssertion: String? = null,
  ) : PodTokenRead

  data class Refresh(
    val refreshToken: String,
    val clientId: String?,
    val scope: String?,
    val grants: Set<String>? = null,
    val clientAssertion: String? = null,
  ) : PodTokenRead

  data class ClientCredentials(
    val clientId: String,
    val secret: String,
    val scope: String?,
    val grants: Set<String>? = null,
  ) : PodTokenRead

  /** `client_credentials` authenticated by a client assertion, its JWT as sent. */
  data class ClientAssertion(
    val clientId: String,
    val assertion: String,
    val scope: String?,
    val grants: Set<String>? = null,
  ) : PodTokenRead

  /** Not a request the pod can act on — answered here, because syntax is this layer's. */
  data class Refused(val result: PodTokenResult) : PodTokenRead
}
