package org.sempods.pods

import org.sempods.pods.store.statements
import com.google.inject.Inject
import org.sempods.SempodsIntegrationTest
import org.sempods.commons.tests.TestUtil.randomId
import org.sempods.pods.mongo.persist.PodDao
import org.sempods.pods.mongo.persist.RdfResourceBackupDao
import org.eclipse.rdf4j.model.util.ModelBuilder
import org.eclipse.rdf4j.model.util.Values
import org.eclipse.rdf4j.model.vocabulary.RDF
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertNull
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The cache's lifecycle contract: a pod's MemoryStore is volatile, so every (re-)initialization
 * rebuilds it from the restart base's rows and the pod's journal.
 *
 * The tests write through the repository (the journal decides, the restart base follows), then
 * [invalidate] to force the rebuild — the same sequence a server restart produces.
 */
class PodRepositoryCacheTest : SempodsIntegrationTest() {

  @Inject
  private lateinit var podRepositoryCache: PodRepositoryCache

  @Inject
  private lateinit var podDao: PodDao

  @Inject
  private lateinit var backupDao: RdfResourceBackupDao

  private fun model(resourceUri: URI, context: URI, name: String) = ModelBuilder()
    .namedGraph(context.toString())
    .subject(resourceUri.toString())
    .add(RDF.TYPE, "https://schema.org/Thing")
    .add("https://schema.org/name", name)
    .build()

  @Test
  fun `an invalidated cache rebuilds the store from what was persisted`() {
    val pod = sempodsTestFactory.newPod()
    val resourceUri = URI("https://example.org/resource-${randomId()}")
    val context = URI("https://contexts.example.org/${pod.name}/${randomId()}")

    assertTrue(podRepositoryCache.get(pod.name)!!.writeResource(resourceUri, model(resourceUri, context, "Test Resource")))

    podRepositoryCache.invalidate(pod.name)

    val statements = podRepositoryCache.get(pod.name)!!.statements()
    assertFalse(statements.isEmpty())
    assertEquals(1, statements.filter(null, Values.iri("https://schema.org/name"), null).size)
  }

  @Test
  fun `invalidating by id leaves the repository of a pod created again under the name`() {
    val first = sempodsTestFactory.newPod()
    val firstId = checkNotNull(first.id)
    deletePodViaAdminApi(first.name)
    val second = sempodsTestFactory.newPod(name = first.name)
    val loaded = assertNotNull(podRepositoryCache.get(second.name))

    podRepositoryCache.invalidate(second.name, firstId)
    assertSame(loaded, podRepositoryCache.get(second.name), "the second pod's repository stays")

    podRepositoryCache.invalidate(second.name, checkNotNull(second.id))
    assertNotSame(loaded, podRepositoryCache.get(second.name), "its own id drops it")
  }

  @Test
  fun `a rebuilt store reflects the latest write, not an earlier one`() {
    val pod = sempodsTestFactory.newPod()
    val resourceUri = URI("https://example.org/resource-${randomId()}")
    val context = URI("https://contexts.example.org/${pod.name}/${randomId()}")

    val repo = podRepositoryCache.get(pod.name)!!
    assertTrue(repo.writeResource(resourceUri, model(resourceUri, context, "Original Name")))
    assertTrue(repo.writeResource(resourceUri, model(resourceUri, context, "Updated Name")))

    podRepositoryCache.invalidate(pod.name)

    val names = podRepositoryCache.get(pod.name)!!.statements()
      .filter(null, Values.iri("https://schema.org/name"), null)
      .map { it.`object`.stringValue() }
    assertEquals(listOf("Updated Name"), names, "the backup row must have been replaced, not appended to")
  }

  @Test
  fun `a rebuilt store does not resurrect a deleted resource`() {
    val pod = sempodsTestFactory.newPod()
    val resourceUri = URI("https://example.org/resource-${randomId()}")
    val context = URI("https://contexts.example.org/${pod.name}/${randomId()}")

    val repo = podRepositoryCache.get(pod.name)!!
    assertTrue(repo.writeResource(resourceUri, model(resourceUri, context, "Doomed")))
    assertTrue(repo.deleteResource(resourceUri))

    podRepositoryCache.invalidate(pod.name)

    assertTrue(podRepositoryCache.get(pod.name)!!.statements().isEmpty(), "the backup row must have been deleted along with the resource")
  }

  @Test
  fun `cache should return null for non-existent pod`() {
    assertNull(podRepositoryCache.get("non-existent-pod"))
  }
}
