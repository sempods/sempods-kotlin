# Testing (IST)

How the integration tests are composed, and the one mechanism that is hard to guess from the code
alone: the **test observer**. It is keyed on the current trace, which is what makes it safe to use
from classes running concurrently in one JVM. A stubbed HTTP server is **not** — each class owns
its own and resets it between tests; see "Stubbing an external API".

For the trace itself see [`request-tracing.md`](request-tracing.md).

## Composition

**Three shapes, one per module, and the difference is which of them a test needs to control.**
Nothing here is convention: a suite composes as much as its subject forces it to.

- **Pod server — `SempodsIntegrationTest`.** A Guice injector built as
  `Modules.override(<production modules>).with(<one test module>)`, so a `@Provides` in a test
  module replaces the production one of the same type — that is how an external client gets
  swapped for a stub. **One** override module, with any further test modules `install()`ed inside
  it; the rule and its reason are in
  [`architecture/dependency-injection.md`](architecture/dependency-injection.md) §"Tests".
- **Identity service — `SempodsAuthIntegrationTest`.** A Guice injector that overrides
  **nothing**: `SempodsAuthModule` takes its configuration as a constructor parameter, so the base
  class builds `Guice.createInjector(SempodsAuthModule(testConfig))` and substitutes no binding at
  all. `withApp` runs each test inside Ktor's `testApplication`.
- **Hosted MCP — no base class, and no injector.** The three integration tests are plain classes
  that assemble what each needs, and they do not need the same things.
  `ReadToolsIntegrationTest` and `WriteToolsIntegrationTest` call the tool objects directly against
  a class-local `ClientAndServer` standing in for the pods; `OAuthFlowIntegrationTest` runs the
  routes through `testApplication` with an in-process `FakeOidcProvider` for the identity leg
  and starts no stub server at all. All three open their own MongoDB database in a `@BeforeAll`
  companion, named for a fresh `UUID`, with `assumeTrue` skipping the class when none is reachable.
  Nothing is shared between classes, so nothing has to be reset between them — which is the trade
  the two suites above make in the other direction. **Do not go looking for an `McpIntegrationTest`;
  there is none, and a new MCP test follows whichever of these two shapes fits rather than
  introducing one.**

Two consequences worth knowing, and both are about the two Guice suites:

- **The injector is built once per JVM** (a `by lazy` companion), and Gradle pins
  `maxParallelForks = 1` so that stays true. What that shares differs by suite, and the difference
  matters when you design a fixture. Under `SempodsIntegrationTest` every test in the module shares
  one running pod server and one set of singletons, with the classes running against it
  *concurrently* — see "Running in parallel" below. `SempodsAuthIntegrationTest` shares the injector
  and its singletons only: `withApp` runs each block inside Ktor's `testApplication`, so the
  application is per call, and that suite starts no pod server at all.
- **Singletons keep state across tests**, in both. Anything cached in a facade outlives the test
  that filled it — see the cache warning under "Stubbing an external API", which is the shape it
  usually takes.

**A pod without the optional modules runs in a test JVM of its own.** The pod server's suite
installs `:sempods-context-management` and `:sempods-pod-management`, as the sempods deployment
does. `:sempods-server:testCore` builds the same injector without them
(`SEMPODS_TEST_WITHOUT_MODULES`), on a port and a database of its own, and runs the classes that
extend `SempodsCoreIntegrationTest`; `test` leaves those out and depends on it, so `./gradlew test`
runs both. A test that compares two compositions, such as an authority approved under one and used
under the other, builds the flow below HTTP with another `ServedModules`.

## Seeding a pod

**There is one way into a pod, and a test takes it too.** The suite seeds over HTTP against the
server in its own JVM: `SempodsTestPodAccess.podFor(pod)` is a session bound to that pod and the
seeding credential, `rdfFor(pod)` reads and writes its RDF, and `SempodsTestFactory.seedEvent` is
`seed` with the model already built. Seeding and assertions therefore cross the same surface a
client crosses, and a call that only works in-process fails in the test run rather than at deploy
time.

**A plain RDF model, not a typed projection.** What the sempods suite needs of a seeded resource is
a known type carrying a name it can look for in a response, so `seedEvent` writes `schema:Event`
with up to three schema.org predicates and PUTs it. A test wanting more builds its own model and
calls `SempodsTestPodAccess.seed`.

