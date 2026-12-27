package org.sempods.management

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockserver.model.HttpRequest.request
import org.mockserver.model.HttpResponse.response
import org.sempods.client.SempodsDecodingException
import org.sempods.client.SempodsPermission
import org.sempods.client.SempodsPodBase
import org.sempods.client.SempodsRequestAuth
import org.sempods.client.SempodsSession
import org.sempods.client.SempodsStatusException
import org.sempods.testsupport.MockPodTest
import java.time.Instant
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What each grant-management operation puts on the wire, and what it reads back. */
class SempodsPodGrantsHttpTest : MockPodTest() {

  private val grants by lazy {
    SempodsPodGrants(SempodsSession(SempodsPodBase.of("$origin/alice"), SempodsRequestAuth.bearer("tok-1")), client)
  }

  private val notes = "https://pods.example/alice/_system/contexts/notes"

  private val work = "https://pods.example/alice/_system/contexts/notes/work"

  private fun b64(value: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(Charsets.UTF_8))

  private fun answer(path: String, status: Int, body: String = "") {
    server.`when`(request().withPath(path)).respond(response().withStatusCode(status).withBody(body))
  }

  @Test
  fun `the counts of an older pod, which sends no managers, read as nobody only managing`() {
    answer("/alice/_system/auth/grants", 200, """{"contexts":[{"context_iri":"$notes","people":2,"apps":1,"services":0}]}""")

    val counts = checkNotNull(grants.counts().body)

    assertEquals(
      listOf(SempodsContextHolderCounts.of(notes, people = 2, apps = 1, services = 0, managers = SempodsManagerCounts.of(0, 0, 0))),
      counts,
    )
  }

  @Test
  fun `managers that are sent but are not an object are a decoding failure`() {
    answer(
      "/alice/_system/auth/grants", 200,
      """{"contexts":[{"context_iri":"$notes","people":0,"apps":0,"services":0,"managers":3}]}""",
    )

    assertThrows<SempodsDecodingException> { grants.counts() }
  }

  @Test
  fun `the counts are read for every context at once, with those who only manage it apart`() {
    answer(
      "/alice/_system/auth/grants", 200,
      """{"contexts":[{"context_iri":"$notes","people":2,"apps":1,"services":0,"managers":{"people":1,"apps":0,"services":1}}]}""",
    )

    val counts = checkNotNull(grants.counts().body)

    assertEquals(
      listOf(
        SempodsContextHolderCounts.of(
          notes, people = 2, apps = 1, services = 0, managers = SempodsManagerCounts.of(people = 1, apps = 0, services = 1),
        ),
      ),
      counts,
    )
    val sent = server.retrieveRecordedRequests(request()).single()
    assertEquals("GET", sent.method.value)
    assertEquals("Bearer tok-1", sent.getFirstHeader("Authorization"))
  }

  @Test
  fun `the holders of a context are addressed by its IRI in base64url and read grouped`() {
    answer(
      "/alice/_system/auth/grants/${b64(work)}", 200,
      """{"context_iri":"$work",""" +
        """"people":[{"web_id":"https://id.example/bob","permissions":["read","write","manage"],""" +
        """"grants":[{"permission":"read","inherited_from":null},{"permission":"write**","inherited_from":"$notes"},""" +
        """{"permission":"manage**","inherited_from":"https://pods.example/alice/_system/contexts"}],""" +
        """"delegations":[{"client_id":"dyn:notes","client_name":"Notes","permissions":["read"],""" +
        """"grants":[{"permission":"read","inherited_from":null}],"last_used_at":"2026-11-26T09:14:00Z"}]}],""" +
        """"apps":[{"client_id":"did:web:app.example","permissions":["write"],"grants":[{"permission":"write","inherited_from":null}]}],""" +
        """"services":[{"client_id":"svc:1","client_name":"Notes Sync","permissions":["read"],""" +
        """"grants":[{"permission":"read","inherited_from":null}],"last_used_at":"2026-11-25T08:00:00Z","grants_version":3},""" +
        """{"client_id":"svc:2","permissions":["manage"],"grants":[{"permission":"manage**","inherited_from":"$notes"}],""" +
        """"grants_version":1}]}""",
    )

    val holders = checkNotNull(grants.holders(work).body)

    assertEquals(work, holders.contextIri)
    val bob = holders.people.single()
    assertEquals(setOf(SempodsPermission.READ, SempodsPermission.WRITE, SempodsPermission.MANAGE), bob.permissions)
    assertTrue(bob.grants[0].isDirect)
    assertEquals(SempodsGrantPermission.WRITE_SUBTREE, bob.grants[1].permission)
    assertEquals(notes, bob.grants[1].inheritedFrom)
    assertEquals(SempodsGrantPermission.MANAGE_SUBTREE, bob.grants[2].permission)
    assertTrue(bob.reachesData)
    val notesApp = bob.delegations.single()
    assertEquals("Notes", notesApp.clientName)
    assertEquals(Instant.parse("2026-11-26T09:14:00Z"), notesApp.lastUsedAt)
    val ownerApp = holders.apps.single()
    assertNull(ownerApp.clientName)
    assertNull(ownerApp.lastUsedAt, "an absent member is no recorded use")
    assertEquals(setOf(SempodsPermission.WRITE), ownerApp.permissions)
    assertTrue(ownerApp.reachesData, "writing without reading reaches the data too")
    assertEquals(3L, holders.services[0].grantsVersion)
    assertTrue(holders.services[0].reachesData)
    assertFalse(holders.services[1].reachesData, "a service that only manages the context")
  }

