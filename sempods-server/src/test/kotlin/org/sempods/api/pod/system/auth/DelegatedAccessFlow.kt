package org.sempods.api.pod.system.auth

import com.google.inject.Inject
import org.sempods.SempodsModule
import org.sempods.auth.ConsentTransactionStore
import org.sempods.commons.json.JsonMappers
import org.sempods.commons.net.UrlUtil
import org.sempods.commons.okhttp.TestHttpClient
import org.sempods.commons.okhttp.TestHttpRequest
import org.sempods.commons.okhttp.TestHttpResponse
import org.sempods.pods.mongo.persist.PodDbo
import org.sempods.pods.mongo.persist.podId
import org.sempods.pods.oauth.PodConsentDecisionStore
import java.net.URI
import java.net.URLEncoder
import kotlin.test.assertEquals

/**
 * Delegated access as a browser and an app run it: an app acting for a person through
 * Authorization Code + PKCE, from registration to the token endpoint.
 *
 * A singleton like `SempodsTestFactory`, and it holds no state. The caller passes the session
 * cookie, usually `signIn(pod.name, webId).cookie`: a test that signs a person out needs the
 * cookie from before the sign-out, and a session cache here would hand it a different one.
 *
 * Two ways to answer the consent screen:
 *
 * | Way | Use it for |
 * |---|---|
 * | [authorize], [ConsentPage.of], [submit] | what the rendered page offers and posts, PKCE included |
 * | [consent], [connect] | a post with no page rendered first, such as a sign-out after the session ended |
 *
 * [consent] posts the form an older node renders: an unbound token beside the request fields. The
 * server accepts that until #341 (`ConsentTransactionStore`, rollout), and so does this.
 *
 * Every authorization carries [CODE_CHALLENGE], and every exchange [CODE_VERIFIER] unless the test
 * leaves it out. A `did:web:` client may leave PKCE out; the server ignores a verifier sent for a
 * code without a challenge.
 */
internal class DelegatedAccessFlow {

  @Inject
  private lateinit var http: TestHttpClient

  @Inject
  private lateinit var consentTransactionStore: ConsentTransactionStore

  @Inject
  private lateinit var consentDecisionStore: PodConsentDecisionStore

  /** A client acting for a person: a `did:web:` identity, or a `dyn:` one from [register]. */
  class App(val clientId: String, val redirectUri: String)

  /** A token endpoint answer. [refreshToken] fails where there is none; read [json] for that case. */
  class Tokens(val json: Map<String, Any?>) {
    val accessToken: String get() = json["access_token"] as String
    val refreshToken: String get() = checkNotNull(json["refresh_token"] as String?) { "no refresh token: $json" }

    /** The grants the answer reports in `authorization_details`, or `null` where it has no such member. */
    val grants: Set<String>?
      get() = (json["authorization_details"] as List<*>?)?.flatMap { entry ->
        val detail = entry as Map<*, *>
        assertEquals(setOf("type", "identifier", "actions"), detail.keys)
        assertEquals(PodAuthorizationDetailsMessages.TYPE, detail["type"])
        (detail["actions"] as List<*>).map { "${detail["identifier"]}#$it" }
      }?.toSet()

    companion object {
      @Suppress("UNCHECKED_CAST")
      fun of(response: TestHttpResponse): Tokens =
        Tokens(JsonMappers.default().readValue(response.responseBody, Map::class.java) as Map<String, Any?>)
    }
  }

