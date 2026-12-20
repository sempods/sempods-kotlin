package org.sempods

import org.sempods.api.PodBearerRoutes
import org.sempods.api.ServiceAuditResponseFilter
import org.sempods.auth.core.HttpTransport
import org.sempods.auth.core.SempodsAuthCoreModule
import org.sempods.auth.core.SigningKeyStore
import org.sempods.auth.core.SigningKeys
import com.google.inject.Provider
import com.google.inject.Provides
import com.google.inject.Singleton
import com.google.inject.multibindings.Multibinder
import com.google.inject.multibindings.OptionalBinder
import org.sempods.api.pod.system.contexts.PodContextLifecycleRoutes
import org.sempods.pods.contexts.ContextManagementInstalled
import org.sempods.pods.grants.PodManagementInstalled
import org.sempods.pods.ServedModules
import com.google.inject.name.Named
import com.google.inject.name.Names
import com.mongodb.client.MongoDatabase
import org.sempods.commons.config.Env
import org.sempods.commons.guice.BaseModule
import org.sempods.commons.okhttp.OkHttpClientModule
import org.sempods.commons.identity.WebIdUriDeriver
import org.sempods.commons.jaxrs.JaxRsApplicationModule
import org.sempods.commons.jaxrs.errors.ApiExceptionMapper
import org.sempods.commons.jaxrs.filters.VaryHeaderFilter
import org.sempods.commons.lifecycle.AsyncWork
import org.sempods.commons.lifecycle.ServiceLifecycle
import org.sempods.commons.lifecycle.VirtualThreadAsyncWork
import org.sempods.commons.mongo.MongoModule
import org.sempods.admin.AdminAuthorizer
import org.sempods.pods.grants.GrantStorePodAuthorizer
import org.sempods.pods.grants.PodAuthorizer
import org.sempods.pods.oauth.PodConsentDecisionStore
import org.sempods.pods.oauth.PodManagementAuthorityStore
import org.sempods.pods.oauth.DynamicClientRegistrationDao
import org.sempods.pods.oauth.DynamicClientStore
import org.sempods.pods.oauth.OAuthSigningKeyDao
import org.sempods.pods.oauth.PodRefreshTokenStore
import org.sempods.pods.oauth.PodSignOut
import org.sempods.pods.authentication.impls.oauth.BearerPodRequestAuthenticator
import org.sempods.pods.authentication.spi.PodRequestAuthenticator
import org.sempods.pods.oauth.PodSignOutStore
import org.sempods.pods.oauth.PodSigningKeyStore
import org.sempods.pods.oauth.flows.PodAuthorizationCodes
import org.sempods.pods.oauth.flows.ConsentSelection
import org.sempods.pods.oauth.flows.PodAppDisconnection
import org.sempods.pods.oauth.flows.PodAppHoldings
import org.sempods.pods.oauth.flows.PodAuthorizeFlow
import org.sempods.pods.oauth.flows.PodClientRegistration
import org.sempods.pods.oauth.flows.PodServiceRegistrationBudget
import org.sempods.pods.oauth.flows.PodConsentFlow
import org.sempods.pods.oauth.flows.PodServiceConsentFlow
import org.sempods.pods.oauth.flows.PodSignIn
import org.sempods.pods.oauth.flows.PodSignInCompletion
import org.sempods.pods.oauth.flows.PodOwnerAuthority
import org.sempods.pods.oauth.flows.PodGrantManagement
import org.sempods.pods.oauth.flows.PodServiceClientManagement
import org.sempods.pods.oauth.flows.PodServiceClientProvisioning
import org.sempods.pods.oauth.flows.PodTokenExchange
import org.sempods.pods.oauth.spi.PodRequestVerifier
import org.sempods.pods.oauth.PodTokenAuthenticator
import org.sempods.pods.oauth.PodTokenIssuer
import org.sempods.admin.StaticCredentialAdminAuthorizer
import org.sempods.ai.AiService
import org.sempods.ai.impls.ollama.OllamaAiConfig
import org.sempods.ai.impls.ollama.OllamaAiService
import org.sempods.ai.impls.openai.OpenAiConfig
import org.sempods.ai.impls.openai.OpenAiService
import org.sempods.api.PathSemicolonFilter
import org.sempods.api.pod.resources.PodContextWriteAuthorizer
import org.sempods.api.pod.resources.PodResourceEndpoint
import org.sempods.api.pod.resources.PodResourceReadService
import org.sempods.api.pod.resources.PodResourceWriteService
import org.sempods.api.pod.system.ai.semweb.PodAiSemWebModule
import org.sempods.api.pod.system.auth.*
import org.sempods.api.pod.system.contexts.ContextRegistryCacheFilter
import org.sempods.api.pod.system.contexts.PodContextsEndpoint
import org.sempods.api.pod.system.find.FindEndpoint
import org.sempods.api.pod.system.mcp.McpEndpoint
import org.sempods.api.pod.system.meta.PodMetaEndpoint
import org.sempods.api.pod.system.resources.PodSlotWriteService
import org.sempods.api.pod.system.resources.PodSystemResourcesEndpoint
import org.sempods.api.system.admin.pods.AdminPodsEndpoint
import org.sempods.api.system.sparql.SparqlEndpoint
import org.sempods.auth.CommonsHttpTransport
import org.sempods.auth.ConsentTransactionStore
import org.sempods.auth.PodIdentityProvider
import org.sempods.auth.PodLoginStateStore
import org.sempods.auth.PodSecretKey
import org.sempods.auth.core.SecretCipher
import okhttp3.OkHttpClient
import org.sempods.client.SempodsOkHttp
import org.sempods.client.net.SempodsOutboundGuard
import org.sempods.client.net.SempodsUrlPolicy
import org.sempods.jaxrs.SempodsCorsFilter
import org.sempods.jaxrs.SempodsObjectMapperResolver
import org.sempods.api.pod.system.mcp.McpPodCalls
import org.sempods.commons.okhttp.TraceparentInterceptor
import org.sempods.mcp.core.PodToolExecutor
import org.sempods.mcp.core.SempodsMcpCoreModule
import org.sempods.mcp.core.ToolCatalog
import org.sempods.mcp.core.ToolVariant
import org.sempods.pods.ContextRemoval
import org.sempods.pods.ContextRemovalResumption
import org.sempods.pods.ContextRemovalSteps
import org.sempods.pods.DefaultContextRemovalSteps
import org.sempods.pods.PodFacade
import org.sempods.pods.JournaledStores
import org.sempods.pods.PodRepositoryCache
import org.sempods.pods.PodWriteBlocks
import org.sempods.pods.store.impls.memory.InMemoryPodGraphStores
import org.sempods.pods.store.spi.PodGraphStores
import org.sempods.pods.journal.JournalFaults
import org.sempods.pods.journal.JournalWriter
import org.sempods.pods.journal.NoJournalFaults
import org.sempods.pods.journal.PodJournal
import org.sempods.pods.journal.RestartBase
import org.sempods.pods.contexts.persist.PodContextsDao
import org.sempods.pods.grants.PodContextPermissionResolver
import org.sempods.pods.grants.PodGrantHolders
import org.sempods.pods.grants.PodGrantsFacade
import org.sempods.pods.grants.PodManageReach
import org.sempods.pods.grants.PodScopeValidator
import org.sempods.pods.grants.persist.PodGrantsDao
import org.sempods.pods.grants.persist.PodWebIdGrantsDao
import org.sempods.pods.media.persist.PodMediaDao
import org.sempods.pods.mongo.persist.PodDao
import org.sempods.pods.mongo.persist.RdfResourceBackupDao
import org.sempods.pods.oauth.didweb.ClientAssertionJtiStore
import org.sempods.pods.oauth.didweb.DidWebClientAuthentication
import org.sempods.pods.oauth.didweb.DidWebKeys
import org.sempods.pods.oauth.didweb.OkHttpDidDocumentFetcher
import org.sempods.pods.oauth.serviceclients.PodServiceClientStore
import org.sempods.pods.oauth.serviceclients.persist.PodServiceAuditLogDao
import org.sempods.pods.oauth.serviceclients.persist.PodServiceClientDao
import org.sempods.query.SparqlQueryService
import org.sempods.query.impls.connections.PodConnectionsBindingCheck
import org.sempods.retrieval.FindAdapter
import org.sempods.retrieval.FindService
import org.sempods.retrieval.spi.FindExecutor
import org.sempods.retrieval.ResourceExpander
import org.sempods.retrieval.impls.sparql.SparqlResourceExpander
import org.sempods.retrieval.impls.sparql.SparqlTextFindAdapter
import java.net.URI
import java.time.Duration
import java.time.InstantSource
import io.github.oshai.kotlinlogging.KotlinLogging

