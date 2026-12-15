package org.sempods.pods

import java.net.URI

/**
 * Where a test makes a context removal stop ([PodFacade.removeContext]), as a crash between two of
 * its steps would. Each hook runs after the step it names.
 */
internal interface ContextRemovalFaults {

  fun after(step: ContextRemovalStep, context: URI) {}
}

/** The steps of a context removal, in their order. The registry row's deletion ends it. */
internal enum class ContextRemovalStep {
  MARKED,
  GRANTS_REVOKED,
  MEDIA_UNASSIGNED,
  STATEMENTS_REMOVED,
  LATE_GRANTS_REVOKED,
}

/** No faults. */
internal object NoContextRemovalFaults : ContextRemovalFaults
