package org.sempods.pods.grants

import java.net.URI

/**
 * OAuth scope literal that requests read-only access to whatever the pod currently exposes as
 * public (`PodFacade.getPublicContexts`). Top-level and in this package because it is read on the
 * authorization path — [GrantStorePodAuthorizer] unions the public contexts in only when a token
 * carries it — and written on the consent path in `PodAuthEndpoint`; neither side owns it.
 *
 * See `SPS-GRANT-020` (sempods-spec).
 */
const val PUBLIC_READ_SCOPE = "public-read"

/**
 * OAuth scope literal by which a client says it needs a durable connection — a sempods extension
 * and not the OIDC scope of the same name: it is requested bare, without `openid`, and this pod
 * issues no `id_token`. Top-level for the same reason as [PUBLIC_READ_SCOPE]: the validator
 * classifies it, `PodOAuthMetadataEndpoint` advertises it, and neither owns it.
 */
const val OFFLINE_ACCESS_SCOPE = "offline_access"

/**
 * OAuth scope literal for the owner's authority over this pod's service clients: registering them
 * and deciding what each reaches, and so, through their secrets, the person's data. What it allows
 * is `sempods-server/docs/auth/oauth.md` §"Managing service clients".
 *
 * Top-level for the same reason as [PUBLIC_READ_SCOPE]: the validator classifies it, the consent
 * screen offers it, [GrantStorePodAuthorizer] refuses context permissions to a token carrying it,
 * and no one of them owns it. The first of [PodScopeValidator.privilegedFeatureScopes], where the
 * rules that follow from being one live.
 */
const val SERVICE_CLIENTS_MANAGE_SCOPE = "service-clients:manage"

/**
 * OAuth scope literal by which a program asks to create, replace and delete any context on this
 * pod — the owner's own authority over the registry (`SPS-CTX-019`), handed to one program for one
 * hour.
 *
 * Without it a bearer is an application whatever its `sub` names, and creates, replaces or deletes
 * only what a `manage**` grant reaches (`SPS-GRANT-011`, `SPS-GRANT-013`). An app the owner approved for one
 * context must not delete the rest of the pod because the person behind its token owns it. The
 * second of [PodScopeValidator.privilegedFeatureScopes]; it reaches no data.
 */
const val CONTEXTS_MANAGE_SCOPE = "contexts:manage"

/**
 * OAuth scope literal for the owner's authority over the grants on each context: listing the people,
 * apps and services that hold grants there, withdrawing a direct one, and setting what a person
 * holds there. It reads no data itself, but it can give a person access to the owner's data. The
 * third of [PodScopeValidator.privilegedFeatureScopes].
 *
 * Granted only as part of a service client's lasting management authority
 * ([PodScopeValidator.serviceManagementScopes]). An authorization request may not ask for it
 * ([PodScopeValidator.requestablePrivilegedScopes]): no consent screen offers it on its own. The
 * routes are `sempods-server/docs/auth/service-clients.md` §"Managing grants".
 */
const val GRANTS_MANAGE_SCOPE = "grants:manage"

/**
 * Whether this bearer carries an authority granted for one named operation.
 *
 * The routes that ask resolve no context — the gate that asks only for an app, the registration
 * profile check, and the MCP call that ends what a client holds. An empty sandbox answers none of
 * them, because none of them looks at one — so what such a token may do is the scope it carries,
 * and the question has one owner here.
 *
 * See [PodScopeValidator.privilegedFeatureScopes].
 */
val SempodsCredentials.carriesPrivilegedFeature: Boolean
  get() = oauthScopes.any { it in PodScopeValidator.privilegedFeatureScopes }

class PodScopeValidator {

