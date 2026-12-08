package org.sempods

import org.sempods.commons.tests.TestUtil.randomId
import org.sempods.ontologies.Ontologies
import org.sempods.pods.seedResource
import org.sempods.rdf.toIri
import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Model
import org.eclipse.rdf4j.model.impl.LinkedHashModel
import org.eclipse.rdf4j.model.util.Values
import org.eclipse.rdf4j.model.vocabulary.RDF
import org.junit.jupiter.api.Test
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What the store does with a resource's statements in one context: `patchResource` replaces them
 * while the resource's other contexts survive, `getResourceInContext` projects back onto one
 * context, and an empty replacement removes the resource from its context alone.
 *
 * On [org.sempods.pods.PodFacade] rather than over HTTP, deliberately. These are assertions about
 * storage, and the transport is narrower than the store: it accepts only contexts registered inside
 * the pod namespace, and several fixtures here use neither. Routed over the wire, each of these
 * would quietly become an assertion about what the HTTP surface exposes.
 */
class PodFacadeResourceTest : SempodsIntegrationTest() {

  @Test
  fun `an empty replacement removes the resource from its context alone`() {
    val pod = sempodsTestFactory.ref(sempodsTestFactory.newPod())

    val subject = URI("https://localhost:8080/item-${randomId()}")
    val emptied = URI("https://localhost:8080/context-emptied-${randomId()}")
    val kept = URI("https://localhost:8080/context-kept-${randomId()}")

    val initial = LinkedHashModel()
    initial.addEvent(subject.toIri(), emptied.toIri(), "emptied-${randomId()}")
    initial.addEvent(subject.toIri(), kept.toIri(), "kept-${randomId()}")
    podFacade.seedResource(pod, subject, initial)

    assertTrue(podFacade.patchResource(pod = pod, resourceUri = subject, contextUri = emptied, replacementModel = LinkedHashModel()))

    assertNull(podFacade.getResourceInContext(pod, subject, emptied))
    assertNotNull(podFacade.getResourceInContext(pod, subject, kept))

    assertTrue(podFacade.patchResource(pod = pod, resourceUri = subject, contextUri = kept, replacementModel = LinkedHashModel()))

    assertNull(podFacade.getResource(pod, subject), "the resource had no other context left")
  }

  @Test
  fun `patchResource replaces the target context and leaves the others alone`() {
    val pod = sempodsTestFactory.ref(sempodsTestFactory.newPod())

    val subject = URI("https://localhost:8080/item-${randomId()}")
    val target = URI("https://localhost:8080/context-target-${randomId()}")
    val untouched = URI("https://localhost:8080/context-untouched-${randomId()}")

    val nameInTarget = "name-target-${randomId()}"
    val nameInUntouched = "name-untouched-${randomId()}"

    val initial = LinkedHashModel()
    initial.addEvent(subject.toIri(), target.toIri(), nameInTarget)
    initial.addEvent(subject.toIri(), untouched.toIri(), nameInUntouched)
    podFacade.seedResource(pod, subject, initial)

    val replacement = LinkedHashModel()
    val replacedName = "replaced-${randomId()}"
    replacement.addEvent(subject.toIri(), target.toIri(), replacedName)

    assertTrue(
      podFacade.patchResource(
        pod = pod,
        resourceUri = subject,
        contextUri = target,
        replacementModel = replacement,
      ),
    )

    val inTarget = assertNotNull(podFacade.getResourceInContext(pod, subject, target))
    assertEquals(
      setOf(replacedName),
      inTarget.names(subject.toIri()),
      "the old value of the patched context is gone rather than doubled",
    )

    val inUntouched = assertNotNull(podFacade.getResourceInContext(pod, subject, untouched))
    assertEquals(
      setOf(nameInUntouched),
      inUntouched.names(subject.toIri()),
      "a write to one context does not reach the resource's other contexts",
    )
  }

  private fun Model.addEvent(subject: IRI, context: IRI, name: String) {
    add(subject, RDF.TYPE, Ontologies.SCHEMA_ORG.Types.Event, context)
    add(subject, Ontologies.SCHEMA_ORG.Properties.name, Values.literal(name), context)
  }

  private fun Model.names(subject: IRI): Set<String> =
    getStatements(subject, Ontologies.SCHEMA_ORG.Properties.name, null)
      .map { it.`object`.stringValue() }
      .toSet()
}