  /**
   * The consent form as the server rendered it, read the way a browser reads it.
   *
   * The inputs of the page's `<template>` are left out: the script clones them for a new context,
   * and until then they are not part of the form.
   *
   * @property action where the form posts.
   * @property hidden every hidden field, by name.
   * @property offered every grant a `scope` control can post: the value of each checkbox, and each
   *   grant an option of a choice of data access names, one value naming two where it posts both.
   * @property ticked those of [offered] rendered ticked or selected.
   * @property durableTicked whether the lifetime control is rendered ticked; `false` where there is none.
   */
  class ConsentPage private constructor(
    val action: String,
    val hidden: Map<String, String>,
    val offered: Set<String>,
    val ticked: Set<String>,
    val durableTicked: Boolean,
    private val form: String,
  ) {

    /** Whether the form holds an element with this `id`, such as `disconnectBtn` or `durableToggle`. */
    fun has(id: String): Boolean = Regex("""\sid="${Regex.escape(id)}"""").containsMatchIn(form)

    companion object {
      /** @param formId `consentForm` for delegated access, `serviceConsentForm` for a service consent. */
      fun of(response: TestHttpResponse, formId: String = "consentForm"): ConsentPage {
        assertEquals(200, response.statusCode, "no consent page: ${response.getHeader("Location")} ${response.responseBody}")
        val form = checkNotNull(Regex("""<form\b[^>]*\sid="$formId".*?</form>""", RegexOption.DOT_MATCHES_ALL).find(response.responseBody)) {
          "no consent form: ${response.responseBody}"
        }.value.replace(Regex("<template.*?</template>", RegexOption.DOT_MATCHES_ALL), "")
        val action = unescape(checkNotNull(Regex("""<form[^>]*\saction="([^"]*)"""").find(form)).groupValues[1])
        val inputs = Regex("<input\\b[^>]*>").findAll(form).map { it.value }.toList()
        val hidden = inputs.filter { attribute(it, "type") == "hidden" }
          .associate { checkNotNull(attribute(it, "name")) to attribute(it, "value").orEmpty() }
        val scopes = inputs.filter { attribute(it, "type") == "checkbox" && attribute(it, "name") == "scope" }
        // A choice posts its selected option's value, which names one grant or two.
        val options = Regex("""(<select\b[^>]*>)(.*?)</select>""", RegexOption.DOT_MATCHES_ALL).findAll(form)
          .filter { attribute(it.groupValues[1], "name") == "scope" }
          .flatMap { select -> Regex("<option\\b[^>]*>").findAll(select.groupValues[2]).map { it.value } }
          .toList()
        fun grants(tag: String): List<String> = attribute(tag, "value").orEmpty().split(' ').filter { it.isNotBlank() }
        val durable = inputs.singleOrNull { attribute(it, "id") == "durableToggle" }
        return ConsentPage(
          action = action,
          hidden = hidden,
          offered = (scopes + options).flatMap(::grants).toSet(),
          ticked = (scopes.filter { isChecked(it) } + options.filter { isSelected(it) }).flatMap(::grants).toSet(),
          durableTicked = durable != null && isChecked(durable),
          form = form,
        )
      }

      private fun attribute(tag: String, name: String): String? =
        Regex("""\s$name="([^"]*)"""").find(tag)?.groupValues?.get(1)?.let(::unescape)

      private fun isChecked(tag: String): Boolean = Regex("""\schecked\b""").containsMatchIn(tag)

      private fun isSelected(tag: String): Boolean = Regex("""\sselected\b""").containsMatchIn(tag)

      /** `escapeHtml`'s five entities undone, as a browser does before it submits a value. */
      private fun unescape(value: String): String =
        value.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'").replace("&amp;", "&")
    }
  }

  /** Registers a public client over RFC 7591 and answers its `dyn:` identity. */
  fun register(pod: PodDbo, redirectUri: String = "http://localhost:5173/callback"): App {
    val response = http.preparePost("${podBase(pod)}/_system/auth/register")
      .addHeader("Content-Type", "application/json")
      .setBody("""{"redirect_uris":["$redirectUri"],"client_name":"Delegated App"}""")
      .execute()
    assertEquals(201, response.statusCode, response.responseBody)
    val clientId = JsonMappers.default().readValue(response.responseBody, Map::class.java)["client_id"] as String
    return App(clientId, redirectUri)
  }

  /** The app's initial `GET /authorize` with the S256 challenge, before the browser supplies a session. */
  fun authorizationRequest(pod: PodDbo, app: App, state: String): TestHttpRequest =
    http.prepareGet("${podBase(pod)}/_system/auth/authorize")
      .addQueryParam("response_type", "code")
      .addQueryParam("client_id", app.clientId)
      .addQueryParam("redirect_uri", app.redirectUri)
      .addQueryParam("state", state)
      .addQueryParam("code_challenge", CODE_CHALLENGE)
      .addQueryParam("code_challenge_method", "S256")

  /**
   * `GET /authorize` for [app] in the browser holding [cookie], with the S256 challenge. Redirects are not followed.
   *
   * @param details the request's `authorization_details`, usually from [detailsOf].
   */
  fun authorize(
    pod: PodDbo,
    app: App,
    cookie: String,
    scope: String? = null,
    prompt: String? = null,
    state: String = "delegated",
    details: String? = null,
    language: String? = null,
  ): TestHttpResponse {
    val request = authorizationRequest(pod, app, state)
    scope?.let { request.addQueryParam("scope", it) }
    details?.let { request.addQueryParam("authorization_details", it) }
    language?.let { request.addHeader("Accept-Language", it) }
    prompt?.let { request.addQueryParam("prompt", it) }
    return request.addHeader("Cookie", cookie).setFollowRedirect(false).execute()
  }

  /**
   * Submits [page] the way a browser does: to its action, with every hidden field it rendered.
   *
   * @param scopes the grants to post as `scope`, ticked or chosen. Each must be one the page offers.
   * @param newContexts the contexts added with the page's "Create Context" control, by relative path,
   *   each with the permissions left ticked. The page must offer the control.
   * @param action the button pressed: `null` for Authorize, or `cancel`, `disconnect` or `signout`.
   *   The page must render that button.
   * @param extra fields posted beside the rest and checked against nothing: what a browser would not
   *   send, for a test of what the server refuses.
   */
  fun submit(
    page: ConsentPage,
    cookie: String,
    scopes: Set<String> = page.ticked,
    newContexts: Map<String, Set<String>> = emptyMap(),
    durable: Boolean = page.durableTicked,
    action: String? = null,
    extra: List<Pair<String, String>> = emptyList(),
    approveManagement: Boolean = false,
  ): TestHttpResponse {
    require(page.offered.containsAll(scopes)) { "the page does not offer ${scopes - page.offered}" }
    require(newContexts.isEmpty() || page.has("newContextInput")) { "the page offers no context creation" }
    require(!durable || page.has("durableToggle")) { "the page offers no lifetime control" }
    action?.let { require(page.has(BUTTONS.getValue(it))) { "the page renders no $it button" } }
    require(!approveManagement || page.has("approvalToggle"))
    val fields = page.hidden.toList() +
      listOfNotNull(if (approveManagement) "approval" to "manage" else null) +
      scopes.map { "scope" to it } +
      newContexts.flatMap { (path, permissions) ->
        listOf("new_context" to path) + permissions.map { "new_context_scope" to "$path#$it" }
      } +
      listOfNotNull(
        if (page.has("durableToggle")) "durable" to (if (durable) "1" else "0") else null,
        action?.let { "action" to it },
      ) +
      extra
    return http.preparePost(page.action)
      .addHeader("Content-Type", "application/x-www-form-urlencoded")
      .addHeader("Cookie", cookie)
      .setBody(fields.joinToString("&") { (name, value) -> "$name=${enc(value)}" })
      .setFollowRedirect(false).execute()
  }

  /**
   * The form token a page an older node rendered for [app] right now would carry: bound to the
   * consent standing now and to the count of endings it stands under, and to no request or rows.
   */
  @Suppress("DEPRECATION")
  fun formToken(pod: PodDbo, webId: String, app: App): String {
    val standing = consentDecisionStore.find(pod.podId(), app.clientId, listOf(webId))
    return consentTransactionStore.issue(pod.name, webId, standing?.generation, emptySet(), standing?.disconnects ?: 0L)
  }

  /**
   * Posts the consent form without rendering it first. Without [action] it ticks `public-read`
   * alone, which every pod from `SempodsTestFactory.newPod` offers.
   */
  fun consent(
    pod: PodDbo,
    webId: String,
    app: App,
    cookie: String,
    state: String,
    durable: Boolean = false,
    action: String? = null,
    csrf: String? = formToken(pod, webId, app),
  ): TestHttpResponse =
    http.preparePost("${podBase(pod)}/_system/auth/authorize/consent")
      .addHeader("Content-Type", "application/x-www-form-urlencoded")
      .addHeader("Cookie", cookie)
      .setBody(
        "client_id=${enc(app.clientId)}&redirect_uri=${enc(app.redirectUri)}&state=$state" +
          "&code_challenge=$CODE_CHALLENGE&code_challenge_method=S256" +
          (csrf?.let { "&csrf=${enc(it)}" } ?: "") +
          (action?.let { "&action=$it" } ?: "&scope=public-read") +
          (if (durable) "&durable=1" else ""),
      )
      .setFollowRedirect(false).execute()

  /** [consent], then the exchange: an app connected the way a browser connects it. */
  fun connect(pod: PodDbo, webId: String, app: App, cookie: String, durable: Boolean = false): Tokens {
    val exchanged = exchangeCode(pod, app, codeFrom(consent(pod, webId, app, cookie, state = "connect", durable = durable)))
    assertEquals(200, exchanged.statusCode, exchanged.responseBody)
    return Tokens.of(exchanged)
  }

  /** The authorization code in a redirect's `Location`. */
  fun codeFrom(response: TestHttpResponse): String {
    val location = checkNotNull(response.getHeader("Location")) { "no redirect: ${response.statusCode} ${response.responseBody}" }
    return Regex("[?&]code=([^&]+)").find(location)?.groupValues?.get(1) ?: error("no code in $location")
  }

  /** The query of a redirect's `Location`, decoded. */
  fun query(response: TestHttpResponse): Map<String, String> {
    val location = checkNotNull(response.getHeader("Location")) { "no redirect: ${response.statusCode} ${response.responseBody}" }
    return UrlUtil.queryParams(URI(location).rawQuery)
  }

  /**
   * The `authorization_code` exchange. A `null` [verifier] leaves `code_verifier` out.
   *
   * @param assertion the client assertion the app authenticates with, or `null` for a public client.
   * @param clientId the form's `client_id`; `null` leaves it out, as an assertion allows.
   */
  fun exchangeCode(
    pod: PodDbo,
    app: App,
    code: String,
    verifier: String? = CODE_VERIFIER,
    details: String? = null,
    assertion: String? = null,
    clientId: String? = app.clientId,
  ): TestHttpResponse = postForm(
    "${podBase(pod)}/_system/auth/token",
    "grant_type=authorization_code&code=${enc(code)}&redirect_uri=${enc(app.redirectUri)}" +
      (verifier?.let { "&code_verifier=${enc(it)}" } ?: "") +
      (details?.let { "&authorization_details=${enc(it)}" } ?: "") +
      client(clientId, assertion),
  )

  /** The `refresh_token` grant; [assertion] and [clientId] as in [exchangeCode]. */
  fun refresh(
    pod: PodDbo,
    app: App,
    refreshToken: String,
    scope: String? = null,
    details: String? = null,
    assertion: String? = null,
    clientId: String? = app.clientId,
  ): TestHttpResponse = postForm(
    "${podBase(pod)}/_system/auth/token",
    "grant_type=refresh_token&refresh_token=${enc(refreshToken)}" +
      (scope?.let { "&scope=${enc(it)}" } ?: "") +
      (details?.let { "&authorization_details=${enc(it)}" } ?: "") +
      client(clientId, assertion),
  )

  private fun client(clientId: String?, assertion: String?): String =
    (clientId?.let { "&client_id=${enc(it)}" } ?: "") +
      (assertion?.let { "&client_assertion_type=${enc(JWT_BEARER)}&client_assertion=${enc(it)}" } ?: "")

  private fun postForm(url: String, body: String): TestHttpResponse =
    http.preparePost(url)
      .addHeader("Content-Type", "application/x-www-form-urlencoded")
      .setBody(body)
      .execute()

  /** The pod `P` — its OAuth issuer, and the `iss` of every redirect its authorization endpoint sends. */
  fun podBase(pod: PodDbo) = "${SempodsModule.config.apiBaseUrl}${pod.name}"

  private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

  companion object {
    /** The PKCE pair from RFC 7636 appendix B. */
    const val CODE_VERIFIER = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
    const val CODE_CHALLENGE = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"

    private const val JWT_BEARER = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer"

    /** The `authorization_details` asking for [grants]: one object for each anchor. */
    fun detailsOf(grants: Iterable<String>): String = JsonMappers.default().writeValueAsString(
      grants.groupBy({ it.substringBefore('#') }, { it.substringAfter('#') }).map { (anchor, actions) ->
        linkedMapOf("type" to PodAuthorizationDetailsMessages.TYPE, "identifier" to anchor, "actions" to actions)
      },
    )

    fun detailsOf(vararg grants: String): String = detailsOf(grants.asList())

    private val BUTTONS = mapOf(
      "cancel" to "cancelBtn", "disconnect" to "disconnectBtn", "signout" to "signOutBtn", "remove" to "removeBtn",
    )
  }
}