  fun validate(scope: String, podBaseUrl: String): ScopeValidationResult {
    val normalized = scope.trim()
    if (normalized.isBlank()) {
      return ScopeValidationResult.Invalid("scope is blank")
    }

    if (normalized in oidcScopes) {
      return ScopeValidationResult.Oidc(normalized)
    }

    if (normalized in featureScopes) {
      return ScopeValidationResult.Feature(normalized)
    }

    val separatorIndex = normalized.lastIndexOf('#')
    if (separatorIndex <= 0 || separatorIndex == normalized.lastIndex) {
      return ScopeValidationResult.Invalid("scope must be '<context-uri>#<permission>'")
    }

    val contextUri = normalized.substring(0, separatorIndex)
    val permissionRaw = normalized.substring(separatorIndex + 1)
    val permission = ScopePermission.of(permissionRaw)
      ?: return ScopeValidationResult.Invalid("unsupported scope permission '$permissionRaw'")

    val context = try {
      URI(contextUri)
    } catch (_: Exception) {
      return ScopeValidationResult.Invalid("invalid context URI")
    }

    if (!context.isAbsolute) {
      return ScopeValidationResult.Invalid("context URI must be absolute")
    }

    val reach = GrantReach(podBaseUrl)
    if (!contextUri.startsWith(reach.podBase)) {
      return ScopeValidationResult.Invalid("context URI must be inside pod base '${reach.podBase}'")
    }
    // A subtree grant reaches every context below its anchor ([GrantReach]), so an ancestor of the
    // context namespace would reach every context on the pod. The namespace itself is the one anchor
    // above a context, and takes `read**` and `manage**` alone (`SPS-GRANT-005`): nothing writes a
    // whole pod by one grant. Everything above it — `{pod}/_system`, the pod — anchors nothing.
    //
    // Stated as "no ancestor of the namespace" rather than "must be under it": the second would
    // also retire the older context shapes `ContextPathRules` records, which is a different rule with
    // a different blast radius.
    if (contextUri == reach.namespace) {
      if (permission !in ScopePermission.onNamespace) {
        return ScopeValidationResult.Invalid(
          "the context namespace '${reach.namespace}' takes only " +
            ScopePermission.onNamespace.joinToString(" and ") { "'${it.value}'" },
        )
      }
    } else if (reach.isAtOrAboveNamespace(contextUri)) {
      return ScopeValidationResult.Invalid(
        "'$contextUri' is at or above the context namespace '${reach.namespace}', so it is not a context",
      )
    }

    return ScopeValidationResult.Context(
      raw = normalized,
      contextUri = contextUri,
      permission = permission,
    )
  }

  companion object {
    val oidcScopes: Set<String> = setOf("openid", OFFLINE_ACCESS_SCOPE)

    /**
     * The feature scopes an authorization holds only because this request asked for them.
     *
     * Five rules follow, and every site reads them from here instead of naming the literal again:
     * the consent screen offers such a scope only where the request names it and never pre-ticked;
     * the submission stores no grant for it; auto-grant cannot re-issue it; a rotation drops it;
     * and a token carrying one resolves no context permissions at all ([GrantStorePodAuthorizer]).
     * Together they keep such an authority inside the one authorization it was granted in.
     *
     * `public-read` stays outside this set. It is additive and unprivileged, and its stored grant
     * is what lets a reconnect skip the dialog.
     */
    val privilegedFeatureScopes: Set<String> =
      setOf(SERVICE_CLIENTS_MANAGE_SCOPE, CONTEXTS_MANAGE_SCOPE, GRANTS_MANAGE_SCOPE)

    /**
     * The privileged scopes an authorization request may ask for, each on a consent screen of its
     * own. [GRANTS_MANAGE_SCOPE] is not among them: it reaches a program only inside a service's
     * management authority, and `/authorize` refuses a request naming it. Each needs its module
     * installed besides (`org.sempods.pods.ServedModules`).
     */
    val requestablePrivilegedScopes: Set<String> = privilegedFeatureScopes - GRANTS_MANAGE_SCOPE

    /**
     * What a service client's lasting management authority covers: the scopes its
     * `client_credentials` token carries while the authority stands
     * ([org.sempods.pods.oauth.serviceclients.ServiceManagementAuthority]). Never
     * [SERVICE_CLIENTS_MANAGE_SCOPE], which can create a service that reaches data. A pod
     * advertises the part its modules serve as `sempods_service_management_scopes`, and offers none
     * without `:sempods-pod-management` (`org.sempods.pods.ServedModules`).
     *
     * [GRANTS_MANAGE_SCOPE] belongs here although it shares data: the owner's console exists to
     * manage who reaches what, so its one lasting authority both withdraws and sets a person's
     * grants (#424). It gives no app and no service anything, and setting needs the owner's approval
     * under the text that says so (`PrivilegedAuthorityRows.GRANTS_CONSENT`).
     */
    val serviceManagementScopes: Set<String> = setOf(CONTEXTS_MANAGE_SCOPE, GRANTS_MANAGE_SCOPE)

    /**
     * Stable, coarse feature/capability scopes that are NOT per-context grants and do not
     * follow the `<context-uri>#<permission>` grammar. `public-read` and the privileged ones today;
     * `ai` / `search` and similar capability gates may be added here. Keeping this an explicit
     * allow-list is what lets the validator tell a legitimate feature scope from a typo now that
     * access tokens carry only feature scopes (context permissions resolve server-side). See
     * sempods-spec `spec/core/grants.md` ("Why context permissions are resolved server-side").
     */
    val featureScopes: Set<String> = setOf(PUBLIC_READ_SCOPE) + privilegedFeatureScopes
  }
}