/**
 * The pod server's bindings.
 *
 * Binds **no in-process pod client**, and must not: the pod server *is* the pod, so its endpoints
 * take the module facades ([PodFacade], [SempodsFacade]) directly. A second, in-process way into a
 * pod is a way no client can take, and the two would drift, since only one of them is what
 * production traffic exercises.
 *
 * [podToolExecutor] is not that, and reads as the exception only until the direction is stated: it
 * binds a client that goes over the pod's **public HTTP surface**, the path every external caller
 * takes. That is the rule being honoured, not bent — the MCP surface stopped being a second way in
 * and became one more caller of the first.
 */
class SempodsModule : BaseModule() {

  override fun configure() {

    // The composition, and the whole of what the pod server takes from the shared infrastructure.
    // Deliberately no application framework: this module is published, so what it installs is what
    // a third party would have to run. See `docs/concepts/modularity.md` §"Open-source readiness".
    bind<SempodsConfig>().toInstance(config)
    install(OkHttpClientModule)
    install(MongoModule(connectionString = config.mongoUrl, databaseName = config.mongoDb))
    install(JaxRsApplicationModule(httpPort = config.httpPort))
    // What runs beside the requests, and the order it stops in: the starter drives the lifecycle,
    // and a host that embeds this module calls `ServiceLifecycle.stop` from its own.
    bind<ServiceLifecycle>().asSingleton()
    // Authorization codes live in this server's own collection — they used to live in a
    // `ConcurrentHashMap`, so a deploy between `/authorize` and `/token` invalidated every code in
    // flight and a second replica would never have seen them at all. Loopback redirect addresses
    // stay a development affordance: in production they would let anything on the user's machine
    // intercept an authorization code.
    install(SempodsAuthCoreModule(allowLoopbackRedirects = Env.isDevelopment))
    // The shared reauthorization challenge is Mongo-backed so a restart or second replica
    // preserves the five-minute window between the deliberate 401 and post-OAuth confirmation;
    // losing that state would cost the caller another consent roundtrip.
    install(SempodsMcpCoreModule())

    // Injected by `SempodsPromptBuilder`; it used to arrive with an application framework's module.
    // `InstantSourceTestObserver` overrides it where a suite needs to move time.
    bind<InstantSource>().toInstance(InstantSource.system())

    // The relying-party side of sign-in: the id-server this server federates logins to, and the
    // one-time store that carries the parked `/authorize` request across the browser round trip.
    // The identity itself is remembered in a session cookie on this pod's origin, so nothing that
    // authenticates a person travels through the browser.
    bind<HttpTransport>().to(CommonsHttpTransport::class.java).asSingleton()
    bind<PodIdentityProvider>().asSingleton()
    bind<PodLoginStateStore>().asSingleton()
    // Eager, so a deployment without its key fails the boot rather than its first sign-in.
    bind<SecretCipher>().toProvider(Provider { PodSecretKey.cipherFromEnv() }).asEagerSingleton()
    bind<ConsentTransactionStore>().asSingleton()

    bind<PodDao>().asSingleton()
    bind<RdfResourceBackupDao>().asSingleton()
    bind<SempodsFacade>().asSingleton()
    bind<InMemoryPodGraphStores>().asSingleton()
    bind<PodGraphStores>().to(InMemoryPodGraphStores::class.java)
    // Eager, so a deployment that still binds PodConnections over this store fails the boot.
    bind<PodConnectionsBindingCheck>().asEagerSingleton()
    bind<PodRepositoryCache>().asSingleton()
    bind<JournaledStores>().asSingleton()
    bind<PodWriteBlocks>().asSingleton()
    bind<PodFacade>().asSingleton()
    // A context's removal: the order here, the effects in the steps, which a test observes.
    bind<ContextRemoval>().asSingleton()
    bind<DefaultContextRemovalSteps>().asSingleton()
    bind<ContextRemovalSteps>().to(DefaultContextRemovalSteps::class.java)
    // Eager: it resumes the context removals a stop left marked.
    bind<ContextRemovalResumption>().asEagerSingleton()

    // The pods' journal: it decides each write to a pod's store, and the restart base follows the
    // in-memory store (`pods/write-through.md`).
    bind<JournalFaults>().toInstance(NoJournalFaults)
    bind<PodJournal>().asSingleton()
    bind<JournalWriter>().asSingleton()
    bind<RestartBase>().asSingleton()

    bind<PodResourceWriteService>().asSingleton()
    bind<PodResourceReadService>().asSingleton()
    bind<PodContextWriteAuthorizer>().asSingleton()
    bind<PodSlotWriteService>().asSingleton()
    bind<PodContextsDao>().asSingleton()
    bind<PodGrantsDao>().asSingleton()
    // Eager (unlike the sibling DAOs): this store is seeded out-of-band (owner writes WebID
    // grants directly, ahead of the owner-facing HTTP API), so its collection + unique index
    // must exist from boot rather than only after the first request constructs the DAO.
    bind<PodWebIdGrantsDao>().asSingleton(eager = true)
    bind<PodScopeValidator>().asSingleton()
    bind<PodContextPermissionResolver>().asSingleton()
    bind<PodGrantsFacade>().asSingleton()
    bind<PodGrantHolders>().asSingleton()
    bind<PodManageReach>().asSingleton()
    bind<PodTokenAuthenticator>().asSingleton()
    bind<PodRequestVerifier>().to(PodTokenAuthenticator::class.java)
    bindPodAuthorizer()
    bind<BearerPodRequestAuthenticator>().asSingleton()
    bind<PodRequestAuthenticator>().to(BearerPodRequestAuthenticator::class.java)
    bind<PodBearerRoutes>().asSingleton()
    // Which optional modules serve their routes: `:sempods-context-management` and
    // `:sempods-pod-management` each set a marker, and without one nothing here advertises or grants
    // what it serves (`ServedModules`). The checked operations their routes call are bound either
    // way, like the dialog's context creation, which is the core's.
    OptionalBinder.newOptionalBinder(binder(), ContextManagementInstalled::class.java)
    OptionalBinder.newOptionalBinder(binder(), PodManagementInstalled::class.java)
    bind<ServedModules>().asSingleton()
    bind<PodContextLifecycleRoutes>().asSingleton()
    bind<PodGrantManagementRoutes>().asSingleton()
    bind<PodServiceClientManagementRoutes>().asSingleton()
    // In-memory per process, so its budget is per replica — see the class for the key.
    bind<PodTokenRateLimiter>().asSingleton()
    bind<PodRegistrationRateLimiter>().asSingleton()
    bind<PodServiceRegistrationBudget>().to(PodRegistrationRateLimiter::class.java)
    bind<DynamicClientRegistrationDao>().asSingleton()
    bind<DynamicClientStore>().asSingleton()
    bind<TemplateRenderer>().asSingleton()
    bind<OAuthSigningKeyDao>().asSingleton()
    bind<PodConsentDecisionStore>().asSingleton()
    bind<PodManagementAuthorityStore>().asSingleton()
    bind<ClientAssertionJtiStore>().asSingleton()
    bind<DidWebClientAuthentication>().asSingleton()
    bind<PodRefreshTokenStore>().asSingleton()
    bind<PodSignOutStore>().asSingleton()
    bind<PodSignOut>().asSingleton()
    bind<PodAuthorizationCodes>().asSingleton()
    bind<PodAppHoldings>().asSingleton()
    bind<PodAppDisconnection>().asSingleton()
    bind<PodAuthorizeFlow>().asSingleton()
    bind<PodClientRegistration>().asSingleton()
    bind<ConsentSelection>().asSingleton()
    bind<PodConsentFlow>().asSingleton()
    bind<PodServiceClientProvisioning>().asSingleton()
    bind<PodOwnerAuthority>().asSingleton()
    bind<PodServiceClientManagement>().asSingleton()
    bind<PodGrantManagement>().asSingleton()
    bind<PodServiceConsentFlow>().asSingleton()
    bind<PodSignIn>().asSingleton()
    bind<PodSignInCompletion>().asSingleton()
    bind<PodTokenExchange>().asSingleton()
    bind<PodServiceClientDao>().asSingleton()
    bind<PodServiceClientStore>().asSingleton()
    bind<PodServiceAuditLogDao>().asSingleton()

    // Graph-retrieval `find`. New search engines (vector, OpenSearch, …) subscribe by
    // contributing a FindAdapter to this set binder — no change to the endpoint or FindService.
    bind<FindService>().asSingleton()
    bind<ResourceExpander>().to(SparqlResourceExpander::class.java).asSingleton()
    bind<SparqlTextFindAdapter>().asSingleton()
    val findAdapters = Multibinder.newSetBinder(binder(), FindAdapter::class.java)
    findAdapters.addBinding().to(SparqlTextFindAdapter::class.java)

    bindAiService()
    bindAdminAuthorizer()

    bindEndpoints(
      // The JAX-RS providers this composition owns — four of the seven an application framework
      // used to register on this connector. Two do not come along: an authentication filter and an
      // admin jobs endpoint, both serving a session login no route here uses. The seventh,
      // `ContainerRequestHolderFilter`, is registered by `JaxRsServerModule` on every connector,
      // because `ApiExceptionMapper` reads it to name the request that failed.
      //
      // `SempodsObjectMapperResolver` is the one that fails *silently* if it is forgotten — see
      // its KDoc.
      ApiExceptionMapper::class.java,
      SempodsCorsFilter::class.java,
      SempodsObjectMapperResolver::class.java,
      VaryHeaderFilter::class.java,

      // Before matching, which would otherwise cut a `;` from the path.
      PathSemicolonFilter::class.java,
      AdminPodsEndpoint::class.java,
      PodContextsEndpoint::class.java,
      // A provider rather than an endpoint: it puts the registry's cache isolation on the answers
      // no registry method builds (`SPS-CTX-036`).
      ContextRegistryCacheFilter::class.java,
      // Writes a service client's audit row once its answer is known (`ServiceRequestAudit`).
      ServiceAuditResponseFilter::class.java,
      PodAuthEndpoint::class.java,
      PodOAuthMetadataEndpoint::class.java,
      RootOAuthMetadataEndpoint::class.java,
      McpEndpoint::class.java,
      SparqlEndpoint::class.java,
      FindEndpoint::class.java,
      PodMetaEndpoint::class.java,
      PodSystemResourcesEndpoint::class.java,
      PodResourceEndpoint::class.java,
    )

    // Inherited from the framework module that used to call this at the end of its `configure()`. An
    // implicit just-in-time binding is a dependency nobody declared, and this module's whole point
    // is that what it installs is what it uses. Injector-global rather than module-local, which is
    // why it belongs in a composition root and not in a module that others install.
    binder().requireExplicitBindings()
  }

