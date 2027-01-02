package org.sempods.api.pod.system.auth

import jakarta.ws.rs.core.MultivaluedHashMap
import org.sempods.auth.core.OAuthErrorCode
import org.sempods.pods.oauth.flows.PodTokenResult
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Pure unit — what [PodTokenMessages] hands the exchange, with no server and no store.
 *
 * The HTTP suites pin the answers end to end; these cases pin the projection between the SDK's
 * parsers and the exchange, which an answer alone does not show.
 */
class PodTokenMessagesTest {

  private fun form(vararg params: Pair<String, String>) =
    MultivaluedHashMap<String, String>().apply { params.forEach { (name, value) -> add(name, value) } }

  private fun basic(credentials: String) = "Basic " + Base64.getEncoder().encodeToString(credentials.toByteArray())

  private fun read(form: MultivaluedHashMap<String, String>, authorization: String?) =
    PodTokenMessages.read(form, authorization, podBaseUrl = "https://example.org/alice/")

  private val verifier = DelegatedAccessFlow.CODE_VERIFIER

  @Test
  fun `a code exchange passes on the form's values, trimmed except the verifier`() {
    val read = read(
      form(
        "grant_type" to "authorization_code",
        "code" to " c ",
        "redirect_uri" to " http://localhost:5173/callback ",
        "client_id" to " dyn:abc ",
        "code_verifier" to verifier,
      ),
      authorization = basic("someone:else"),
    )

    // The header names nobody here: a code exchange is a public client's.
    assertEquals(PodTokenRead.AuthorizationCode("c", "http://localhost:5173/callback", "dyn:abc", verifier), read)
  }

  @Test
  fun `authorization_details passes on as the grants it names, none included`() {
    fun refresh(vararg details: String): PodTokenRead {
      val form = form("grant_type" to "refresh_token", "refresh_token" to "rt")
      details.forEach { form.add("authorization_details", it) }
      return read(form, authorization = null)
    }
    val notes = "https://example.org/alice/_system/contexts/notes"
    val named = """[{"type":"${PodAuthorizationDetailsMessages.TYPE}","identifier":"$notes","actions":["read","write"]}]"""

    assertEquals(setOf("$notes#read", "$notes#write"), (refresh(named) as PodTokenRead.Refresh).grants)
    assertEquals(emptySet(), (refresh("[]") as PodTokenRead.Refresh).grants, "an app can hold no grant")
    assertNull((refresh() as PodTokenRead.Refresh).grants)
    assertEquals(OAuthErrorCode.INVALID_AUTHORIZATION_DETAILS, refusal(refresh("[{}]")))
    assertEquals(OAuthErrorCode.INVALID_REQUEST, refusal(refresh(named, named)), "a repeated parameter")
  }

  private fun refusal(read: PodTokenRead): OAuthErrorCode =
    ((read as PodTokenRead.Refused).result as PodTokenResult.Refused).code

  @Test
  fun `a parameter the route does not read may repeat, and is not read`() {
    val read = read(
      form(
        "grant_type" to "refresh_token",
        "refresh_token" to "rt",
        "client_id" to "dyn:abc",
        "resource" to "not a uri",
        "resource" to "http://example.org/#fragment",
        "client_secret" to "s",
        "client_secret" to "s",
      ),
      authorization = null,
    )

    assertEquals(PodTokenRead.Refresh("rt", "dyn:abc", scope = null), read)
  }

  @Test
  fun `refresh and client_credentials pass scope on as text`() {
    assertEquals(
      PodTokenRead.Refresh("rt", "dyn:abc", "public-read profile"),
      read(
        form("grant_type" to "refresh_token", "refresh_token" to "rt", "client_id" to "dyn:abc", "scope" to " public-read profile "),
        authorization = null,
      ),
    )
    assertEquals(
      PodTokenRead.ClientCredentials("svc:a", "s", "x"),
      read(form("grant_type" to "client_credentials", "scope" to "x"), basic("svc%3Aa:s")),
    )
  }

  @Test
  fun `the budget is keyed by the client the exchange then authenticates`() {
    for (header in listOf(basic("svc%3Aa:s"), basic(" svc%3Aa :s"), "basic " + Base64.getEncoder().encodeToString("svc%3Aa:s".toByteArray()))) {
      val read = read(form("grant_type" to "client_credentials"), header)
      assertEquals("svc:a", (read as PodTokenRead.ClientCredentials).clientId, header)
      assertEquals(read.clientId, PodTokenMessages.basicClientId(header), header)
    }
    // A blank client id fails the SDK's identifier rather than its parser.
    assertNull(PodTokenMessages.basicClientId(basic(":s")))
    assertEquals(
      PodTokenRead.Refused(PodTokenResult.ClientAuthenticationRequired("HTTP Basic authentication or a client assertion required")),
      read(form("grant_type" to "client_credentials"), basic(":s")),
    )
  }

