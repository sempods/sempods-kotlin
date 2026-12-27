package org.sempods.pods.grants

import com.google.inject.Inject
import org.sempods.commons.identity.WebIdUriDeriver
import org.sempods.pods.HostedPod
import org.sempods.pods.grants.persist.PodGrantsDao
import org.sempods.pods.mongo.persist.objectId

/**
 * What a caller administers on a pod: its `manage**` grants, as far as they still stand. Context
 * creation and deletion, the grant routes and the context catalogue ask here.
 *
 * **An application's `manage**` holds only while the person it acts for holds it** (`SPS-GRANT-015`).
 * Cascades narrow a delegation when a grant is withdrawn ([PodGrantsFacade]), but nothing runs when
 * a pod changes owner: this server never moves a pod, and a deployment that does writes the pod row
 * directly. So each call intersects the delegation with what the person holds now
 * ([PodGrantsFacade.resolveUserGrants]), and a former owner's console keeps only what their
 * explicit grants give. The stored delegation stays as it is, so a grant the former owner receives
 * later backs it again, which `SPS-GRANT-019` rules out
 * ([#527](https://github.com/sempods/sempods-kotlin/issues/527)). Reads and writes skip this
 * ([PodContextPermissionResolver.resolve] says why).
 *
 * The person is the token's subject, its twins, and the URIs the dialog recognised at consent
 * ([org.sempods.pods.grants.persist.PodGrantDbo.subjectUris]). A service acting as itself, or a
 * caller the deployment identified without an app, holds its `manage**` as it is.
 */
internal class PodManageReach @Inject constructor(
  private val podGrantsFacade: PodGrantsFacade,
  private val podGrantsDao: PodGrantsDao,
  private val podContextPermissionResolver: PodContextPermissionResolver,
  private val webIdUriDeriver: WebIdUriDeriver,
) {

  /** The `manage**` grants [caller] holds on [pod], each narrowed to what still backs it. */
  internal fun of(pod: HostedPod, caller: SempodsCredentials): ManageReach {
    val reach = GrantReach(pod.baseUrl)
    val held = podContextPermissionResolver.parse(caller.oauthRawScopes, pod.baseUrl).filter { it.permission.administers }
    val subject = caller.tokenSub
    val clientId = caller.oauthClientId
    if (held.isEmpty() || caller.serviceClient || subject == null || clientId == null) return ManageReach(reach, held)

    val consentedAs = podGrantsDao.fetchGrantsForSubject(pod.id.objectId(), listOf(subject))
      .filter { it.appId == clientId && it.webId == subject }
      .flatMap { it.subjectUris.orEmpty() }
    val person = webIdUriDeriver.derivableAliases(subject) + subject + consentedAs
    val backing = podContextPermissionResolver.parse(podGrantsFacade.resolveUserGrants(pod, person), pod.baseUrl)
    return ManageReach(reach, reach.intersect(backing, held).filter { it.permission.administers })
  }
}

/** The `manage**` grants one caller holds on one pod ([PodManageReach]), and what they reach. */
internal class ManageReach(
  private val reach: GrantReach,
  val grants: List<ScopeValidationResult.Context>,
) {

  /** Whether the caller manages anything on the pod. */
  val any: Boolean get() = grants.isNotEmpty()

  /**
   * Whether [anchor] — a context, registered or not, or the context namespace — lies within reach:
   * at or below one of [grants] by the slash-delimited rule. Only `manage**` on the namespace reaches
   * the namespace itself, and with it the grants anchored there.
   */
  fun covers(anchor: String): Boolean = grants.any { reach.covers(it.contextUri, anchor) }
}
