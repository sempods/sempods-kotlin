package org.sempods.pods

import com.google.inject.Inject
import org.bson.types.ObjectId
import org.eclipse.rdf4j.model.impl.LinkedHashModel
import org.eclipse.rdf4j.model.util.Values
import org.eclipse.rdf4j.model.vocabulary.RDFS
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.sempods.SempodsFacade
import org.sempods.SempodsIntegrationTest
import org.sempods.SempodsModule
import org.sempods.commons.identity.WebIdUriDeriver
import org.sempods.commons.okhttp.TestHttpClient
import org.sempods.commons.tests.TestUtil.randomId
import org.sempods.pods.contexts.ContextRemovalInProgressException
import org.sempods.pods.contexts.persist.PodContextsDao
import org.sempods.pods.grants.PodGrantsFacade
import org.sempods.pods.grants.persist.PodGrantsDao
import org.sempods.pods.media.persist.MediaAssignment
import org.sempods.pods.media.persist.PodMedia
import org.sempods.pods.media.persist.PodMediaDao
import org.sempods.pods.mongo.persist.PodDao
import org.sempods.pods.mongo.persist.PodDbo
import org.sempods.pods.mongo.persist.toHostedPod
import org.sempods.pods.store.spi.PodGraphStores
import org.sempods.rdf.toIri
import java.net.URI
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A context removal under faults: each test stops [PodFacade.removeContext] after one of its steps,
 * as a crash there would, and checks that the mark holds the context until a later attempt or the
 * next start completes the removal (#541).
 */
class ContextRemovalFaultTest : SempodsIntegrationTest() {

  @Inject
  private lateinit var sempodsFacade: SempodsFacade

  @Inject
  private lateinit var podGraphStores: PodGraphStores

  @Inject
  private lateinit var podDao: PodDao

  @Inject
  private lateinit var podContextsDao: PodContextsDao

  @Inject
  private lateinit var podGrantsFacade: PodGrantsFacade

  @Inject
  private lateinit var podGrantsDao: PodGrantsDao

  @Inject
  private lateinit var podMediaDao: PodMediaDao

  @Inject
  private lateinit var writeBlocks: PodWriteBlocks

  @Inject
  private lateinit var http: TestHttpClient

  @Inject
  private lateinit var webIdUriDeriver: WebIdUriDeriver

  private class Crash : Error("simulated crash")

  /** A [PodFacade] whose removals stop after [stopAt]. */
  private fun stoppingAfter(stopAt: ContextRemovalStep) = PodFacade(
    sempodsFacade, podGraphStores, podDao, podContextsDao, podGrantsFacade, podMediaDao, sempodsUriBuilder, writeBlocks,
    object : ContextRemovalFaults {
      override fun after(step: ContextRemovalStep, context: URI) {
        if (step == stopAt) throw Crash()
      }
    },
  )

  /** A pod with one public context that holds a resource, a grant and a media assignment. */
  private inner class Seeded(val pod: PodDbo = sempodsTestFactory.newPod(createPublicContext = false)) {
    val podId: ObjectId = checkNotNull(pod.id)
    val ref = sempodsTestFactory.ref(pod)
    val context: URI = sempodsUriBuilder.buildContext(pod.name, "notes-${randomId()}")
    val resource = URI("${ref.uri}/notes/${randomId()}")
    val mediaId = randomId()

    init {
      assertTrue(podFacade.createContext(podName = pod.name, contextUri = context, public = true, label = "Notes", description = null))
      assertTrue(podFacade.patchResource(ref, resource, context, label("note")))
      podGrantsDao.addGrants(podId = podId, appId = "did:web:notes.example", webId = "https://id.example.org/reader", grants = listOf("$context#read"), grantedBy = "test")
      podMediaDao.upsertAndAssign(
        PodMedia(podId = podId, mediaId = mediaId, size = 42, assignments = emptySet(), unreferencedSince = null),
        MediaAssignment(context = context.toString(), contentType = "image/jpeg", filename = "photo.jpg", createdAt = Instant.now().truncatedTo(ChronoUnit.MILLIS), createdBy = "test"),
      )
    }

    fun label(value: String) = LinkedHashModel().apply { add(resource.toIri(), RDFS.LABEL, Values.literal(value), context.toIri()) }

    fun assertMarked() {
      assertTrue(podContextsDao.isRemoving(podId, context.toString()), "the mark stands")
      assertNull(podFacade.findContext(pod.name, context), "a marked context reads as gone")
      assertFalse(podFacade.contextExists(pod.toHostedPod(sempodsUriBuilder), context))
      assertFalse(context in podFacade.getContexts(pod.name))
      assertFalse(context in podFacade.getPublicContexts(pod.name))
    }

    fun assertRemoved() {
      assertFalse(podContextsDao.isRemoving(podId, context.toString()), "the mark went with the row")
      assertNull(podFacade.findContext(pod.name, context))
      assertEquals(emptyList(), podGrantsDao.fetchByContext(podId, context.toString()), "the grants are gone")
      assertNull(podFacade.getResource(ref, resource, listOf(context)), "the statements are gone")
      assertEquals(emptySet(), assertNotNull(podMediaDao.find(podId, mediaId)).contexts, "the media is no longer assigned")
    }
  }

  // By name: the steps are internal, and a test method is public.
  @ParameterizedTest
  @ValueSource(strings = ["MARKED", "GRANTS_REVOKED", "MEDIA_UNASSIGNED", "STATEMENTS_REMOVED", "LATE_GRANTS_REVOKED"])
  fun `a removal stopped after a step leaves the mark, and the next attempt completes it`(step: String) {
    val seeded = Seeded()

    assertFailsWith<Crash> { stoppingAfter(ContextRemovalStep.valueOf(step)).removeContext(seeded.pod.name, seeded.context) }
    seeded.assertMarked()

    assertTrue(podFacade.removeContext(seeded.pod.name, seeded.context), "the marked row is found and the removal resumed")
    seeded.assertRemoved()
    assertFalse(podFacade.removeContext(seeded.pod.name, seeded.context), "a removal after the end finds nothing")
  }

  @Test
  fun `while the mark stands, a write that adds and a creation are refused, and a write that removes is not`() {
    val seeded = Seeded()
    assertFailsWith<Crash> { stoppingAfter(ContextRemovalStep.MARKED).removeContext(seeded.pod.name, seeded.context) }

    assertFailsWith<ContextRemovalInProgressException> { podFacade.patchResource(seeded.ref, seeded.resource, seeded.context, seeded.label("again")) }
    assertFailsWith<ContextRemovalInProgressException> {
      podFacade.createContext(podName = seeded.pod.name, contextUri = seeded.context, public = false, label = null, description = null)
    }
    assertFailsWith<ContextRemovalInProgressException> {
      podFacade.registerContext(seeded.pod.name, seeded.context, label = null, description = null, public = false, createdBy = "test")
    }
    assertTrue(podFacade.deleteFromContext(seeded.ref, seeded.resource, seeded.context), "removing statements needs no live context")

    assertTrue(podFacade.removeContext(seeded.pod.name, seeded.context))
    assertTrue(
      podFacade.createContext(podName = seeded.pod.name, contextUri = seeded.context, public = false, label = null, description = null),
      "the IRI is free once the removal ended",
    )
  }

  @Test
  fun `the next start resumes a stopped removal, and drops the mark of a pod that is gone`() {
    val seeded = Seeded()
    assertFailsWith<Crash> { stoppingAfter(ContextRemovalStep.STATEMENTS_REMOVED).removeContext(seeded.pod.name, seeded.context) }
    val orphan = ObjectId()
    podContextsDao.create(orphan, "https://pod.test/gone/_system/contexts/notes", null, null, "test")
    assertTrue(podContextsDao.markRemoving(orphan, "https://pod.test/gone/_system/contexts/notes", Instant.now()))

    podFacade.resumeContextRemovals()

    seeded.assertRemoved()
    assertFalse(podContextsDao.isRemoving(orphan, "https://pod.test/gone/_system/contexts/notes"))
  }

  @Test
  fun `over HTTP a creation under a marked context answers 409, and a DELETE finishes the removal`() {
    val owner = sempodsTestFactory.newOwner()
    val seeded = Seeded(sempodsTestFactory.newPod(ownerUser = owner, createPublicContext = false))
    val bearer = mintContextsManagerToken(seeded.pod.name, webIdUriDeriver.deriveFromEmail(owner.email))
    val path = seeded.context.toString().substringAfter("/_system/contexts/")
    val url = "${SempodsModule.config.apiBaseUrl}${seeded.pod.name}/_system/contexts/$path"
    assertFailsWith<Crash> { stoppingAfter(ContextRemovalStep.GRANTS_REVOKED).removeContext(seeded.pod.name, seeded.context) }

    fun put() = http.preparePut(url).addHeader("Content-Type", "application/json").addHeader("Authorization", "Bearer $bearer")
      .setBody("""{"label":"Notes"}""").execute()
    fun get() = http.prepareGet(url).addHeader("Accept", "application/ld+json").addHeader("Authorization", "Bearer $bearer").execute()

    assertEquals(404, get().statusCode, "a marked context reads as gone")
    assertEquals(409, put().statusCode)
    assertEquals(204, http.prepareDelete(url).addHeader("Authorization", "Bearer $bearer").execute().statusCode)
    seeded.assertRemoved()
    assertEquals(201, put().statusCode)
  }
}
