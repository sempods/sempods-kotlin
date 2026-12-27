package org.sempods.management

import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Request
import org.sempods.client.SempodsExchange
import org.sempods.client.SempodsResponse
import org.sempods.client.SempodsSession
import java.io.IOException
import java.util.Base64

/**
 * The grants held on each context of a pod, the withdrawal of one direct grant, setting what a
 * person holds on one, and revoking an app entirely — what an owner console shows its owner. Only explicit grants are listed: a
 * public context is readable by anyone, and withdrawing grants leaves that as it is.
 * `sempods-server/docs/auth/service-clients.md` §"Managing grants" has the pod's side.
 *
 * **These routes are the sempods reference implementation's own, and stay so:** the specification
 * leaves an owner's grant management to implementations (sempods-spec#137). That is why this is a
 * module of its own rather than a group of `:sempods-client`, which speaks what any pod offers.
 *
 * Every call needs one of two bearers:
 *
 * | Bearer | Reaches |
 * |---|---|
 * | An application's, whose grants include `manage**` — `{pod}/_system/contexts#manage**`, which the owner can delegate as "every context", or `manage**` on a subtree — or a service's whose own grants include one | the grants anchored at or below that anchor. A service's [setPerson] answers `403` |
 * | A service's holding the pod's management authority, carrying `grants:manage` | every grant |
 *
 * An application's `manage**` holds as long as the person who delegated it still holds it: once the
 * owner no longer owns the pod, their console is answered `403`. A pod without these routes answers
 * [counts], [holders] and [setPerson] with `404`, and a withdrawal or a revocation with `false`.
 *
 * ```java
 * var grants = new SempodsPodGrants(new SempodsSession(pod, SempodsRequestAuth.bearer(token)), client);
 * SempodsContextHolders holders = grants.holders(contextIri).getBody();
 * for (SempodsGrantPerson person : holders.getPeople()) {
 *   if (person.getGrants().stream().anyMatch(SempodsReachingGrant::isDirect)) {
 *     grants.withdrawPerson(contextIri, person.getWebId());
 *   }
 * }
 * ```
 *
 * **Only a direct grant is withdrawn on a context.** One whose [SempodsReachingGrant.inheritedFrom]
 * names an ancestor is withdrawn there, and the pod answers `409` here. A withdrawal holds on the
 * holder's next request.
 *
 * **What is safe to send again:** every call. A withdrawal whose answer was lost answers, on the
 * resend, `false` where nothing is left, `409` where an inherited grant still reaches the context,
 * and [withdrawService] `412`, because the version moved. Read [holders] again before deciding.
 *
 * A refusal is a [SempodsStatusException] with the status, the headers and the pod's error document:
 *
 * | The pod answers | Means |
 * |---|---|
 * | `401` with `WWW-Authenticate: Bearer error="invalid_token"` | the token is unknown, expired or withdrawn |
 * | `400` | [setPerson]: the WebID is not an absolute `http` or `https` IRI, or it is the owner's; or the permissions are none this context takes, such as `write` on `{pod}/_system/contexts` |
 * | `403` with `error="insufficient_scope"` | no `manage**` of the token's reaches the context, or the person behind it no longer holds that `manage**`; [revokeApp], [revokeDelegation]: one of the app's grants, or its authority to manage the pod, lies outside the token's reach; [setPerson] by a service holding `manage**`; the service's authority ended with a change of owner, or [setPerson]: the owner approved the authority before it could share data, and approves it again at the service consent |
 * | `404` | [holders], [setPerson]: no such context, or a pod without these routes. A withdrawal or a revocation answers `false` instead |
 * | `409` | a withdrawal: the holder reaches the context only through an ancestor; the error document's `inherited_from` names it |
 * | `412` | [withdrawService]: the grants changed since [SempodsGrantService.grantsVersion]; read them again |
 * | `428` | [withdrawService] sent without a version; this client always sends one |
 */
