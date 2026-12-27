package org.sempods.pods.grants

import com.google.inject.Inject
import org.bson.types.ObjectId
import org.sempods.auth.core.DidWeb
import org.sempods.pods.contexts.persist.PodContextsDao
import org.sempods.pods.grants.persist.PodGrantsDao
import org.sempods.pods.oauth.spi.PodAccessToken
import org.sempods.pods.oauth.serviceclients.persist.PodServiceClientDao
import java.net.URI

/**
 * Single source of truth for what a caller's grants let it do on which context, by the reach and
 * permission rules of sempods-spec `spec/core/grants.md` §2 and §3 ([GrantReach]).
 *
 * The read path ([resolve], called from [GrantStorePodAuthorizer]), the write path
 * ([writesContext], from `PodContextWriteAuthorizer`) and the catalogue
 * ([describeEffectivePermissions]) ask here; administration asks [PodManageReach], over the grants
 * [parse] validates and the same [GrantReach]. A subtree
 * grant (`read**`, `write**`, `manage**`) is expanded live over the registered contexts below its
 * anchor, so a context registered after the grant is reached on the next request.
 *
 * Each permission allows one action (`SPS-GRANT-009`): a context only `write` reaches is writable and
 * not readable, and one only `manage**` reaches is manageable alone.
 *
 * Routing through [PodScopeValidator] rather than raw string operations is load-bearing: a subtree
 * anchor at or above the context namespace would reach every context of the pod. The validator
 * refuses all of those except `read**` and `manage**` on the namespace itself. It sits on the
 * read path as well, so a wildcard or a spelling the grammar no longer has, such as `manage`, is
 * filtered out on the way back in, not merely refused at registration.
 *
 * TODO: the `scopes` naming here predates the token slimming — `effectiveScopes` /
 *   `rawContextScopes` hold *grant strings* (`<context>#<permission>`), which are server-side
 *   policy and never travel in a token, unlike the OAuth feature scopes they sit next to. Rename
 *   when touching this class; sempods-spec `spec/core/grants.md` §"Terminology" has the split.
 */
