package org.sempods

import com.google.inject.Inject
import com.google.inject.Provider
import org.sempods.pods.oauth.DynamicClientRegistrationDao
import org.sempods.pods.oauth.PodConsentDecisionStore
import org.sempods.pods.oauth.PodRefreshTokenStore
import org.sempods.pods.oauth.PodSignOutStore
import org.sempods.pods.JournaledStores
import org.sempods.pods.PodRepositoryCache
import org.sempods.pods.PodWriteBlocks
import org.sempods.pods.mongo.persist.PodDbo
import org.sempods.pods.contexts.persist.PodContextsDao
import org.sempods.pods.grants.persist.PodGrantsDao
import org.sempods.pods.grants.persist.PodWebIdGrantsDao
import org.sempods.pods.media.persist.PodMediaDao
import org.sempods.pods.mongo.persist.PodDao
import org.sempods.pods.journal.PodJournal
import org.sempods.pods.mongo.persist.RdfResourceBackupDao
import org.sempods.pods.mongo.persist.toPodId
import org.sempods.pods.mongo.persist.toRef
import org.sempods.pods.oauth.serviceclients.persist.PodServiceAuditLogDao
import org.sempods.pods.oauth.serviceclients.PodServiceClientStore
import org.sempods.pods.store.spi.PodGraphStores
import org.sempods.spec.PodRef
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import org.bson.types.ObjectId
import io.github.oshai.kotlinlogging.KotlinLogging
import org.sempods.commons.logging.LogSafeText

