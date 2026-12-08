package org.sempods.pods.store

import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.util.Values.iri
import org.eclipse.rdf4j.model.util.Values.literal
import org.eclipse.rdf4j.model.vocabulary.RDF
import org.eclipse.rdf4j.repository.sail.SailRepository
import org.eclipse.rdf4j.sail.memory.MemoryStore
import org.sempods.spec.PodRef

/**
 * One store holding [alicePod] and [bobPod] behind [stores]. Both pods hold [shared]; alice's `notes`
 * context is split across two internal graphs, which both hold its `rdf:type`; a metadata graph
 * belongs to neither pod.
 */
class TwoPodStore(val alicePod: PodRef, val bobPod: PodRef) : AutoCloseable {

  val aliceNotes: IRI = context(alicePod, "notes")
  val alicePrivate: IRI = context(alicePod, "private")
  val bobNotes: IRI = context(bobPod, "notes")

  val shared: IRI = iri("https://example.org/shared")
  val aliceRef: IRI = iri("https://example.org/alice-ref")
  val bobRef: IRI = iri("https://example.org/bob-ref")
  val event: IRI = iri("https://schema.org/Event")
  val name: IRI = iri("https://schema.org/name")
  val about: IRI = iri("https://schema.org/about")
  val owner: IRI = iri("urn:store:owner")

  /** The internal graphs; no pod knows these names. */
  val aliceNotesFirst: IRI = iri("urn:store:graph:1")
  val aliceNotesSecond: IRI = iri("urn:store:graph:2")
  val alicePrivateGraph: IRI = iri("urn:store:graph:3")
  val bobNotesGraph: IRI = iri("urn:store:graph:4")
  val metadata: IRI = iri("urn:store:metadata")

  private val repository = SailRepository(MemoryStore()).apply {
    init()
    connection.use { conn ->
      conn.add(shared, name, literal("Alice's"), aliceNotesFirst)
      conn.add(shared, RDF.TYPE, event, aliceNotesSecond)
      conn.add(shared, RDF.TYPE, event, aliceNotesFirst)
      conn.add(aliceRef, about, shared, aliceNotesSecond)
      conn.add(shared, name, literal("Alice's, private"), alicePrivateGraph)
      conn.add(shared, name, literal("Bob's"), bobNotesGraph)
      conn.add(bobRef, about, shared, bobNotesGraph)
      conn.add(shared, owner, literal(alicePod.name), metadata)
      conn.add(aliceNotesFirst, owner, literal(alicePod.name), metadata)
    }
  }

  val stores = SharedStorePodGraphStores(
    base = repository.sail,
    graphs = mapOf(
      alicePod.name to mapOf(aliceNotes to setOf(aliceNotesFirst, aliceNotesSecond), alicePrivate to setOf(alicePrivateGraph)),
      bobPod.name to mapOf(bobNotes to setOf(bobNotesGraph)),
    ),
  )

  override fun close() {
    repository.shutDown()
  }

  private fun context(pod: PodRef, name: String): IRI = iri("${pod.uri}/_system/contexts/$name")
}