class PodContextPermissionResolver @Inject constructor(
  private val podContextsDao: PodContextsDao,
  private val podGrantsDao: PodGrantsDao,
  private val podServiceClientDao: PodServiceClientDao,
  private val podScopeValidator: PodScopeValidator,
) {

  /**
   * What [token]'s recipient holds on [podId], resolved from the grant store with one read. Slim
   * access tokens carry no context grants; this is the request-time source of truth, so a grant
   * revoked or cascaded away takes effect on the next request.
   *
   * The token's grant type names the recipient ([GrantRecipient]), never its `client_id` alone:
   * - **A Client Credentials token** is a service client acting as itself, and reads the grants on
   *   the registration it was issued for (`PodServiceClientDao`), and on no other made since under
   *   its `client_id`.
   *   A single-document write replaces them, so a request sees one version of them or the next.
   * - **Any other token** is an app acting for its `sub`, and reads `PodGrantsDao` under
   *   `(pod, client_id, sub)`. A request overlapping a replace there can see part of either
   *   selection (`PodGrantsDao.replaceGrants`).
   *
   * The delegation half resolves the *app-delegation* level only. The user level
   * (`PodWebIdGrantsDao`, owner-granted WebID→context access) is applied once at consent time and
   * is deliberately not re-intersected here — a request carries a single identity URI (`sub`), so
   * an intersection would drop grants made under an equivalent one, and it would add a second
   * grant-store round-trip to every authenticated request. Owner-level revocation cascades into
   * this store instead; see [PodGrantsFacade].
   *
   * Reads the token's identity only. Its scopes are the authorizer's to sanitize.
   */
  internal fun resolve(
    podId: ObjectId,
    token: PodAccessToken,
    podBaseUrl: String,
  ): ResolvedContextAccess {
    val rawGrants = if (token.isServiceClient) {
      // The registration the token was issued for: one made again under the same `client_id` since
      // holds nothing of this token's. A token without the claim is from a server before it, and at
      // most a service token's lifetime old — for a `svc:` or an operator's client. No such server
      // issued one for a `did:web` service, so one of those without the claim holds nothing.
      //
      // A registration holding the management authority resolves none either. Its tokens carry the
      // authority and reach no data (`GrantStorePodAuthorizer`), and one it obtained before the owner
      // granted it carries nothing: asking the registration ends that token's data access at once.
      podServiceClientDao.findByClientId(podId, token.clientId)
        ?.takeIf { row ->
          if (token.registrationId == null) !token.clientId.startsWith(DidWeb.PREFIX) else row.id?.toHexString() == token.registrationId
        }
        ?.takeIf { row -> row.managementGrantedBy == null }
        ?.scopes ?: emptySet()
    } else {
      podGrantsDao.fetchGrantStrings(podId, token.clientId, listOf(checkNotNull(token.sub)))
    }
    return resolveContextScopes(rawGrants, podId, podBaseUrl)
  }

  /**
   * Shared core: keep only valid context grant strings, expand the subtree grants over the registered
   * contexts, and derive the readable context URIs. [ResolvedContextAccess.rawContextScopes] are the
   * pre-expansion grants.
   */
  private fun resolveContextScopes(
    rawScopes: Set<String>,
    podId: ObjectId,
    podBaseUrl: String,
  ): ResolvedContextAccess {
    val grants = parse(rawScopes, podBaseUrl)
    val contextGrants = grants.mapTo(mutableSetOf()) { it.raw }
    val effectiveScopes = expandSubtrees(contextGrants, podId, podBaseUrl)
    // The namespace anchors `read**` and is no context itself; what it reaches is expanded beside it.
    val namespace = GrantReach(podBaseUrl).namespace
    val contexts = parse(effectiveScopes, podBaseUrl)
      .filter { it.permission.reads && it.contextUri != namespace }
      .mapTo(mutableSetOf()) { URI(it.contextUri) }
    return ResolvedContextAccess(
      rawContextScopes = contextGrants,
      effectiveScopes = effectiveScopes,
      contexts = contexts,
    )
  }

  /**
   * [scopes] with one grant per registered context a subtree grant among them reaches: `<C>#read`
   * where it reads, `<C>#write` where it writes, `<C>#manage**` where it administers. Only
   * contexts in [PodContextsDao] are expanded, so a context registered after a grant is reached on
   * the next request, and an unregistered prefix-match stays out.
   *
   * Returns [scopes] unchanged when none of them reaches a subtree, so a caller holding only plain
   * grants, and a public-read session, skips the registry read.
   */
  internal fun expandSubtrees(scopes: Set<String>, podId: ObjectId, podBaseUrl: String): Set<String> {
    val subtrees = parse(scopes, podBaseUrl).filter { it.permission.subtree }
    if (subtrees.isEmpty()) return scopes

    val reach = GrantReach(podBaseUrl)
    val synthesized = podContextsDao.fetchByPod(podId).flatMap { row ->
      subtrees.filter { reach.reaches(it, row.contextUri) }.flatMap { grant -> plainGrants(row.contextUri, grant.permission) }
    }
    return scopes + synthesized
  }

  /** The grants on [contextUri] itself that allow what [permission] allows there. */
  private fun plainGrants(contextUri: String, permission: ScopePermission): List<String> = buildList {
    if (permission.reads) add("$contextUri#${ScopePermission.read.value}")
    if (permission.writes) add("$contextUri#${ScopePermission.write.value}")
    if (permission.administers) add("$contextUri#${ScopePermission.manageSubtree.value}")
  }

  /**
   * Whether one of [scopes] writes [contextUri], registered or not (`SPS-GRANT-033`): `write` on it,
   * or `write**` on it or an ancestor by the slash-delimited rule.
   */
  fun writesContext(scopes: Set<String>, podBaseUrl: String, contextUri: URI): Boolean =
    reachedBy(scopes, podBaseUrl, contextUri) { it.writes }

  /**
   * The contexts the caller may write, ascending, from its subtree-expanded grants
   * (`credentials.oauthScopes`): each registered one a `write**` among them reaches is there by a
   * plain grant ([expandSubtrees]).
   */
  internal fun writableContexts(effectiveScopes: Set<String>, podBaseUrl: String): List<String> =
    parse(effectiveScopes, podBaseUrl)
      .filter { it.permission.writes && !it.permission.subtree }
      .map { it.contextUri }
      .distinct()
      .sorted()

  /**
   * Whether a grant among [scopes] that [allows] reaches [contextUri]. Validated one at a time and
   * stopped at the first: [scopes] carries a plain grant per context a subtree grant reaches.
   */
  private fun reachedBy(scopes: Set<String>, podBaseUrl: String, contextUri: URI, allows: (ScopePermission) -> Boolean): Boolean {
    val reach = GrantReach(podBaseUrl)
    return scopes.asSequence()
      .mapNotNull { podScopeValidator.validate(it, podBaseUrl) as? ScopeValidationResult.Context }
      .any { allows(it.permission) && reach.reaches(it, contextUri.toString()) }
  }

  /**
   * Build the display-oriented effective-permission view behind both `GET _system/contexts`
   * (REST) and the MCP `list_contexts` tool, so the two surfaces cannot drift.
   *
   * Inputs are passed as primitives rather than as a whole [SempodsCredentials], so a caller
   * holding only the three sets — the MCP listing does — needs no credentials object to ask:
   * - [effectiveScopes]: the caller's subtree-expanded grant set (`credentials.oauthScopes`).
   * - [rawScopes]: the grants before expansion (`credentials.oauthRawScopes`), used to tag a
   *   context's [ContextPermissionSource].
   * - [visibleContexts]: the caller's readable contexts (`credentials.restrictedContexts`); a
   *   visible context with no grant reaching it is a public read-only context.
   * - [registryContexts]: the registered contexts the caller may create and delete by the owner's
   *   `contexts:manage` authority ([ContextPermissionSource.OWNER]). That bearer is privileged and
   *   resolves no grants, so the two do not meet.
   * - [manages]: whether the caller's `manage**` still reaches a context ([ManageReach.covers]). A
   *   `manage**` among [effectiveScopes] that no longer stands is not reported: the catalogue shows
   *   what the grant routes and the context lifecycle answer.
   *
   * Readable, writable and manageable are reported independently (`SPS-CTX-034`), and a context any
   * of the three reaches is listed: one the caller only writes carries `write` alone.
   *
   * TODO: the primitives were not originally a choice. Until S1 this class could not name
   *   [SempodsCredentials] at all — it lived in `org.sempods.api`, and this package must not depend
   *   upwards. It lives here now, so whether the two call sites read better passing credentials is
   *   a decision worth taking once rather than per call site.
   */
  fun describeEffectivePermissions(
    effectiveScopes: Set<String>,
    rawScopes: Set<String>,
    visibleContexts: Set<URI>,
    podBaseUrl: String,
    registryContexts: Collection<String> = emptyList(),
    manages: (contextUri: String) -> Boolean = { true },
  ): EffectiveContextPermissions {
    // Without `read**` and `write**`: [effectiveScopes] carries a plain grant per registered context
    // one reaches ([expandSubtrees]), so their anchor counts where it is registered. `manage**` keeps
    // its spelling when expanded, and the context namespace, which no catalogue lists, is left out.
    val reach = GrantReach(podBaseUrl)
    val permissionsByContext: Map<String, Set<ScopePermission>> = parse(effectiveScopes, podBaseUrl)
      .filter { (!it.permission.subtree || it.permission.administers) && it.contextUri != reach.namespace }
      .filter { !it.permission.administers || manages(it.contextUri) }
      .groupBy({ it.contextUri }, { it.permission })
      .mapValues { (_, perms) -> perms.toSet() }

    val dataGrants = parse(rawScopes, podBaseUrl).filter { it.permission.reachesData }
    val visible = visibleContexts.map { it.toString() }.toSet()
    val registry = registryContexts.toSet()
    val writable = writableContexts(effectiveScopes, podBaseUrl)
    val manageable = permissionsByContext.filterValues { perms -> perms.any { it.administers } }.keys
    val byContext = (visible + writable + manageable + registry).sorted().associateWith { ctx ->
      val perms = permissionsByContext[ctx].orEmpty()
      val permissions = collapse(
        perms + listOfNotNull(
          ScopePermission.read.takeIf { ctx in visible },
          ScopePermission.manageSubtree.takeIf { ctx in registry },
        ),
      )
      val source = when {
        dataGrants.any { reach.reaches(it, ctx) } -> ContextPermissionSource.GRANT
        ctx in visible -> ContextPermissionSource.PUBLIC
        perms.any { it.administers } -> ContextPermissionSource.MANAGE
        else -> ContextPermissionSource.OWNER
      }
      ContextPermissionEntry(ctx, permissions, source)
    }
    return EffectiveContextPermissions(byContext = byContext, writableContexts = writable)
  }

  /**
   * What a holder can do with the permissions it holds on one context, as the catalogue reports it:
   * `read` where one reads, `write` where one writes, `manage` where one administers. These name the
   * action, not the grant: administering comes from `manage**`.
   */
  internal fun collapse(perms: Set<ScopePermission>): List<String> = buildList {
    if (perms.any { it.reads }) add("read")
    if (perms.any { it.writes }) add("write")
    if (perms.any { it.administers }) add("manage")
  }

  /** The context grants among [scopes], validated; everything else is dropped. */
  internal fun parse(scopes: Collection<String>, podBaseUrl: String): List<ScopeValidationResult.Context> =
    scopes.mapNotNull { podScopeValidator.validate(it, podBaseUrl) as? ScopeValidationResult.Context }
}

