package org.sempods.api.pod.system.auth

import com.nimbusds.oauth2.sdk.ErrorObject
import com.nimbusds.oauth2.sdk.ParseException
import com.nimbusds.oauth2.sdk.id.Identifier
import com.nimbusds.oauth2.sdk.rar.Action
import com.nimbusds.oauth2.sdk.rar.AuthorizationDetail
import com.nimbusds.oauth2.sdk.rar.AuthorizationType
import org.sempods.pods.contexts.ContextPathRules
import org.sempods.pods.grants.GrantReach
import org.sempods.pods.grants.ScopePermission
import org.sempods.pods.oauth.flows.PodAuthorizationDetails
import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.json.JsonMapper

/**
 * `authorization_details` (RFC 9396) of the one type this pod knows, read into the grants it names
 * and written from the grants an app holds (`SPS-AUTH-075`, `SPS-AUTH-083`):
 *
 * ```json
 * [{"type": "https://schema.sempods.org/authorization/context-access",
 *   "identifier": "https://example.org/alice/_system/contexts/notes",
 *   "actions": ["read"]}]
 * ```
 *
 * is `https://example.org/alice/_system/contexts/notes#read`.
 *
 * The SDK reads the JSON and the `type`. It leaves out what it does not understand, an `actions`
 * that is no array say, and keeps the last of two equal fields. So the shape of an object is checked
 * here on top.
 */
internal object PodAuthorizationDetailsMessages {

  /** What `authorization_details_types_supported` lists (`SPS-AUTH-074`). */
  const val TYPE = "https://schema.sempods.org/authorization/context-access"

  /**
   * @param value the parameter as decoded from the query or form; `null` or blank where the request
   *   sent none.
   * @param podBaseUrl ends in `/`.
   * @param emptyAllowed whether `[]` is a statement: none at the authorization endpoint, where it asks
   *   for nothing, and one at the token endpoint, where an app can hold no grant.
   */
  fun read(value: String?, podBaseUrl: String, emptyAllowed: Boolean = false): PodAuthorizationDetails? {
    if (value.isNullOrBlank()) return null
    val details = try {
      AuthorizationDetail.parseList(value).also {
        // The SDK passes over a `null` between the objects.
        if (it.size != STRICT_JSON.readTree(value).size()) return malformed("an entry is not an object")
      }
    } catch (e: ParseException) {
      return malformed(e.message ?: "not a JSON array of objects")
    } catch (_: JacksonException) {
      return malformed("not valid JSON, or an object names a field twice")
    }
    if (details.isEmpty() && !emptyAllowed) return malformed("the array has no object")
    val grants = linkedSetOf<String>()
    details.forEach { detail ->
      when (val read = grantsOf(detail, podBaseUrl)) {
        is PodAuthorizationDetails.Malformed -> return read
        is PodAuthorizationDetails.Requested -> grants += read.grants
      }
    }
    return PodAuthorizationDetails.Requested(grants)
  }

  /** One object per anchor, ordered by it. [grants] are context grants as the store holds them. */
  fun write(grants: Set<String>): List<AuthorizationDetail> =
    grants.groupBy({ it.substringBeforeLast('#') }, { it.substringAfterLast('#') }).toSortedMap().map { (anchor, actions) ->
      AuthorizationDetail.Builder(AuthorizationType(TYPE))
        .identifier(Identifier(anchor))
        .actions(ScopePermission.entries.map { it.value }.filter(actions::contains).map(::Action))
        .build()
    }

  private fun grantsOf(detail: AuthorizationDetail, podBaseUrl: String): PodAuthorizationDetails {
    if (detail.type.value != TYPE) return malformed("the only supported type is $TYPE")
    val fields = detail.toJSONObject()
    if (fields.keys != FIELDS) return malformed("an object has exactly the fields ${FIELDS.joinToString(", ")}")

    val anchor = fields["identifier"] as? String
    val onNamespace = anchor == GrantReach(podBaseUrl).namespace
    if (anchor == null || !(onNamespace || ContextPathRules.isContextOf(podBaseUrl, anchor))) {
      return malformed("identifier must be the IRI of a context of this pod, or of its context namespace")
    }

    val actions = fields["actions"] as? List<*>
    val permissions = actions?.map { (it as? String)?.let(ScopePermission::of) }
    if (permissions.isNullOrEmpty() || null in permissions) {
      return malformed("actions must be a nonempty array of ${ScopePermission.entries.joinToString(", ") { it.value }}")
    }
    if (permissions.toSet().size != permissions.size) return malformed("actions names a permission twice")
    if (onNamespace && !ScopePermission.onNamespace.containsAll(permissions)) {
      return malformed("the context namespace takes only ${ScopePermission.onNamespace.joinToString(" and ") { it.value }}")
    }
    return PodAuthorizationDetails.Requested(permissions.mapTo(linkedSetOf()) { GrantReach.grant(anchor, checkNotNull(it)).raw })
  }

  /** Held to RFC 6749 §4.1.2.1's character set: the sentence can be the SDK's, quoting the request. */
  private fun malformed(description: String): PodAuthorizationDetails.Malformed =
    PodAuthorizationDetails.Malformed(ErrorObject.removeIllegalChars("authorization_details: $description"))

  private val FIELDS = setOf("type", "identifier", "actions")

  private val STRICT_JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()
}
