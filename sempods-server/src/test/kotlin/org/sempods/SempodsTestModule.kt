package org.sempods

import org.sempods.contexts.ContextManagementModule
import org.sempods.pods.management.PodManagementModule
import org.sempods.api.pod.system.auth.DidWebAccessFlow
import org.sempods.api.pod.system.auth.DidWebServiceFixture
import org.sempods.pods.oauth.didweb.DidWebKeys
import com.google.inject.Provides
import com.google.inject.name.Named
import com.google.inject.Singleton
import org.sempods.commons.guice.BaseModule
import org.sempods.pods.authentication.PodRequestAuthenticatorObserver
import org.sempods.pods.oauth.PodRequestVerifierObserver
import org.sempods.ai.AiService
import org.sempods.ai.AiServiceException
import org.sempods.ai.AiStructuredOutputRequest
import org.sempods.ai.AiStructuredOutputResponse
import org.sempods.api.pod.system.ai.semweb.PodAiSemWebModule
import org.sempods.commons.tests.TestUtil
import org.sempods.admin.AdminAuthorizer
import org.sempods.admin.AdminAuthorizerTestDouble
import org.sempods.api.pod.system.auth.DelegatedAccessFlow
import org.sempods.api.pod.system.auth.ServiceAccessFlow
import org.sempods.auth.core.SecretCipher
import org.sempods.pods.media.InterveningPodMediaStore
import org.sempods.pods.media.LoopbackOnlyAddressGuard
import org.sempods.pods.media.PodMediaConfig
import org.sempods.pods.media.PodMediaModule
import org.sempods.pods.media.impls.fs.FilesystemPodMediaStore
import org.sempods.commons.okhttp.TestHttpClient
import org.sempods.retrieval.FindAdapterObserver
import org.sempods.commons.lifecycle.AsyncWork
import org.sempods.commons.lifecycle.AsyncWorkObserver
import org.sempods.commons.lifecycle.ServiceLifecycle
import org.sempods.commons.lifecycle.VirtualThreadAsyncWork
import org.sempods.pods.store.PodGraphStoresObserver
import okhttp3.OkHttpClient
import java.nio.file.Files
import java.time.Duration