  private fun bindEndpoints(vararg endpoints: Class<out Any>) {
    JaxRsApplicationModule.bindEndpoints(binder(), httpPort = config.httpPort, *endpoints)
  }

  /**
   * The pod server's own URI base: the address it is known by, which is exactly what
   * `SEMPODS_PUBLIC_BASE_URL` means.
   *
   * Stated here rather than derived inside the builder. `SempodsUriBuilder` used to pick a base
   * out of an injected set of registered applications, which was right only because this process
   * registered the app named `sempods` — the same lookup in any other application's injector
   * answered with that app's address and persisted it into resource subjects and named graphs.
   */
  @Provides
  @Singleton
  fun provideSempodsUriBuilder(): SempodsUriBuilder = SempodsUriBuilder(config.apiBaseUrl)

  /**
   * SPARQL reads of each pod's store as [JournaledStores] brings it to the head of the pod's journal.
   * A composition without this module injects [SparqlQueryService] over its [PodGraphStores] as
   * they are.
   */
  @Provides
  @Singleton
  internal fun sparqlQueryService(stores: JournaledStores): SparqlQueryService = SparqlQueryService(stores)

  /**
   * The server's async work. A deployment that bounds its threads binds its own in a
   * `Modules.override`.
   */
  @Provides
  @Singleton
  fun asyncWork(lifecycle: ServiceLifecycle): AsyncWork = VirtualThreadAsyncWork(lifecycle)

  /** The `find` fan-out, on the async work's executor `find`. A deployment that bounds it binds its own pool. */
  @Provides
  @Singleton
  fun findExecutor(work: AsyncWork): FindExecutor = FindExecutor(work.executor("find")::execute)

