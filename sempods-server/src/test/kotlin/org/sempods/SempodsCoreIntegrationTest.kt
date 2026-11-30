package org.sempods

import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.sempods.pods.ServedModules

/**
 * The base of a test of the core composition: a pod without `:sempods-context-management` and
 * `:sempods-pod-management`. Its classes run in `testCore`, a test JVM whose injector leaves both
 * out, and `test` leaves them out — `docs/testing.md` §"Composition".
 */
@Tag(SempodsCoreIntegrationTest.TAG)
abstract class SempodsCoreIntegrationTest : SempodsIntegrationTest() {

  companion object {

    /** The tag `testCore` runs and `test` leaves out. */
    const val TAG = "core-composition"

    @BeforeAll
    @JvmStatic
    fun requireCoreComposition() {
      val served = sempodsInjector.getInstance(ServedModules::class.java)
      check(!served.contextLifecycle && !served.podManagement) {
        "a core-composition test runs in its own test JVM: ./gradlew :sempods-server:testCore"
      }
    }
  }
}
