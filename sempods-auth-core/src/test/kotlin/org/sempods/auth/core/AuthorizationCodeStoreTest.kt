package org.sempods.auth.core

import com.mongodb.client.MongoDatabase
import com.mongodb.client.model.Filters
import com.mongodb.client.model.Updates
import org.sempods.commons.utils.HashUtil.sha256Hex
import org.bson.Document
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import java.util.Date
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Mongo-backed; skipped when Mongo is unreachable so the build stays green where it is absent. */
class AuthorizationCodeStoreTest {

  companion object {
    private const val COLLECTION = "authCodes"
    private var db: MongoDatabase? = null

    @BeforeAll @JvmStatic
    fun setup() {
      db = TestMongo.database()
    }

    @AfterAll @JvmStatic
    fun teardown() {
      db?.drop()
    }
  }

  private val store = AuthorizationCodeStore(db!!, COLLECTION)
  private val raw = db!!.getCollection(COLLECTION)

  private fun issue(): String = store.issue(
    subject = "https://id.test/e/u1",
    realm = "default",
    clientId = "dyn:abc",
    scopes = setOf("read", "write"),
    redirectUri = "http://127.0.0.1:1/cb",
    codeChallenge = "challenge",
    codeChallengeMethod = "S256",
  )

  @Test
  fun `issue then consume roundtrips the entry, one-time only`() {
    val code = issue()
    val entry = store.consume(code)
    assertNotNull(entry)
    assertEquals("https://id.test/e/u1", entry.subject)
    assertEquals(setOf("read", "write"), entry.scopes)
    assertEquals("challenge", entry.codeChallenge)
    assertNull(store.consume(code), "second consume must lose (one-time use)")
  }

  @Test
  fun `peek answers the entry and leaves the code redeemable`() {
    val code = issue()

    assertEquals("dyn:abc", assertNotNull(store.peek(code)).clientId)
    assertNotNull(store.consume(code))

    assertNull(store.peek(code), "a spent code is gone for both")
  }

  @Test
  fun `a code issued before the URI set existed still names its subject`() {
    // The rolling deploy this store keeps its wire format stable for: an old node issues the code,
    // a new one redeems it. An empty set here would refuse an owner who is one — the installation
    // check asks whether any of these URIs owns the pod.
    val entry = assertNotNull(store.consume(issue()))

    assertEquals(setOf("https://id.test/e/u1"), entry.subjectUris)
  }

  @Test
  fun `the code is stored hashed, never as plaintext id`() {
    val code = issue()
    assertNull(raw.find(Filters.eq("_id", code)).firstOrNull(), "plaintext code must not be an _id")
    assertNotNull(raw.find(Filters.eq("_id", sha256Hex(code))).firstOrNull())
    store.consume(code)
  }

  @Test
  fun `an expired but not yet TTL-reaped row is not consumable`() {
    // Insert a past-expiry row directly — the Mongo TTL reaper only runs periodically, so consume
    // must enforce expiry itself.
    val code = UUID.randomUUID().toString()
    raw.insertOne(
      Document().apply {
        put("_id", sha256Hex(code))
        put("subject", "u"); put("realm", "default"); put("clientId", "c")
        put("scopes", listOf("read")); put("redirectUri", "r")
        put("codeChallenge", null); put("codeChallengeMethod", null)
        put("expiresAt", Date(System.currentTimeMillis() - 1_000))
      },
    )
    assertNull(store.consume(code))
  }

  @Test
  fun `an unknown code is null`() {
    assertNull(store.consume("no-such-code"))
  }

  @Test
  fun `a stored code omits its empty fields rather than writing null`() {
    // `commons-mongo` pins this wire format, and it is not cosmetic: a written `null` changes what
    // `exists` and `size` mean on the collection later. Every code today has a null `nonce`, so
    // this would be the common case rather than the corner.
    val code = store.issue(
      subject = "u",
      realm = "default",
      clientId = "c",
      scopes = emptySet(),
      redirectUri = "https://pod.test/cb",
      codeChallenge = null,
      codeChallengeMethod = null,
      nonce = null,
    )
    val doc = requireNotNull(raw.find(Filters.eq("_id", sha256Hex(code))).first())

    for (absent in listOf("codeChallenge", "codeChallengeMethod", "nonce", "scopes", "subjectUris")) {
      assertFalse(doc.containsKey(absent), "$absent should have been omitted, got: ${doc[absent]}")
    }
    assertTrue(doc.containsKey("subject"))
  }