  /**
   * The thirteen MCP tools, run against this pod server over its own public HTTP surface.
   *
   * `McpEndpoint` used to call the pod services in process, which made the MCP a second
   * implementation of what `_system/…` already answers. It now goes out through
   * [SempodsConfig.apiBaseUrl] and back in, so the tools authorize, sandbox and validate through
   * exactly the routes an external client hits — the equivalence is the deployment's, not a claim
   * this codebase has to keep true by hand. The costs are in `docs/mcp/endpoint.md`.
   */
  @Provides
  @Singleton
  fun podToolExecutor(): PodToolExecutor = PodToolExecutor(ToolCatalog.of(ToolVariant.SINGLE_POD))

  /**
   * The client those tool calls run on, bound as [McpPodCalls] so only they receive it.
   *
   * **The exemption is needed, not cosmetic.** Without it `SempodsUrlPolicy` refuses `localhost`
   * as a loopback name (`NON_GLOBAL_HOST`, which is precisely the refusal `trustedHosts` clears),
   * and local development and the test run would have an MCP that cannot reach its own pod. This
   * client dials a single address, and the address comes from deployment configuration rather than
   * from any request, so the case the exemption is dangerous in — a caller-supplied URL naming the
   * trusted host — cannot arise.
   *
   * **No admission budget**, as the transport it replaces had none: a tool call is already bounded
   * by the deadline below, and a second queue in front of a pod dialling itself buys nothing.
   *
   * The whole-call bound is 60 s, deliberately not the 10 s the hosted service gives a foreign pod:
   * there a hanging stranger is the risk, here the risk is cutting off a legal query, and the pod's
   * own SPARQL guard already stops at 10 s with `find` and JSON-LD serialisation on top of it.
   *
   * [TraceparentInterceptor] goes on the builder, where `docs/request-tracing.md` says it belongs —
   * so one tool call stays one trace across the two hops.
   */
  @Provides
  @Singleton
  fun mcpPodCalls(): McpPodCalls = McpPodCalls(
    SempodsOkHttp.install(
      OkHttpClient.Builder()
        .connectTimeout(Duration.ofSeconds(5))
        .readTimeout(Duration.ofSeconds(30))
        .writeTimeout(Duration.ofSeconds(30))
        .addInterceptor(TraceparentInterceptor),
      guard = SempodsOutboundGuard(
        policy = SempodsUrlPolicy(allowPrivateAddresses = false),
        trustedHosts = setOfNotNull(runCatching { URI(config.apiBaseUrl).host }.getOrNull()),
      ),
      admission = null,
    )
      // After `install`, which would otherwise read an unset deadline and put its own two minutes in.
      .callTimeout(Duration.ofSeconds(60))
      .build(),
  )

  /**
   * The media registry ([PodMediaDao]).
   *
   * **Bound unconditionally, including on a deployment that configures no blob store.** The
   * registry and the store are separable, and that is what keeps `SEMPODS_MEDIA_BACKEND=none` from
   * breaking the injector: removing a context from every assignment and marking a deleted pod's
   * rows unreferenced are pure registry work that touches no byte, so the lifecycle cascades can
   * take this DAO directly — the way `SempodsFacade` already takes `podContextsDao`, `podGrantsDao`
   * and the rest. `PodMediaFacade`, which does need bytes, is bound by `SempodsMediaModule` in the
   * deployment instead. See `docs/media.md` §"The seam".
   */
  @Provides
  @Singleton
  internal fun providePodMediaDao(db: MongoDatabase): PodMediaDao = PodMediaDao(db)

  /**
   * The keys `did:web` service clients authenticate with, read from their DID documents.
   *
   * A singleton because it is a cache. Loopback hosts and private addresses are reachable only in
   * development, the same gate as loopback redirects: there a test or a local service serves its
   * document from `localhost`, and nowhere else may a caller-named identifier point the pod inward.
   */
  @Provides
  @Singleton
  internal fun provideDidWebKeys(http: OkHttpClient): DidWebKeys = DidWebKeys(
    fetcher = OkHttpDidDocumentFetcher(http, allowPrivateAddresses = Env.isDevelopment),
    allowLoopbackHttp = Env.isDevelopment,
  )

  /**
   * The pod's signing keys, read (or minted) once at construction.
   *
   * A singleton, and the only place the key set is read: an issuer and a verifier that each went
   * to the store for themselves would disagree on a first boot, where whichever ran first found it
   * empty. Reading here also makes an unreachable database a startup failure rather than a failure
   * on the first authenticated request.
   */
  @Provides
  @Singleton
  fun providePodSigningKeyStore(dao: OAuthSigningKeyDao): SigningKeyStore = PodSigningKeyStore(dao)

  @Provides
  @Singleton
  fun providePodSigningKeys(store: SigningKeyStore): SigningKeys = SigningKeys(store)

  @Provides
  @Singleton
  fun providePodTokenIssuer(signingKeys: SigningKeys): PodTokenIssuer {
    return PodTokenIssuer(
      apiBaseUrl = config.apiBaseUrl,
      signingKeys = signingKeys,
    )
  }

  @Provides
  @Singleton
  @Named("idBaseUrl")
  fun provideIdBaseUrl(): String {
    return Env.get("ID_BASE_URL")?.trimEnd('/')?.takeIf { it.isNotBlank() }
      ?: if (Env.isDevelopment) "http://localhost:8091" else "https://id.sempods.org"
  }

  @Provides
  @Singleton
  fun provideWebIdUriDeriver(@Named("idBaseUrl") idBaseUrl: String): WebIdUriDeriver {
    return WebIdUriDeriver(idBaseUrl)
  }

  /**
   * Binds the admin-authority seam ([AdminAuthorizer]) to [StaticCredentialAdminAuthorizer] over
   * the `clientId:secret` pairs in `SEMPODS_ADMIN_CLIENTS`. With no pairs configured the authorizer
   * **fails closed**: every `_system/admin/…` route answers 503. That is deliberately a request-
   * time failure, not a boot failure, so a deployment can start before its operator credential is
   * provisioned — but no admin operation runs until it is.
   *
   * The one way out of that state without a real credential is [DEV_ADMIN_FALLBACK_ENV_VARIABLE],
   * which a deployment never sets; see [resolveAdminClients].
   *
   * Deliberately *not* an env-selected switch like [bindAiService]: a credential check is right for
   * every deployment whose admin surface is reachable across a process or network boundary, which
   * is every deployment this repository ships — the server always binds an HTTP connector. The seam
   * permits a deployment-specific authority. A proposed WebID/operator-allowlist implementation
   * is tracked in https://github.com/sempods/sempods-kotlin/issues/139; this binding currently
   * selects the static credential check.
   */
  /**
   * Binds the authorization seam ([PodAuthorizer]) to [GrantStorePodAuthorizer] — durable
   * per-context grants, resolved per request, with subtree grants (`read**`, `write**`, `manage`) and `public-read`
   * as an additive feature scope.
   *
   * A single unconditional binding, like [bindAdminAuthorizer] and unlike [bindAiService]: every
   * deployment this repository ships runs the grant model, and an authorization switch is not
   * something an operator should be able to get wrong. What keeps it an interface rather than a
   * concrete class is that the behaviour behind it is genuinely deployment-shaped — a fixed
   * read-only view over virtual contexts, or an external policy engine, are the cases
   * `docs/concepts/modularity.md` names. This method is where such a selection would go back in.
   *
   * What no implementation may do is decide *whether* the sandbox applies; see [PodAuthorizer].
   */
  private fun bindPodAuthorizer() {
    bind<PodAuthorizer>().to(GrantStorePodAuthorizer::class.java).asSingleton()
  }

