package org.sempods.pods.store

import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Model
import org.eclipse.rdf4j.model.Resource
import org.eclipse.rdf4j.model.impl.LinkedHashModel
import org.eclipse.rdf4j.model.impl.SimpleValueFactory
import org.sempods.pods.store.spi.GraphScope
import org.sempods.pods.store.spi.PodGraphStore
import org.sempods.pods.store.spi.SparqlRead
import java.time.Duration

/** Every statement the pod's store holds, in its context — read through the seam, as any reader would. */
fun PodGraphStore.statements(): Model = select(
  SparqlRead(text = "SELECT ?s ?p ?o ?g WHERE { GRAPH ?g { ?s ?p ?o } }", timeout = Duration.ofSeconds(10)),
  GraphScope.AllContexts,
) { rows ->
  rows.mapTo(LinkedHashModel()) { row ->
    SimpleValueFactory.getInstance().createStatement(
      row.getValue("s") as Resource,
      row.getValue("p") as IRI,
      row.getValue("o"),
      row.getValue("g") as Resource,
    )
  }
}
