plugins {
  `java-library`
  id("java-test-fixtures")
}

dependencies {

  // dependent projects. **No application framework, and that is the point** — this module goes
  // public, so it carries no framework a third party would have to inherit; see
  // `docs/concepts/modularity.md` §"Open-source readiness". Everything below used to arrive
  // transitively through a framework's `api` declarations and is named here instead.
  // `api` because their types appear in this module's public signatures, so a deployment
  // implementing a seam has to name them.
  api(project(":sempods-commons"))            // BaseModule, WebIdUriDeriver
  api(project(":sempods-commons-jaxrs"))      // BaseEndpoint, ApiException, CorsFilter, ObjectMapperResolver
  implementation(project(":sempods-commons-json"))
  implementation(project(":sempods-commons-okhttp"))
  implementation(project(":sempods-commons-mongo"))

  // The artifacts behind those signatures. `JsonNode` and `JsonMapper` are in many of them, and
  // `jakarta.ws.rs-api` is what `BaseEndpoint`'s subclasses hand back a `Response` from.
  api(libs.jackson3Databind)
  api(libs.jakartaWsRsApi)

  implementation(libs.mongodb)
  implementation(libs.bson)

  // OkHttp, and not by choice: `CommonsHttpTransport`, `MediaSourceFetcher` and the two AI
  // services take an `OkHttpClient` in a public `@Inject` constructor, so it is in this module's
  // ABI. Surface nobody designed — Guice builds these classes and an embedder never names them —
  // and narrowing it is #15.
  api(libs.okhttp)
  api(project(":sempods-model"))      // PodRef, SempodsUriBuilder
  api(project(":sempods-auth-core"))  // SigningKeyStore, RefreshTokenStore, AuthorizationCodeStore, …

  // The MCP tool catalog, JSON-RPC envelope and `PodToolExecutor`, shared with the hosted
  // `sempods-mcp` service. Framework-free like `:sempods-auth-core`, so the module that goes public
  // inherits no HTTP stack from it — the pod client it brings along runs on whatever `Call.Factory`
  // its caller hands it.
  api(project(":sempods-mcp-core"))   // PodToolExecutor, JsonRpcRequest, ToolInputSchema, …

  // `PodMediaSource.MEDIA_TYPE`, which the upload route recognises and a client sends.
  implementation(project(":sempods-media"))

  // Reached in production: `SempodsModule` builds the client the MCP tools dial this pod's own
  // public surface on, with the outbound guard and the deadlines on it, so the MCP surface talks to
  // this pod the way any other client does. Declared rather than inherited through
  // `:sempods-mcp-core`'s `api`, because main code names these types directly and a dependency you
  // compile against is one you say you have.
  //
  // The suite seeds pods over that same HTTP surface — through this module and its RDF4J adapter —
  // so a seeding call that only works in-process fails in the test run rather than at deploy time.
  implementation(project(":sempods-client"))

  // Guice and the logging facade. Neither reaches a consumer as an obligation: Guice is
  // `compileOnly` in the commons siblings, and `libs.bundles.logging` is the facade alone — the
  // logback binding is declared by whoever owns a `main`, not here. See `docs/logging.md`.
  api(libs.guice)   // `SempodsModule` hands out an `Injector`.
  implementation(libs.bundles.logging)

  // RDF4J, split along what a consumer can see. The graph store answers with a `Model` and query
  // results, `SparqlQueryService` hands out a parsed query, and a store built on
  // `ConnectionGraphStore` names its `RepositoryConnection`; those five artifacts carry the
  // interfaces in its signatures. Below them
  // is how a pod is built rather than how it is called — the implementations, the algebra the
  // SPARQL checks walk, the sail the store runs on — and the parsers and result writers,
  // which `ServiceLoader` finds at runtime.
  api(libs.rdf4jModelApi)
  api(libs.rdf4jQuery)
  api(libs.rdf4jQueryparserApi)
  api(libs.rdf4jRepositoryApi)
  api(libs.rdf4jRioApi)
  implementation(libs.rdf4jModel)
  implementation(libs.rdf4jModelVocabulary)
  implementation(libs.rdf4jQueryalgebraModel)
  implementation(libs.rdf4jQueryresultioApi)
  implementation(libs.rdf4jRepoSail)
  implementation(libs.rdf4jSailApi)
  implementation(libs.rdf4jSailMemory)
  implementation(libs.rdf4jCommonTransaction)
  implementation(libs.rdf4jCommonIo)
  implementation(libs.rdf4jRioJsonld)
  runtimeOnly(libs.rdf4jRioNquads)
  runtimeOnly(libs.rdf4jSparqlJson)

  implementation(libs.jackson3Kotlin)
  implementation(libs.jwt)
  implementation(libs.oidcSdk)
  implementation(libs.thymeleaf)
  // bcrypt for service-client secret hashing (see PodServiceClientStore)
  implementation(libs.bouncycastle)

  // test fixtures — the media seam's conformance suite, so `:sempods-media-s3` runs the same
  // assertions against the other implementation instead of a copy that drifts. No MongoDB artifact:
  // the suite mints `PodId`s, so subclassing it needs no driver.
  //
  // `implementation` and not `compileOnly`: the conformance suite runs in the test JVM of whoever
  // extends it and calls `kotlin.test` assertions from its own bytecode, so an implementer of the
  // seam resolving `testFixtures("org.sempods:sempods-server")` has to receive them. Keeping them
  // out of the *published POM*, where they would land on a plain Maven consumer's runtime
  // classpath, is the root build file's job — see `pom.withXml` there.
  testFixturesImplementation(libs.bundles.test)
  // The graph store seam's contract suite: a backend's subclass mints `PodRef`s, and the suite
  // builds its statements with the RDF4J value factory.
  testFixturesApi(project(":sempods-model"))
  testFixturesImplementation(libs.rdf4jModel)

  // dependent test projects
  testImplementation(testFixtures(project(":sempods-commons")))
  // `FakeOidcProvider`, the id-server the sign-in tests run against.
  testImplementation(testFixtures(project(":sempods-auth-core")))
  // The HTTP client the suite drives a running server with — see `TestHttpClient`. A fixture of
  // the module that owns the engine, so the two cannot end up on different OkHttp versions.
  testImplementation(testFixtures(project(":sempods-commons-okhttp")))
  // `SempodsPodBaseVectors`, the pod base table the client is tested against.
  testImplementation(testFixtures(project(":sempods-client")))
  // The suite runs the sempods composition, which serves context creation and deletion and the
  // owner's grant administration: their tests are HTTP tests against this server's harness, which
  // lives in this source set.
  testImplementation(project(":sempods-context-management"))
  testImplementation(project(":sempods-pod-management"))
  // The client's RDF4J adapter, run against the routes it reads and writes.
  testImplementation(project(":sempods-client-rdf4j"))
  // The media client, run against the media routes.
  testImplementation(project(":sempods-client-media"))
  // The host admin client, run against the admin routes.
  testImplementation(project(":sempods-control-plane-client"))
  // The pod owner's grant client, run against the grant routes.
  testImplementation(project(":sempods-pod-management-client"))

  // test libs
  // The suite drives a real connector, so it builds a Jetty `Server`; Jersey rides on it.
  testImplementation(libs.jettyServer)
  testRuntimeOnly(libs.jerseyJettyHttp)

  testImplementation(libs.rdf4jQueryalgebraEvaluation)
  // The test store holding many pods hands its view's statements to RDF4J's evaluation itself.
  testImplementation(libs.rdf4jCommonIterator)
  testImplementation(libs.rdf4jCommonOrder)
  // The graph store contract over a SPARQL 1.1 Protocol store: RDF4J's client against Fuseki and
  // TDB2, both in the test JVM, and the form in which TDB2 holds a literal.
  testImplementation(libs.rdf4jRepoSparql)
  testImplementation(libs.jenaArq)
  testImplementation(libs.jenaCore)
  testImplementation(libs.jenaFusekiMain)
  testImplementation(libs.jenaTdb2)
  // RDF4J's RDFS inferencer, for the graph store over a Sail that infers statements.
  testImplementation(libs.rdf4jSailInferencer)
  // RDF4J's connection that reads within given contexts, wrapped around the SPARQL client.
  testImplementation(libs.rdf4jRepoContextaware)
  testImplementation(libs.slf4jApi)
  // sempods-spec's find examples are YAML; `src/test/resources/spec/find/README.md` says where they come from.
  testImplementation(libs.jackson3Yaml)
  testImplementation(libs.junitJupiterParams)

  // test implementation bundles
  testImplementation(libs.bundles.test)

  // Reads the compiled classes rather than the source, which is what lets one rule hold a package
  // to what it may *reach for* — a driver type inside a method body, where one would first appear,
  // and not only a name in an import list. `PodOAuthFlowsBoundaryTest` is its only subject.
  testImplementation(libs.archunit)

  // Three tests attach an appender and therefore name logback types directly:
  // `PodTokenAuthenticatorTest` asserts at which *level* this module logs — the success line has
  // to stay out of a production log — `PodTokenRateLimiterTest` asserts the *volume*, since one
  // line per refusal would rebuild what the sampler it pins exists to remove, and
  // `PodAuthEndpointHttpTest` asserts that a caller-supplied scope reaches the line escaped, which
  // a published module owes for itself (`docs/logging.md` §"Three rules").
  // Test-only: `checkNoLoggingBinding` guards the *runtime* classpath, which this does not touch,
  // and the binding itself comes from the root build script. Same reasoning as `:sempods-commons-jaxrs`.
  testImplementation(libs.logbackClassic)
}

