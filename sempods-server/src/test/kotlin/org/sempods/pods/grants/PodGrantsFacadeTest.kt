package org.sempods.pods.grants

import org.sempods.pods.ContextRemoval
import com.google.inject.Inject
import org.sempods.commons.identity.WebIdUriDeriver
import org.sempods.SempodsIntegrationTest
import org.sempods.SempodsModule
import org.sempods.pods.oauth.PodRefreshTokenStore
import org.sempods.pods.HostedPod
import org.sempods.pods.PodId
import org.sempods.pods.contexts.persist.PodContextsDao
import org.sempods.pods.contexts.persist.deleteAsRemoval
import org.sempods.pods.grants.persist.PodGrantsDao
import org.sempods.pods.grants.persist.PodWebIdGrantsDao
import org.sempods.pods.mongo.persist.PodDbo
import org.sempods.pods.mongo.persist.podId
import org.sempods.pods.mongo.persist.toPodId
import org.sempods.pods.mongo.persist.toHostedPod
import org.sempods.pods.mongo.persist.toRef
import org.sempods.commons.okhttp.TestHttpClient
import org.sempods.spec.PodRef
import org.bson.types.ObjectId
import org.junit.jupiter.api.Test
import java.net.URI
import java.net.URLEncoder
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Covers the owner-level revocation cascade: a narrowed or removed WebID grant must reach an app
 * that already consented, because the request path resolves permissions from the app level alone.
 *
 * The end-to-end HTTP proof (token issued, resource readable, revoke, resource refused) lives in
 * `org.sempods.api.pod.resources.PodResourceRevocationHttpTest`; this class pins the cascade's
 * own semantics.
 */
class PodGrantsFacadeTest : SempodsIntegrationTest() {

  @Inject
  private lateinit var contextRemoval: ContextRemoval

  @Inject
  private lateinit var http: TestHttpClient

  @Inject
  private lateinit var podGrantsFacade: PodGrantsFacade

  @Inject
  private lateinit var podGrantsDao: PodGrantsDao

  @Inject
  private lateinit var podWebIdGrantsDao: PodWebIdGrantsDao

  @Inject
  private lateinit var podContextsDao: PodContextsDao

  @Inject
  private lateinit var refreshTokenStore: PodRefreshTokenStore

  @Inject
  private lateinit var webIdUriDeriver: WebIdUriDeriver

  private val testClientId = "did:web:localhost%3A5173"
  private val testRedirectUri = "http://localhost:5173/callback"

  /** The identity issuer this deployment is configured with — env-dependent, so read it back. */
  private val idBaseUrl: String by lazy {
    webIdUriDeriver.deriveFromEmail("probe@example.com").substringBeforeLast("/e/")
  }