`SempodsTestPodAccess` resolves the pod name and mints the credential — the resolution is the
suite's own, as it is for any consumer holding names rather than pods. Two things about it are not
free choices:

- **The seeder is an ordinary OAuth client, not the pod owner.** `PodContextWriteAuthorizer`
  matches `<context>#write` or a covering `<root>#write**` and has no owner branch, and the scope
  validator refuses a blanket `<pod-base>#write**`. So it holds per-context scopes, re-derived from
  the registry on each call — a token minted before a context existed carries no scope for it.
- **It carries its own `clientId`/`webId`.** Grants are authoritative per `(pod, clientId, webId)`,
  so sharing an identity with `SempodsIntegrationTest.mintScopedToken` would let seeding revoke
  the scopes a test just minted for itself.

The route is stricter than the store, and that is the point rather than an obstacle: it refuses
contexts outside the pod namespace (400) and unregistered ones — the seeder holds no grant there, so
that is a 403 — and a subject at or under the pod's `_system/contexts` (400). A fixture must register
the contexts it writes to — `SempodsTestFactory` hands back the public one it creates. A test that
needs statements already stored there writes them through `PodFacade`.

**Storage semantics are tested on `PodFacade` instead**, and deliberately so:
`PodFacadeResourceTest` and `SempodsFacadeTest` assert what the store does with a resource model or
a cascade, and the transport is narrower on both ends — it accepts only contexts registered inside
the pod namespace, which several of those fixtures deliberately are not, so routed over the wire
each would quietly become an assertion about what the HTTP surface exposes.

## Client or raw HTTP

**A route's happy path goes through the published client; the wire itself goes through
`TestHttpClient`.** A test that drives the pod through `sempods-client` runs the official code on
both ends, so drift between client and server fails in this suite before a consumer meets it.

| Through the client | Raw HTTP (`TestHttpClient`) |
|---|---|
| A read, write, patch or delete that succeeds, a conditional read answered `304` | A refusal and its status: `400`, `401`, `403`, `404`, `406`, `412` |
| What a consumer reads from the answer: the body, the model, a tag to send back | Exact headers and challenges: `WWW-Authenticate`, `Location`, `Vary`, `Allow`, `Retry-After`, cache headers |
| | Error bodies, `HEAD`, `OPTIONS` |
| | The browser steps of a sign-in: redirects, the login and consent forms, cookies, sign-out |
| | Input the client cannot or must not send: a wrong bearer, a repeated or blank `context`, an unparseable body, a reserved path |

A test of the first column takes its session from `withSetup { }` — `podAs(pod.name)` for an
anonymous caller, `podAs(pod.name, bearer = token)` for one holding a token, `rdfAs` for RDF4J
values, `mediaAs` for the media routes and `adminAs()` for the host admin routes:

<!-- doc-example: sempods-server/src/test/kotlin/org/sempods/api/pod/resources/PodResourceEndpointHttpTest.kt#anonymous-read -->
```kotlin
val read = podAs(pod.name).resources().getText(eventUri.toString())
assertEquals(200, read.status)
```

Once a route's happy path runs through the client, the route needs no separate "the client core
against this route" test: every happy-path test is that check.

A route no published client reaches stays raw in both columns: the MCP endpoint, because
`sempods-client` has no MCP client, the admin media routes, which no client method covers, and
token grants the client does not make (`refresh_token`, a code without PKCE). So do
the shared fixtures that set up a sign-in or a service (`DelegatedAccessFlow`,
`ServiceAccessFlow`): like seeding, they prepare what a test asserts on.

## The test observer

`GuiceAppTestProxy` (`sempods-commons` test fixtures) binds a JDK interface proxy in place of a real
collaborator. Every call goes to the default implementation *and* to any delegate registered for
the current trace:

<!-- doc-example: illustrative; schematic use of GuiceAppTestProxy.observe in sempods-commons/src/testFixtures/kotlin/org/sempods/commons/guice/GuiceAppTestProxy.kt -->
```kotlin
someFacadeTestProxy.observe { delegate ->
  // inside this block, calls to the facade also hit `delegate`
  doSomethingThatShouldCallIt()
  verify { delegate.expectedMethod(any()) }
}
```

Two modes. By default the delegate only observes and its result is discarded. With
`observe(useDelegateResult = true)` the delegate's result is returned instead of the real one,
and the real implementation is not called — that is the seam for forcing a behaviour rather than
watching one. Two strict delegates in the same trace are a conflict and throw.

