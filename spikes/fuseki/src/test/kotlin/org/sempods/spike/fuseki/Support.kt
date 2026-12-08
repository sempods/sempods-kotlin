package org.sempods.spike.fuseki

import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Literal
import org.eclipse.rdf4j.model.util.Values.literal
import org.eclipse.rdf4j.model.vocabulary.XSD
import org.sempods.pods.store.spi.GraphScope

fun int(n: Long): Literal = literal(n.toString(), XSD.INTEGER)

/** What a run found, in a form that is easy to pick out of the test output. */
fun finding(topic: String, text: String) {
  println("FINDING [$topic] $text")
}

fun millis(block: () -> Unit): Long {
  val start = System.nanoTime()
  block()
  return (System.nanoTime() - start) / 1_000_000
}

/**
 * The known way of D1 in a dataset many pods share: the scope names contexts, and the backend bounds
 * it by the pod's own context space before anything reaches the store. `null` reads nothing and asks
 * no store. [allContexts] lists the pod's graphs, which the store cannot do for a pod it does not know.
 */
fun sharedDataset(pod: Pod, scope: GraphScope, allContexts: () -> Collection<IRI>): ProtocolDataset? {
  val own = "${pod.iri.stringValue()}_system/contexts/"
  val contexts = when (scope) {
    GraphScope.AllContexts -> allContexts()
    is GraphScope.Contexts -> scope.contexts.filter { it.stringValue().startsWith(own) }
  }
  return if (contexts.isEmpty()) null else ProtocolDataset.of(contexts)
}

/** The pod's graphs in a shared dataset, found by their prefix. */
fun podGraphs(dataset: Dataset, pod: Pod): List<IRI> =
  dataset.select(
    """
    SELECT DISTINCT ?g WHERE {
      GRAPH ?g { }
      FILTER(STRSTARTS(STR(?g), "${pod.iri.stringValue()}_system/contexts/"))
    }
    """.trimIndent(),
  ).map { it.getValue("g") as IRI }
