package org.sempods.api.pod.system.auth

import com.google.inject.Inject
import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Updates
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.sempods.SempodsCollections
import org.sempods.SempodsIntegrationTest
import org.sempods.SempodsModule
import org.sempods.api.pod.system.auth.DelegatedAccessFlow.ConsentPage
import org.sempods.auth.core.RefreshTokenStore
import org.sempods.client.SempodsPermission
import org.sempods.client.SempodsRequestAuth
import org.sempods.client.SempodsStatusException
import org.sempods.commons.identity.WebIdUriDeriver
import org.sempods.commons.json.JsonMappers
import org.sempods.commons.okhttp.TestHttpClient
import org.sempods.commons.okhttp.TestHttpResponse
import org.sempods.management.SempodsGrantPermission
import org.sempods.management.SempodsPodGrants
import org.sempods.pods.grants.PodGrantsFacade
import org.sempods.pods.grants.SERVICE_CLIENTS_MANAGE_SCOPE
import org.sempods.pods.mongo.persist.PodDao
import org.sempods.pods.mongo.persist.PodDbo
import org.sempods.pods.mongo.persist.toHostedPod
import org.sempods.pods.mongo.persist.toPodId
import org.sempods.pods.oauth.PodRefreshTokenStore
import org.sempods.pods.oauth.PodTokenIssuer
import java.net.URI
import java.time.Instant
import java.util.Date
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * An owner console administering a pod through a delegation of `manage**`, as an application: the
 * routes under `{pod}/_system/auth/grants`, called through [SempodsPodGrants] with the token the
 * owner's consent gave it. It lists, withdraws and sets the grants anchored within its `manage**`,
 * revokes an app whose every grant lies there, widens no app's delegation, reaches no data, and
 * administers nothing once the person behind the delegation no longer holds that `manage**`. A
 * service holding `manage**` sets nothing.
 *
 * Every console token comes from the consent dialog. The people and services it administers are
 * set up through the store, as `PodGrantsEndpointHttpTest` sets them up.
 */
class ManageDelegationGrantsHttpTest : SempodsIntegrationTest() {

  @Inject
  private lateinit var http: TestHttpClient

  @Inject
  private lateinit var flow: DelegatedAccessFlow

  @Inject
  private lateinit var services: ServiceAccessFlow

  @Inject
  private lateinit var webIdUriDeriver: WebIdUriDeriver

  @Inject
  private lateinit var podGrantsFacade: PodGrantsFacade

  @Inject
  private lateinit var podDao: PodDao

  @Inject
  private lateinit var refreshTokenStore: PodRefreshTokenStore

  @Inject
  private lateinit var podTokenIssuer: PodTokenIssuer

  @Inject
  private lateinit var db: MongoDatabase

  @Test
  fun `a console the owner delegated manage on every context to lists and withdraws grants`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val note = sempodsTestFactory.seedEvent(pod = owned.pod.name, context = URI(notes))
    val bob = person()
    podGrantsFacade.addWebIdGrants(owned.hosted(), bob, listOf("$notes#read"), grantedBy = owned.webId)
    val bobsApp = mintScopedToken(owned.pod.name, listOf("$notes#read"), webId = bob)
    val sync = services.register(owned.pod)
    services.confirm(owned.pod, sync.clientId, owned.cookie, setOf("$notes#read"))
    val syncToken = services.accessToken(owned.pod, sync)
    val console = connect(owned, owned.webId, setOf(owned.everyContext))
    val grants = grants(owned, console.token)

    val holders = checkNotNull(grants.holders(notes).body)
    val counts = checkNotNull(grants.counts().body).single { it.contextIri == notes }
    // `seedEvent` writes through a person of its own, who is listed beside Bob.
    assertTrue(bob in holders.people.map { it.webId }, "${holders.people.map { it.webId }}")
    assertEquals(holders.people.size, counts.people)
    assertEquals(listOf(sync.clientId), holders.services.map { it.clientId })
    assertEquals(1, counts.services)
    assertTrue(console.clientId in holders.apps.map { it.clientId }, "the console is listed, managing every context")

    assertTrue(grants.withdrawPerson(notes, bob))
    assertTrue(grants.withdrawService(notes, sync.clientId, holders.services.single().grantsVersion))