class SempodsPodGrants(
  val session: SempodsSession,
  val calls: Call.Factory,
) {

  private val exchange = SempodsExchange(calls)

  /**
   * How many people, owner's apps and services hold grants reaching each registered context the
   * bearer manages, in one request. A service holding the management authority is not counted: its
   * tokens reach no data.
   */
  @Throws(IOException::class)
  fun counts(): SempodsResponse<List<SempodsContextHolderCounts>> = countsJson().map { GrantsJson.counts(it) }

  /** The same answer with the body as the text the server sent, malformed or not. */
  @Throws(IOException::class)
  fun countsJson(): SempodsResponse<String> = exchange.text(countsRequest(), *ANSWERS)

  /** Who holds grants reaching [contextIri], grouped by person, the owner's apps and services. */
  @Throws(IOException::class)
  fun holders(contextIri: String): SempodsResponse<SempodsContextHolders> = holdersJson(contextIri).map { GrantsJson.holders(it) }

  /** The same answer with the body as the text the server sent, malformed or not. */
  @Throws(IOException::class)
  fun holdersJson(contextIri: String): SempodsResponse<String> = exchange.text(holdersRequest(contextIri), *ANSWERS)

  /**
   * Makes [permissions] [webId]'s direct grants on [contextIri], and answers their entry as [holders]
   * lists it. A narrower set also ends what the apps acting for them no longer have behind them; a
   * wider one reaches no app until the person delegates it. A grant inherited from an ancestor's
   * subtree grant stays as it is. To withdraw them all, [withdrawPerson].
   *
   * No permission implies another: `WRITE` alone lets the person add, replace and delete, and read
   * nothing. To let them read and edit, name `READ` and `WRITE`.
   *
   * Sending it again sets the same grants. The pod checks no version here: two consoles setting the
   * same person's grants on the same context at the same moment can leave both sets, and the next
   * set replaces them.
   */
  @Throws(IOException::class)
  fun setPerson(contextIri: String, webId: String, permissions: Set<SempodsGrantPermission>): SempodsResponse<SempodsGrantPerson> {
    require(permissions.isNotEmpty()) { "Name at least one permission; withdrawPerson withdraws them all." }
    val body = permissions.sortedBy { it.ordinal }.joinToString(",", """{"permissions":[""", "]}") { "\"${it.value}\"" }
    val request = session.newRequest("PUT", GRANTS, segment(contextIri, "context"), PEOPLE, segment(webId, "WebID"))
      .header("Accept", APPLICATION_JSON)
      .put(body.toRequestBody(APPLICATION_JSON.toMediaType()))
      .build()
    return exchange.text(request, *ANSWERS).map { GrantsJson.person(it) }
  }

  /**
   * Withdraws [webId]'s direct grants on [contextIri], and with them the apps acting for that person
   * there. `true` for `204`, `false` for `404`: they hold nothing there to withdraw.
   */
  @Throws(IOException::class)
  fun withdrawPerson(contextIri: String, webId: String): Boolean =
    exchange.status(withdrawal(contextIri, PEOPLE, webId).build(), 204, 404) == 204

  /**
   * Withdraws what [webId] delegated to [clientId] on [contextIri]: one of the person's
   * [SempodsGrantPerson.delegations]. Their own grants and their other apps stay, and so does what
   * another person delegated to the same app. `true` for `204`, `false` for `404`. The owner's own
   * apps are [withdrawApp]'s. A pod before 0.4 has no such route and answers `false` too, with the
   * delegation in place: [holders] still lists it.
   */
  @Throws(IOException::class)
  fun withdrawDelegation(contextIri: String, webId: String, clientId: String): Boolean =
    deleted(segment(contextIri, "context"), PEOPLE, segment(webId, "WebID"), APPS, segment(clientId, "client ID"))

  /**
   * Withdraws what the owner delegated to [clientId] on [contextIri]. `true` for `204`, `false` for
   * `404`. The owner's console withdraws its own delegation this way, on the context its `manage**` is
   * anchored at; a console another person delegated to, with [withdrawDelegation].
   */
  @Throws(IOException::class)
  fun withdrawApp(contextIri: String, clientId: String): Boolean =
    exchange.status(withdrawal(contextIri, APPS, clientId).build(), 204, 404) == 204

  /**
   * Revokes the owner's app [clientId] entirely: what the owner delegated to it on every context, its
   * refresh tokens, and the consent that stood. The app's next request reaches none of those grants,
   * though an access token carrying `public-read` still reads the public contexts until it expires.
   * Its refresh token is answered `invalid_grant`, and it asks for consent again to come back. What
   * another person delegated to the same app stays. `true` for `204`, `false` for `404`: nothing to
   * revoke within the token's reach, or a pod without this route, which still lists the app in
   * [holders].
   *
   * The token's `manage**` must reach every grant the app holds. Refresh tokens and a feature scope
   * such as `public-read` belong to no context and end with those grants. An app holding an authority
   * to manage the pod, or nothing anchored at a context, takes `manage**` on every context. A token
   * reaching some of that but not all is refused with a [SempodsStatusException] carrying `403`:
   * [withdrawApp] on each context within its reach withdraws the grants there, and only `manage**` on
   * every context ends the authority.
   */
  @Throws(IOException::class)
  fun revokeApp(clientId: String): Boolean = deleted(APPS, segment(clientId, "client ID"))

  /**
   * Revokes the app [clientId] entirely for [webId], as [revokeApp] does for the owner's: every one
   * of the person's [SempodsGrantPerson.delegations] to it, on every context. Their own grants and
   * their other apps stay. `true` for `204`, `false` for `404`, also for the owner's WebID: the
   * owner's apps are [revokeApp]'s. The token's reach is [revokeApp]'s too; a narrower one withdraws
   * on each context with [withdrawDelegation].
   */
  @Throws(IOException::class)
  fun revokeDelegation(webId: String, clientId: String): Boolean =
    deleted(PEOPLE, segment(webId, "WebID"), APPS, segment(clientId, "client ID"))

  /**
   * Withdraws [clientId]'s direct grants on [contextIri], keeping its others — only if its grants are
   * still at [grantsVersion], the [SempodsGrantService.grantsVersion] of a read: otherwise `412`.
   * `true` for `204`, `false` for `404`.
   */
  @Throws(IOException::class)
  fun withdrawService(contextIri: String, clientId: String, grantsVersion: Long): Boolean {
    require(grantsVersion >= 0) { "A grants version is not negative." }
    val request = withdrawal(contextIri, SERVICES, clientId).header("If-Match", "\"$grantsVersion\"").build()
    return exchange.status(request, 204, 404) == 204
  }

  private fun countsRequest(): Request = session.newRequest("GET", GRANTS).header("Accept", APPLICATION_JSON).build()

  private fun holdersRequest(contextIri: String): Request =
    session.newRequest("GET", GRANTS, segment(contextIri, "context")).header("Accept", APPLICATION_JSON).build()

  /** `DELETE` on the grants below [segments]: `true` for `204`, `false` for `404`. */
  private fun deleted(vararg segments: String): Boolean = exchange.status(
    session.newRequest("DELETE", GRANTS, *segments).header("Accept", APPLICATION_JSON).build(),
    204,
    404,
  ) == 204

  private fun withdrawal(contextIri: String, group: String, holder: String): Request.Builder =
    session.newRequest("DELETE", GRANTS, segment(contextIri, "context"), group, segment(holder, "holder"))
      .header("Accept", APPLICATION_JSON)

  private companion object {

    const val GRANTS = "_system/auth/grants"

    const val PEOPLE = "people"

    const val APPS = "apps"

    const val SERVICES = "services"

    const val APPLICATION_JSON = "application/json"

    val ANSWERS = (200..299).toList().toIntArray()

    /** base64url without padding over the UTF-8 bytes (RFC 4648 §5), as `_system/resources` addresses an IRI. */
    fun segment(value: String, role: String): String {
      require(value.isNotBlank()) { "A $role must not be blank." }
      return Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(Charsets.UTF_8))
    }
  }
}