sealed interface ScopeValidationResult {
  data class Oidc(val scope: String) : ScopeValidationResult

  /** A recognized stable feature scope (see [PodScopeValidator.featureScopes]). */
  data class Feature(val scope: String) : ScopeValidationResult

  data class Context(
    val raw: String,
    val contextUri: String,
    val permission: ScopePermission,
  ) : ScopeValidationResult

  data class Invalid(val reason: String) : ScopeValidationResult
}

/**
 * The five permissions a grant names (`SPS-GRANT-006`), with the one action each allows and how far
 * it reaches (sempods-spec `spec/core/grants.md` §2). `**` is part of the permission, never a
 * wildcard. [GrantReach] is where the reach and the intersection are computed.
 *
 * None implies another: who reads and writes a context holds a grant for each. `manage**`
 * administers — the grants anchored within its reach, and creating and deleting contexts there —
 * and reads and writes nothing (`SPS-GRANT-009`). It has no form for one context alone.
 */
enum class ScopePermission(
  val value: String,
  /** Whether it reads the contexts it reaches. */
  val reads: Boolean,
  /** Whether it writes the contexts it reaches. */
  val writes: Boolean,
  /** Whether it administers the contexts it reaches. */
  val administers: Boolean,
  /** Whether it reaches the contexts below its anchor as well as the anchor. */
  val subtree: Boolean,
) {
  read("read", reads = true, writes = false, administers = false, subtree = false),
  readSubtree("read**", reads = true, writes = false, administers = false, subtree = true),
  write("write", reads = false, writes = true, administers = false, subtree = false),
  writeSubtree("write**", reads = false, writes = true, administers = false, subtree = true),
  manageSubtree("manage**", reads = false, writes = false, administers = true, subtree = true),
  ;

  /** Whether it reaches statements at all, to read or to write them. `manage**` does not. */
  val reachesData: Boolean get() = reads || writes

  companion object {
    /** What the context namespace itself takes, each reaching every context of the pod (`SPS-GRANT-005`). */
    val onNamespace: Set<ScopePermission> = setOf(readSubtree, manageSubtree)

    /** The permission [value] spells, or `null` where the grant grammar has no such permission. */
    fun of(value: String): ScopePermission? = entries.firstOrNull { it.value == value }

    /**
     * The permission [grant] names after its last `#`, or `null` where it names none, such as
     * `public-read`. Its context is not checked: what [PodScopeValidator] already accepted, such as
     * a resolved grant set, needs only the permission read back.
     */
    internal fun ofGrant(grant: String): ScopePermission? = of(grant.substringAfterLast('#', missingDelimiterValue = ""))

    /**
     * The permission allowing exactly what is asked for, or `null` where none does: each allows one
     * action, and administering always reaches the subtree.
     */
    fun of(reads: Boolean, writes: Boolean, administers: Boolean, subtree: Boolean): ScopePermission? =
      entries.firstOrNull {
        it.reads == reads && it.writes == writes && it.administers == administers && it.subtree == subtree
      }
  }
}
