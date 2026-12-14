package org.sempods.pods.journal

import org.eclipse.rdf4j.model.Model
import org.eclipse.rdf4j.model.impl.LinkedHashModel
import org.eclipse.rdf4j.rio.RDFFormat
import org.eclipse.rdf4j.rio.Rio
import org.eclipse.rdf4j.rio.helpers.BasicParserSettings
import org.eclipse.rdf4j.rio.helpers.StatementCollector

/**
 * The quads of a journal record or a restart base row, as the server wrote them. A blank node keeps
 * its label: a row stored before blank nodes were refused then loads as the same statement every
 * time, so a record can remove it and the state hash stays the same from one load to the next.
 */
internal fun readStoredNQuads(nquads: String): Model {
  val model = LinkedHashModel()
  Rio.createParser(RDFFormat.NQUADS).apply {
    parserConfig.set(BasicParserSettings.PRESERVE_BNODE_IDS, true)
    setRDFHandler(StatementCollector(model))
  }.parse(nquads.reader())
  return model
}