Delegates are matched on `TraceContextHolder.getTraceId()`, so an observer registered by one test
is invisible to another. It follows that **the observed work must happen on a thread that carries
the trace**. The executors of `AsyncWork` bind the caller's trace for every task; code that hops
threads another way needs the same capture-and-rebind (`podIo` in `sempods-mcp`), or the delegate
silently never fires.

The proxy needs an interface — it cannot wrap a final class. Where a collaborator is injected by
concrete type, this mechanism does not apply. It passes on unchecked exceptions as they were
thrown; a checked one arrives wrapped in an `UndeclaredThrowableException`, so a seam whose
contract throws one gets an observer written out instead (`PodMediaStoreObserver`).

A test in `sempods-server` does not call `observe` itself. `SempodsIntegrationTest.withSetup`
nests the observers and hands the block a `SempodsTestSetup` holding each seam's test
implementation, which answers like the real one until the test changes it:

<!-- doc-example: sempods-server/src/test/kotlin/org/sempods/api/pod/system/meta/PodRequestVerifierHttpTest.kt#rejecting-verifier -->
```kotlin
@Test
fun `a verifier that rejects is answered with the pod's bearer challenge`() = withSetup {
  val pod = sempodsTestFactory.newPod()
  requestVerifier.answerWith { _, _ -> PodTokenAuthentication.Rejected(PodTokenRejection.invalidToken) }

  assertPodBearerChallenge(http.prepareGet(url(pod.name)).execute(), pod.name)
}
```

The block's requests reach the rejecting verifier; every other class still reaches the real one.
The setup holds these seams:

| In the setup | Observer | Seam | A test changes it with |
|---|---|---|---|
| `requestAuthenticator` | `PodRequestAuthenticatorObserver` | Turns a request into the caller's credentials. A test that answers here decides who is calling, and `requestVerifier` is not asked | `answerWith` |
| `requestVerifier` | `PodRequestVerifierObserver` | Decides who is calling | `answerWith` |
| `idServer` | `IdServerObserver` | A variant of the suite's `FakeOidcProvider` | its own settings |
| `findAdapter` | `FindAdapterObserver` | A `find` engine beside the SPARQL adapter; answers nothing. It runs on a thread of its own, and `FindService` re-binds the trace there | `answerWith`, `overReturnWith` for an engine that does not scope itself |
| `graphStores` | `PodGraphStoresObserver` | Where SPARQL reads reach a pod's store, as `SharedGraphStoreSparqlHttpTest` uses over one store holding two pods | `answerWith` |
| `asyncWork` | `AsyncWorkObserver` (`sempods-commons` test fixtures) | The tasks the block's requests run, such as each `find` adapter; read from `ran` and `scheduled` | `refuse`, as a full or stopping pool does; `hold`, then `advance` to run the scheduled tasks on a clock the test moves |
| `adminAuthorizer` | `AdminAuthorizerObserver` | The host admin authority, knowing the suite's credential | `answerWith`, `unconfigured` |
| `mediaStore` | `PodMediaStoreObserver` | Where uploaded bytes go | `afterPut` |
| `aiService` | `AiServiceObserver` | The AI provider behind the AI routes; refuses every call | `answerWith` |
| `removalSteps` | `ContextRemovalStepsObserver` | The effects of a context's removal, one per step. A hook that throws stops the removal before that step, as a crash there would; one that waits pauses it | `beforeStep` |

`AsyncWorkObserver` cannot proxy method calls, because a service takes its executors while it is
wired, outside any test's trace; it picks the test implementation for each task instead. A scheduled
task runs under a trace of its own. One the test holds runs under a trace that leads back to the
test's implementation, so what it schedules in turn is held too.

**A new seam brings its observer.** Where an integration test may need to change a seam, the seam
gets a test implementation that answers like the real one until a test changes it, and joins
`withSetup` as one more nested `observe`. Without it, a test has to stub the seam for every class
in the JVM, which the shared injector cannot isolate.

**A unit test uses the same test implementation.** It constructs it over the real one or a stand-in,
instead of writing a fake of its own, so a scripted answer or a clock is written once and serves
both kinds of test. `ContextRemovalResumptionTest` runs its retries on an `AsyncWorkTestImpl` that
holds them. A fake of its own stays where the test needs behaviour no test implementation has, such
as an adapter that says it scopes itself and does not.

**A stateless test implementation keeps nothing.** One that records, or that can serve as the
suite-wide default, takes `stateful`. Only a stateful instance, the one a test gets or constructs,
records, holds tasks or takes an answer. A stateless one passes everything to the real
implementation and refuses a change, so no test's answer reaches another and nothing grows over the
run (`FindAdapterTestImpl`, `AsyncWorkTestImpl`, `PodGraphStoresTestImpl`). One that exists only per
block and records nothing, such as `AdminAuthorizerTestImpl`, needs no flag.

`podAs` and `rdfAs` in the setup carry the block's trace, so their requests reach these test
implementations. Seeding (`SempodsTestPodAccess.podFor`, `seedEvent`) carries none: a fixture always
reaches the real seams, and a test that changed one is not refused while it seeds.

## Stubbing an external API

A test that needs an external HTTP API stubs it with a local server and passes the base URI into
the production client — which therefore takes its base URI as a constructor parameter with the real
host as the default. Nothing in the suite is allowed to reach the network or use a live credential.

**The stub belongs to the class, not to the suite.** A client module's test class extends
`MockPodTest` from the unpublished [`:test-support:mock-pod`](../test-support/mock-pod/) module,
which has that shape: a `ClientAndServer` started once in `@BeforeAll` on a freshly picked port,
`reset()` in `@BeforeEach`, stopped in `@AfterAll`, and a `client` built with
`SempodsOkHttp.install` and shut down after the class. That is the isolation —
one server per class, cleared between methods, which the class-level parallelism leaves intact
because methods within a class do not run side by side. A stub is *not* keyed on the trace the way
the test observer is, so sharing one between classes would need isolation you would have to build
yourself; owning one per class costs a port and needs nothing.

**A stub listens on `127.0.0.1`.** On macOS, a listener on the wildcard address can be handed a
port that another process already holds on `127.0.0.1` — Podman's `vfkit` and `gvproxy` are two
that do. The kernel sends connections to `127.0.0.1` to that process, so the test talks to it: a
MockServer expectation fails with someone else's `404 page not found`, or with
`SocketConnectionException: Channel handler removed` when the other side is not HTTP. A loopback
listener never gets a held port, and no later bind on `127.0.0.1` can take its own. The JDK's
`HttpServer` and `ServerSocket` take the address in their constructor
(`InetAddress.getLoopbackAddress()`). MockServer reads it from `mockserver.localBoundIP`, which the
root `build.gradle.kts` sets for every test JVM; `MockServerLoopbackTest` fails on macOS without it,
and `MockPodLoopbackTest` on any machine with an address beyond loopback.
One class is the exception: `SempodsForeignTargetGuardTest` has to answer at `[::1]` too, so its
server binds `::` and stays exposed to the shadowing above. `ClientAndServer`'s own client talks to
`127.0.0.1` only, which rules out a second server bound to `::1`.

**Watch for a cache in front of the stub.** A per-test stub is worthless behind a memo that
outlives the test: once any earlier test has looked a value up, the stub is never asked again, and
deleting the row behind it does not evict it. The symptom is the worst kind — **the test passes
alone and fails in a full run**, depending on execution order — and with classes running
concurrently that order is not even stable. If a stub appears to be ignored, look for a cache before
suspecting the stub. Where a facade caches like this and offers no eviction hook, assert against the
stub's known permanent values instead of a per-test scenario, or reach for `@ResourceLock` (see
below).

## Running in parallel

**Classes run side by side, the methods inside one class do not.** The unit of isolation is the
class: it owns any stub it starts, its pods carry names from `randomId()`, and the test observer
keys its state on a `ThreadLocal` trace. Methods within a class share all of that, which is what
`same_thread` preserves.

The three switches are in the root `build.gradle.kts`, in the `subprojects { tasks.test }` block —
this repository has no `buildSrc`, and that block already holds the shared test configuration.
Sizing is deliberately not set: JUnit's default is one worker per processor. Across modules,
`org.gradle.parallel` runs four `test` tasks at once (`org.gradle.workers.max`), each in one JVM.

**Each module's test task gets its own database and its own connector.** `MONGODB_DB_NAME` becomes
`test-<slot>-<module>`, for example `test-19000-sempods-server`, and the ports come from the same
slot, a base of 19000. Without that, any two modules' `test` tasks would share one database and the
port 8090. The development defaults are deliberately not in that range, so a locally running server
no longer collides with a test run — and the shared database stops accumulating: it had grown to 38k
pods, and the one test that walks every account row spent twelve of the suite's hundred-and-fifty
seconds reading other runs' leftovers.

**A second build on the same machine takes another slot.** `-PtestPortBase=<n>` sets it, for every
module at once:

<!-- doc-example: illustrative; the property is read in the root build.gradle.kts, subprojects { tasks.test } -->
```bash
./gradlew test -PtestPortBase=19100
```

That build writes to `test-19100-…` and listens from 19100 up, so it shares nothing with a build on
19000. Two builds on the same slot share both, and nothing stops them. The suites that open their
own database — `sempods-mcp`, `sempods-mcp-core`, `sempods-auth-core` — take a random name per
class and need no slot.

**No build drops its databases**, before or after a run. A failed run's rows stay for inspection.
Tests have to tolerate a non-empty store anyway, because their classes share it within one run. A
drop is also unsafe while another build might use the slot: it takes the indexes with the rows, and
that build's server creates them only at startup, so it goes on writing without them. Duplicate
client registrations then stop its next start at the unique `(registeredForPodId, fingerprint)`
index. The local MongoDB keeps its data on a tmpfs, so restarting the container empties every slot.
To empty one slot, run this once no build uses it:

<!-- doc-example: illustrative; checked by hand against the mongo service in deployments/test/compose.test.yaml -->
```bash
docker compose -f deployments/local/compose.yaml -f deployments/test/compose.test.yaml exec mongo \
  mongosh --quiet --eval 'db.adminCommand({listDatabases: 1, nameOnly: true}).databases
    .filter(d => d.name.startsWith("test-19100-")).forEach(d => db.getSiblingDB(d.name).dropDatabase())'