  @Test
  fun `a client assertion is read with the client it names`() {
    val assertion = unsignedJwt(subject = "did:web:console.example")
    val read = read(
      form("grant_type" to "client_credentials", "client_assertion_type" to JWT_BEARER, "client_assertion" to assertion),
      authorization = null,
    )

    assertEquals(PodTokenRead.ClientAssertion("did:web:console.example", assertion, null), read)
    assertEquals("did:web:console.example", PodTokenMessages.clientCredentialsClientId(null, assertion), "the budget's key")
    assertEquals(
      PodTokenRead.ClientAssertion("did:web:other.example", assertion, null),
      read(
        form(
          "grant_type" to "client_credentials", "client_id" to "did:web:other.example",
          "client_assertion_type" to JWT_BEARER, "client_assertion" to assertion,
        ),
        authorization = null,
      ),
      "a client_id beside it is what the verifier holds the assertion to",
    )
  }

  @Test
  fun `a code exchange and a refresh pass on the assertion and the client it names`() {
    val assertion = unsignedJwt(subject = "did:web:app.example")
    val asserted = arrayOf("client_assertion_type" to JWT_BEARER, "client_assertion" to assertion)
    val code = arrayOf("grant_type" to "authorization_code", "code" to "c", "redirect_uri" to "https://app.example/cb", *asserted)
    val refresh = arrayOf("grant_type" to "refresh_token", "refresh_token" to "rt", *asserted)

    for ((named, client) in listOf(
      emptyArray<Pair<String, String>>() to "did:web:app.example",
      arrayOf("client_id" to "did:web:other.example") to "did:web:other.example",
    )) {
      assertEquals(
        PodTokenRead.AuthorizationCode("c", "https://app.example/cb", client, codeVerifier = null, clientAssertion = assertion),
        read(form(*code, *named), authorization = null),
      )
      assertEquals(
        PodTokenRead.Refresh("rt", client, scope = null, clientAssertion = assertion),
        read(form(*refresh, *named), authorization = null),
      )
      assertEquals(client, PodTokenMessages.delegatedClientId(named.toMap()["client_id"], assertion), "the budget's key")
    }
  }

  @Test
  fun `a client assertion beside Basic, or half of one, is refused on every grant`() {
    val assertion = unsignedJwt(subject = "did:web:console.example")
    val grants = listOf(
      arrayOf("grant_type" to "client_credentials"),
      arrayOf("grant_type" to "authorization_code", "code" to "c", "redirect_uri" to "https://console.example/cb"),
      arrayOf("grant_type" to "refresh_token", "refresh_token" to "rt"),
    )
    for (grant in grants) {
      fun code(vararg fields: Pair<String, String>, authorization: String? = null): OAuthErrorCode =
        refusal(read(form(*grant, *fields), authorization))

      assertEquals(
        OAuthErrorCode.INVALID_REQUEST,
        code("client_assertion_type" to JWT_BEARER, "client_assertion" to assertion, authorization = basic("svc%3Aa:s")),
      )
      assertEquals(OAuthErrorCode.INVALID_REQUEST, code("client_assertion" to assertion))
      assertEquals(OAuthErrorCode.INVALID_REQUEST, code("client_assertion_type" to JWT_BEARER))
      assertEquals(OAuthErrorCode.INVALID_CLIENT, code("client_assertion_type" to "urn:example:saml", "client_assertion" to assertion))
      assertEquals(OAuthErrorCode.INVALID_CLIENT, code("client_assertion_type" to JWT_BEARER, "client_assertion" to "not-a-jwt"))
    }
  }

  /** A JWT with [subject], signed with nothing: this layer reads its shape, never its signature. */
  private fun unsignedJwt(subject: String): String {
    fun part(json: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray())
    return "${part("""{"alg":"ES256","kid":"k"}""")}.${part("""{"iss":"$subject","sub":"$subject"}""")}.${part("sig")}"
  }

  @Test
  fun `a grant the SDK knows but the pod does not offer is unsupported, not malformed`() {
    // `password` without `username` would be `invalid_request` from the SDK's own parser.
    val read = read(form("grant_type" to "password"), authorization = null)

    assertEquals(OAuthErrorCode.UNSUPPORTED_GRANT_TYPE, ((read as PodTokenRead.Refused).result as PodTokenResult.Refused).code)
  }

  private companion object {
    const val JWT_BEARER = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer"
  }
}
