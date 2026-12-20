package org.sempods

import org.sempods.pods.authentication.PodRequestAuthenticatorTestImpl
import org.sempods.client.SempodsPod
import org.sempods.client.SempodsRequestAuth
import org.sempods.client.media.SempodsPodMedia
import org.sempods.controlplane.SempodsControlPlaneClient
import org.sempods.admin.AdminAuthorizerObserver
import org.sempods.admin.AdminAuthorizerTestImpl
import org.sempods.ai.AiServiceTestImpl
import org.sempods.pods.media.PodMediaStoreTestImpl
import org.sempods.auth.core.FakeOidcProvider
import org.sempods.client.rdf4j.SempodsRdf4jPod
import org.sempods.pods.oauth.PodRequestVerifierTestImpl
import org.sempods.retrieval.FindAdapterTestImpl
import org.sempods.pods.store.PodGraphStoresTestImpl
import org.sempods.pods.ContextRemovalStepsTestImpl
import org.sempods.commons.lifecycle.AsyncWorkTestImpl

/**
 * The scenario a `withSetup { }` block in [SempodsIntegrationTest] runs in: the test implementations
 * standing in for the server's seams, for the requests this block makes and for nobody else's, and
 * the published client to make them with.
 */
class SempodsTestSetup internal constructor(
  /**
   * Turns a request into the caller's credentials; this server's bearer pipeline until a test calls
   * `answerWith`. Everything below it, [requestVerifier] included, is reached only through it.
   */
  val requestAuthenticator: PodRequestAuthenticatorTestImpl,
  /** Decides who is calling; the real verifier until a test calls `answerWith`. */
  val requestVerifier: PodRequestVerifierTestImpl,
  /**
   * The id-server this block's token exchanges reach. It answers like the suite's until a test
   * changes it, and sign-ins armed on either complete on both.
   */
  val idServer: FakeOidcProvider,
  /** A `find` engine beside the SPARQL adapter; it answers nothing until a test calls `answerWith` or `overReturnWith`. */
  val findAdapter: FindAdapterTestImpl,
  /** Where SPARQL reads reach a pod's store; this server's in-memory stores until a test calls `answerWith`. */
  val graphStores: PodGraphStoresTestImpl,
  /**
   * The async work's tasks this block's requests submit, such as the `find` fan-out; it refuses
   * none until a test calls `refuse`.
   */
  val asyncWork: AsyncWorkTestImpl,
  /** Who may use the host admin surface; the suite's admin credential until a test calls `answerWith` or `unconfigured`. */
  val adminAuthorizer: AdminAuthorizerTestImpl,
  /** Where uploaded bytes go; the suite's store, with a hook a test sets through `afterPut`. */
  val mediaStore: PodMediaStoreTestImpl,
  /** The AI provider behind the AI routes; it refuses every call until a test calls `answerWith`. */
  val aiService: AiServiceTestImpl,
  /** The effects of a context's removal, one per step; the real ones until a test calls `beforeStep`. */
  internal val removalSteps: ContextRemovalStepsTestImpl,
  private val podAccess: SempodsTestPodAccess,
) {

  /**
   * The pod named [name] as a caller presenting [auth] sees it, through `sempods-client`. Its
   * requests carry this block's trace, so they reach the seams above.
   */
  fun podAs(name: String, auth: SempodsRequestAuth = SempodsRequestAuth.anonymous()): SempodsPod =
    podAccess.sessionFor(name, auth)

  /** [podAs] with a bearer. */
  fun podAs(name: String, bearer: String): SempodsPod = podAs(name, SempodsRequestAuth.bearer(bearer))

  /** [podAs] reading and writing RDF4J values. */
  fun rdfAs(name: String, auth: SempodsRequestAuth = SempodsRequestAuth.anonymous()): SempodsRdf4jPod =
    SempodsRdf4jPod(podAs(name, auth))

  /** [rdfAs] with a bearer. */
  fun rdfAs(name: String, bearer: String): SempodsRdf4jPod = SempodsRdf4jPod(podAs(name, bearer))

  /** [podAs] for its media routes. */
  fun mediaAs(name: String, auth: SempodsRequestAuth = SempodsRequestAuth.anonymous()): SempodsPodMedia =
    SempodsPodMedia(podAs(name, auth))

  /** [mediaAs] with a bearer. */
  fun mediaAs(name: String, bearer: String): SempodsPodMedia = SempodsPodMedia(podAs(name, bearer))

  /** This server's host admin surface, by default under the suite's admin credential. */
  fun adminAs(
    auth: SempodsRequestAuth = SempodsRequestAuth.bearer(AdminAuthorizerObserver.TEST_ADMIN_SECRET),
  ): SempodsControlPlaneClient = podAccess.hostSessionFor(auth)
}