/** Where a context's effective permissions came from, surfaced as the listing `source`. */
enum class ContextPermissionSource(val value: String) {
  /** A grant reading or writing the context reaches it: on it, or `read**`/`write**` on an ancestor. */
  GRANT("grant"),

  /** Only a `manage**` grant reaches the context: manageable, with no data. */
  MANAGE("manage"),

  /** Visible because the context is public (no explicit grant). */
  PUBLIC("public"),

  /**
   * The owner's registry authority, `contexts:manage`: the context may be created and deleted, and
   * its data is not reachable. The entry carries `manage` alone, as a `manage**` grant's does.
   */
  OWNER("owner"),
}

data class ContextPermissionEntry(
  val contextUri: String,
  /** What the caller can do there: `read`, `write`, `manage`, each where it holds and none implying another. */
  val permissions: List<String>,
  val source: ContextPermissionSource,
)

data class EffectiveContextPermissions(
  /** The contexts the caller reads, writes or manages, keyed by context URI, ascending. */
  val byContext: Map<String, ContextPermissionEntry>,
  /** Contexts the caller may write to, ascending. */
  val writableContexts: List<String>,
)

/**
 * A grant that reaches one context. [inheritedFrom] is the ancestor whose subtree grant it is — the
 * context namespace for a pod-wide `read**` or `manage**` — or `null` for a grant anchored at the
 * context itself, the only kind withdrawn there.
 */
data class ReachingGrant(
  val permission: ScopePermission,
  val inheritedFrom: String?,
)

/** Server-resolved context access for one token, replacing token-carried context scopes. */
data class ResolvedContextAccess(
  /** Validated grant strings before subtree expansion (provenance for `source`). */
  val rawContextScopes: Set<String>,
  /** The grants with every subtree grant expanded into plain ones on the registered contexts it reaches. */
  val effectiveScopes: Set<String>,
  /** Readable context URIs derived from [effectiveScopes]; `write` and `manage**` read none. */
  val contexts: Set<URI>,
)