  @Test
  fun `what is set round-trips`() {
    val code = store.issue(
      subject = "u",
      realm = "default",
      clientId = "c",
      scopes = setOf("openid"),
      redirectUri = "https://pod.test/cb",
      codeChallenge = "challenge",
      codeChallengeMethod = "S256",
      nonce = "n-1",
      subjectUris = setOf("u", "urn:sempods:e:u"),
    )
    val entry = requireNotNull(store.consume(code))

    assertEquals(setOf("openid"), entry.scopes)
    assertEquals("challenge", entry.codeChallenge)
    assertEquals("n-1", entry.nonce)
    assertEquals(setOf("u", "urn:sempods:e:u"), entry.subjectUris)
  }

  @Test
  fun `a live code is held for its subject under the generation it was issued under`() {
    val subject = "https://id.test/e/${UUID.randomUUID()}"
    val code = issueAuthority(subject, alsoKnownAs = "https://id.test/e/${UUID.randomUUID()}", generation = 3)
    fun holds(realm: String = "pod-a", clientId: String = "dyn:tool", scope: String = "manage", generations: Map<String, Long>) =
      store.holdsLive(realm = realm, clientId = clientId, scope = scope, generations = generations)

    assertTrue(holds(generations = mapOf("https://id.test/e/other" to 3L, subject to 3L)), "one subject is enough")
    assertFalse(holds(generations = mapOf(subject to 4L)), "a later answer superseded it")
    assertFalse(holds(realm = "pod-b", generations = mapOf(subject to 3L)))
    assertFalse(holds(clientId = "dyn:other", generations = mapOf(subject to 3L)))
    assertFalse(holds(scope = "read", generations = mapOf(subject to 3L)))
    assertFalse(holds(generations = emptyMap()))
    assertNotNull(store.consume(code))
    assertFalse(holds(generations = mapOf(subject to 3L)), "an exchanged code is gone")
  }

  @Test
  fun `a code is held for its subject alone, not for the other URIs it records`() {
    // The exchange reads the generation under the subject, so only a disconnect under the subject
    // refuses the code. A match on another URI would name a code that disconnect leaves redeemable.
    val (subject, alias) = "https://id.test/e/${UUID.randomUUID()}" to "https://id.test/e/${UUID.randomUUID()}"
    issueAuthority(subject, alsoKnownAs = alias, generation = 1)

    assertFalse(store.holdsLive(realm = "pod-a", clientId = "dyn:tool", scope = "manage", generations = mapOf(alias to 1L)))
  }

  @Test
  fun `an expired code is not held, and the query has its index`() {
    val subject = "https://id.test/e/${UUID.randomUUID()}"
    raw.insertOne(
      Document().apply {
        put("_id", sha256Hex(UUID.randomUUID().toString()))
        put("subject", subject); put("realm", "pod-a"); put("clientId", "dyn:tool")
        put("scopes", listOf("manage")); put("redirectUri", "r"); put("consentGeneration", 1L)
        put("expiresAt", Date(System.currentTimeMillis() - 1_000))
      },
    )

    assertFalse(store.holdsLive(realm = "pod-a", clientId = "dyn:tool", scope = "manage", generations = mapOf(subject to 1L)))
    assertTrue(
      raw.listIndexes().any { it["key"] == Document("realm", 1).append("clientId", 1).append("subject", 1) },
      "realm, clientId and subject are indexed",
    )
  }

  @Test
  fun `the URIs live codes recorded are answered per realm, until the code is exchanged or expires`() {
    val realm = "pod-${UUID.randomUUID()}"
    fun issue(realm: String, subject: String, uris: Set<String>) = store.issue(
      subject = subject, realm = realm, clientId = "dyn:tool", scopes = setOf("manage"),
      redirectUri = "http://127.0.0.1:1/cb", codeChallenge = null, codeChallengeMethod = null, subjectUris = uris,
    )
    val alice = issue(realm, "a", setOf("a", "b"))
    issue(realm, "c", setOf("c", "d"))
    issue(realm, "e", emptySet())
    issue("$realm-other", "f", setOf("f", "g"))
    raw.updateOne(Filters.eq("_id", sha256Hex(issue(realm, "h", setOf("h", "i")))), Updates.set("expiresAt", Date(System.currentTimeMillis() - 1_000)))

    assertEquals(setOf(setOf("a", "b"), setOf("c", "d")), store.recognisedUris(realm).toSet())
    assertNotNull(store.consume(alice))
    assertEquals(listOf(setOf("c", "d")), store.recognisedUris(realm))
  }

  private fun issueAuthority(subject: String, alsoKnownAs: String, generation: Long): String = store.issue(
    subject = subject,
    realm = "pod-a",
    clientId = "dyn:tool",
    scopes = setOf("manage"),
    redirectUri = "http://127.0.0.1:1/cb",
    codeChallenge = "challenge",
    codeChallengeMethod = "S256",
    consentGeneration = generation,
    subjectUris = setOf(subject, alsoKnownAs),
  )
}
