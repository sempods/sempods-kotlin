package org.sempods.pods.grants

import org.sempods.commons.net.SempodsPodRoutes

/**
 * Reach and intersection of the grants of one pod (sempods-spec `spec/core/grants.md` §2, §3 and
 * §5), over grants [PodScopeValidator] accepted. The read path, the write path, delegation, the
 * cascades and the owner's grant listing ask here, so they cannot drift apart.
 *
 * **Reach** (`SPS-GRANT-007`). A plain `read` or `write` reaches its anchor. `read**`, `write**` and
 * `manage**` reach the anchor and every context whose IRI continues it with `/`, registered or not
 * (`SPS-GRANT-033`). A raw `startsWith` would let `tasks` reach `tasks-private`. `read**` and
 * `manage**` on the context namespace `{pod}/_system/contexts` reach every context of the pod, those
 * of an older shape outside the namespace included.
 *
 * **Intersection** (`SPS-GRANT-028`) is taken per permission and over reach, never over grant
 * strings: `notes#write**` ∩ `notes#write` is `notes#write`, `notes#read**` ∩ `notes/work#read**`
 * is `notes/work#read**`, and `notes#write**` ∩ `notes#read` is nothing. The result is kept as
 * grants with their reach, so a context created later below an anchor is reached by what the
 * intersection kept.
 */
class GrantReach(podBaseUrl: String) {

  /** The pod's base URL with one trailing `/`. */
  internal val podBase = podBaseUrl.trimEnd('/') + "/"

  /** `{pod}/_system/contexts`: the anchor of a pod-wide `read**` or `manage**`, and of nothing else. */
  val namespace: String = podBase + SempodsPodRoutes.CONTEXT_PATH_PREFIX.trimEnd('/')

  /** `manage**` on the namespace: administering every context of the pod. */
  internal val manageAll: String get() = grant(namespace, ScopePermission.manageSubtree).raw

  /** `read**` on the namespace: reading every context of the pod. */
  internal val readAll: String get() = grant(namespace, ScopePermission.readSubtree).raw

  /**
   * Every grant the namespace can anchor. No context row shows one, so a consent for individual
   * contexts neither gives nor takes one away.
   */
  internal val namespaceGrants: Set<String> =
    ScopePermission.onNamespace.mapTo(linkedSetOf()) { grant(namespace, it).raw }

  /** Whether [grant] reaches [contextUri]. */
  fun reaches(grant: ScopeValidationResult.Context, contextUri: String): Boolean =
    if (grant.permission.subtree) covers(grant.contextUri, contextUri) else grant.contextUri == contextUri

  /**
   * Whether [contextUri] is [anchor] or lies below it, by the slash-delimited rule: the anchor, or
   * the anchor followed by `/`. The namespace covers every IRI of the pod below it and beside it.
   */
  fun covers(anchor: String, contextUri: String): Boolean = when {
    contextUri == anchor -> true
    anchor == namespace -> contextUri.startsWith(podBase) && !isAtOrAboveNamespace(contextUri)
    else -> contextUri.startsWith("$anchor/")
  }

  /** What [a] and [b] both allow, as one grant, or `null` where they share nothing. */
  fun meet(a: ScopeValidationResult.Context, b: ScopeValidationResult.Context): ScopeValidationResult.Context? {
    val reads = a.permission.reads && b.permission.reads
    val writes = a.permission.writes && b.permission.writes
    val administers = a.permission.administers && b.permission.administers
    if (!reads && !writes && !administers) return null
    val (anchor, subtree) = when {
      a.permission.subtree && b.permission.subtree -> when {
        covers(a.contextUri, b.contextUri) -> b.contextUri to true
        covers(b.contextUri, a.contextUri) -> a.contextUri to true
        else -> return null
      }

      a.permission.subtree -> if (covers(a.contextUri, b.contextUri)) b.contextUri to false else return null
      b.permission.subtree -> if (covers(b.contextUri, a.contextUri)) a.contextUri to false else return null
      a.contextUri == b.contextUri -> a.contextUri to false
      else -> return null
    }
    val permission = ScopePermission.of(reads = reads, writes = writes, administers = administers, subtree = subtree)
      ?: return null
    return grant(anchor, permission)
  }