  private fun bindAdminAuthorizer() {
    val configured = StaticCredentialAdminAuthorizer.parseClients(Env.get("SEMPODS_ADMIN_CLIENTS"))
    val clients = resolveAdminClients(
      configured = configured,
      fallbackRequested = Env.get(DEV_ADMIN_FALLBACK_ENV_VARIABLE)?.toBooleanStrictOrNull() == true,
      isDevelopment = Env.isDevelopment,
    )
    bind<AdminAuthorizer>().toInstance(StaticCredentialAdminAuthorizer(clients))
    if (clients.isEmpty()) {
      logger.warn {
        "SEMPODS_ADMIN_CLIENTS is empty — every _system/admin route will answer 503 (fail closed). " +
            "Set it, or set $DEV_ADMIN_FALLBACK_ENV_VARIABLE=true for a local run."
      }
    } else {
      // Count only — the client ids are the other half of a credential pair, and the 401 path
      // deliberately keeps them unenumerable. Logging them would hand that set to anyone with log
      // access.
      logger.info { "Admin authority configured: ${clients.size} client(s)" }
    }
  }

  private fun bindAiService() {
    val provider = Env.get("AI_PROVIDER")
      ?.trim()
      ?.lowercase()
      ?.takeIf { it.isNotEmpty() }
      ?: "disabled"

    when (provider) {
      "disabled" -> return
      "ollama" -> bindOllamaAiService()
      "openai" -> bindOpenAiService()
      else -> throw IllegalStateException("unsupported AI_PROVIDER '$provider' (supported: disabled, ollama, openai)")
    }
    install(PodAiSemWebModule(httpPort = config.httpPort))
  }

  private fun bindOllamaAiService() {
    val ollamaBaseUrl = Env.get("OLLAMA_BASE_URL")?.trimEnd('/') ?: "http://localhost:11434"
    val ollamaModel = Env.get("OLLAMA_MODEL")
      ?.trim()
      ?.takeIf { it.isNotEmpty() }
      ?: "qwen3.5:4b"

    bind(String::class.java)
      .annotatedWith(Names.named(OllamaAiConfig.OLLAMA_BASE_URL))
      .toInstance(ollamaBaseUrl)
    bind(String::class.java)
      .annotatedWith(Names.named(OllamaAiConfig.OLLAMA_MODEL))
      .toInstance(ollamaModel)
    bind<AiService>().to(OllamaAiService::class.java).asSingleton()
    logger.info { "AI provider configured: ollama baseUrl='$ollamaBaseUrl', model='$ollamaModel'" }
  }

  private fun bindOpenAiService() {
    val openAiBaseUrl = Env.get("OPENAI_BASE_URL")?.trimEnd('/') ?: "https://api.openai.com"

    val openAiApiKey = Env.get("OPENAI_API_KEY")
      ?.trim()
      ?.takeIf { it.isNotEmpty() }
      ?: throw IllegalStateException("OPENAI_API_KEY must be configured when AI_PROVIDER=openai")
    val openAiModel = Env.get("OPENAI_MODEL")
      ?.trim()
      ?.takeIf { it.isNotEmpty() }
      ?: throw IllegalStateException("OPENAI_MODEL must be configured when AI_PROVIDER=openai")

    bind(String::class.java)
      .annotatedWith(Names.named(OpenAiConfig.OPENAI_BASE_URL))
      .toInstance(openAiBaseUrl)
    bind(String::class.java)
      .annotatedWith(Names.named(OpenAiConfig.OPENAI_API_KEY))
      .toInstance(openAiApiKey)
    bind(String::class.java)
      .annotatedWith(Names.named(OpenAiConfig.OPENAI_MODEL))
      .toInstance(openAiModel)

    bind<AiService>().to(OpenAiService::class.java).asSingleton()
    logger.info { "AI provider configured: openai baseUrl='$openAiBaseUrl', model='$openAiModel'" }
  }