// The version the pod-immanent MCP endpoint reports as `serverInfo.version`. Written at build time
// from `version`, where a literal in the source had said `1.0.0` since the endpoint was written.
// Read by `SempodsServerVersion`; `:sempods-mcp` does the same for the hosted service.
val versionResource = tasks.register("versionResource") {
  val version = project.version.toString()
  val output = layout.buildDirectory.dir("generated/version")
  inputs.property("version", version)
  outputs.dir(output)
  doLast {
    output.get().file("org/sempods/version").asFile.apply {
      parentFile.mkdirs()
      writeText(version)
    }
  }
}
sourceSets.main { resources.srcDir(versionResource) }

// The server declares `ExperimentalSempodsServerApi` and uses what it marks throughout. The opt-in is
// asked of the modules beside it.
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
  compilerOptions.optIn.add("org.sempods.ExperimentalSempodsServerApi")
}

// The core composition, a pod without either optional module, in a test JVM of its own: one
// injector per JVM, and the classes tagged for it. `docs/testing.md` §"Composition".
val testCore = tasks.register<Test>("testCore") {
  description = "Runs the tests of a pod without the optional modules."
  group = "verification"
  testClassesDirs = sourceSets.test.get().output.classesDirs
  classpath = sourceSets.test.get().runtimeClasspath
  useJUnitPlatform { includeTags("core-composition") }
  environment("SEMPODS_TEST_WITHOUT_MODULES", "context-management,pod-management")
}

tasks.test {
  useJUnitPlatform { excludeTags("core-composition") }
  dependsOn(testCore)
}

// What the `serverInfo` test compares against — the build's own value, not the resource it reads.
tasks.withType<Test>().configureEach { systemProperty("sempods.version", project.version.toString()) }