  /** Whether [outer] allows everything [inner] allows, wherever [inner] reaches. */
  fun includes(outer: ScopeValidationResult.Context, inner: ScopeValidationResult.Context): Boolean =
    meet(outer, inner)?.let { it.contextUri == inner.contextUri && it.permission == inner.permission } == true

  /** Whether one of [held] includes [grant] whole, so a person holding [held] can delegate it as it is. */
  internal fun backs(held: Collection<ScopeValidationResult.Context>, grant: ScopeValidationResult.Context): Boolean =
    held.any { includes(it, grant) }

  /**
   * Whether [grant] reaches [contextUri], and from where: anchored at the context itself
   * ([ReachingGrant.inheritedFrom] `null`), or a subtree grant on an ancestor, the context namespace
   * included. `null` where it does not reach it.
   */
  internal fun reaching(grant: ScopeValidationResult.Context, contextUri: String): ReachingGrant? = when {
    grant.contextUri == contextUri -> ReachingGrant(grant.permission, inheritedFrom = null)
    reaches(grant, contextUri) -> ReachingGrant(grant.permission, inheritedFrom = grant.contextUri)
    else -> null
  }

  /**
   * The nearest anchor among [grants] whose subtree grant reaches [contextUri] from above, or `null`.
   * A grant anchored at the context itself does not count.
   */
  internal fun subtreeAnchorAbove(grants: Collection<ScopeValidationResult.Context>, contextUri: String): String? =
    grants
      .filter { it.permission.subtree && it.contextUri != contextUri && reaches(it, contextUri) }
      .maxByOrNull { it.contextUri.length }
      ?.contextUri

  /**
   * What [held] and [wanted] have in common, per permission and reach (`SPS-GRANT-028`), taken for
   * each of [wanted] on its own and without a grant another one includes, where both come from the
   * same wanted grant or share an anchor. A share anchored below another wanted grant's stays:
   * `projects/alpha#read` wanted beside `projects#read**` outlives the deletion of `projects`
   * (`SPS-GRANT-017`), and `notes#read` beside `notes#read**` goes.
   */
  fun intersect(
    held: Collection<ScopeValidationResult.Context>,
    wanted: Collection<ScopeValidationResult.Context>,
  ): Set<ScopeValidationResult.Context> {
    val shares = wanted.flatMap { w -> reduce(held.mapNotNull { h -> meet(h, w) }) }.distinctBy { it.contextUri to it.permission }
    return shares.filterTo(linkedSetOf()) { share ->
      shares.none { other -> other !== share && other.contextUri == share.contextUri && includes(other, share) }
    }
  }

  /** [grants] without the ones another of them includes, one of two equal ones kept. */
  fun reduce(grants: Collection<ScopeValidationResult.Context>): Set<ScopeValidationResult.Context> {
    val distinct = grants.distinctBy { it.contextUri to it.permission }
    return distinct.filterTo(linkedSetOf()) { grant ->
      distinct.none { other -> other !== grant && includes(other, grant) }
    }
  }

  /** Whether [uri] is the context namespace or one of its ancestors, a trailing `/` ignored. */
  internal fun isAtOrAboveNamespace(uri: String): Boolean {
    val candidate = uri.trimEnd('/')
    return namespace == candidate || namespace.startsWith("$candidate/")
  }

  companion object {

    /** The grant [permission] on [anchor], as [PodScopeValidator] would read its string. */
    fun grant(anchor: String, permission: ScopePermission): ScopeValidationResult.Context =
      ScopeValidationResult.Context(raw = "$anchor#${permission.value}", contextUri = anchor, permission = permission)
  }
}