  companion object {
    private val logger = KotlinLogging.logger {}

    /**
     * Deterministic development credential, so that a developer who starts the server and an
     * application against it locally gets a working pod lifecycle without hand-picking a secret.
     *
     * The client half lives with the application that dials this server and is configured there;
     * the secret is what has to match, since [StaticCredentialAdminAuthorizer] identifies the
     * caller by the secret and never by the id. The id is a log label.
     *
     * **This value is published with the source.** It is a credential only in the sense that the
     * comparison uses it; anyone reading the repository has it. That is why arming it takes
     * [DEV_ADMIN_FALLBACK_ENV_VARIABLE] and not an inference about the environment.
     */
    internal const val DEVELOPMENT_ADMIN_CLIENT_ID = "development"
    internal const val DEVELOPMENT_ADMIN_SECRET = "sc_development-admin-secret"

    /**
     * Arms the development credential above. Unset means fail closed, on a developer machine too.
     *
     * It exists because the two halves of a local setup are otherwise asymmetric: a client that
     * falls back to a deterministic secret meets a server that falls back to *no* clients, so
     * every local pod creation answers 503. What changed is where that is settled — in the env
     * template a developer copies, rather than in a rule the server infers.
     */
    internal const val DEV_ADMIN_FALLBACK_ENV_VARIABLE = "SEMPODS_DEV_ADMIN_FALLBACK"

    /**
     * What the admin authorizer is configured with.
     *
     * Configured pairs always win. With none, the published development pair is used **only** when
     * [DEV_ADMIN_FALLBACK_ENV_VARIABLE] asks for it; anything else is fail closed.
     *
     * The earlier rule was `PRODUCTION != "true"`, which reads a forgotten variable as consent.
     * Two things make that worse than it sounds: the connector binds every interface
     * (`JaxRsServerModule` never sets `connector.host`), and TLS is terminated upstream in most
     * deployments, so "not production" is exactly the state a first self-host is in. A published
     * credential must not arm itself in a state that a deployment can reach by omission.
     *
     * Asking for the fallback **in production is refused at boot** rather than ignored. Silently
     * dropping it would leave an operator with 503s and a variable that looks set, which is the
     * failure mode this function exists to remove — and it matches how the rest of the tree
     * handles a setting that contradicts its deployment ([Env.requiredInProduction]).
     */
    internal fun resolveAdminClients(
      configured: Map<String, String>,
      fallbackRequested: Boolean,
      isDevelopment: Boolean,
    ): Map<String, String> {
      check(!(fallbackRequested && !isDevelopment)) {
        "$DEV_ADMIN_FALLBACK_ENV_VARIABLE arms the published development admin credential " +
            "($DEVELOPMENT_ADMIN_SECRET) and must not be set in production — configure " +
            "SEMPODS_ADMIN_CLIENTS instead"
      }
      if (configured.isNotEmpty()) return configured
      if (!fallbackRequested) return emptyMap()
      logger.warn {
        "$DEV_ADMIN_FALLBACK_ENV_VARIABLE is set — the admin surface accepts the development " +
            "credential, which is published with the source. Development only."
      }
      return mapOf(DEVELOPMENT_ADMIN_CLIENT_ID to DEVELOPMENT_ADMIN_SECRET)
    }

    /** Where the pod server listens. Configurable so a third party can run it on its own port. */
    internal const val HTTP_PORT_ENV_VARIABLE = "SEMPODS_HTTP_PORT"

    /**
     * The address this server is **known by** — not merely reachable at.
     *
     * Pod IRIs are minted by appending to it (`SempodsUriBuilder`, the routes), it is
     * the `iss` claim of every pod token (`PodTokenIssuer`), and grants are compared against it
     * byte for byte (`PodGrantsFacade`). Changing it on a live host therefore does not redirect
     * traffic — it starts writing a second set of identities beside the existing ones.
     *
     * Deliberately distinct from a client's own `SEMPODS_BASE_URL`, which says where *it* reaches
     * this server. After the deployment split those can legitimately differ: an internal
     * `http://sempods:8090/` for the container network, a public `https://sempods.org/` in the
     * data.
     */
    internal const val PUBLIC_BASE_URL_ENV_VARIABLE = "SEMPODS_PUBLIC_BASE_URL"

    /** Where the collections live. Same variable names and defaults the object-mapping layer read. */
    internal const val MONGODB_URL_ENV_VARIABLE = "MONGODB_URL"
    internal const val MONGODB_DB_NAME_ENV_VARIABLE = "MONGODB_DB_NAME"

    /**
     * The documentation address every OAuth error redirect points at — see
     * [SempodsConfig.oauthErrorDocBase].
     *
     * **No default on purpose.** Unset means no `error_uri` on the redirect at all, which is a
     * valid OAuth error and better than a link to a page nobody serves. A deployment that
     * publishes this repository's `docs/auth/oauth-errors.md` sets this to where it publishes it.
     *
     * Deliberately separate from [PUBLIC_BASE_URL_ENV_VARIABLE]: the documentation and the pod
     * need not live on the same host, and on sempods.org today they do not — the site is
     * chat-only and serves no documentation pages.
     */
    internal const val OAUTH_ERROR_DOC_BASE_ENV_VARIABLE = "SEMPODS_OAUTH_ERROR_DOC_BASE"

    /**
     * How long `oauth.serviceAuditLog` keeps a row — see [SempodsConfig.serviceAuditRetentionDays].
     *
     * Spelled with the `SEMPODS_` prefix every knob this server owns carries, rather than the
     * hosted MCP service's bare `AUDIT_RETENTION_DAYS`: the two trails are different collections
     * in different databases, and a host that exports one variable globally must not silently set
     * both. `SERVICE_` says *which* trail — this one records service-client requests, and is the
     * only audit collection the pod server has.
     */
    internal const val SERVICE_AUDIT_RETENTION_DAYS_ENV_VARIABLE = "SEMPODS_SERVICE_AUDIT_RETENTION_DAYS"

    /**
     * The per-client budget at the token endpoint — see [SempodsConfig.tokenRateLimitPerMinute].
     *
     * `SEMPODS_` prefixed for the same reason the one above is: a host running more than one of
     * these services must be able to give each its own budget, and a bare `TOKEN_RATE_LIMIT…`
     * exported globally would set all of them at once.
     */
    internal const val TOKEN_RATE_LIMIT_PER_MINUTE_ENV_VARIABLE = "SEMPODS_TOKEN_RATE_LIMIT_PER_MINUTE"

    /** The spike allowed beside that rate — see [SempodsConfig.tokenRateLimitBurst]. */
    internal const val TOKEN_RATE_LIMIT_BURST_ENV_VARIABLE = "SEMPODS_TOKEN_RATE_LIMIT_BURST"

    /** The aggregate per address — see [SempodsConfig.tokenRateLimitAddressPerMinute]. */
    internal const val TOKEN_RATE_LIMIT_ADDRESS_PER_MINUTE_ENV_VARIABLE =
      "SEMPODS_TOKEN_RATE_LIMIT_ADDRESS_PER_MINUTE"

    /** The spike allowed on that tier. */
    internal const val TOKEN_RATE_LIMIT_ADDRESS_BURST_ENV_VARIABLE = "SEMPODS_TOKEN_RATE_LIMIT_ADDRESS_BURST"

    /** The three registration budgets — see [SempodsConfig.registerRateLimitPublicPerMinute]. */
    internal const val REGISTER_RATE_LIMIT_PUBLIC_PER_MINUTE_ENV_VARIABLE = "SEMPODS_REGISTER_RATE_LIMIT_PUBLIC_PER_MINUTE"
    internal const val REGISTER_RATE_LIMIT_PUBLIC_BURST_ENV_VARIABLE = "SEMPODS_REGISTER_RATE_LIMIT_PUBLIC_BURST"
    internal const val REGISTER_RATE_LIMIT_PROTECTED_PER_MINUTE_ENV_VARIABLE =
      "SEMPODS_REGISTER_RATE_LIMIT_PROTECTED_PER_MINUTE"
    internal const val REGISTER_RATE_LIMIT_PROTECTED_BURST_ENV_VARIABLE = "SEMPODS_REGISTER_RATE_LIMIT_PROTECTED_BURST"
    internal const val REGISTER_RATE_LIMIT_SERVICE_PER_MINUTE_ENV_VARIABLE =
      "SEMPODS_REGISTER_RATE_LIMIT_SERVICE_PER_MINUTE"
    internal const val REGISTER_RATE_LIMIT_SERVICE_BURST_ENV_VARIABLE = "SEMPODS_REGISTER_RATE_LIMIT_SERVICE_BURST"

    /**
     * How long a connection lives — see [SempodsConfig.sessionConnectionIdleHours].
     *
     * `CONNECTION` in the name because the pod has a second session, the sign-in cookie
     * (`PodTokenIssuer.SESSION_TTL_SECONDS`), and `SEMPODS_SESSION_IDLE_HOURS` would read as that one.
     */
    internal const val SESSION_CONNECTION_IDLE_HOURS_ENV_VARIABLE = "SEMPODS_SESSION_CONNECTION_IDLE_HOURS"
    internal const val SESSION_CONNECTION_ABSOLUTE_DAYS_ENV_VARIABLE = "SEMPODS_SESSION_CONNECTION_ABSOLUTE_DAYS"
    internal const val DURABLE_CONNECTION_IDLE_DAYS_ENV_VARIABLE = "SEMPODS_DURABLE_CONNECTION_IDLE_DAYS"
    internal const val DURABLE_CONNECTION_ABSOLUTE_DAYS_ENV_VARIABLE = "SEMPODS_DURABLE_CONNECTION_ABSOLUTE_DAYS"
    internal const val REFRESH_REUSE_GRACE_SECONDS_ENV_VARIABLE = "SEMPODS_REFRESH_REUSE_GRACE_SECONDS"

    internal const val CONNECTION_MAX_FAMILIES_ENV_VARIABLE = "SEMPODS_CONNECTION_MAX_FAMILIES"

    /**
     * What a deployment that sets nothing gets.
     *
     * Named rather than written into [config] as literals so `SempodsConfigTest` can pin them.
     * That guard used to read [config] and assert the values it found, which held only while the
     * test JVM's environment was empty — it no longer is: the build hands every module's test JVM
     * its own database and its own port so the suites can run side by side (see the
     * `subprojects { tasks.test }` block in the root `build.gradle.kts`). The literals still live
     * in the test, these constants live here, and a silent change to either still fails.
     */
    internal const val DEFAULT_HTTP_PORT = 8090
    internal const val DEFAULT_MONGODB_URL = "mongodb://localhost:27018"
    internal const val DEFAULT_MONGODB_DB_NAME = "sempods-server"

    /**
     * 90 days, the retention the hosted MCP service's audit trail already runs on. Unlike the
     * three above this default is not "what has always been shipped" — the collection had no
     * retention at all — so it is a deliberate new value rather than a preserved one.
     */
    internal const val DEFAULT_SERVICE_AUDIT_RETENTION_DAYS = 90L

    /**
     * 20 requests a minute per `(address, client)` in production, and **off** in development.
     *
     * The on/off split follows the hosted MCP service's two budgets, and for the same reason: a
     * limit is a property of a deployment that faces the open internet, not of a machine running
     * the suite.
     *
     * **The rate is chosen against the traffic that is not wanted, and only that.** The client this
     * limit exists for sustained 78 requests a minute for twenty-one hours; anything at or above
     * that would never have emptied a bucket and never have refused it a single request. 20 a
     * minute holds it to roughly a quarter of what it managed, and every refusal carries
     * `Retry-After`. Nothing legitimate comes near: a browser refreshes once per pod connection per
     * hour, and a service client mints one token per pod per hour. What *does* arrive in a rush is
     * a provisioning sweep, and that is [DEFAULT_TOKEN_RATE_LIMIT_BURST]'s job rather than this
     * one's — the mistake this pair replaces was a single number trying to be both.
     */
    internal const val DEFAULT_TOKEN_RATE_LIMIT_PER_MINUTE = 20

    /**
     * 300 in one go, then the rate above.
     *
     * The number a legitimate spike is sized against: a service client provisioning many pods asks
     * for their tokens back to back, and being throttled there aborts the operation rather than
     * queuing it. Well past anything a browser does, and spent within seconds by a retry loop —
     * which then meets the rate.
     */
    internal const val DEFAULT_TOKEN_RATE_LIMIT_BURST = 300

    /**
     * 100 a minute per address after a burst of 1000 — five times the per-client tier, because one
     * address legitimately runs several clients and any one of them may be spending its own burst.
     *
     * What the number is really chosen against is the key space: to hold the shared bucket map full
     * a caller would have to touch every one of its entries inside the eviction window, which is
     * upwards of 4,000 requests a minute. At 100 it cannot come near, so the per-client tier below
     * cannot be reserved by anyone — and a caller varying its `client_id` gains nothing, since
     * every request it makes is counted here first.
     */
    internal const val DEFAULT_TOKEN_RATE_LIMIT_ADDRESS_PER_MINUTE = 100
    internal const val DEFAULT_TOKEN_RATE_LIMIT_ADDRESS_BURST = 1000

    /**
     * 10 public registrations a minute per address after a burst of 30, and off in development.
     *
     * A client registers once per install and again when its stored registration is lost. A
     * reconnect with the same metadata answers the existing `dyn:` client, but is still counted,
     * so the burst leaves room for a handful of clients reconnecting together behind one address.
     */
    internal const val DEFAULT_REGISTER_RATE_LIMIT_PUBLIC_PER_MINUTE = 10
    internal const val DEFAULT_REGISTER_RATE_LIMIT_PUBLIC_BURST = 30

    /** 10 bearer-carrying registrations a minute per address after a burst of 20. */
    internal const val DEFAULT_REGISTER_RATE_LIMIT_PROTECTED_PER_MINUTE = 10
    internal const val DEFAULT_REGISTER_RATE_LIMIT_PROTECTED_BURST = 20

    /**
     * 2 service registrations a minute per pod after a burst of 5. A service registers once and
     * waits for the owner, so a pod with a few services never comes near.
     */
    internal const val DEFAULT_REGISTER_RATE_LIMIT_SERVICE_PER_MINUTE = 2
    internal const val DEFAULT_REGISTER_RATE_LIMIT_SERVICE_BURST = 5

    /**
     * 96 hours unused and 7 days at most, for a connection the person left unticked.
     *
     * 96 hours covers a long weekend: somebody who last used an app on Friday at 18:00 opens it again
     * after a public holiday on Tuesday at 09:00, 87 hours later, without signing in. The idle window
     * bounds how long a stolen refresh token that nobody rotates stays usable, and four days is
     * accepted because every client of a pod is a proof of concept today. A token bound to a key
     * removes that reason, and a longer window for such connections is
     * [#146](https://github.com/sempods/sempods-kotlin/issues/146).
     */
    internal const val DEFAULT_SESSION_CONNECTION_IDLE_HOURS = 96
    internal const val DEFAULT_SESSION_CONNECTION_ABSOLUTE_DAYS = 7

    /** 90 days unused and 180 days at most, for a connection the person ticked. */
    internal const val DEFAULT_DURABLE_CONNECTION_IDLE_DAYS = 90
    internal const val DEFAULT_DURABLE_CONNECTION_ABSOLUTE_DAYS = 180
    internal const val DEFAULT_REFRESH_REUSE_GRACE_SECONDS = 60

    internal const val DEFAULT_CONNECTION_MAX_FAMILIES = 10

    /** A registration budget from [variable]: off in development, [default] in a deployment. */
    internal fun registerBudget(variable: String, default: Int): Int =
      Env.int(variable, default = if (Env.isDevelopment) 0 else default)

    /**
     * The pod server's configuration, read once from the environment.
     *
     * A companion `by lazy` rather than an injected object, and that is not a preference: the value
     * is read before an injector exists — `SempodsMediaModule` needs the port to register its
     * routes, and the modules it binds are built from it. `Env` carries a standing note that a global lookup is a hidden dependency and that
     * configuration belongs in a typed object at the entry point; this *is* that typed object, and
     * everything downstream of the injector takes it by injection.
     */
    val config: SempodsConfig by lazy {
      val httpPort = Env.int(HTTP_PORT_ENV_VARIABLE, default = DEFAULT_HTTP_PORT)
      // `Env.baseUrl` normalises the trailing slash — pod IRIs are minted by appending to this
      // value and then persisted, so a missing slash would write `https://example.orgalice/…` into
      // every resource subject and named graph.
      val publicBaseUrl = Env.baseUrl(
        PUBLIC_BASE_URL_ENV_VARIABLE,
        default = SempodsConfig.defaultPublicBaseUrl(Env.isDevelopment, httpPort),
      )

      // Hoisted for the same reason `httpPort` is: the address tier's rule below reads it, and a
      // constructor argument cannot refer to a sibling argument.
      val tokenRateLimitPerMinute = Env.int(
        TOKEN_RATE_LIMIT_PER_MINUTE_ENV_VARIABLE,
        default = if (Env.isDevelopment) 0 else DEFAULT_TOKEN_RATE_LIMIT_PER_MINUTE,
      )

      SempodsConfig(
        httpPort = httpPort,
        apiBaseUrl = SempodsConfig.checkPublicBaseUrl(PUBLIC_BASE_URL_ENV_VARIABLE, publicBaseUrl),
        mongoUrl = Env.get(MONGODB_URL_ENV_VARIABLE, default = DEFAULT_MONGODB_URL),
        mongoDb = Env.get(MONGODB_DB_NAME_ENV_VARIABLE, default = DEFAULT_MONGODB_DB_NAME),
        // No default: unset means the redirects carry no `error_uri`. The normalisation rule
        // lives on `SempodsConfig` so it can be checked without an injector.
        oauthErrorDocBase = SempodsConfig.normalizeErrorDocBase(
          Env.get(OAUTH_ERROR_DOC_BASE_ENV_VARIABLE)
        ),
        // Unparseable or non-positive falls back to the default rather than failing the boot: the
        // value bounds a log, and a typo that stopped the server would cost more than the day
        // count it fixes. `0` is not "keep for ever" but "expire on write", which is the one
        // reading a typo must not be able to mean here.
        serviceAuditRetentionDays = Env.get(SERVICE_AUDIT_RETENTION_DAYS_ENV_VARIABLE)
          ?.toLongOrNull()
          ?.takeIf { it > 0 }
          ?: DEFAULT_SERVICE_AUDIT_RETENTION_DAYS,
        // Read above. `Env.int` rather than a lenient parse: a typo here would leave the endpoint
        // on a budget nobody chose, and unlike the retention above there is a value that
        // legitimately means "off" (`0`), so a fallback could not tell a mistake from a decision.
        // A *negative* value parses fine and is refused by `SempodsConfig` itself, because it
        // would otherwise read as "disabled" — silently, and in production.
        tokenRateLimitPerMinute = tokenRateLimitPerMinute,
        // Defaults to the rate outside a deployment, so a suite or a local run that sets only the
        // rate gets a bucket that behaves like the one number it stated.
        tokenRateLimitBurst = Env.int(
          TOKEN_RATE_LIMIT_BURST_ENV_VARIABLE,
          default = if (Env.isDevelopment) 0 else DEFAULT_TOKEN_RATE_LIMIT_BURST,
        ),
        tokenRateLimitAddressPerMinute = Env.int(
          TOKEN_RATE_LIMIT_ADDRESS_PER_MINUTE_ENV_VARIABLE,
          // The rule applies to the **default**, not to a value somebody typed. An operator who
          // sets only the documented off switch above gets the limit actually off, rather than a
          // tier they never chose still refusing. One who sets *both*, contradicting themselves, is
          // told by `SempodsConfig` — quietly picking one of the two would be the same trap this
          // rule exists to remove, just moved one variable along.
          default = SempodsConfig.resolveAddressRateLimit(
            perMinute = tokenRateLimitPerMinute,
            addressPerMinute = if (Env.isDevelopment) 0 else DEFAULT_TOKEN_RATE_LIMIT_ADDRESS_PER_MINUTE,
          ),
        ),
        tokenRateLimitAddressBurst = Env.int(
          TOKEN_RATE_LIMIT_ADDRESS_BURST_ENV_VARIABLE,
          default = if (Env.isDevelopment) 0 else DEFAULT_TOKEN_RATE_LIMIT_ADDRESS_BURST,
        ),
        registerRateLimitPublicPerMinute = registerBudget(
          REGISTER_RATE_LIMIT_PUBLIC_PER_MINUTE_ENV_VARIABLE, DEFAULT_REGISTER_RATE_LIMIT_PUBLIC_PER_MINUTE,
        ),
        registerRateLimitPublicBurst = registerBudget(
          REGISTER_RATE_LIMIT_PUBLIC_BURST_ENV_VARIABLE, DEFAULT_REGISTER_RATE_LIMIT_PUBLIC_BURST,
        ),
        registerRateLimitProtectedPerMinute = registerBudget(
          REGISTER_RATE_LIMIT_PROTECTED_PER_MINUTE_ENV_VARIABLE, DEFAULT_REGISTER_RATE_LIMIT_PROTECTED_PER_MINUTE,
        ),
        registerRateLimitProtectedBurst = registerBudget(
          REGISTER_RATE_LIMIT_PROTECTED_BURST_ENV_VARIABLE, DEFAULT_REGISTER_RATE_LIMIT_PROTECTED_BURST,
        ),
        registerRateLimitServicePerMinute = registerBudget(
          REGISTER_RATE_LIMIT_SERVICE_PER_MINUTE_ENV_VARIABLE, DEFAULT_REGISTER_RATE_LIMIT_SERVICE_PER_MINUTE,
        ),
        registerRateLimitServiceBurst = registerBudget(
          REGISTER_RATE_LIMIT_SERVICE_BURST_ENV_VARIABLE, DEFAULT_REGISTER_RATE_LIMIT_SERVICE_BURST,
        ),
        refreshReuseGraceSeconds = Env.int(
          REFRESH_REUSE_GRACE_SECONDS_ENV_VARIABLE, default = DEFAULT_REFRESH_REUSE_GRACE_SECONDS,
        ),
        connectionMaxFamilies = Env.int(CONNECTION_MAX_FAMILIES_ENV_VARIABLE, default = DEFAULT_CONNECTION_MAX_FAMILIES),
        sessionConnectionIdleHours = Env.int(
          SESSION_CONNECTION_IDLE_HOURS_ENV_VARIABLE,
          default = DEFAULT_SESSION_CONNECTION_IDLE_HOURS,
        ),
        sessionConnectionAbsoluteDays = Env.int(
          SESSION_CONNECTION_ABSOLUTE_DAYS_ENV_VARIABLE,
          default = DEFAULT_SESSION_CONNECTION_ABSOLUTE_DAYS,
        ),
        durableConnectionIdleDays = Env.int(
          DURABLE_CONNECTION_IDLE_DAYS_ENV_VARIABLE,
          default = DEFAULT_DURABLE_CONNECTION_IDLE_DAYS,
        ),
        durableConnectionAbsoluteDays = Env.int(
          DURABLE_CONNECTION_ABSOLUTE_DAYS_ENV_VARIABLE,
          default = DEFAULT_DURABLE_CONNECTION_ABSOLUTE_DAYS,
        ),
      )
    }
  }
}