class SempodsFacade @Inject internal constructor(
  private val podDao: PodDao,
  private val backupDao: RdfResourceBackupDao,
  private val podJournal: PodJournal,
  private val podMediaDao: PodMediaDao,
  private val podContextsDao: PodContextsDao,
  private val podGrantsDao: PodGrantsDao,
  private val podWebIdGrantsDao: PodWebIdGrantsDao,
  private val refreshTokenStore: PodRefreshTokenStore,
  private val consentDecisionStore: PodConsentDecisionStore,
  private val signOutStore: PodSignOutStore,
  private val dynamicClientRegistrationDao: DynamicClientRegistrationDao,
  private val podServiceClientStore: PodServiceClientStore,
  private val podServiceAuditLogDao: PodServiceAuditLogDao,
  // Providers break the injection cycles through this facade: the cache depends on it, the in-memory
  // PodGraphStores on the cache, and JournaledStores on it as well.
  private val podRepositoryCacheProvider: Provider<PodRepositoryCache>,
  private val journaledStoresProvider: Provider<JournaledStores>,
  private val sempodsUriBuilder: SempodsUriBuilder,
  private val writeBlocks: PodWriteBlocks,
) {

  private val podIdCache = ConcurrentHashMap<String, ObjectId>()

  /**
   * Moves when a pod row is deleted, so that a lookup which read the row before the delete cannot
   * leave its id in [podIdCache] after the delete cleared it.
   */
  private val podIdGeneration = AtomicLong()

  internal fun getPodId(pod: String): ObjectId? {

    // TODO: this cache will not be invalidate, if a pod gets deleted on another vm. Since S1 the
    //  authorization path reads through here too (`PodFacade.getPodId`, called per authenticated
    //  request now that credentials carry a `PodRef` rather than the row), so a stale entry is no
    //  longer only a lookup that misses — it is a request resolving grants against a pod id that
    //  another replica has deleted. Fails closed today: the grant rows go with the pod, so the
    //  resolved context set is empty.
    podIdCache[pod]?.let { return it }

    val generation = podIdGeneration.get()
    val podId = podDao.fetchByName(name = pod)?.id
    if (podId != null) {
      podIdCache[pod] = podId
      // A delete in between may have cleared the cache before this put landed.
      if (podIdGeneration.get() != generation) podIdCache.remove(pod, podId)
    }

    return podId
  }

  internal fun existsPod(pod: String): Boolean {
    return getPodId(pod = pod) != null
  }

  /**
   * Deletes the pod named [pod], if there is one. All of it runs in the name's write block
   * ([PodWriteBlocks]), the cache eviction too, so no write to the pod still holds the repository it
   * evicts; [deletePod] by id takes the same block again.
   *
   * Where no pod has the name, the store an earlier pod left under it goes
   * ([JournaledStores.dropLeftBehind]).
   */
  internal fun deletePod(pod: String) {
    // Ahead of the lookup, so `pod` is still whatever the admin route was called with. Deleting an
    // unknown pod succeeds by contract, and a name that is not a pod name never becomes one.
    logger.info { "Delete pod ${LogSafeText.of(pod)}" }
    writeBlocks.run(pod) {
      // By name as well, so a repository still cached for a pod another replica deleted goes too.
      podRepositoryCacheProvider.get().invalidate(pod)
      podIdCache.clear()
      val podId = getPodId(pod = pod)
      when {
        podId != null -> deletePod(podId)
        isPodName(pod) -> journaledStoresProvider.get().dropLeftBehind(unowned(pod))
      }
    }
  }

  private fun isPodName(name: String): Boolean = runCatching { SempodsUriBuilder.checkPodName(name) }.isSuccess

  /** The pod [name] would name, where none has it. */
  private fun unowned(name: String) = PodRef(uri = sempodsUriBuilder.buildPodUri(name), name = name, owner = "")

  /**
   * Deletes the pod stored under [podId] — the instance its caller read, and no other. Every row
   * goes by that id, so a pod deleted and created again under the same name in the meantime has a
   * new id and stays as it is.
   *
   * Returns whether this call removed the pod's row. `false` means the row was gone already: another
   * delete of the same pod got there first. The cascade still runs, and removes nothing it left.
   *
   * The pod's in-memory repository is dropped first, so an in-flight SPARQL query cannot observe
   * stale state while the rows disappear, and again once the row is gone: until then a concurrent
   * read still resolves the pod and can load its repository anew, which a pod created later under
   * the name would otherwise find cached.
   *
   * The pod's store goes through [PodGraphStores.drop] while the registry row is still there. The
   * restart base's rows and the journal this server wrote go by [podId] whatever the binding: a
   * deployment that binds a store of its own can still hold them from writes before it did.
   *
   * It runs in the pod's write block ([PodWriteBlocks]), and reads the row again in it: no write to
   * the pod and no create of its name runs meanwhile, so a store that resolves the pod by its name
   * in [PodGraphStores.drop] finds this pod and no other.
   */
  internal fun deletePod(podId: ObjectId): Boolean {
    val name = podDao.fetchById(podId)?.name ?: return removePod(podId, row = null)
    return writeBlocks.run(name) { removePod(podId, row = podDao.fetchById(podId)) }
  }

  /** [deletePod]'s cascade, for [row] as read in the pod's write block, or `null` where it is gone. */
  private fun removePod(podId: ObjectId, row: PodDbo?): Boolean {
    val name = row?.name
    val repositories = podRepositoryCacheProvider.get()
    name?.let { repositories.invalidate(it, podId) }
    podIdCache.clear()
    // Security-sensitive rows first: tokens, DCR rows and statically-registered
    // service-client credentials so a stale session or client cannot keep any
    // handle on data that's about to disappear.
    val pod = podId.toPodId()
    refreshTokenStore.deleteByPod(pod)
    consentDecisionStore.deleteByPod(pod)
    dynamicClientRegistrationDao.deleteByPod(podId)
    podServiceClientStore.deleteByPod(pod)
    podServiceAuditLogDao.deleteByPod(podId)
    row?.let { journaledStoresProvider.get().drop(it.toRef(sempodsUriBuilder), pod) }
    backupDao.deleteByPod(podId)
    podJournal.deleteByPod(pod)
    podContextsDao.deleteByPod(podId)
    // The pod's own media, on the other path: stamped unreferenced rather than deleted, so the
    // sweep's grace period cushions an accidental pod deletion the way it cushions an accidental
    // unassign. The rows outlive the pod on purpose — they still carry `podId` and `mediaId`, so
    // the row *is* the tombstone and the sweep needs nothing else to reach the bytes. That is also
    // why the sweep route is host-level: after `podDao.delete` below there is no pod left to scope
    // it to. The DAO directly, because this touches no byte and must keep working on a deployment
    // that configured no store at all (`docs/media.md` §"The seam").
    //
    // An upload checks its context's registration and writes its assignment in the pod's write
    // block, as this runs, so it either lands before this mark or finds no pod.
    // `PodMediaFacade.sweepUnreferenced` still marks the media of pods that no longer exist, for
    // whatever a second writer of the pod leaves behind
    // ([#534](https://github.com/sempods/sempods-kotlin/issues/534)).
    val mediaMarked = podMediaDao.markPodUnreferenced(podId = podId, now = Instant.now())
    if (mediaMarked > 0) {
      logger.info { "Marked $mediaMarked media row(s) of pod $pod unreferenced — the sweep reclaims them" }
    }
    podGrantsDao.deleteByPod(podId)
    podWebIdGrantsDao.deleteByPod(podId)
    val removed = podDao.delete(podId)
    podIdGeneration.incrementAndGet()
    podIdCache.clear()
    // The sign-outs go last, after the pod row. They are a deny list: removed while the pod still
    // resolved and its grants stood, a token or session its person had signed out of would be
    // accepted again for that moment.
    signOutStore.deleteByPod(pod)
    name?.let { repositories.invalidate(it, podId) }
    return removed
  }

  companion object {
    private val logger = KotlinLogging.logger {}
  }
}