  @Test
  fun `a body that is not the route's document is a decoding failure`() {
    answer(
      "/alice/_system/auth/grants/${b64(notes)}", 200,
      """{"context_iri":"$notes","people":[],"apps":[{"client_id":"a","permissions":[],"grants":[],"last_used_at":"1700000000"}],"services":[]}""",
    )
    answer(
      "/alice/_system/auth/grants", 200,
      """{"contexts":[{"context_iri":"$notes","people":-1,"apps":0,"services":0,"managers":{"people":0,"apps":0,"services":0}}]}""",
    )

    assertThrows<SempodsDecodingException> { grants.holders(notes) }
    assertThrows<SempodsDecodingException> { grants.counts() }
  }

  @Test
  fun `a permission this client does not know is a decoding failure`() {
    answer(
      "/alice/_system/auth/grants/${b64(notes)}", 200,
      """{"context_iri":"$notes","people":[],"apps":[{"client_id":"a","permissions":["append"],"grants":[]}],"services":[]}""",
    )

    assertThrows<SempodsDecodingException> { grants.holders(notes) }
  }

  @Test
  fun `withdrawing a person, one of their delegations, an app and a service sends a DELETE to the holder's route`() {
    answer("/alice/_system/auth/grants/${b64(notes)}/people/${b64("https://id.example/bob")}", 204)
    answer("/alice/_system/auth/grants/${b64(notes)}/people/${b64("https://id.example/bob")}/apps/${b64("dyn:notes")}", 204)
    answer("/alice/_system/auth/grants/${b64(notes)}/apps/${b64("dyn:notes")}", 404)
    answer("/alice/_system/auth/grants/${b64(notes)}/services/${b64("svc:1")}", 204)

    assertTrue(grants.withdrawPerson(notes, "https://id.example/bob"))
    assertTrue(grants.withdrawDelegation(notes, "https://id.example/bob", "dyn:notes"))
    assertFalse(grants.withdrawApp(notes, "dyn:notes"), "404: nothing held there")
    assertTrue(grants.withdrawService(notes, "svc:1", grantsVersion = 3))

    val sent = server.retrieveRecordedRequests(request())
    assertEquals(listOf("DELETE", "DELETE", "DELETE", "DELETE"), sent.map { it.method.value })
    assertEquals("\"3\"", sent.last().getFirstHeader("If-Match"), "the version as a strong ETag")
    assertTrue(sent.dropLast(1).all { it.getFirstHeader("If-Match").isEmpty() })
  }

  @Test
  fun `revoking an app or one person's app sends a DELETE to the holder's route without a context`() {
    answer("/alice/_system/auth/grants/apps/${b64("dyn:notes")}", 204)
    answer("/alice/_system/auth/grants/people/${b64("https://id.example/bob")}/apps/${b64("dyn:notes")}", 404)
    answer("/alice/_system/auth/grants/apps/${b64("dyn:wide")}", 403, """{"error":"insufficient_scope"}""")

    assertTrue(grants.revokeApp("dyn:notes"))
    assertFalse(grants.revokeDelegation("https://id.example/bob", "dyn:notes"), "404: nothing to revoke")
    assertEquals(403, assertThrows<SempodsStatusException> { grants.revokeApp("dyn:wide") }.status, "a grant beyond the token's reach")

    val sent = server.retrieveRecordedRequests(request())
    assertEquals(listOf("DELETE", "DELETE", "DELETE"), sent.map { it.method.value })
    assertEquals(
      listOf(
        "/alice/_system/auth/grants/apps/${b64("dyn:notes")}",
        "/alice/_system/auth/grants/people/${b64("https://id.example/bob")}/apps/${b64("dyn:notes")}",
        "/alice/_system/auth/grants/apps/${b64("dyn:wide")}",
      ),
      sent.map { it.path.value },
    )
  }

  @Test
  fun `setting a person's grants sends the permissions as a PUT and reads their entry`() {
    val bob = "https://id.example/bob"
    answer(
      "/alice/_system/auth/grants/${b64(notes)}/people/${b64(bob)}", 200,
      """{"web_id":"$bob","permissions":["read","write"],"grants":[{"permission":"read","inherited_from":null},""" +
        """{"permission":"write","inherited_from":null}],"delegations":[]}""",
    )

    val person = checkNotNull(grants.setPerson(notes, bob, setOf(SempodsGrantPermission.MANAGE_SUBTREE, SempodsGrantPermission.READ_SUBTREE)).body)

    assertEquals(bob, person.webId)
    assertEquals(setOf(SempodsPermission.READ, SempodsPermission.WRITE), person.permissions)
    val sent = server.retrieveRecordedRequests(request()).single()
    assertEquals("PUT", sent.method.value)
    assertEquals("""{"permissions":["read**","manage**"]}""", sent.bodyAsString.filterNot(Char::isWhitespace), "MockServer re-indents a JSON body")
    assertThrows<IllegalArgumentException> { grants.setPerson(notes, bob, emptySet()) }
  }

  @Test
  fun `an inherited grant and a stale version are refusals carrying the pod's answer`() {
    answer("/alice/_system/auth/grants/${b64(work)}/people/${b64("https://id.example/bob")}", 409, """{"inherited_from":["$notes"]}""")
    answer("/alice/_system/auth/grants/${b64(notes)}/services/${b64("svc:1")}", 412)

    val inherited = assertThrows<SempodsStatusException> { grants.withdrawPerson(work, "https://id.example/bob") }
    assertEquals(409, inherited.status)
    assertTrue(notes in inherited.bodyExcerpt, "the error document names the ancestor")
    assertEquals(412, assertThrows<SempodsStatusException> { grants.withdrawService(notes, "svc:1", grantsVersion = 2) }.status)
  }
}