```

### When a test is not safe

In this order, and stop at the first that works:

1. **Give the shared thing a key nothing else holds** — a pod id, the trace, whatever the
   production code already scopes by, so the isolation survives a change of storage. Where the
   subject has no such scope, `SempodsIntegrationTest.ownStore` hands out an empty store for one
   test method. The only rung that costs no parallelism.
2. **`@ResourceLock("name")`** — the class serialises against other holders of that name and
   against nothing else. `@ResourceLock(Resources.SYSTEM_PROPERTIES)` for a class that mutates them.
3. **`@Isolated`** — the whole engine waits. Justify it in a comment.
4. **Opt the module out**, in its own build file, with the reason:
   `tasks.test { systemProperty("junit.jupiter.execution.parallel.enabled", "false") }`

**`@Execution(SAME_THREAD)` is not on that list**, and it is the one a reader reaches for. It puts
the annotated node on its *parent's* thread; it does not serialise the class against its siblings,
which keep running on the other workers. Against process-wide state it changes nothing — and the
methods it would pin are already on one thread. Use rung 2.

To force a failure out of hiding, run a module with methods concurrent too — harsher than the
committed configuration, which is the point:

<!-- doc-example: illustrative; the property is read in the root build.gradle.kts, subprojects { tasks.test } -->
```bash
./gradlew :sempods-server:test --rerun-tasks -PtestMethodsConcurrent
```

A project property, not `-Djunit.jupiter.…`: that would set it on the Gradle daemon, and the forked
test JVM would go on reading the value the build script hands it.

Console output is off by default (`showStandardStreams`); `-PtestStdout` brings it back for one
run. The trace id in `gradle/logback-test.xml`'s pattern is what makes an interleaved log readable.

**Each test task's JVM has its own temp directory.** `java.io.tmpdir` is the task's temporary
directory, such as `sempods-server/build/tmp/test`, so a second build on the same machine shares no
temp files with this one. `MediaSourceFetcherTest`, for example, counts the media buffers there
before and after its refusals. In a shared directory, a buffer from the other build can appear
between the two counts and fail the test.

Classes in one JVM still share that directory, and process-wide clocks can still couple tests;
inspect the local test setup before enabling more concurrency.

## Waiting, and the ten-second rule

Some assertions have to wait: indexing, task execution and pod writes are not synchronous. Those
waits go through Awaitility, and [`TestUtil.initializeAwaitilityDefaults`](../sempods-commons/src/testFixtures/kotlin/org/sempods/commons/tests/TestUtil.kt)
gives every one of them the same **10 s** ceiling.

**That ceiling does not get raised.** No integration test in this repository has a legitimate
reason to wait longer than ten seconds — the work behind these waits is milliseconds of indexing
or one queued task, and an order of magnitude of headroom is already generous. A test that needs
more is reporting something, and the something is almost never "the machine was slow":

- **A bug in the code under test.** The work never completes, or completes and is undone. A wait
  that always ends with the *same* empty result — rather than a partial one that grows — is the
  signature: nothing is converging, so no ceiling would have caught it.
- **A test that grew its own workload.** The classic is a query over everything a shared store
  holds, in a suite that keeps adding to it — a build's Mongo databases are
  [not emptied between runs](#running-in-parallel). Such a test passes on a
  fresh store, then slows with every run until it fails, and it fails for a reason that has nothing
  to do with what it claims to assert. Scope the query, or give the test its own data.
- **A wait on the wrong thing.** Waiting for a side effect to become visible when what you mean is
  "once this task has run" is a guess dressed as an assertion. It cannot be right for every
  machine, only large enough for the one it was tuned on.

**When it is the machine, the failures look different.** Requests time out in classes that share
nothing, in the same run, and MongoDB's log shows simple operations taking seconds. A container VM
short of memory does that: its memory pressure (`/proc/pressure/memory` inside the VM) stays high,
and a second build on the same machine tips it over. Fix the machine; the test stays as it is.

So `atMost(…)` with a bigger number is **not a fix and is not accepted as one**, whether it is
written into a single assertion or into the shared default. It converts a red build into a slow
green one and throws away the evidence. Diagnose it: what completed, what did not, and why. If the
cause is genuinely not yet known, say so and leave the test failing or record it — do not widen the
budget to make the symptom go away.

The one thing a longer ceiling is good for is *diagnosis* — locally, temporarily, to learn whether
the result eventually arrives at all. That answer belongs in the fix, not in the committed test.

## Reading the log of a CI failure

The application log of a failing CI run is **not** out of reach, which is worth stating because
assuming it was is what left one flaky wait unexplained for months. `showStandardStreams` only
governs what Gradle echoes to the console; the JUnit XML carries the suite's output either way, and
`.github/workflows/test.yml` uploads it as the `gradle-test-reports` artifact:

<!-- doc-example: illustrative; needs a CI run id, the artifact is uploaded by .github/workflows/test.yml -->
```bash
gh run view <run-id>
```

Take the artifact id from `gh api repos/{owner}/{repo}/actions/runs/<run-id>/artifacts`, fetch
its `/zip`, and read the `<system-out>` block of `TEST-<class>.xml`. Every line carries its thread
and trace id, so a background task's run is as readable there as it is locally — including an
exception thrown on a task pool thread, which no assertion ever sees.

## Conventions

- **Follow the shape your module already has** (§Composition). Where there is a base test class,
  extend it and do not build an injector by hand; where there is none — the hosted MCP suite —
  compose the fixtures the way the classes beside you do, and do not introduce a base class to
  make the module look like the other two.
- Name tests as sentences: ``fun `sync should work`()``. **ASCII only** — no em-dash, no umlaut,
  nothing outside 7-bit. A backticked name becomes a class file name (`Test$the name$1.class` for
  a lambda inside it), and a JVM whose `sun.jnu.encoding` is not UTF-8 cannot write that path:
  the compile fails with `InvalidPathException`, not the test. That encoding follows the OS locale
  and **cannot** be overridden — `-Dsun.jnu.encoding=UTF-8` is ignored on JDK 18 and later — so a
  build box or container with a `POSIX`/`C` locale has no way out but to edit the source. Use a
  comma or "and" where the prose wants a dash.
- JUnit Jupiter, `kotlin.test` assertions, MockK for unit-level mocking.
- A shared test utility is a class of its own, never a companion in a test class: that companion
  is a shared dependency in disguise. It goes in `testFixtures` when another module uses it, unless
  it would put a test library into a published contract: test fixtures are published, so such a
  utility gets an unpublished module under `test-support/`, like `MockPodTest`. One
  suite's own helper stays in `src/test`, bound in that suite's test module, like
  `SempodsTestFactory`.
- No test may depend on the network or on a live credential.

<!-- doc-examples: checked -->