    assertRefused(read(note, bobsApp))
    assertRefused(read(note, syncToken))
    assertRefused(read(note, console.token))
    assertTrue(checkNotNull(grants.holders(notes).body).let { after -> after.people.none { it.webId == bob } && after.services.isEmpty() })
  }

  @Test
  fun `a console withdraws another app of the owner's, and its own delegation last`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val note = sempodsTestFactory.seedEvent(pod = owned.pod.name, context = URI(notes))
    val reader = connect(owned, owned.webId, setOf("$notes#read"))
    val console = connect(owned, owned.webId, setOf(owned.everyContext))
    val grants = grants(owned, console.token)
    assertEquals(200, read(note, reader.token).statusCode)

    assertTrue(grants.withdrawApp(notes, reader.clientId))
    assertRefused(read(note, reader.token))
    // A manager withdraws a delegation anchored within its reach, its own included.
    assertTrue(grants.withdrawApp(owned.namespace, console.clientId))

    assertEquals(403, assertThrows<SempodsStatusException> { grants.counts() }.status)
  }

  @Test
  fun `a console withdraws one person's delegation, and another person's delegation to the same app stays`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val note = sempodsTestFactory.seedEvent(pod = owned.pod.name, context = URI(notes))
    val (bob, carol) = person() to person()
    listOf(bob, carol).forEach { podGrantsFacade.addWebIdGrants(owned.hosted(), it, listOf("$notes#read"), grantedBy = owned.webId) }
    val bobsApp = mintScopedToken(owned.pod.name, listOf("$notes#read"), webId = bob)
    val carolsApp = mintScopedToken(owned.pod.name, listOf("$notes#read"), webId = carol)
    val grants = ownerConsole(owned)
    val app = checkNotNull(grants.holders(notes).body).people.single { it.webId == bob }.delegations.single().clientId

    assertTrue(grants.withdrawDelegation(notes, bob, app))

    assertRefused(read(note, bobsApp))
    assertEquals(200, read(note, carolsApp).statusCode, "Carol signed in to the same app")
    assertEquals(setOf("$notes#read"), podGrantsFacade.resolveUserGrants(owned.hosted(), listOf(bob)), "Bob's own grant stays")
    val people = checkNotNull(grants.holders(notes).body).people.associateBy { it.webId }
    assertTrue(people.getValue(bob).delegations.isEmpty())
    assertEquals(listOf(app), people.getValue(carol).delegations.map { it.clientId })
    assertFalse(grants.withdrawDelegation(notes, bob, app), "nothing left to withdraw")
  }

  @Test
  fun `a console revokes an app of the owner's on every context, its refresh token is refused, and it asks for consent again`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val todo = owned.context("todo")
    val note = sempodsTestFactory.seedEvent(pod = owned.pod.name, context = URI(notes))
    val reader = newApp(owned)
    val tokens = consent(owned, owned.webId, reader, setOf("$notes#read", "$todo#read"))
    val renderedBefore = ConsentPage.of(flow.authorize(owned.pod, reader, owned.cookie))
    val grants = ownerConsole(owned)
    assertEquals(200, read(note, tokens.accessToken).statusCode)

    assertTrue(grants.revokeApp(reader.clientId))

    assertRefused(read(note, tokens.accessToken))
    assertEquals("invalid_grant", json(flow.refresh(owned.pod, reader, tokens.refreshToken))["error"])
    for (context in listOf(notes, todo)) {
      assertTrue(checkNotNull(grants.holders(context).body).apps.none { it.clientId == reader.clientId }, "gone from $context")
    }
    val stale = flow.submit(renderedBefore, owned.cookie, scopes = setOf("$notes#read"))
    assertEquals(403, stale.statusCode, "a page rendered before the revocation hands nothing back: ${stale.responseBody}")
    val again = ConsentPage.of(flow.authorize(owned.pod, reader, owned.cookie))
    assertTrue(again.ticked.none { it.startsWith(notes) || it.startsWith(todo) }, "the app asks again from nothing: ${again.ticked}")
    assertFalse(grants.revokeApp(reader.clientId), "nothing left to revoke")
  }

  @Test
  fun `a console revokes one person's app on every context, and another person's delegation to the same app stays`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val todo = owned.context("todo")
    val note = sempodsTestFactory.seedEvent(pod = owned.pod.name, context = URI(notes))
    val (bob, carol) = person() to person()
    podGrantsFacade.addWebIdGrants(owned.hosted(), bob, listOf("$notes#read", "$todo#read"), grantedBy = owned.webId)
    podGrantsFacade.addWebIdGrants(owned.hosted(), carol, listOf("$notes#read"), grantedBy = owned.webId)
    val app = newApp(owned)
    val bobs = consent(owned, bob, app, setOf("$notes#read", "$todo#read"))
    val carols = consent(owned, carol, app, setOf("$notes#read"))
    val grants = ownerConsole(owned)

    assertTrue(grants.revokeDelegation(bob, app.clientId))

    assertRefused(read(note, bobs.accessToken))
    assertEquals("invalid_grant", json(flow.refresh(owned.pod, app, bobs.refreshToken))["error"])
    assertEquals(200, read(note, carols.accessToken).statusCode, "Carol signed in to the same app")
    assertEquals(200, flow.refresh(owned.pod, app, carols.refreshToken).statusCode, "and keeps her refresh token")
    assertEquals(setOf("$notes#read", "$todo#read"), resolve(owned, bob), "Bob's own grants stay")
    for (context in listOf(notes, todo)) {
      assertTrue(checkNotNull(grants.holders(context).body).people.single { it.webId == bob }.delegations.isEmpty(), "gone from $context")
    }
    assertFalse(grants.revokeDelegation(bob, app.clientId), "nothing left to revoke")
    assertFalse(grants.revokeDelegation(owned.webId, app.clientId), "the owner's apps are revokeApp's")
  }

  @Test
  fun `revoking one app of a former owner leaves another app they delegated to`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val (revoked, kept) = newApp(owned) to newApp(owned)
    consent(owned, owned.webId, revoked, setOf("$notes#read"))
    consent(owned, owned.webId, kept, setOf("$notes#read"))
    val newOwner = person()
    podDao.setOwner(checkNotNull(owned.pod.id), newOwner)
    val grants = grants(owned, connect(owned, newOwner, setOf(owned.everyContext)).token)

    assertTrue(grants.revokeDelegation(owned.webId, revoked.clientId))

    val podId = checkNotNull(owned.pod.id).toPodId()
    // Nothing backs the former owner's delegations any more; ending them is not this revocation's.
    assertEquals(setOf("$notes#read"), podGrantsFacade.appGrants(podId, kept.clientId, listOf(owned.webId)))
    assertTrue(refreshTokenStore.liveFamilies(podId, kept.clientId, listOf(owned.webId)).isNotEmpty())
  }

  @Test
  fun `a subtree console revokes an app whose every grant lies within its reach, and is refused one reaching beyond it`() {
    val owned = ownedPod()
    val family = owned.context("family")
    val kids = owned.context("family/kids")
    val notes = owned.context("notes")
    val (bob, dan) = person() to person()
    podGrantsFacade.addWebIdGrants(owned.hosted(), bob, listOf("$family#manage**"), grantedBy = owned.webId)
    podGrantsFacade.addWebIdGrants(owned.hosted(), dan, listOf("$kids#read", "$notes#read"), grantedBy = owned.webId)
    val (within, beyond) = newApp(owned) to newApp(owned)
    val dansWithin = consent(owned, dan, within, setOf("$kids#read"))
    consent(owned, dan, beyond, setOf("$kids#read", "$notes#read"))
    val ownersElsewhere = connect(owned, owned.webId, setOf("$notes#read"))
    val grants = grants(owned, connect(owned, bob, setOf("$family#manage**")).token)

    val refused = assertThrows<SempodsStatusException> { grants.revokeDelegation(dan, beyond.clientId) }
    assertEquals(403, refused.status, "its notes#read lies outside the console's reach")
    assertFalse(grants.revokeApp(ownersElsewhere.clientId), "an app holding nothing within its reach")

    assertTrue(grants.revokeDelegation(dan, within.clientId))
    assertEquals("invalid_grant", json(flow.refresh(owned.pod, within, dansWithin.refreshToken))["error"])
    assertTrue(grants.withdrawDelegation(kids, dan, beyond.clientId), "the other is withdrawn on each context within its reach")
  }

  @Test
  fun `only manage on every context revokes an app that holds refresh tokens and no grant`() {
    val owned = ownedPod()
    val family = owned.context("family")
    val bob = person()
    podGrantsFacade.addWebIdGrants(owned.hosted(), bob, listOf("$family#manage**"), grantedBy = owned.webId)
    val podId = checkNotNull(owned.pod.id).toPodId()
    refreshTokenStore.issueNewFamily(podId, owned.pod.name, "dyn:idle", owned.webId, emptySet(), PodRefreshTokenStore.Lifetime.SESSION)
    val subtree = grants(owned, connect(owned, bob, setOf("$family#manage**")).token)
    val everything = ownerConsole(owned)

    assertFalse(subtree.revokeApp("dyn:idle"), "a refresh token belongs to no context, so no subtree reaches it")
    assertTrue(refreshTokenStore.liveTokens(podId, "dyn:idle", listOf(owned.webId)).isNotEmpty())
    assertTrue(everything.revokeApp("dyn:idle"))
    assertTrue(refreshTokenStore.liveTokens(podId, "dyn:idle", listOf(owned.webId)).isEmpty())
    assertFalse(everything.revokeApp("dyn:idle"), "nothing left to revoke")

    val expired = refreshTokenStore.issueNewFamily(podId, owned.pod.name, "dyn:expired", owned.webId, emptySet(), PodRefreshTokenStore.Lifetime.SESSION)
    db.getCollection(SempodsCollections.OAUTH_REFRESH_TOKENS).updateOne(
      Filters.eq(RefreshTokenStore.Field.TOKEN_HASH, expired.token.tokenHash),
      Updates.set(RefreshTokenStore.Field.EXPIRES_AT, Date.from(Instant.now().minusSeconds(1))),
    )
    assertFalse(everything.revokeApp("dyn:expired"), "an expired refresh token holds nothing, before the reaper removes it too")
  }

  @Test
  fun `an app whose family ended with its last grant holds nothing to revoke`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val app = newApp(owned)
    val tokens = consent(owned, owned.webId, app, setOf("$notes#read"))
    // The rotation leaves the spent token standing beside its successor, for reuse detection.
    assertEquals(200, flow.refresh(owned.pod, app, tokens.refreshToken).statusCode)
    val grants = ownerConsole(owned)
    assertTrue(grants.withdrawApp(notes, app.clientId))

    assertFalse(grants.revokeApp(app.clientId), "withdrawing its last grant ended the family, its spent token included")
  }

  @Test
  fun `a console revokes a management authority the owner approved under a linked WebID`() {
    val owned = ownedPod()
    val linked = person()
    val tool = newApp(owned)
    // It writes no grant, so only the authority's row knows the linked WebID it was approved under.
    val manager = consent(owned, linked, tool, setOf(SERVICE_CLIENTS_MANAGE_SCOPE), alsoKnownAs = listOf(owned.webId), scope = SERVICE_CLIENTS_MANAGE_SCOPE)
    val grants = ownerConsole(owned)
    assertEquals(200, serviceClients(owned, manager.accessToken).statusCode)

    assertTrue(grants.revokeApp(tool.clientId))

    assertEquals(401, serviceClients(owned, manager.accessToken).statusCode, "the authority ended with the app")
    assertFalse(grants.revokeApp(tool.clientId), "nothing left to revoke")
  }

  @Test
  fun `a console revokes a management authority approved under a linked WebID before its code is exchanged`() {
    val owned = ownedPod()
    val tool = newApp(owned)
    val linkedAsOwner = signIn(owned.pod.name, person(), listOf(owned.webId)).cookie
    val code = consentCode(owned, tool, setOf(SERVICE_CLIENTS_MANAGE_SCOPE), scope = SERVICE_CLIENTS_MANAGE_SCOPE, cookie = linkedAsOwner)

    assertTrue(ownerConsole(owned).revokeApp(tool.clientId))

    assertEquals(400, flow.exchangeCode(owned.pod, tool, code).statusCode)
  }

  @Test
  fun `only manage on every context revokes an app holding an authority to manage the pod`() {
    val owned = ownedPod()
    val family = owned.context("family")
    val bob = person()
    podGrantsFacade.addWebIdGrants(owned.hosted(), bob, listOf("$family#manage**"), grantedBy = owned.webId)
    val tool = newApp(owned)
    consent(owned, owned.webId, tool, setOf("$family#read"))
    val manager = consent(owned, owned.webId, tool, setOf(SERVICE_CLIENTS_MANAGE_SCOPE), scope = SERVICE_CLIENTS_MANAGE_SCOPE)
    val subtree = grants(owned, connect(owned, bob, setOf("$family#manage**")).token)
    val everything = ownerConsole(owned)

    val refused = assertThrows<SempodsStatusException> { subtree.revokeApp(tool.clientId) }

    assertEquals(403, refused.status, "its family#read lies within family#manage**, its authority manages the whole pod")
    assertTrue("only manage** on every context ends the authority" in refused.bodyExcerpt, refused.bodyExcerpt)
    assertEquals(200, serviceClients(owned, manager.accessToken).statusCode, "and stands")
    assertTrue(everything.revokeApp(tool.clientId))
    assertEquals(401, serviceClients(owned, manager.accessToken).statusCode)
  }

  @Test
  fun `a revocation checks what the app holds under a WebID only its authority links to the owner`() {
    val owned = ownedPod()
    val family = owned.context("family")
    val notes = owned.context("notes")
    val note = sempodsTestFactory.seedEvent(pod = owned.pod.name, context = URI(notes))
    val (linked, bob) = person() to person()
    podGrantsFacade.addWebIdGrants(owned.hosted(), linked, listOf("$notes#read"), grantedBy = owned.webId)
    podGrantsFacade.addWebIdGrants(owned.hosted(), bob, listOf("$family#manage**"), grantedBy = owned.webId)
    val app = newApp(owned)
    consent(owned, owned.webId, app, setOf("$family#read"))
    // Delegated before the WebID was linked to the owner's, so no grant row links the two.
    val linkedsOwn = consent(owned, linked, app, setOf("$notes#read"))
    // A later sign-in that asserts the link is a browser of its own; `signIn` keeps the first.
    val linkedAsOwner = "sempods_pod_session=${podTokenIssuer.issueSession(owned.pod.name, linked, listOf(owned.webId))}"
    val manager = consent(owned, linked, app, setOf(SERVICE_CLIENTS_MANAGE_SCOPE), scope = SERVICE_CLIENTS_MANAGE_SCOPE, cookie = linkedAsOwner)
    val subtree = grants(owned, connect(owned, bob, setOf("$family#manage**")).token)
    val everything = ownerConsole(owned)

    val refused = assertThrows<SempodsStatusException> { subtree.revokeApp(app.clientId) }

    assertEquals(403, refused.status, "notes#read under the linked WebID lies outside family#manage**")
    assertEquals(200, read(note, linkedsOwn.accessToken).statusCode, "and stays")
    assertTrue(everything.revokeApp(app.clientId))
    assertRefused(read(note, linkedsOwn.accessToken))
    assertEquals(401, serviceClients(owned, manager.accessToken).statusCode)
  }

  @Test
  fun `a WebID only an authority links to the owner is listed as the owner, and the person routes answer for it so`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val linked = person()
    podGrantsFacade.addWebIdGrants(owned.hosted(), linked, listOf("$notes#read"), grantedBy = owned.webId)
    val tool = newApp(owned)
    // Delegated before the WebID was linked to the owner's, so no grant row links the two.
    consent(owned, linked, tool, setOf("$notes#read"))
    val grants = ownerConsole(owned)
    assertTrue(checkNotNull(grants.holders(notes).body).people.any { it.webId == linked }, "a person of its own before the link")
    val linkedAsOwner = "sempods_pod_session=${podTokenIssuer.issueSession(owned.pod.name, linked, listOf(owned.webId))}"
    consent(owned, linked, tool, setOf(SERVICE_CLIENTS_MANAGE_SCOPE), scope = SERVICE_CLIENTS_MANAGE_SCOPE, cookie = linkedAsOwner)

    val listed = checkNotNull(grants.holders(notes).body)

    assertTrue(listed.people.none { it.webId == linked }, "the authority's row links it to the owner")
    assertTrue(tool.clientId in listed.apps.map { it.clientId }, "and lists its delegation among the owner's apps")
    assertFalse(grants.withdrawPerson(notes, linked), "no person of that WebID holds anything")
    assertFalse(grants.revokeDelegation(linked, tool.clientId), "its apps are the owner's")
    assertTrue(grants.withdrawApp(notes, tool.clientId), "and withdrawn as the owner's")
    assertEquals(emptySet(), podGrantsFacade.appGrants(checkNotNull(owned.pod.id).toPodId(), tool.clientId, listOf(linked)))
  }

  @Test
  fun `the owner signed in alone removes an authority approved under a linked WebID on the consent page`() {
    val owned = ownedPod()
    val linked = person()
    val tool = newApp(owned)
    // It writes no grant, so only the authority's row knows the linked WebID it was approved under.
    val manager = consent(owned, linked, tool, setOf(SERVICE_CLIENTS_MANAGE_SCOPE), alsoKnownAs = listOf(owned.webId), scope = SERVICE_CLIENTS_MANAGE_SCOPE)
    assertEquals(200, serviceClients(owned, manager.accessToken).statusCode)

    val page = ConsentPage.of(flow.authorize(owned.pod, tool, owned.cookie))
    assertTrue(page.has("disconnectBtn"), "the page offers to remove what the app holds")
    val removed = flow.submit(page, owned.cookie, scopes = emptySet(), action = "disconnect")

    assertEquals(303, removed.statusCode, removed.responseBody)
    assertEquals("app disconnected", flow.query(removed)["error_description"])
    assertEquals(401, serviceClients(owned, manager.accessToken).statusCode, "the authority ended")
  }

  @Test
  fun `only manage on every context revokes an authority approved and not yet exchanged, and its code is refused`() {
    val owned = ownedPod()
    val family = owned.context("family")
    val bob = person()
    podGrantsFacade.addWebIdGrants(owned.hosted(), bob, listOf("$family#manage**"), grantedBy = owned.webId)
    val tool = newApp(owned)
    consent(owned, owned.webId, tool, setOf("$family#read"))
    // A management consent writes no grant, and the authority's row is written at the exchange.
    val code = consentCode(owned, tool, setOf(SERVICE_CLIENTS_MANAGE_SCOPE), scope = SERVICE_CLIENTS_MANAGE_SCOPE)
    val subtree = grants(owned, connect(owned, bob, setOf("$family#manage**")).token)
    val everything = ownerConsole(owned)

    val refused = assertThrows<SempodsStatusException> { subtree.revokeApp(tool.clientId) }

    assertEquals(403, refused.status, "the approved authority manages the whole pod before its code is exchanged")
    assertTrue(everything.revokeApp(tool.clientId))
    assertFalse(everything.revokeApp(tool.clientId), "the code the revocation refused holds nothing")
    val exchanged = flow.exchangeCode(owned.pod, tool, code)
    assertEquals(400, exchanged.statusCode, exchanged.responseBody)
    assertTrue("invalid_grant" in exchanged.responseBody, exchanged.responseBody)
  }

  @Test
  fun `an approved authority a later consent superseded is not counted in a revocation`() {
    val owned = ownedPod()
    val family = owned.context("family")
    val bob = person()
    podGrantsFacade.addWebIdGrants(owned.hosted(), bob, listOf("$family#manage**"), grantedBy = owned.webId)
    val tool = newApp(owned)
    val superseded = consentCode(owned, tool, setOf(SERVICE_CLIENTS_MANAGE_SCOPE), scope = SERVICE_CLIENTS_MANAGE_SCOPE)
    consent(owned, owned.webId, tool, setOf("$family#read"))
    val subtree = grants(owned, connect(owned, bob, setOf("$family#manage**")).token)

    assertTrue(subtree.revokeApp(tool.clientId), "family#read lies within family#manage**, and the earlier code no longer redeems")
    assertEquals(400, flow.exchangeCode(owned.pod, tool, superseded).statusCode)
  }

  @Test
  fun `a subtree console withdraws a delegation anchored within its reach, and is refused one inherited there or outside it`() {
    val owned = ownedPod()
    val family = owned.context("family")
    val kids = owned.context("family/kids")
    val notes = owned.context("notes")
    val inFamily = sempodsTestFactory.seedEvent(pod = owned.pod.name, context = URI(family))
    val inNotes = sempodsTestFactory.seedEvent(pod = owned.pod.name, context = URI(notes))
    val (bob, dan) = person() to person()
    podGrantsFacade.addWebIdGrants(owned.hosted(), bob, listOf("$family#manage**"), grantedBy = owned.webId)
    podGrantsFacade.addWebIdGrants(owned.hosted(), dan, listOf("$family#read**", "$notes#read"), grantedBy = owned.webId)
    val dansApp = mintScopedToken(owned.pod.name, listOf("$family#read**", "$notes#read"), webId = dan)
    val console = connect(owned, bob, setOf("$family#manage**"))
    val grants = grants(owned, console.token)
    val app = checkNotNull(grants.holders(family).body).people.single { it.webId == dan }.delegations.single().clientId

    assertEquals(403, assertThrows<SempodsStatusException> { grants.withdrawDelegation(notes, dan, app) }.status, "notes is outside its reach")
    val inherited = assertThrows<SempodsStatusException> { grants.withdrawDelegation(kids, dan, app) }
    assertEquals(409, inherited.status)
    assertTrue(family in inherited.bodyExcerpt, "the error document names the ancestor: ${inherited.bodyExcerpt}")

    assertTrue(grants.withdrawDelegation(family, dan, app))
    assertRefused(read(inFamily, dansApp))
    assertEquals(200, read(inNotes, dansApp).statusCode, "its grant outside the console's reach stays")
    // Bob's console withdraws its own delegation last, under Bob.
    assertTrue(grants.withdrawDelegation(family, bob, console.clientId))
    assertEquals(403, assertThrows<SempodsStatusException> { grants.counts() }.status)
    assertEquals(setOf("$family#manage**"), podGrantsFacade.resolveUserGrants(owned.hosted(), listOf(bob)), "Bob keeps his manage")
  }

  @Test
  fun `a subtree console sees and changes only what is anchored within its reach`() {
    val owned = ownedPod()
    val family = owned.context("family")
    val kids = owned.context("family/kids")
    val notes = owned.context("notes")
    val (bob, carol, dan) = Triple(person(), person(), person())
    podGrantsFacade.addWebIdGrants(owned.hosted(), bob, listOf("$kids#manage**"), grantedBy = owned.webId)
    podGrantsFacade.addWebIdGrants(owned.hosted(), carol, listOf("$family#write**"), grantedBy = owned.webId)
    podGrantsFacade.addWebIdGrants(owned.hosted(), dan, listOf("$kids#read"), grantedBy = owned.webId)
    val console = connect(owned, bob, setOf("$kids#manage**"))
    val grants = grants(owned, console.token)

    assertEquals(listOf(kids), checkNotNull(grants.counts().body).map { it.contextIri })
    // Carol's `family#write**` reaches `family/kids`, and is anchored above the reach.
    assertEquals(setOf(bob, dan), checkNotNull(grants.holders(kids).body).people.mapTo(mutableSetOf()) { it.webId })
    for (outside in listOf(family, notes, owned.namespace, owned.contextIri("nowhere"))) {
      assertEquals(403, assertThrows<SempodsStatusException> { grants.holders(outside) }.status, outside)
    }
    assertEquals(403, assertThrows<SempodsStatusException> { grants.withdrawPerson(family, carol) }.status)
    assertFalse(grants.withdrawPerson(kids, carol), "Carol holds nothing within its reach there")
    assertEquals(setOf("$family#write**"), podGrantsFacade.resolveUserGrants(owned.hosted(), listOf(carol)))

    assertTrue(grants.withdrawPerson(kids, dan))
    assertEquals(emptySet(), podGrantsFacade.resolveUserGrants(owned.hosted(), listOf(dan)))
  }

  @Test
  fun `a subtree console learns nothing about a service it does not see`() {
    val owned = ownedPod()
    val kids = owned.context("family/kids")
    val notes = owned.context("notes")
    val bob = person()
    podGrantsFacade.addWebIdGrants(owned.hosted(), bob, listOf("$kids#manage**"), grantedBy = owned.webId)
    val hidden = services.register(owned.pod, name = "Hidden Sync")
    services.confirm(owned.pod, hidden.clientId, owned.cookie, setOf("$notes#read"))
    val seen = services.register(owned.pod, name = "Kids Sync")
    services.confirm(owned.pod, seen.clientId, owned.cookie, setOf("$kids#read", "$notes#read"))
    val console = connect(owned, bob, setOf("$kids#manage**"))

    // No grants version, stale or not, tells the console that a service outside its reach exists.
    assertEquals(404, withdrawService(owned, kids, hidden.clientId, console.token, ifMatch = "\"999\"").statusCode)
    assertEquals(412, withdrawService(owned, kids, seen.clientId, console.token, ifMatch = "\"999\"").statusCode)
  }

  @Test
  fun `a console the owner delegated every context to sets a person's grants, and the person can delegate them`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val note = sempodsTestFactory.seedEvent(pod = owned.pod.name, context = URI(notes))
    val bob = person()
    podGrantsFacade.addWebIdGrants(owned.hosted(), bob, listOf("$notes#read"), grantedBy = owned.webId)
    val grants = ownerConsole(owned)

    val set = checkNotNull(grants.setPerson(notes, bob, setOf(SempodsGrantPermission.READ, SempodsGrantPermission.WRITE)).body)

    assertEquals(bob, set.webId)
    assertEquals(setOf(SempodsPermission.READ, SempodsPermission.WRITE), set.permissions)
    assertEquals(setOf("$notes#read", "$notes#write"), resolve(owned, bob))
    // Bob's own consent is what hands it to an app of his: the dialog offers only what he holds.
    assertEquals(200, read(note, connect(owned, bob, setOf("$notes#read", "$notes#write")).token).statusCode)
  }

  @Test
  fun `a subtree console sets grants within its reach, and is refused above it, beside it and on the namespace`() {
    val owned = ownedPod()
    val family = owned.context("family")
    val kids = owned.context("family/kids")
    val school = owned.context("family/kids/school")
    val notes = owned.context("notes")
    val (bob, carol, dan) = Triple(person(), person(), person())
    podGrantsFacade.addWebIdGrants(owned.hosted(), bob, listOf("$kids#manage**"), grantedBy = owned.webId)
    podGrantsFacade.addWebIdGrants(owned.hosted(), carol, listOf("$family#write**"), grantedBy = owned.webId)
    val grants = grants(owned, connect(owned, bob, setOf("$kids#manage**")).token)

    checkNotNull(grants.setPerson(kids, dan, setOf(SempodsGrantPermission.READ_SUBTREE)).body)
    checkNotNull(grants.setPerson(school, dan, setOf(SempodsGrantPermission.WRITE)).body)
    // Carol's `family#write**` reaches `family/kids` from above the reach: her entry leaves it out.
    val carols = checkNotNull(grants.setPerson(kids, carol, setOf(SempodsGrantPermission.MANAGE_SUBTREE)).body)
    assertEquals(listOf(SempodsGrantPermission.MANAGE_SUBTREE to null), carols.grants.map { it.permission to it.inheritedFrom })
    assertEquals(setOf(SempodsPermission.MANAGE), carols.permissions)

    for (outside in listOf(family, notes, owned.namespace, owned.contextIri("nowhere"))) {
      assertEquals(403, assertThrows<SempodsStatusException> { grants.setPerson(outside, dan, setOf(SempodsGrantPermission.READ)) }.status, outside)
    }
    assertEquals(404, assertThrows<SempodsStatusException> { grants.setPerson(owned.contextIri("family/kids/nowhere"), dan, setOf(SempodsGrantPermission.READ)) }.status)
    assertEquals(setOf("$kids#read**", "$school#write"), resolve(owned, dan))
    assertEquals(setOf("$family#write**", "$kids#manage**"), resolve(owned, carol))
  }

  @Test
  fun `a person is given the reading and the management of every context on the namespace, and no writing there`() {
    // `SPS-GRANT-005`: the namespace takes `read**` and `manage**` alone.
    val owned = ownedPod()
    val grants = ownerConsole(owned)
    val (bob, carol) = person() to person()

    checkNotNull(grants.setPerson(owned.namespace, bob, setOf(SempodsGrantPermission.READ_SUBTREE, SempodsGrantPermission.MANAGE_SUBTREE)).body)
    checkNotNull(grants.setPerson(owned.namespace, carol, setOf(SempodsGrantPermission.READ_SUBTREE)).body)
    for (permission in listOf(SempodsGrantPermission.READ, SempodsGrantPermission.WRITE, SempodsGrantPermission.WRITE_SUBTREE)) {
      val refused = assertThrows<SempodsStatusException> { grants.setPerson(owned.namespace, carol, setOf(permission)) }
      assertEquals(400, refused.status, refused.bodyExcerpt)
      assertTrue("read** and manage**" in refused.bodyExcerpt, refused.bodyExcerpt)
    }

    assertEquals(setOf("${owned.namespace}#read**", "${owned.namespace}#manage**"), resolve(owned, bob))
    assertEquals(setOf("${owned.namespace}#read**"), resolve(owned, carol))
    // A context created afterwards is reached too, and Carol's app is offered what she may read there.
    val later = owned.context("later")
    val note = sempodsTestFactory.seedEvent(pod = owned.pod.name, context = URI(later))
    val people = checkNotNull(grants.holders(later).body).people.associateBy { it.webId }
    assertEquals(setOf(SempodsPermission.READ, SempodsPermission.MANAGE), people.getValue(bob).permissions)
    assertEquals(setOf(SempodsPermission.READ), people.getValue(carol).permissions)
    val carols = connect(owned, carol, setOf("$later#read"))
    assertEquals(200, read(note, carols.token).statusCode)

    // Taking `read**` away leaves `manage**`, and the app that read through it.
    checkNotNull(grants.setPerson(owned.namespace, carol, setOf(SempodsGrantPermission.MANAGE_SUBTREE)).body)
    assertRefused(read(note, carols.token))
  }

  @Test
  fun `a console refuses the bare manage of 0_3 as an unknown permission`() {
    // `SPS-GRANT-006`: `manage` exists as `manage**` alone.
    val owned = ownedPod()
    val notes = owned.context("notes")
    val console = connect(owned, owned.webId, setOf(owned.everyContext))
    val bob = person()

    assertEquals(400, setPerson(owned, notes, bob, console.token, """{"permissions":["manage"]}""").statusCode)
    assertEquals(200, setPerson(owned, notes, bob, console.token, """{"permissions":["manage**"]}""").statusCode)
    assertEquals(setOf("$notes#manage**"), resolve(owned, bob))
  }

  @Test
  fun `an app whose consent gave no manage, and a service holding manage, set no person's grants`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val bob = person()
    podGrantsFacade.addWebIdGrants(owned.hosted(), bob, listOf("$notes#read"), grantedBy = owned.webId)
    val writer = connect(owned, owned.webId, setOf("$notes#write**"))
    val sync = services.register(owned.pod)
    services.confirm(owned.pod, sync.clientId, owned.cookie, setOf("$notes#write**", "$notes#manage**"))
    val syncToken = services.accessToken(owned.pod, sync)
    assertEquals(200, grants(owned, syncToken).holders(notes).status, "the service's manage lists the grants")

    for ((token, description) in listOf(writer.token to "manages no context", syncToken to "sets no person's")) {
      val set = setPerson(owned, notes, bob, token, """{"permissions":["write"]}""")
      assertEquals(403, set.statusCode, set.responseBody)
      assertEquals("insufficient_scope", json(set)["error"])
      assertTrue(description in json(set)["error_description"] as String, set.responseBody)
    }
    assertEquals(setOf("$notes#read"), resolve(owned, bob))
  }

  @Test
  fun `setting a person's grants widens no app's delegation, the console's own included`() {
    val owned = ownedPod()
    val family = owned.context("family")
    val photo = sempodsTestFactory.seedEvent(pod = owned.pod.name, context = URI(family))
    val (bob, dan) = person() to person()
    podGrantsFacade.addWebIdGrants(owned.hosted(), bob, listOf("$family#manage**"), grantedBy = owned.webId)
    podGrantsFacade.addWebIdGrants(owned.hosted(), dan, listOf("$family#read"), grantedBy = owned.webId)
    val dansApp = connect(owned, dan, setOf("$family#read"))
    val console = connect(owned, bob, setOf("$family#manage**"))
    val grants = grants(owned, console.token)

    grants.setPerson(family, dan, setOf(SempodsGrantPermission.READ_SUBTREE, SempodsGrantPermission.WRITE_SUBTREE))
    // Bob gives himself the data as well; the console holds only the manage he delegated to it.
    grants.setPerson(family, bob, setOf(SempodsGrantPermission.MANAGE_SUBTREE, SempodsGrantPermission.WRITE_SUBTREE))

    assertEquals(setOf("$family#read**", "$family#write**"), resolve(owned, dan))
    assertEquals(setOf("$family#manage**", "$family#write**"), resolve(owned, bob))
    val people = checkNotNull(grants.holders(family).body).people.associateBy { it.webId }
    assertEquals(setOf(SempodsPermission.READ), people.getValue(dan).delegations.single { it.clientId == dansApp.clientId }.permissions)
    assertEquals(setOf(SempodsPermission.MANAGE), people.getValue(bob).delegations.single { it.clientId == console.clientId }.permissions)
    assertRefused(read(photo, console.token))
    assertEquals(200, read(photo, dansApp.token).statusCode)
  }

  @Test
  fun `a console that sets its person's grants without manage ends its own manage there`() {
    val owned = ownedPod()
    val family = owned.context("family")
    val bob = person()
    podGrantsFacade.addWebIdGrants(owned.hosted(), bob, listOf("$family#manage**"), grantedBy = owned.webId)
    val console = connect(owned, bob, setOf("$family#manage**"))

    // The set replaces Bob's grants on `family`: `write**` alone takes his `manage**`, and the console's with it.
    val set = setPerson(owned, family, bob, console.token, """{"permissions":["write**"]}""")

    assertEquals(200, set.statusCode, set.responseBody)
    assertEquals(setOf("$family#write**"), resolve(owned, bob))
    assertEquals(403, assertThrows<SempodsStatusException> { grants(owned, console.token).holders(family) }.status)
  }

  @Test
  fun `the consent for manage says the app gives others access without asking, and a service's that it only withdraws`() {
    val owned = ownedPod()
    owned.context("notes")
    val app = flow.register(owned.pod, redirectUri = "http://localhost:5173/callback/${UUID.randomUUID()}")
    val sync = services.register(owned.pod)

    val appDialog = words(flow.authorize(owned.pod, app, owned.cookie).responseBody)
    val serviceDialog = words(services.open(owned.pod, sync.clientId, owned.cookie).responseBody)

    for (dialog in listOf(appDialog, serviceDialog)) {
      assertTrue("deleting it with all its contents" in dialog && "all current and future subareas" in dialog)
    }
    assertTrue("give others access without asking you each time" in appDialog)
    assertTrue("until withdrawn, even after you disconnect the app" in appDialog)
    assertTrue("see and withdraw others" in serviceDialog)
    assertFalse("give others access" in serviceDialog)
  }

  @Test
  fun `a console loses its access when the owner changes`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    owned.context("photos")
    val console = connect(owned, owned.webId, setOf(owned.everyContext))
    val grants = grants(owned, console.token)
    assertEquals(200, grants.holders(notes).status)
    assertEquals(listOf("manage"), catalogue(owned, console.token)[notes])

    val newOwner = webIdUriDeriver.deriveFromEmail(sempodsTestFactory.newOwner().email)
    podDao.setOwner(checkNotNull(owned.pod.id), newOwner)

    assertEquals(emptyMap(), catalogue(owned, console.token), "the catalogue reports no manage that no longer stands")
    assertEquals(404, http.prepareGet(notes).addHeader("Authorization", "Bearer ${console.token}").addHeader("Accept", "application/json").execute().statusCode)
    assertEquals(403, assertThrows<SempodsStatusException> { grants.counts() }.status)
    assertEquals(403, assertThrows<SempodsStatusException> { grants.holders(notes) }.status)
    assertEquals(403, assertThrows<SempodsStatusException> { grants.withdrawApp(owned.namespace, console.clientId) }.status)
    assertEquals(403, contextChange(owned, "notes/2026", console.token, create = true).statusCode)
    assertEquals(403, contextChange(owned, "photos", console.token, create = false).statusCode)
  }

  @Test
  fun `a console loses its access when the person's manage grant ends`() {
    val owned = ownedPod()
    val family = owned.context("family")
    val bob = person()
    podGrantsFacade.addWebIdGrants(owned.hosted(), bob, listOf("$family#manage**"), grantedBy = owned.webId)
    val bobsConsole = grants(owned, connect(owned, bob, setOf("$family#manage**")).token)
    val ownersConsole = ownerConsole(owned)
    assertEquals(200, bobsConsole.holders(family).status)

    assertTrue(ownersConsole.withdrawPerson(family, bob))

    assertEquals(403, assertThrows<SempodsStatusException> { bobsConsole.holders(family) }.status)
    assertEquals(403, assertThrows<SempodsStatusException> { bobsConsole.counts() }.status)
    assertEquals(403, assertThrows<SempodsStatusException> { bobsConsole.setPerson(family, person(), setOf(SempodsGrantPermission.READ)) }.status)
  }

  @Test
  fun `a console the owner delegated under a linked WebID still manages`() {
    val owned = ownedPod()
    val notes = owned.context("notes")
    val linked = person()
    val console = connect(owned, linked, setOf(owned.everyContext), alsoKnownAs = listOf(owned.webId))

    assertEquals(200, grants(owned, console.token).holders(notes).status)
  }

  /** A token from the consent dialog for an app of its own ([newApp]), as [webId] signed in, with [scopes] ticked. */
  private fun connect(owned: Owned, webId: String, scopes: Set<String>, alsoKnownAs: List<String> = emptyList()): Console {
    val app = newApp(owned)
    return Console(app.clientId, consent(owned, webId, app, scopes, alsoKnownAs).accessToken)
  }

  /** An app of its own: the pod answers a registration it holds already with the same client. */
  private fun newApp(owned: Owned): DelegatedAccessFlow.App =
    flow.register(owned.pod, redirectUri = "http://localhost:5173/callback/${UUID.randomUUID()}")

  /**
   * [app] connected through the consent dialog as [webId] signed in, with [scopes] ticked: its
   * access and refresh token. A [scope] the app asks for opens a screen of its own, such as a
   * privileged one. [cookie] is the browser it runs in, the one [signIn] keeps for [webId] by default.
   */
  private fun consent(
    owned: Owned,
    webId: String,
    app: DelegatedAccessFlow.App,
    scopes: Set<String>,
    alsoKnownAs: List<String> = emptyList(),
    scope: String? = null,
    cookie: String = signIn(owned.pod.name, webId, alsoKnownAs).cookie,
  ): DelegatedAccessFlow.Tokens {
    val exchanged = flow.exchangeCode(owned.pod, app, consentCode(owned, app, scopes, scope, cookie))
    assertEquals(200, exchanged.statusCode, exchanged.responseBody)
    return DelegatedAccessFlow.Tokens.of(exchanged)
  }

  /** The code [consent] exchanges, left unexchanged. Signed in as the owner unless [cookie] says otherwise. */
  private fun consentCode(
    owned: Owned,
    app: DelegatedAccessFlow.App,
    scopes: Set<String>,
    scope: String? = null,
    cookie: String = owned.cookie,
  ): String {
    // Managing every context is offered to an app that asks for it, and to no other.
    val details = if (owned.everyContext in scopes) DelegatedAccessFlow.detailsOf(scopes) else null
    val page = ConsentPage.of(flow.authorize(owned.pod, app, cookie, scope = scope, details = details))
    val submitted = flow.submit(page, cookie, scopes = scopes)
    assertEquals(303, submitted.statusCode, submitted.responseBody)
    return flow.codeFrom(submitted)
  }

  private class Console(val clientId: String, val token: String)

  /** The owner's console, with `manage**` on every context. */
  private fun ownerConsole(owned: Owned): SempodsPodGrants =
    grants(owned, connect(owned, owned.webId, setOf(owned.everyContext)).token)

  private fun grants(owned: Owned, token: String): SempodsPodGrants =
    podAccess.sessionFor(owned.pod.name, SempodsRequestAuth.bearer(token)).let { SempodsPodGrants(it.session, it.calls) }

  /** `GET {pod}/_system/auth/service-clients` with [token]: 200 while a `service-clients:manage` authority stands. */
  private fun serviceClients(owned: Owned, token: String): TestHttpResponse =
    http.prepareGet("${podBase(owned)}/_system/auth/service-clients").addHeader("Authorization", "Bearer $token").execute()

  private fun contextChange(owned: Owned, path: String, token: String, create: Boolean): TestHttpResponse {
    val url = "${podBase(owned)}/_system/contexts/$path"
    val request = if (create) http.preparePut(url).addHeader("Content-Type", "application/json").setBody("{}") else http.prepareDelete(url)
    return request.addHeader("Authorization", "Bearer $token").execute()
  }

  private fun setPerson(owned: Owned, context: String, webId: String, token: String, body: String): TestHttpResponse =
    http.preparePut("${grantsOf(owned, context)}/people/${b64(webId)}")
      .addHeader("Authorization", "Bearer $token")
      .addHeader("Content-Type", "application/json")
      .setBody(body)
      .execute()

  /** The grants [webId] holds on the pod, as the store resolves them. */
  private fun resolve(owned: Owned, webId: String): Set<String> = podGrantsFacade.resolveUserGrants(owned.hosted(), listOf(webId))

  /** A page's text with every run of whitespace one space, so a sentence the template wraps reads whole. */
  private fun words(html: String): String = html.replace(Regex("\\s+"), " ")

  private fun withdrawService(owned: Owned, context: String, clientId: String, token: String, ifMatch: String): TestHttpResponse =
    http.prepareDelete("${grantsOf(owned, context)}/services/${b64(clientId)}")
      .addHeader("Authorization", "Bearer $token")
      .addHeader("If-Match", ifMatch)
      .execute()

  /** The context catalogue as [token] sees it: each context's IRI and what the caller may do there. */
  @Suppress("UNCHECKED_CAST")
  private fun catalogue(owned: Owned, token: String): Map<String, List<String>> {
    val response = http.prepareGet("${podBase(owned)}/_system/contexts")
      .addHeader("Authorization", "Bearer $token")
      .addHeader("Accept", "application/json")
      .execute()
    assertEquals(200, response.statusCode, response.responseBody)
    return (json(response)["contexts"] as List<Map<String, Any?>>)
      .associate { it["context_iri"] as String to it["permissions"] as List<String> }
  }

  private fun read(resource: URI, bearer: String): TestHttpResponse =
    http.prepareGet(resource.toString()).addHeader("Authorization", "Bearer $bearer").addHeader("Accept", "application/n-quads").execute()

  private fun assertRefused(response: TestHttpResponse) =
    assertTrue(response.statusCode == 403 || response.statusCode == 404, "status=${response.statusCode} body=${response.responseBody}")

  private fun grantsOf(owned: Owned, context: String) = "${podBase(owned)}/_system/auth/grants/${b64(context)}"

  private fun b64(value: String) = org.sempods.commons.utils.UriEncodingUtil.encodeUriToUrlSafeBase64(URI(value))

  private fun person() = webIdUriDeriver.deriveFromEmail(sempodsTestFactory.newOwner().email)

  @Suppress("UNCHECKED_CAST")
  private fun json(response: TestHttpResponse): Map<String, Any?> =
    JsonMappers.default().readValue(response.responseBody, Map::class.java) as Map<String, Any?>

  private fun podBase(owned: Owned) = "${SempodsModule.config.apiBaseUrl}${owned.pod.name}"

  private inner class Owned(val pod: PodDbo, val webId: String) {
    val cookie: String get() = signIn(pod.name, webId).cookie

    /** `{pod}/_system/contexts`, the anchor of a `manage**` reaching every context. */
    val namespace: String get() = "${podBase(this)}/_system/contexts"

    /** The grant on the separate area management screen. */
    val everyContext: String get() = "$namespace#manage**"

    /** The pod as it is stored now, its current owner included. */
    fun hosted() = checkNotNull(podDao.fetchByName(pod.name)).toHostedPod(sempodsUriBuilder)

    fun contextIri(path: String): String = sempodsUriBuilder.buildContext(pod.name, path).toString()

    /** Registers a private context at [path] and answers its IRI. */
    fun context(path: String): String {
      val uri = sempodsUriBuilder.buildContext(pod.name, path)
      podFacade.createContext(podName = pod.name, contextUri = uri, public = false, label = path, description = null)
      return uri.toString()
    }
  }

  private fun ownedPod(): Owned {
    val owner = sempodsTestFactory.newOwner()
    return Owned(sempodsTestFactory.newPod(ownerUser = owner, createPublicContext = false), webIdUriDeriver.deriveFromEmail(owner.email))
  }
}
