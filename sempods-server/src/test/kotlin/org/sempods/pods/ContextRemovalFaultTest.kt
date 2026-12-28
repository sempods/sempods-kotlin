package org.sempods.pods

import com.google.inject.Inject
import org.bson.types.ObjectId
import org.eclipse.rdf4j.model.impl.LinkedHashModel
import org.eclipse.rdf4j.model.util.Values
import org.eclipse.rdf4j.model.vocabulary.RDFS
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.sempods.SempodsIntegrationTest
import org.sempods.SempodsModule
import org.sempods.commons.identity.WebIdUriDeriver
import org.sempods.commons.jaxrs.errors.ApiException
import org.sempods.commons.lifecycle.AsyncWork
import org.sempods.commons.okhttp.TestHttpClient
import org.sempods.commons.okhttp.TestHttpResponse
import org.sempods.commons.tests.TestUtil.randomId
import org.sempods.commons.trace.TraceContextHolder
import org.sempods.pods.ContextRemovalStepsTestImpl.Step
import org.sempods.pods.contexts.ContextRemovalInProgressException
import org.sempods.pods.contexts.persist.PodContextsDao
import org.sempods.pods.contexts.persist.deleteAsRemoval
import org.sempods.pods.contexts.persist.markRemoving
import org.sempods.pods.grants.persist.PodGrantsDao
import org.sempods.pods.journal.ChangeRecord
import org.sempods.pods.journal.PodJournal
import org.sempods.pods.media.persist.MediaAssignment
import org.sempods.pods.media.persist.PodMedia
import org.sempods.pods.media.persist.PodMediaDao
import org.sempods.pods.mongo.persist.PodDao
import org.sempods.pods.mongo.persist.PodDbo
import org.sempods.pods.mongo.persist.toHostedPod
import org.sempods.pods.mongo.persist.toPodId
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.pods.store.spi.PodGraphStores
import org.sempods.rdf.toIri
import org.sempods.spec.PodRef
import java.net.URI
import java.net.URLEncoder
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A context removal under faults: each test stops [ContextRemoval.remove] before one of its steps,
 * as a crash there would, through the steps' test observer, and checks that the mark holds the
 * context until a later attempt or the next start completes the removal (#541).
 */
class ContextRemovalFaultTest : SempodsIntegrationTest() {

  @Inject
  private lateinit var serviceAsyncWork: AsyncWork

  @Inject
  private lateinit var contextRemoval: ContextRemoval

  @Inject
  private lateinit var podDao: PodDao

  @Inject
  private lateinit var podContextsDao: PodContextsDao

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

  @Inject
  private lateinit var journal: PodJournal

  @Inject
  private lateinit var cache: PodRepositoryCache

  /** A crash in a removal; a request that meets it answers `500`. */
  private class Crash : RuntimeException("simulated crash")

  /** A failure no `Exception` handler catches, as running out of memory on a huge context is. */
  private class Fatal : Error("simulated fatal error")

  /** Removes [s]'s context in a block of its own, stopping before [step] as a crash there would. */
  private fun stopBefore(step: Step, s: Seeded) = withSetup {
    removalSteps.beforeStep { at, context -> if (at == step && context == s.context) throw Crash() }
    assertFailsWith<Crash> { contextRemoval.remove(s.pod.name, s.context) }
  }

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
      assertNotNull(podContextsDao.fetchRow(podId, context.toString())?.removingSince, "the mark stands")
      assertNull(podFacade.findContext(pod.name, context), "a marked context reads as gone")
      assertFalse(podFacade.contextExists(pod.toHostedPod(sempodsUriBuilder), context))
      assertFalse(context in podFacade.getContexts(pod.name))
      assertFalse(context in podFacade.getPublicContexts(pod.name))
    }

    fun assertRemoved() {
      assertNull(podContextsDao.fetchRow(podId, context.toString()), "the mark went with the row")
      assertNull(podFacade.findContext(pod.name, context))
      assertEquals(emptyList(), podGrantsDao.fetchByContext(podId, context.toString()), "the grants are gone")
      assertNull(podFacade.getResource(ref, resource, listOf(context)), "the statements are gone")
      assertEquals(emptySet(), assertNotNull(podMediaDao.find(podId, mediaId)).contexts, "the media is no longer assigned")
    }
  }

  // By name: the steps are internal, and a test method is public.
  @ParameterizedTest
  @ValueSource(strings = ["REVOKE_GRANTS", "UNASSIGN_MEDIA", "DROP_STATEMENTS", "REVOKE_LATE_GRANTS", "DELETE_ROW"])
  fun `a removal stopped before a step leaves the mark, and the next attempt completes it`(step: String) {
    val seeded = Seeded()

    stopBefore(Step.valueOf(step), seeded)
    seeded.assertMarked()

    assertTrue(contextRemoval.remove(seeded.pod.name, seeded.context), "the marked row is found and the removal resumed")
    seeded.assertRemoved()
    assertFalse(contextRemoval.remove(seeded.pod.name, seeded.context), "a removal after the end finds nothing")
  }

  @ParameterizedTest
  @ValueSource(strings = ["REVOKE_GRANTS", "UNASSIGN_MEDIA", "DROP_STATEMENTS", "REVOKE_LATE_GRANTS", "DELETE_ROW"])
  fun `over HTTP a DELETE stopped before a step answers 500 and leaves the mark, and the next DELETE completes it`(step: String) {
    val s = Seeded()
    val manager = mintNamespaceManagerToken(s.pod.name, s.pod.owner)
    fun delete() = http.prepareDelete(s.context.toString()).addHeader("Authorization", "Bearer $manager").execute()

    withSetup {
      removalSteps.beforeStep { at, context -> if (at == Step.valueOf(step) && context == s.context) throw Crash() }
      val stopped = delete()
      assertEquals(500, stopped.statusCode, stopped.responseBody)
    }
    s.assertMarked()

    val completed = delete()
    assertEquals(204, completed.statusCode, completed.responseBody)
    s.assertRemoved()
  }

  @Test
  fun `while the mark stands, every write to the context and a creation under its IRI are refused`() {
    val seeded = Seeded()
    stopBefore(Step.REVOKE_GRANTS, seeded)
    val head = journal.head(seeded.podId.toPodId())

    assertFailsWith<ContextRemovalInProgressException> { podFacade.patchResource(seeded.ref, seeded.resource, seeded.context, seeded.label("again")) }
    assertFailsWith<ContextRemovalInProgressException> { podFacade.deleteFromContext(seeded.ref, seeded.resource, seeded.context) }
    assertEquals(head, journal.head(seeded.podId.toPodId()), "no write was decided")
    assertNotNull(podFacade.getResource(seeded.ref, seeded.resource, listOf(seeded.context)), "the data is as it was")
    assertFailsWith<ContextRemovalInProgressException> {
      podFacade.createContext(podName = seeded.pod.name, contextUri = seeded.context, public = false, label = null, description = null)
    }
    assertFailsWith<ContextRemovalInProgressException> {
      podFacade.registerContext(seeded.pod.name, seeded.context, label = null, description = null, public = false, createdBy = "test")
    }

    assertTrue(contextRemoval.remove(seeded.pod.name, seeded.context))
    assertTrue(
      podFacade.createContext(podName = seeded.pod.name, contextUri = seeded.context, public = false, label = null, description = null),
      "the IRI is free once the removal ended",
    )
  }

  @Test
  fun `a write that adds to an unregistered context answers 409, and one that only removes still goes`() {
    val s = Seeded()
    val loose = URI("${s.context}-loose")
    fun labelled(value: String) = LinkedHashModel().apply { add(s.resource.toIri(), RDFS.LABEL, Values.literal(value), loose.toIri()) }
    assertTrue(podFacade.createContext(podName = s.pod.name, contextUri = loose, public = false, label = null, description = null))
    assertTrue(podFacade.patchResource(s.ref, s.resource, loose, labelled("kept")))
    // The row goes and the statements stay: data stored outside the registry.
    podContextsDao.deleteAsRemoval(s.podId, loose.toString())

    val refused = assertFailsWith<ApiException> { podFacade.patchResource(s.ref, s.resource, loose, labelled("added")) }
    assertEquals(409, refused.statusCode)
    assertEquals("pod.context.not-registered", refused.errors.single().code)
    assertNotNull(podFacade.getResource(s.ref, s.resource, listOf(loose)), "the refused write changed nothing")

    assertTrue(podFacade.deleteFromContext(s.ref, s.resource, loose), "a write that only removes reaches it")
    assertNull(podFacade.getResource(s.ref, s.resource, listOf(loose)))
  }

  @Test
  fun `a resumed removal that dies of an Error leaves the others to complete`() {
    val failing = Seeded()
    val other = Seeded()
    for (s in listOf(failing, other)) stopBefore(Step.REVOKE_GRANTS, s)

    var failed = 0
    withSetup {
      removalSteps.beforeStep { step, context -> if (step == Step.UNASSIGN_MEDIA && context == failing.context) throw Fatal() }
      failed = contextRemoval.resumeStopped()
    }

    assertTrue(failed >= 1, "the failure is counted")
    failing.assertMarked()
    other.assertRemoved()
    assertTrue(contextRemoval.remove(failing.pod.name, failing.context))
    failing.assertRemoved()
  }

  @Test
  fun `the next start resumes a stopped removal, and drops the mark of a pod that is gone`() {
    val seeded = Seeded()
    stopBefore(Step.REVOKE_LATE_GRANTS, seeded)
    val orphan = ObjectId()
    val orphanContext = "https://pod.test/gone/_system/contexts/notes"
    podContextsDao.create(orphan, orphanContext, null, null, "test")
    assertNotNull(podContextsDao.markRemoving(orphan, orphanContext, Instant.now()))

    contextRemoval.resumeStopped()

    seeded.assertRemoved()
    assertNull(podContextsDao.fetchRow(orphan, orphanContext))
  }

  @Test
  fun `at boot the resumption is a task of the async work`() {
    val seeded = Seeded()
    stopBefore(Step.UNASSIGN_MEDIA, seeded)

    withSetup {
      asyncWork.hold()

      ContextRemovalResumption(contextRemoval, serviceAsyncWork)

      assertEquals(listOf(ContextRemovalResumption.TASK), asyncWork.held.map { it.name }, "scheduled, not run on the booting thread")
      seeded.assertMarked()
      assertEquals(listOf(ContextRemovalResumption.TASK), asyncWork.advance())
      seeded.assertRemoved()
    }
  }

  @Test
  fun `over HTTP a creation under a marked context answers 409, and a DELETE finishes the removal`() {
    val owner = sempodsTestFactory.newOwner()
    val seeded = Seeded(sempodsTestFactory.newPod(ownerUser = owner, createPublicContext = false))
    val bearer = mintNamespaceManagerToken(seeded.pod.name, webIdUriDeriver.deriveFromEmail(owner.email))
    val path = seeded.context.toString().substringAfter("/_system/contexts/")
    val url = "${SempodsModule.config.apiBaseUrl}${seeded.pod.name}/_system/contexts/$path"
    stopBefore(Step.UNASSIGN_MEDIA, seeded)

    fun put() = http.preparePut(url).addHeader("Content-Type", "application/json").addHeader("Authorization", "Bearer $bearer")
      .setBody("""{"label":"Notes"}""").execute()
    fun get() = http.prepareGet(url).addHeader("Accept", "application/ld+json").addHeader("Authorization", "Bearer $bearer").execute()

    assertEquals(404, get().statusCode, "a marked context reads as gone")
    assertEquals(409, put().statusCode)
    assertEquals(204, http.prepareDelete(url).addHeader("Authorization", "Bearer $bearer").execute().statusCode)
    seeded.assertRemoved()
    assertEquals(201, put().statusCode)
  }

  @ParameterizedTest
  @ValueSource(strings = ["REVOKE_LATE_GRANTS", "DELETE_ROW"])
  fun `resuming after the drop does not decide a second removal`(step: String) {
    val s = Seeded()
    val podId = s.podId.toPodId()
    val before = assertNotNull(journal.head(podId)).sequence
    stopBefore(Step.valueOf(step), s)
    val drop = assertNotNull(journal.head(podId))
    assertEquals(before + 1, drop.sequence)
    val first = journal.records(podId, after = before, upTo = drop.sequence).complete.single()
    assertTrue(first.change is ChangeRecord.Change.ContextRemoved)
    assertEquals(1, first.removed.size)
    cache.invalidate(s.pod.name)
    contextRemoval.resumeStopped()
    s.assertRemoved()
    val after = assertNotNull(journal.head(podId))
    val last = journal.records(podId, after = after.sequence - 1, upTo = after.sequence).complete.single()
    assertEquals(drop.sequence, after.sequence, "first record ${first.change}, record after resume ${last.change}")
  }

  @Test
  fun `a later write can advance the checkpoint without causing a second removal on resume`() {
    val s = Seeded()
    val other = URI("${s.context}-other")
    val id = s.podId.toPodId()
    assertTrue(podFacade.createContext(s.pod.name, other, false, "Keep", null))
    assertTrue(podFacade.deleteFromContext(s.ref, s.resource, s.context))
    val before = assertNotNull(journal.head(id)).sequence
    stopBefore(Step.REVOKE_LATE_GRANTS, s)
    assertEquals(before + 1, journal.head(id)?.sequence, "an empty context still gets one record")
    assertTrue(podFacade.patchResource(s.ref, s.resource, other, s.label("keep")))
    val latest = assertNotNull(journal.head(id))
    assertEquals(before + 2, latest.sequence)
    assertTrue(journal.records(id, after = before, upTo = before + 1).complete.isEmpty())
    cache.invalidate(s.pod.name)
    contextRemoval.resumeStopped()
    s.assertRemoved()
    assertNotNull(podFacade.getResource(s.ref, s.resource, listOf(other)))
    assertEquals(latest.sequence, journal.head(id)?.sequence)
  }

  /**
   * Over HTTP: DELETE [s]'s context, answered [deleted], then create it again, write a resource into
   * it and read it back.
   */
  private fun retryAndRecreate(s: Seeded, deleted: Int = 204) {
    val manager = mintNamespaceManagerToken(s.pod.name, s.pod.owner)
    val contextUrl = s.context.toString()
    val delete = http.prepareDelete(contextUrl).addHeader("Authorization", "Bearer $manager").execute()
    assertEquals(deleted, delete.statusCode, delete.responseBody)
    val created = http.preparePut(contextUrl)
      .addHeader("Authorization", "Bearer $manager").addHeader("Content-Type", "application/json")
      .setBody("""{"label":"Replacement"}""").execute()
    assertEquals(201, created.statusCode, created.responseBody)
    val writer = mintScopedToken(s.pod.name, listOf("${s.context}#read", "${s.context}#write"))
    val resourceUrl = "${s.resource}?context=" + URLEncoder.encode(contextUrl, Charsets.UTF_8)
    val added = http.preparePut(resourceUrl)
      .addHeader("Authorization", "Bearer $writer").addHeader("Content-Type", "application/ld+json")
      .setBody("""{"@id":"${s.resource}","https://schema.org/name":"new data"}""").execute()
    assertEquals(201, added.statusCode, added.responseBody)
    val get = http.prepareGet(resourceUrl).addHeader("Authorization", "Bearer $writer")
      .addHeader("Accept", "application/ld+json").execute()
    assertEquals(200, get.statusCode, get.responseBody)
    assertTrue(get.responseBody.contains("new data"))
    assertEquals("Replacement", podFacade.findContext(s.pod.name, s.context)?.label)
    assertNotNull(podFacade.getResource(s.ref, s.resource, listOf(s.context)))
  }

  private fun checkRecreated(s: Seeded) {
    val manager = mintNamespaceManagerToken(s.pod.name, s.pod.owner)
    val get = http.prepareGet(s.context.toString()).addHeader("Authorization", "Bearer $manager")
      .addHeader("Accept", "application/ld+json").execute()
    val data = podFacade.getResource(s.ref, s.resource, listOf(s.context))
    assertEquals(200, get.statusCode, "context GET after resume, new data = $data")
    assertNotNull(data)
  }

  @Test
  fun `a completed retry and new creation are preserved with no concurrent scan`() {
    val s = Seeded()
    stopBefore(Step.REVOKE_GRANTS, s)
    retryAndRecreate(s)
    contextRemoval.resumeStopped()
    checkRecreated(s)
  }

  @Test
  fun `a stopped removal keeps descendants and other contexts across recovery`() {
    val s = Seeded()
    val child = URI("${s.context}/child")
    val other = URI("${s.context}-other")
    val old = podFacade.findContext(s.pod.name, s.context)
    for (ctx in listOf(child, other)) {
      assertTrue(podFacade.createContext(s.pod.name, ctx, false, "Keep", null))
      assertTrue(podFacade.patchResource(s.ref, s.resource, ctx, s.label("keep")))
    }
    stopBefore(Step.DROP_STATEMENTS, s)
    cache.invalidate(s.pod.name)
    contextRemoval.resumeStopped()
    s.assertRemoved()
    for (ctx in listOf(child, other)) {
      assertEquals("Keep", podFacade.findContext(s.pod.name, ctx)?.label)
      assertNotNull(podFacade.getResource(s.ref, s.resource, listOf(ctx)))
    }
    assertTrue(podFacade.createContext(s.pod.name, s.context, false, "Empty", null))
    assertTrue(old?.id != podFacade.findContext(s.pod.name, s.context)?.id)
    assertNull(podFacade.getResource(s.ref, s.resource, listOf(s.context)))
    assertTrue(podGrantsDao.fetchByContext(s.podId, s.context.toString()).isEmpty())
    assertTrue(assertNotNull(podMediaDao.find(s.podId, s.mediaId)).contexts.isEmpty())
  }

  // The PATCH passed the route's own context check; the mark lands before its write block.
  @ParameterizedTest
  @ValueSource(strings = ["remove", "add"])
  fun `a PATCH already admitted when the context is marked must not change its data`(operation: String) {
    val s = Seeded()
    val writer = mintScopedToken(s.pod.name, listOf("${s.context}#read", "${s.context}#write"))
    val resourceUrl = "${s.resource}?context=" + URLEncoder.encode(s.context.toString(), Charsets.UTF_8)
    val first = AtomicBoolean(true)
    val body = if (operation == "remove") """{"${RDFS.LABEL}":null}""" else """{"${RDFS.LABEL}":[{"@value":"new"}]}"""
    val before = journal.head(s.podId.toPodId())!!.sequence
    lateinit var response: TestHttpResponse
    withSetup {
      removalSteps.beforeStep { step, context -> if (step == Step.REVOKE_GRANTS && context == s.context) throw Crash() }
      val actual = graphStores.real
      graphStores.answerWith(object : PodGraphStores by actual {
        override fun forPod(pod: PodRef): PodGraphStore? {
          if (pod == s.ref && first.getAndSet(false)) {
            assertFailsWith<Crash> { contextRemoval.remove(s.pod.name, s.context) }
          }
          return actual.forPod(pod)
        }
      })
      response = http.prepare("PATCH", resourceUrl)
        .addHeader("Authorization", "Bearer $writer").addHeader("Content-Type", "application/merge-patch+json")
        .setBody(body).execute()
    }
    assertFalse(first.get(), "the request never reached the step")
    s.assertMarked()
    val after = journal.head(s.podId.toPodId())!!.sequence
    val data = podFacade.getResource(s.ref, s.resource, listOf(s.context))
    assertTrue(contextRemoval.remove(s.pod.name, s.context))
    assertEquals(409, response.statusCode, "head $before -> $after, data $data, body ${response.responseBody}")
    assertEquals(before, after)
  }

  @Test
  fun `a pending item in the startup scan does not remove a replacement created before the item starts`() {
    val pending = listOf(Seeded(), Seeded())
    for (s in pending) stopBefore(Step.REVOKE_GRANTS, s)
    val replacement = AtomicReference<Seeded>()
    // The scan has read both rows. Finish and recreate the second before the scan reaches it.
    withSetup {
      removalSteps.beforeStep { step, context ->
        if (step == Step.REVOKE_GRANTS && replacement.get() == null && pending.any { it.context == context }) {
          replacement.set(pending.single { it.context != context })
          retryAndRecreate(replacement.get())
        }
      }
      contextRemoval.resumeStopped()
    }
    checkRecreated(assertNotNull(replacement.get()))
  }

  @Test
  fun `a second DELETE waits for the removal in progress, and the context created after it stays`() {
    val s = Seeded()
    val failure = AtomicReference<Throwable>()
    val done = CountDownLatch(1)
    var second: Thread? = null
    withSetup {
      removalSteps.beforeStep { step, context ->
        if (context == s.context && step == Step.DROP_STATEMENTS && second == null) {
          // Its own thread: the removal holds the pod's write block, which the DELETE waits for.
          second = thread(name = "second-delete") {
            try {
              retryAndRecreate(s, deleted = 404)
            } catch (e: Throwable) {
              failure.set(e)
            } finally {
              done.countDown()
            }
          }
          assertFalse(done.await(500, TimeUnit.MILLISECONDS), "the second DELETE waits for the removal in progress")
        }
      }
      assertTrue(contextRemoval.remove(s.pod.name, s.context))
    }
    assertTrue(done.await(30, TimeUnit.SECONDS), "the second DELETE ends once the removal did")
    failure.get()?.let { throw it }
    checkRecreated(s)
  }

  @Test
  fun `a DELETE queued behind another removal leaves the context created after the first one answered`() = withSetup {
    val s = Seeded()
    val other = Seeded(s.pod)
    val manager = mintNamespaceManagerToken(s.pod.name, s.pod.owner)
    val url = s.context.toString()
    fun delete() = http.prepareDelete(url).addHeader("Authorization", "Bearer $manager").execute().statusCode
    fun get() = http.prepareGet(url).addHeader("Authorization", "Bearer $manager")
      .addHeader("Accept", "application/ld+json").execute().statusCode
    val trace = assertNotNull(TraceContextHolder.get())
    fun <T> async(block: () -> T) = FutureTask<T> { TraceContextHolder.with(trace) { block() } }.also { task -> thread { task.run() } }

    val droppingA = CountDownLatch(1)
    val finishA = CountDownLatch(1)
    val markedB = CountDownLatch(1)
    val finishB = CountDownLatch(1)
    val pauseA = AtomicBoolean(true)
    removalSteps.beforeStep { step, context ->
      if (context == s.context && step == Step.DROP_STATEMENTS && pauseA.compareAndSet(true, false)) {
        droppingA.countDown()
        check(finishA.await(15, TimeUnit.SECONDS))
      }
      if (context == other.context && step == Step.REVOKE_GRANTS) {
        markedB.countDown()
        check(finishB.await(15, TimeUnit.SECONDS))
      }
    }
    try {
      val first = async { delete() }
      assertTrue(droppingA.await(10, TimeUnit.SECONDS))
      val target = assertNotNull(podContextsDao.fetchRow(s.podId, url))
      assertNotNull(target.removingSince)
      // Both wait in the pod's write block, B first, before A's first removal ends.
      fun awaitQueue(size: Int) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (writeBlocks.queued(s.pod.name) < size && System.nanoTime() < deadline) Thread.sleep(5)
        assertEquals(size, writeBlocks.queued(s.pod.name))
      }
      val secondContext = async { contextRemoval.remove(other.pod.name, other.context) }
      awaitQueue(1)
      val retry = async { delete() }
      awaitQueue(2)
      finishA.countDown()
      val firstResult = first.get(10, TimeUnit.SECONDS)
      assertEquals(204, firstResult)
      assertTrue(markedB.await(10, TimeUnit.SECONDS))

      val put = http.preparePut(url).addHeader("Authorization", "Bearer $manager")
        .addHeader("Content-Type", "application/json").setBody("""{"label":"Replacement"}""").execute()
      assertEquals(201, put.statusCode, put.responseBody)
      val replacement = assertNotNull(podFacade.findContext(s.pod.name, s.context))
      assertTrue(replacement.id != target.id)
      assertEquals("Replacement", replacement.label)
      val readBefore = get()
      assertEquals(200, readBefore)
      assertFalse(retry.isDone)
      finishB.countDown()
      assertTrue(secondContext.get(10, TimeUnit.SECONDS))
      val retryResult = retry.get(10, TimeUnit.SECONDS)
      val readAfter = get()
      val result = "DELETE A $firstResult, PUT A ${put.statusCode}, GET A $readBefore, queued DELETE A $retryResult, GET A $readAfter"
      assertEquals(404, retryResult, result)
      assertEquals(200, readAfter, result)
      assertEquals(replacement.id, podFacade.findContext(s.pod.name, s.context)?.id)
    } finally {
      finishA.countDown()
      finishB.countDown()
    }
  }
}