data class SempodsTestModule(
  private val config: SempodsConfig = SempodsModule.config,
): BaseModule() {

  override fun configure() {
    // Awaitility's defaults. `pollInSameThread` is the load-bearing one — see
    // `TestUtil.initializeAwaitilityDefaults`.
    TestUtil.initializeAwaitilityDefaults()

    bind<SempodsTestFactory>().asSingleton()
    bind<DelegatedAccessFlow>().asSingleton()
    bind<ServiceAccessFlow>().asSingleton()
    bind<DidWebAccessFlow>().asSingleton()

    // How the suite seeds pod state: an HTTP client against this JVM's own server, see
    // `docs/testing.md` §"Seeding a pod". Deliberately without an in-process alternative to
    // select — both halves of a test, the seeding and the assertion, have to cross the surface a
    // client crosses, or a call that only works in-process passes here and fails at deploy time.
    // An application's own suite seeds the same way, through the client it uses in production.
    bind<SempodsTestPodAccess>().asSingleton()

    // An engine that annotates its hits, beside the SPARQL adapter. It answers nothing outside a
    // `withSetup` block, so every other test sees the SPARQL adapter alone.
    FindAdapterObserver.bindTestProxy(binder())

    // Overrides the env-selected admin authority (SempodsModule.bindAdminAuthorizer) with a known
    // test credential, and lets a test swap in a different authorizer — see AdminAuthorizerTestDouble.
    val adminAuthorizer = AdminAuthorizerTestDouble()
    bind<AdminAuthorizer>().toInstance(adminAuthorizer)
    bind<AdminAuthorizerTestDouble>().toInstance(adminAuthorizer)

    PodRequestVerifierObserver.bindTestProxy(binder())
    PodRequestAuthenticatorObserver.bindTestProxy(binder())
    PodGraphStoresObserver.bindTestProxy(binder())

    // Sign-ins complete against an in-process id-server, over the transport port, so the OIDC
    // round trip is genuinely exercised and no test opens a socket to do it.
    IdServerObserver.bindTestProxy(binder())

    // `SempodsModule` binds the AI routes only for a configured `AI_PROVIDER`, and the suite
    // configures none. So it binds them here, with a provider that refuses every call: enough to
    // test who reaches the routes, and nothing in the suite reaches a model.
    bind<AiService>().toInstance(
      object : AiService {
        override fun generateStructuredOutput(request: AiStructuredOutputRequest): AiStructuredOutputResponse =
          throw AiServiceException("the test suite configures no AI provider")
      },
    )
    install(PodAiSemWebModule(httpPort = config.httpPort))

    bindMediaForTests()

    // As the sempods deployment installs them (`SempodsServerStarter`), unless the test JVM leaves
    // them out: `testCore` runs the pod without them (`SempodsCoreIntegrationTest`).
    val without = withoutModules()
    if (CONTEXT_MANAGEMENT !in without) install(ContextManagementModule)
    if (POD_MANAGEMENT !in without) install(PodManagementModule)

    // DID documents from memory, under portless identifiers a path segment can carry — see
    // `DidWebServiceFixture`. The HTTP fetch and its guard are tested on their own.
    bind<DidWebKeys>().toInstance(DidWebKeys(fetcher = DidWebServiceFixture.fetcher, allowLoopbackHttp = false))
  }

  /**
   * Stands in for `SempodsMediaModule`, which lives in `:deployments:sempods:image` and therefore
   * cannot be imported here — that module depends on `:sempods`, not the other way round.
   *
   * So this makes the choice that module makes — which store, which limits, which address guard —
   * and installs the same [PodMediaModule] with it. What it deliberately does **not** cover is
   * whether the *deployment* selects them from the environment, which is a different assertion and
   * belongs to `SempodsMediaModuleTest` over there.
   *
   * The store root is a temp directory per JVM rather than per test: the injector is a lazily
   * created singleton shared by every integration test, so there is nowhere to hang a per-test
   * lifecycle. Media are content-addressed and scoped by pod id, so tests cannot collide anyway.
   */
  private fun bindMediaForTests() {
    val root = Files.createTempDirectory("sempods-media-test")
    root.toFile().deleteOnExit()

    // The same module the deployment installs, with test arguments — the store, the limits and the
    // guard are exactly what it takes. The one place in the project that passes a guard accepting a
    // non-public address, and it is in a test source set: see LoopbackOnlyAddressGuard for why that
    // matters. It lets the copy-from-URL route be exercised end to end against a server the test
    // itself started; SempodsMediaModule passes MediaSourceAddressGuard.GLOBAL_UNICAST_ONLY and
    // offers no alternative.
    install(
      PodMediaModule(
        store = InterveningPodMediaStore(FilesystemPodMediaStore(root)),
        config = PodMediaConfig(
          maxUploadBytes = TEST_MAX_UPLOAD_BYTES,
          // Short enough that a stalling source fails inside a test's patience rather than the
          // production minute.
          sourceReadTimeout = Duration.ofSeconds(2),
          sourceRequestTimeout = Duration.ofSeconds(5),
        ),
        addressGuard = LoopbackOnlyAddressGuard,
        httpPort = config.httpPort,
      ),
    )
  }

  /**
   * The suite does not set `SEMPODS_SECRET_KEY`, so it brings its own key. How a deployment
   * resolves one is `PodSecretKeyTest`'s.
   */
  /** The server's async work, observed per trace: a `withSetup` block sees the tasks its requests fan out to. */
  @Provides
  @Singleton
  fun asyncWorkObserver(lifecycle: ServiceLifecycle): AsyncWorkObserver = AsyncWorkObserver(VirtualThreadAsyncWork(lifecycle))

  @Provides
  @Singleton
  fun asyncWork(observer: AsyncWorkObserver): AsyncWork = observer

  @Provides
  @Singleton
  fun provideSecretCipher(): SecretCipher = SecretCipher(ByteArray(SecretCipher.KEY_BYTES) { (it + 1).toByte() })

  /**
   * Pin the identity issuer so the fake id-server and the WebID namespace agree on it. Without this
   * it comes from the environment, and the relying party refuses a provider whose advertised
   * issuer differs from the one it was configured with — correctly, and unhelpfully in a test.
   */
  @Provides
  @Singleton
  @Named("idBaseUrl")
  fun provideIdBaseUrl(): String = IdServerObserver.ISSUER

  companion object {

    /**
     * Small on purpose — 4 KiB — so the size-limit test can exceed it with a string literal instead
     * of allocating the production default's 25 MiB just to be refused.
     */
    internal const val TEST_MAX_UPLOAD_BYTES: Long = 4096

    internal const val CONTEXT_MANAGEMENT = "context-management"
    internal const val POD_MANAGEMENT = "pod-management"

    /** The optional modules `SEMPODS_TEST_WITHOUT_MODULES` names, comma-separated; a name it does not know fails. */
    internal fun withoutModules(): Set<String> {
      val named = System.getenv("SEMPODS_TEST_WITHOUT_MODULES").orEmpty().split(',').map(String::trim).filter(String::isNotEmpty).toSet()
      val unknown = named - setOf(CONTEXT_MANAGEMENT, POD_MANAGEMENT)
      require(unknown.isEmpty()) { "SEMPODS_TEST_WITHOUT_MODULES names no optional module: $unknown" }
      return named
    }
  }

  /**
   * The client the suite drives the running server with.
   *
   * Bound here rather than constructed per test class so every test shares the one connection pool
   * — and so the engine a test uses is the engine `SempodsModule` composed, not a second one that
   * could drift from it.
   */
  @Provides
  @Singleton
  fun testHttpClient(okHttpClient: OkHttpClient): TestHttpClient = TestHttpClient(okHttpClient)
}