  @Test
  fun `a delegation is the intersection per permission and reach`() {
    // sempods-spec `examples/grants/cases.yaml`, section `delegation` (`SPS-GRANT-013`, `SPS-GRANT-028`).
    val pod = sempodsTestFactory.newPod().hosted
    fun grants(vararg short: String) = short.mapTo(mutableSetOf()) { "${pod.baseUrl}_system/contexts${if (it.startsWith("#")) "" else "/"}$it" }
    fun check(person: Set<String>, app: Set<String>, delegated: Set<String>) =
      assertEquals(delegated, podGrantsFacade.delegatable(pod, held = person, wanted = app), "$person and $app")

    check(grants("notes#write", "notes#read**"), grants("notes#read**", "notes#write**"), grants("notes#read**", "notes#write"))
    check(grants("notes#write**"), grants("notes#read"), emptySet())
    check(grants("family#manage**"), grants("family#read**", "family#write**"), emptySet())
    check(grants("family#manage**"), grants("#manage**"), grants("family#manage**"))
    check(grants("#read**"), grants("family#read**", "family/trip#read"), grants("family#read**", "family/trip#read"))
    check(grants("family#manage**"), grants("family-archive#manage**"), emptySet())
    // `SPS-GRANT-011`, `SPS-GRANT-014`: the owner holds everything, a pod without contexts included.
    val everything = grants("#read**", "#manage**")
    check(podGrantsFacade.resolveUserGrants(pod, listOf(pod.owner)), everything, everything)
  }

  @Test
  fun `revoking a subtree WebID grant sweeps the derived descendant app grants`() {
    val pod = sempodsTestFactory.newPod()
    val webId = newPerson()

    val root = contextUri(pod.name, "projects")
    val child = contextUri(pod.name, "projects/alpha")
    // Shares a string prefix but is NOT a slash-delimited descendant — must survive.
    val sibling = contextUri(pod.name, "projects-private")
    listOf("projects", "projects/alpha", "projects-private").forEach { createContext(pod, it) }

    // One single owner-level grant, on the subtree root.
    podWebIdGrantsDao.addGrants(checkNotNull(pod.id), webId, listOf("$root#write**"), grantedBy = null)
    // Plus an unrelated one on the sibling, to prove isolation.
    podWebIdGrantsDao.addGrants(checkNotNull(pod.id), webId, listOf("$sibling#read"), grantedBy = null)

    // The descendant is offered at consent even though no grant names it: `write**` reaches it.
    assertEquals(303, consent(pod, webId, listOf("$child#write", "$sibling#read")).statusCode)
    assertEquals(
      setOf("$child#write", "$sibling#read"),
      appGrants(pod, webId),
    )

    val result = podGrantsFacade.revokeWebIdGrants(pod.hosted, webId, listOf("$root#write**"))

    // The derived descendant goes even though its text never equalled the revoked grant — this is
    // the case a plain string match would miss.
    assertEquals(setOf("$sibling#read"), appGrants(pod, webId))
    assertEquals(1L, result.deletedAppGrants)
    assertEquals(setOf(testClientId), result.affectedApps)
  }

  @Test
  fun `deleting a subtree root sweeps app grants derived for its surviving descendants`() {
    // Context deletion does not cascade into sub-contexts, so `<root>/child` outlives `<root>`.
    // But deleting `<root>` removes the `<root>#write**` grant the person's authority rested on,
    // and the derived app grant names the *descendant* — no string match reaches it. Without the
    // recompute the app would keep writing to a context that still exists.
    val pod = sempodsTestFactory.newPod()
    val webId = newPerson()

    val root = contextUri(pod.name, "projects")
    val child = contextUri(pod.name, "projects/alpha")
    listOf("projects", "projects/alpha").forEach { createContext(pod, it) }

    podWebIdGrantsDao.addGrants(checkNotNull(pod.id), webId, listOf("$root#write**"), grantedBy = null)
    assertEquals(303, consent(pod, webId, listOf("$child#write")).statusCode)
    assertEquals(setOf("$child#write"), appGrants(pod, webId))

    contextRemoval.remove(pod.name, URI(root))

    // The descendant context itself is untouched — that is what makes the stale grant dangerous.
    assertTrue(
      podContextsDao.fetchByPod(checkNotNull(pod.id)).any { it.contextUri == child },
      "the descendant context must survive its root's deletion",
    )
    assertEquals(emptySet(), appGrants(pod, webId))
  }

  @Test
  fun `the context sweep repairs a run that died after the owner-level rows were deleted`() {
    // Simulates the partial-failure window: the owner-level grants are already gone but the
    // derived app grants were never swept. The repair pass must find the work from
    // `(pod, contextUri)` alone — there is no record left of whose authority changed.
    val pod = sempodsTestFactory.newPod()
    val webId = newPerson()

    val root = contextUri(pod.name, "projects")
    val child = contextUri(pod.name, "projects/alpha")
    listOf("projects", "projects/alpha").forEach { createContext(pod, it) }

    podWebIdGrantsDao.addGrants(checkNotNull(pod.id), webId, listOf("$root#write**"), grantedBy = null)
    assertEquals(303, consent(pod, webId, listOf("$child#write")).statusCode)

    // The state a crashed attempt would leave behind: owner-level authority gone, app grant stale.
    podWebIdGrantsDao.deleteByContext(checkNotNull(pod.id), root)
    assertEquals(setOf("$child#write"), appGrants(pod, webId))

    // Re-running the whole operation must converge.
    val result = podGrantsFacade.revokeContextGrants(pod.hosted, root)

    assertEquals(emptySet(), appGrants(pod, webId))
    assertEquals(1L, result.deletedAppGrants)

    // And once more: idempotent, nothing further to do.
    assertEquals(0L, podGrantsFacade.revokeContextGrants(pod.hosted, root).deletedAppGrants)
  }

  @Test
  fun `the context sweep leaves grants outside the deleted subtree alone`() {
    // The sweep is restricted to the deleted root's subtree, so an unrelated context's grants are
    // never collateral — important because it runs pod-wide to stay retryable.
    val pod = sempodsTestFactory.newPod()
    val webId = newPerson()

    val root = contextUri(pod.name, "projects")
    val child = contextUri(pod.name, "projects/alpha")
    val unrelated = contextUri(pod.name, "notes")
    listOf("projects", "projects/alpha", "notes").forEach { createContext(pod, it) }

    podWebIdGrantsDao.addGrants(
      checkNotNull(pod.id), webId, listOf("$root#write**", "$unrelated#read"), grantedBy = null,
    )
    assertEquals(303, consent(pod, webId, listOf("$child#write", "$unrelated#read")).statusCode)

    contextRemoval.remove(pod.name, URI(root))

    assertEquals(setOf("$unrelated#read"), appGrants(pod, webId))
  }

  @Test
  fun `deleting a subtree root leaves the owner's delegations on surviving descendants intact`() {
    // The owner's authority is implicit over every *registered* context, and the descendant stays
    // registered — so the same deletion must not strip their delegation.
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val ownerWebId = webIdUriDeriver.deriveFromEmail(checkNotNull(ownerUser.email))

    val root = contextUri(pod.name, "projects")
    val child = contextUri(pod.name, "projects/alpha")
    listOf("projects", "projects/alpha").forEach { createContext(pod, it) }

    assertEquals(303, consent(pod, ownerWebId, listOf("$root#write", "$child#write")).statusCode)

    contextRemoval.remove(pod.name, URI(root))

    // The grant on the deleted context goes (exact-string sweep), the descendant's stays.
    assertEquals(setOf("$child#write"), appGrants(pod, ownerWebId))
  }

  @Test
  fun `narrowing a WebID grant from read and write to read takes the app's write`() {
    val pod = sempodsTestFactory.newPod()
    val webId = newPerson()
    val ctx = contextUri(pod.name, "reports")
    createContext(pod, "reports")

    podWebIdGrantsDao.addGrants(checkNotNull(pod.id), webId, listOf("$ctx#read", "$ctx#write"), grantedBy = null)
    assertEquals(303, consent(pod, webId, listOf("$ctx#read", "$ctx#write")).statusCode)
    assertEquals(setOf("$ctx#read", "$ctx#write"), appGrants(pod, webId))

    podGrantsFacade.replaceWebIdGrants(pod.hosted, webId, listOf("$ctx#read"), grantedBy = null)

    assertEquals(setOf("$ctx#read"), appGrants(pod, webId), "what the person still backs stays (SPS-GRANT-015)")
  }

  @Test
  fun `narrowing write** re-intersects the app's delegation, and never widens it`() {
    val pod = sempodsTestFactory.newPod()
    val webId = newPerson()
    val notes = contextUri(pod.name, "notes")
    val work = contextUri(pod.name, "notes/work")
    listOf("notes", "notes/work", "diary").forEach { createContext(pod, it) }

    podWebIdGrantsDao.addGrants(checkNotNull(pod.id), webId, listOf("$notes#read**", "$notes#write**"), grantedBy = null)
    assertEquals(303, consent(pod, webId, listOf("$notes#read**", "$notes#write**")).statusCode)
    assertEquals(setOf("$notes#read**", "$notes#write**"), appGrants(pod, webId))

    podGrantsFacade.replaceWebIdGrants(pod.hosted, webId, listOf("$notes#write", "$notes#read**"), grantedBy = null)

    assertEquals(setOf("$notes#write", "$notes#read**"), appGrants(pod, webId))

    // A wider grant later gives the app nothing it was not given.
    podGrantsFacade.replaceWebIdGrants(pod.hosted, webId, listOf("$notes#read**", "$notes#write**", "$work#manage**"), grantedBy = null)
    assertEquals(setOf("$notes#write", "$notes#read**"), appGrants(pod, webId))

    // Nothing of `notes#write` is left: a `read**` backs no write.
    podGrantsFacade.replaceWebIdGrants(pod.hosted, webId, listOf("$notes#read**"), grantedBy = null)
    assertEquals(setOf("$notes#read**"), appGrants(pod, webId))
  }

  @Test
  fun `narrowing keeps a grant anchored below what another one narrows to`() {
    // `SPS-GRANT-017`: a delegation on a child context outlives the deletion of its parent, so
    // `notes/work#read**` stays beside `notes#read**`.
    val pod = sempodsTestFactory.newPod()
    val webId = newPerson()
    val notes = contextUri(pod.name, "_system/contexts/notes")
    val work = contextUri(pod.name, "_system/contexts/notes/work")
    listOf("notes", "notes/work").forEach { createContext(pod, "_system/contexts/$it") }

    val everything = GrantReach(pod.hosted.baseUrl).readAll
    podWebIdGrantsDao.addGrants(checkNotNull(pod.id), webId, listOf(everything), grantedBy = null)
    podGrantsDao.addGrants(checkNotNull(pod.id), testClientId, webId, listOf(everything, "$work#read**"), grantedBy = null)

    podGrantsFacade.replaceWebIdGrants(pod.hosted, webId, listOf("$notes#read**"), grantedBy = null)

    assertEquals(setOf("$notes#read**", "$work#read**"), appGrants(pod, webId))
  }

  @Test
  fun `cascade must not delete the public-read scope or kill a live refresh family`() {
    // `public-read` is a genuine OAuth feature scope that also lives in `grants` but never
    // appears in the user-grant set. Sweeping "everything not in the recomputed set" would delete
    // it — and if it were the app's last row, the refresh exchange would read that as a full
    // revocation and force re-consent. A narrowing must not end a session.
    val pod = sempodsTestFactory.newPod()
    val webId = newPerson()
    val ctx = contextUri(pod.name, "reports")
    createContext(pod, "reports")

    podWebIdGrantsDao.addGrants(checkNotNull(pod.id), webId, listOf("$ctx#read"), grantedBy = null)
    assertEquals(303, consent(pod, webId, listOf("$ctx#read", "public-read")).statusCode)
    assertEquals(setOf("$ctx#read", "public-read"), appGrants(pod, webId))

    val issued = refreshTokenStore.issueNewFamily(
      pod = pod.podId(),
      podName = pod.name,
      clientId = testClientId,
      webId = webId,
      scopes = setOf("public-read"),
      lifetime = PodRefreshTokenStore.Lifetime.DURABLE,
    )

    podGrantsFacade.revokeWebIdGrants(pod.hosted, webId, listOf("$ctx#read"))

    assertEquals(setOf("public-read"), appGrants(pod, webId))
    assertNull(
      refreshTokenStore.findByFamily(issued.token.familyId).single().revokedAt,
      "narrowing one context grant must not revoke the refresh family",
    )
  }

  @Test
  fun `deleting a context leaves a session the app still holds grants for`() {
    // The refresh-token sweep that used to run alongside the grant deletion selected rows by a
    // context-shaped scope. No row minted since the token went slim can hold one, and one old
    // enough to hold it authorizes nothing by it — the refresh exchange intersects against the
    // feature scopes before issuing, and context permissions are resolved per request from the
    // rows deleted here. Sweeping by the scope would therefore end the sessions of the oldest
    // families and only those, for a string that grants nothing.
    val pod = sempodsTestFactory.newPod()
    val webId = newPerson()
    val ctx = contextUri(pod.name, "reports")
    createContext(pod, "reports")

    podWebIdGrantsDao.addGrants(checkNotNull(pod.id), webId, listOf("$ctx#read"), grantedBy = null)
    assertEquals(303, consent(pod, webId, listOf("$ctx#read", "public-read")).statusCode)

    // The shape a family predating slim tokens has on disk: the context scope is still on the row.
    val issued = refreshTokenStore.issueNewFamily(
      pod = pod.podId(),
      podName = pod.name,
      clientId = testClientId,
      webId = webId,
      scopes = setOf("$ctx#read", "public-read"),
      lifetime = PodRefreshTokenStore.Lifetime.DURABLE,
    )

    contextRemoval.remove(pod.name, URI(ctx))

    assertEquals(setOf("public-read"), appGrants(pod, webId))
    assertNull(
      refreshTokenStore.findByFamily(issued.token.familyId).single().revokedAt,
      "the app still holds a grant, so deleting one context must not end its session",
    )
  }

  @Test
  fun `deleting the context an app's last grant named also ends its session`() {
    // The pair this leaves with nothing never reaches the recompute: its only row is deleted
    // before that pass reads the pod, so there is no group for the emptiness branch to find. The
    // owner-level cascade, which reads its rows first, has always covered the same case — this is
    // the two paths giving one answer.
    val pod = sempodsTestFactory.newPod()
    val webId = newPerson()
    val ctx = contextUri(pod.name, "reports")
    createContext(pod, "reports")

    podWebIdGrantsDao.addGrants(checkNotNull(pod.id), webId, listOf("$ctx#read"), grantedBy = null)
    assertEquals(303, consent(pod, webId, listOf("$ctx#read")).statusCode)

    val issued = refreshTokenStore.issueNewFamily(
      pod = pod.podId(),
      podName = pod.name,
      clientId = testClientId,
      webId = webId,
      scopes = emptySet(),
      lifetime = PodRefreshTokenStore.Lifetime.DURABLE,
    )

    contextRemoval.remove(pod.name, URI(ctx))

    assertEquals(emptySet(), appGrants(pod, webId))
    assertNotNull(
      refreshTokenStore.findByFamily(issued.token.familyId).single().revokedAt,
      "an app left holding nothing loses its family here too, not only at its next refresh",
    )
  }

  @Test
  fun `a deletion does not reach a connection whose grants it never held`() {
    // The narrowing that keeps the pass above safe. `replaceGrants` is a delete followed by
    // inserts, so a pod-wide "revoke whoever holds nothing" would sooner or later catch an
    // unrelated re-consent mid-replacement and irreversibly end a connection it was renewing.
    // Candidates are this deletion's own subjects, which is why a family belonging to nobody it
    // touched survives — even one that holds no grant at all.
    val pod = sempodsTestFactory.newPod()
    val webId = newPerson()
    val bystander = newPerson()
    val ctx = contextUri(pod.name, "reports")
    createContext(pod, "reports")

    podWebIdGrantsDao.addGrants(checkNotNull(pod.id), webId, listOf("$ctx#read"), grantedBy = null)
    assertEquals(303, consent(pod, webId, listOf("$ctx#read")).statusCode)

    // Holds nothing, and never held anything on the deleted context — the shape a re-consent wears
    // for the instant between its delete and its inserts.
    val untouched = refreshTokenStore.issueNewFamily(
      pod = pod.podId(),
      podName = pod.name,
      clientId = testClientId,
      webId = bystander,
      scopes = emptySet(),
      lifetime = PodRefreshTokenStore.Lifetime.DURABLE,
    )

    contextRemoval.remove(pod.name, URI(ctx))

    assertNull(
      refreshTokenStore.findByFamily(untouched.token.familyId).single().revokedAt,
      "a deletion must not end a connection it never had a grant of",
    )
  }

  @Test
  fun `revoking every context grant also revokes the app's refresh family`() {
    val pod = sempodsTestFactory.newPod()
    val webId = newPerson()
    val ctx = contextUri(pod.name, "reports")
    createContext(pod, "reports")

    podWebIdGrantsDao.addGrants(checkNotNull(pod.id), webId, listOf("$ctx#read"), grantedBy = null)
    assertEquals(303, consent(pod, webId, listOf("$ctx#read")).statusCode)

    val issued = refreshTokenStore.issueNewFamily(
      pod = pod.podId(),
      podName = pod.name,
      clientId = testClientId,
      webId = webId,
      scopes = emptySet(),
      lifetime = PodRefreshTokenStore.Lifetime.DURABLE,
    )

    val result = podGrantsFacade.revokeAllWebIdGrants(pod.hosted, webId)

    assertEquals(emptySet(), appGrants(pod, webId))
    assertTrue(result.revokedRefreshTokens > 0, "full revocation should revoke the family")
    assertNotNull(refreshTokenStore.findByFamily(issued.token.familyId).single().revokedAt)
  }

  @Test
  fun `revoking a WebID grant for the pod owner leaves the owner's app grants intact`() {
    // The owner's authority is implicit (every registered context), not stored in webIdGrants, so
    // the recompute must take the owner branch and sweep nothing.
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val ownerWebId = webIdUriDeriver.deriveFromEmail(checkNotNull(ownerUser.email))
    val ctx = contextUri(pod.name, "reports")
    createContext(pod, "reports")

    assertEquals(303, consent(pod, ownerWebId, listOf("$ctx#write")).statusCode)
    assertEquals(setOf("$ctx#write"), appGrants(pod, ownerWebId))

    // A redundant owner-level row, then revoke everything the owner holds at that level.
    podWebIdGrantsDao.addGrants(checkNotNull(pod.id), ownerWebId, listOf("$ctx#read"), grantedBy = null)
    val result = podGrantsFacade.revokeAllWebIdGrants(pod.hosted, ownerWebId)

    assertEquals(setOf("$ctx#write"), appGrants(pod, ownerWebId))
    assertEquals(0L, result.deletedAppGrants)
  }

  @Test
  fun `cascade reaches app grants consented under a different identity URI`() {
    // The owner writes the grant under an alias URI; the person consents under their primary one,
    // so the app row is keyed by the primary WebID. `subjectUris`, recorded at consent, is what
    // connects the two — the equivalence itself lives in sempods-auth and is not resolvable here.
    val pod = sempodsTestFactory.newPod()
    val user = sempodsTestFactory.newOwner()
    val primaryWebId = webIdUriDeriver.deriveFromEmail(checkNotNull(user.email))
    val aliasWebId = "https://acme.example/people/${ObjectId()}"

    val ctx = contextUri(pod.name, "reports")
    createContext(pod, "reports")
    podWebIdGrantsDao.addGrants(checkNotNull(pod.id), aliasWebId, listOf("$ctx#read"), grantedBy = null)

    assertEquals(303, consent(pod, primaryWebId, listOf("$ctx#read"), alsoKnownAs = listOf(aliasWebId)).statusCode)
    assertEquals(setOf("$ctx#read"), appGrants(pod, primaryWebId))

    podGrantsFacade.revokeWebIdGrants(pod.hosted, aliasWebId, listOf("$ctx#read"))

    assertEquals(emptySet(), appGrants(pod, primaryWebId))
  }

  @Test
  fun `cascade reaches the urn twin of an email-based WebID`() {
    // `{idBaseUrl}/e/<hash>` and `urn:sempods:e:<hash>` are built from one SHA-256, so revoking
    // under either form must find grants stored under the other — no profile lookup involved.
    val pod = sempodsTestFactory.newPod()
    val user = sempodsTestFactory.newOwner()
    val email = checkNotNull(user.email)
    val httpsWebId = webIdUriDeriver.deriveFromEmail(email)
    val urnWebId = WebIdUriDeriver.deriveUrnFromEmail(email)

    val ctx = contextUri(pod.name, "reports")
    createContext(pod, "reports")
    podWebIdGrantsDao.addGrants(checkNotNull(pod.id), httpsWebId, listOf("$ctx#read"), grantedBy = null)
    assertEquals(303, consent(pod, httpsWebId, listOf("$ctx#read")).statusCode)

    // Revoke naming the URN twin, not the URI the grant was written under.
    podGrantsFacade.revokeWebIdGrants(pod.hosted, urnWebId, listOf("$ctx#read"))

    assertEquals(emptySet(), appGrants(pod, httpsWebId))
    assertEquals(emptySet(), podWebIdGrantsDao.fetchGrantStrings(checkNotNull(pod.id), listOf(httpsWebId)))
  }

  @Test
  fun `cascade reaches the urn twin of an OIDC-based WebID`() {
    // sempods-auth mints `{idBaseUrl}/oidc/<hash>` for logins without an email, with
    // `urn:sempods:oidc:<hash>` as its URN twin. A pod owner can only pre-record a
    // grant under the URN form, so revoking by the canonical WebID has to bridge the pair — the
    // same rule as the email namespace, which is easy to implement for `e:` only and forget here.
    val pod = sempodsTestFactory.newPod()
    val hash = WebIdUriDeriver.sha256Hex("https://accounts.example.com:subject-${ObjectId()}")
    val oidcUrn = "${WebIdUriDeriver.URN_OIDC_PREFIX}$hash"
    val oidcWebId = "$idBaseUrl/oidc/$hash"

    val ctx = contextUri(pod.name, "reports")
    createContext(pod, "reports")
    podWebIdGrantsDao.addGrants(checkNotNull(pod.id), oidcUrn, listOf("$ctx#read"), grantedBy = null)

    assertEquals(303, consent(pod, oidcWebId, listOf("$ctx#read"), alsoKnownAs = listOf(oidcUrn)).statusCode)
    assertEquals(setOf("$ctx#read"), appGrants(pod, oidcWebId))

    // Revoke naming the canonical WebID, not the URN the grant was written under.
    podGrantsFacade.revokeWebIdGrants(pod.hosted, oidcWebId, listOf("$ctx#read"))

    assertEquals(emptySet(), podWebIdGrantsDao.fetchGrantStrings(checkNotNull(pod.id), listOf(oidcUrn)))
    assertEquals(emptySet(), appGrants(pod, oidcWebId))
  }

  @Test
  fun `legacy app grants without subjectUris still cascade via webId`() {
    val pod = sempodsTestFactory.newPod()
    val webId = newPerson()
    val ctx = contextUri(pod.name, "reports")
    createContext(pod, "reports")

    podWebIdGrantsDao.addGrants(checkNotNull(pod.id), webId, listOf("$ctx#read"), grantedBy = null)
    // Written the way rows looked before `subjectUris` existed.
    podGrantsDao.addGrants(
      podId = checkNotNull(pod.id),
      appId = testClientId,
      webId = webId,
      grants = listOf("$ctx#read"),
      grantedBy = webId,
    )

    podGrantsFacade.revokeWebIdGrants(pod.hosted, webId, listOf("$ctx#read"))

    assertEquals(emptySet(), appGrants(pod, webId))
  }

  @Test
  fun `a delegated replace drops a grant whose backing was revoked mid-flight`() {
    // The race the post-write re-check exists for: a caller intersects against the user level,
    // an owner-level revocation completes before the app row is written — so the revocation's own
    // cascade finds nothing to sweep — and the caller then persists its now-stale intersection.
    // The check keeps to the app consented to, and still ends it.
    val pod = sempodsTestFactory.newPod()
    val webId = newPerson()
    val ctx = contextUri(pod.name, "reports")
    createContext(pod, "reports")
    podWebIdGrantsDao.addGrants(checkNotNull(pod.id), webId, listOf("$ctx#read"), grantedBy = null)
    val chosen = podGrantsFacade.delegatable(pod.hosted, podGrantsFacade.resolveUserGrants(pod.hosted, listOf(webId)), listOf("$ctx#read"))

    val revoked = podGrantsFacade.revokeAllWebIdGrants(pod.hosted, webId)
    val persisted = podGrantsFacade.replaceGrants(
      pod = pod.hosted,
      recipient = GrantRecipient.Delegation(clientId = testClientId, webId = webId, aliases = listOf(webId)),
      selection = chosen,
      grantedBy = webId,
    ).granted

    assertEquals(setOf("$ctx#read"), chosen, "the consent read the grant before the revocation")
    assertEquals(0L, revoked.deletedAppGrants, "the revocation's own cascade found nothing to sweep")
    assertEquals(emptySet(), persisted, "an unbacked grant must not survive the write")
    assertEquals(emptySet(), appGrants(pod, webId))
  }

  @Test
  fun `a delegation written between a deletion's sweep and its registry delete is dropped after it`() {
    // The person reads `reports` and below it, so `reports#read**` backs `reports/q1` after its own
    // grants went. The consent's check still saw `reports/q1` registered; the deletion looks again.
    val pod = sempodsTestFactory.newPod()
    val webId = newPerson()
    val parent = contextUri(pod.name, "reports")
    val child = contextUri(pod.name, "reports/q1")
    listOf("reports", "reports/q1").forEach { createContext(pod, it) }
    podWebIdGrantsDao.addGrants(checkNotNull(pod.id), webId, listOf("$parent#read**"), grantedBy = null)

    podGrantsFacade.revokeContextGrants(pod.hosted, child)
    val granted = podGrantsFacade.replaceGrants(
      pod = pod.hosted,
      recipient = GrantRecipient.Delegation(clientId = testClientId, webId = webId, aliases = listOf(webId)),
      selection = setOf("$child#read"),
      grantedBy = webId,
    ).granted
    assertEquals(setOf("$child#read"), granted, "the consent's own check saw the context registered")
    val issued = refreshTokenStore.issueNewFamily(
      pod = pod.podId(),
      podName = pod.name,
      clientId = testClientId,
      webId = webId,
      scopes = emptySet(),
      lifetime = PodRefreshTokenStore.Lifetime.DURABLE,
    )

    podContextsDao.deleteAsRemoval(podId = checkNotNull(pod.id), contextUri = child)
    podGrantsFacade.revokeAnchoredAfterRemoval(pod.hosted, child)

    assertEquals(emptySet(), appGrants(pod, webId))
    assertNotNull(
      refreshTokenStore.findByFamily(issued.token.familyId).single().revokedAt,
      "the connection this pass left holding nothing loses its session, as after the first pass",
    )
  }

  @Test
  fun `a delegated replace keeps public-read when the raced context grant is dropped`() {
    val pod = sempodsTestFactory.newPod()
    val webId = newPerson()
    val ctx = contextUri(pod.name, "reports")
    createContext(pod, "reports")

    val persisted = podGrantsFacade.replaceGrants(
      pod = pod.hosted,
      recipient = GrantRecipient.Delegation(clientId = testClientId, webId = webId, aliases = listOf(webId)),
      selection = setOf("$ctx#read", "public-read"),
      grantedBy = webId,
    ).granted

    // `public-read` is an OAuth feature scope, never a sweep candidate — the session survives.
    assertEquals(setOf("public-read"), persisted)
    assertEquals(setOf("public-read"), appGrants(pod, webId))
  }

  @Test
  fun `a delegated replace leaves a properly backed delegation untouched`() {
    val pod = sempodsTestFactory.newPod()
    val webId = newPerson()
    val ctx = contextUri(pod.name, "reports")
    createContext(pod, "reports")
    podWebIdGrantsDao.addGrants(checkNotNull(pod.id), webId, listOf("$ctx#read"), grantedBy = null)

    val persisted = podGrantsFacade.replaceGrants(
      pod = pod.hosted,
      recipient = GrantRecipient.Delegation(clientId = testClientId, webId = webId, aliases = listOf(webId)),
      selection = setOf("$ctx#read"),
      grantedBy = webId,
    ).granted

    assertEquals(setOf("$ctx#read"), persisted, "the re-check must be a no-op when nothing raced")
    assertEquals(setOf("$ctx#read"), appGrants(pod, webId))
  }

  @Test
  fun `a delegated replace leaves the pod owner's delegation untouched`() {
    // The owner holds no rows in the user-level store at all — the re-check must take the owner
    // branch rather than reading their authority as revoked.
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val ownerWebId = webIdUriDeriver.deriveFromEmail(checkNotNull(ownerUser.email))
    val ctx = contextUri(pod.name, "reports")
    createContext(pod, "reports")

    val persisted = podGrantsFacade.replaceGrants(
      pod = pod.hosted,
      recipient = GrantRecipient.Delegation(clientId = testClientId, webId = ownerWebId, aliases = listOf(ownerWebId)),
      selection = setOf("$ctx#read", "$ctx#write"),
      grantedBy = ownerWebId,
    ).granted

    assertEquals(setOf("$ctx#read", "$ctx#write"), persisted)
  }

  @Test
  fun `of two delegated replaces one after the other, the later stands`() {
    // No version: the later submission is the state, whatever the earlier one held. Overlapping
    // ones are not atomic, and nothing here pins which of them wins (#338).
    val ownerUser = sempodsTestFactory.newOwner()
    val pod = sempodsTestFactory.newPod(ownerUser = ownerUser)
    val ownerWebId = webIdUriDeriver.deriveFromEmail(checkNotNull(ownerUser.email))
    val reports = contextUri(pod.name, "reports")
    val notes = contextUri(pod.name, "notes")
    createContext(pod, "reports")
    createContext(pod, "notes")
    val recipient = GrantRecipient.Delegation(clientId = testClientId, webId = ownerWebId, aliases = listOf(ownerWebId))

    podGrantsFacade.replaceGrants(pod.hosted, recipient, setOf("$reports#read", "$notes#read"), grantedBy = ownerWebId)
    val later = podGrantsFacade.replaceGrants(pod.hosted, recipient, setOf("$notes#write"), grantedBy = ownerWebId)

    assertEquals(setOf("$notes#write"), later.granted)
    assertEquals(setOf("$notes#write"), appGrants(pod, ownerWebId))
  }

  @Test
  fun `granting additional WebID access does not widen an already consented app`() {
    // Widening is not retroactive: the app level is `requested ∩ user_grants` fixed at consent.
    val pod = sempodsTestFactory.newPod()
    val webId = newPerson()
    val ctx = contextUri(pod.name, "reports")
    createContext(pod, "reports")

    podWebIdGrantsDao.addGrants(checkNotNull(pod.id), webId, listOf("$ctx#read"), grantedBy = null)
    assertEquals(303, consent(pod, webId, listOf("$ctx#read")).statusCode)

    podGrantsFacade.addWebIdGrants(pod.hosted, webId, listOf("$ctx#write"), grantedBy = null)

    assertEquals(setOf("$ctx#read"), appGrants(pod, webId))
  }

  @Test
  fun `revocation leaves another person's app grants untouched`() {
    val pod = sempodsTestFactory.newPod()
    val webIdA = newPerson()
    val webIdB = newPerson()
    val ctx = contextUri(pod.name, "reports")
    createContext(pod, "reports")

    listOf(webIdA, webIdB).forEach {
      podWebIdGrantsDao.addGrants(checkNotNull(pod.id), it, listOf("$ctx#read"), grantedBy = null)
    }
    assertEquals(303, consent(pod, webIdA, listOf("$ctx#read")).statusCode)
    assertEquals(303, consent(pod, webIdB, listOf("$ctx#read")).statusCode)

    podGrantsFacade.revokeAllWebIdGrants(pod.hosted, webIdA)

    assertEquals(emptySet(), appGrants(pod, webIdA))
    assertEquals(setOf("$ctx#read"), appGrants(pod, webIdB))
    assertFalse(podWebIdGrantsDao.fetchGrantStrings(checkNotNull(pod.id), listOf(webIdB)).isEmpty())
  }

  // ── helpers ─────────────────────────────────────────────────────────────────

  /** A fresh non-owner's WebID. */
  private fun newPerson(): String {
    val user = sempodsTestFactory.newOwner()
    return webIdUriDeriver.deriveFromEmail(checkNotNull(user.email))
  }

  private fun contextUri(podName: String, contextPath: String): String =
    "${SempodsModule.config.apiBaseUrl}${podName}/$contextPath"

  private fun createContext(pod: PodDbo, contextPath: String) {
    podContextsDao.create(
      podId = checkNotNull(pod.id),
      contextUri = contextUri(pod.name, contextPath),
      label = null,
      description = null,
      createdBy = "test",
    )
  }

  private fun appGrants(pod: PodDbo, webId: String): Set<String> =
    podGrantsDao.fetchGrantStrings(checkNotNull(pod.id), testClientId, listOf(webId))

  /** Drives the real consent submission so the tests exercise the same derivation production does. */
  private fun consent(pod: PodDbo, webId: String, scopes: List<String>, alsoKnownAs: List<String> = emptyList()) =
    signIn(pod.name, webId, alsoKnownAs).let { browser ->
    http.preparePost("${SempodsModule.config.apiBaseUrl}${pod.name}/_system/auth/authorize/consent")
      .addHeader("Content-Type", "application/x-www-form-urlencoded")
      // The session says who; the CSRF token says the form came from that session.
      .addHeader("Cookie", browser.cookie)
      .setBody(
        "client_id=${URLEncoder.encode(testClientId, "UTF-8")}" +
          "&redirect_uri=${URLEncoder.encode(testRedirectUri, "UTF-8")}" +
          "&state=cascade" +
          "&csrf=${URLEncoder.encode(browser.csrf, "UTF-8")}" +
          scopes.joinToString("") { "&scope=${URLEncoder.encode(it, "UTF-8")}" }
      )
      .setFollowRedirect(false)
      .execute()
    }
}
