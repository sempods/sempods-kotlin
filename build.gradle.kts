import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.api.publish.maven.tasks.GenerateMavenPom
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.w3c.dom.Element
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
  // Version in `settings.gradle.kts`, which is where the dependency-analysis plugin needs to see
  // it. See the comment there.
  id("org.jetbrains.kotlin.jvm")
}

// The root project builds nothing, but `com.autonomousapps.dependency-analysis` resolves
// `kotlin-metadata-jvm` against it, and the repositories below are declared inside
// `subprojects { }` only.
repositories {
  mavenCentral()
}

// The version catalog, resolved once here: the generated `libs` accessor exists only in a build
// script's own scope, not on the `Project` receiver inside `subprojects { }`.
val catalog = extensions.getByType<VersionCatalogsExtension>().named("libs")

// The modules published to Maven Central, and what `sempods-bom` builds its constraints from.
// Listed rather than derived from `java-library`: a platform is configured before the modules it
// would inspect, so deriving it silently yields a short list.
val publishedModules = listOf(
  "sempods-commons",
  "sempods-commons-jaxrs",
  "sempods-commons-json",
  "sempods-commons-ktor",
  "sempods-commons-mongo",
  "sempods-commons-okhttp",
  "sempods-auth",
  "sempods-auth-core",
  "sempods-client",
  "sempods-client-media",
  "sempods-client-rdf4j",
  "sempods-context-management",
  "sempods-control-plane-client",
  "sempods-graph-store-sail-native",
  "sempods-mcp",
  "sempods-mcp-core",
  "sempods-media",
  "sempods-media-s3",
  "sempods-model",
  "sempods-pod-management",
  "sempods-pod-management-client",
  "sempods-server",
)
extra["publishedModules"] = publishedModules

// The Java release the published modules target, and so the JVM their consumers need. Set apart
// from the toolchain, so a newer toolchain does not raise it.
val publishedJavaRelease = 25

// The commit the container images are built from, for the OCI `revision` label — README §"The three
// services" says what it buys. `providers.exec` rather than a bare `ProcessBuilder`, so the value
// stays a build input rather than something read behind Gradle's back, and every failure answers
// `unknown` rather than breaking a build over something informational.
//
// **Two answers that would mislead, refused.** Git's parent-directory search hands a tree without
// its own `.git` the surrounding checkout's HEAD, so the toplevel is compared against this build's
// root first — a foreign commit on the label is worse than none. A dirty tree is marked for the
// same reason.
val gitRevision: String = run {
  // `null` is the command failing, `""` the command succeeding with nothing to say. Collapsing the
  // two would read a `status` that could not run as a clean tree, and publish a bare SHA for a
  // build whose cleanliness was never established.
  fun git(vararg args: String): String? = runCatching {
    val exec = providers.exec {
      commandLine("git", *args)
      isIgnoreExitValue = true
    }
    if (exec.result.get().exitValue != 0) null else exec.standardOutput.asText.get().trim()
  }.getOrNull()

  val toplevel = git("rev-parse", "--show-toplevel")?.ifEmpty { null } ?: return@run "unknown"
  if (File(toplevel).canonicalFile != rootDir.canonicalFile) return@run "unknown"

  val head = git("rev-parse", "--short", "HEAD")?.ifEmpty { null } ?: return@run "unknown"
  // `--untracked-files=all` because `status.showUntrackedFiles=no` in a developer's config makes
  // `--porcelain` answer empty for a tree that has new files in it, and a build reading that as
  // clean publishes a bare SHA for source that is not.
  val status = git("status", "--porcelain", "--untracked-files=all") ?: return@run "unknown"
  if (status.isEmpty()) head else "$head-dirty"
}
extra["gitRevision"] = gitRevision

// Only a revision naming one commit is worth a tag: `unknown` and `<sha>-dirty` each describe any
// number of builds. The label carries them either way, which is where they belong.
extra["revisionTags"] = if (gitRevision == "unknown" || gitRevision.endsWith("-dirty")) {
  emptySet<String>()
} else {
  setOf(gitRevision)
}

// A label nobody looks at can be dropped unnoticed, until a deployment asks what is running.
//
// Reflection because the jib plugin is applied in the three image projects and not here, so its
// types are off this script's classpath — and `apply false` at the root would put the plugin's
// version in a second place for one property read.
subprojects {
  plugins.withId("com.google.cloud.tools.jib") {
    // On the `Project` receiver, not inside `doLast` where it is the task's — the trap
    // `checkNoLoggingBinding` names above. Captured now, read later: `jib { }` has not run yet.
    val jib = extensions.findByName("jib")
      ?: throw GradleException("${project.path} applies the jib plugin but exposes no `jib` extension.")

    val checkImageMetadata = tasks.register("checkImageMetadata") {
      group = "verification"
      description = "Fails if a container image would ship without the OCI revision label."
      doLast {
        val container = jib.javaClass.getMethod("getContainer").invoke(jib)
        @Suppress("UNCHECKED_CAST")
        val labels = (container.javaClass.getMethod("getLabels").invoke(container)
          as org.gradle.api.provider.MapProperty<String, String>).get()
        val revision = labels["org.opencontainers.image.revision"]
        if (revision.isNullOrBlank()) {
          throw GradleException(
            "${project.path} publishes a container image without an " +
              "`org.opencontainers.image.revision` label, so a running container cannot say which " +
              "commit it is. See the root `build.gradle.kts` and README §\"The three services\".",
          )
        }
      }
    }
    tasks.matching { it.name == "check" }.configureEach { dependsOn(checkImageMetadata) }
  }
}

subprojects {

  // `sempods-bom` is a `java-platform`, and a platform is a POM and nothing else: it has no source
  // set, no classpath and no tests. Everything below this line configures a JVM module — the Kotlin
  // plugin, a toolchain, a test task — and `java-platform` refuses to coexist with the `java`
  // plugin those rest on, so applying any of it fails the build rather than being merely useless.
  if (name == "sempods-bom") return@subprojects

  // Only the Kotlin plugin: it applies `java` itself, which is what the `java-library` and
  // `java-test-fixtures` plugins in the module scripts build on. There are no Java sources —
  // `compileJava` exists but is always NO-SOURCE.
  apply {
    plugin("org.jetbrains.kotlin.jvm")
  }

  repositories {
    mavenCentral()
  }

  java {
    toolchain {
      languageVersion = JavaLanguageVersion.of(25)
    }
  }

  dependencies {
    // The logback binding, for tests only. Production code gets it from whichever artifact owns
    // the `main`; a test JVM has no such artifact, and without a binding every module would log
    // to slf4j's NOP and `logback-test.xml` would be inert. One place beats twelve.
    "testRuntimeOnly"(catalog.findBundle("loggingBinding").get())
  }

  // The other half of `LoggingAssertions`: a library must not carry the logback binding into a
  // consumer's runtime. `implementation` is transitive at runtime, so this is easy to reintroduce by
  // adding one bundle to one build file, and impossible to notice — the consumer just silently gets
  // logback. Applications are exempt: choosing a binding is exactly their job. See `docs/logging.md`.
  //
  // Out here on the `Project` receiver, not inside `doLast`: the receiver in there is the task,
  // whose `name` is in no module list, so the guard would skip every module and still report green.
  val mustCheckLoggingBinding = name in publishedModules

  val checkNoLoggingBinding = tasks.register("checkNoLoggingBinding") {
    group = "verification"
    description = "Fails if a library module carries the logback binding on its runtime classpath."
    // A module nobody publishes has no consumer to impose a binding on, and the `:consumer-probe`
    // modules inherit a service's anyway. `onlyIf` rather than a `return@doLast`, so an exempt
    // module reports `SKIPPED` instead of looking like one that ran and found nothing.
    onlyIf { mustCheckLoggingBinding && !it.project.plugins.hasPlugin("application") }
    doLast {
      // Not `?: return@doLast`: every published module applies the Kotlin plugin and so has this
      // configuration. Its absence is a build that changed shape, not a module to wave through.
      val runtimeClasspath = configurations.findByName("runtimeClasspath")
        ?: throw GradleException(
          "${project.path} is published but has no `runtimeClasspath` configuration, so " +
            "`checkNoLoggingBinding` cannot inspect it. See `docs/logging.md`.",
        )
      val offenders = runtimeClasspath.incoming.artifacts.artifacts
        .map { it.id.componentIdentifier.displayName }
        .filter { it.startsWith("ch.qos.logback:") }
        .distinct()
      if (offenders.isNotEmpty()) {
        throw GradleException(
          "${project.path} is a library and must declare `libs.bundles.logging` (the facade) " +
            "only, but its runtime classpath carries the binding: ${offenders.joinToString()}. " +
            "The binding belongs to `runtimeOnly(libs.bundles.loggingBinding)` in an artifact that " +
            "owns a `main`. See `docs/logging.md`.",
        )
      }
    }
  }
  tasks.matching { it.name == "check" }.configureEach { dependsOn(checkNoLoggingBinding) }

  // The Java client probes, configured here because this block applies the Kotlin plugin that gives
  // them a source set. What they check and why: `docs/concepts/modularity.md` §"Open-source
  // readiness".
  class JavaProbe(
    val probed: String,
    // What a consumer must not resolve. A key with a `:` is one artifact's coordinates, matched
    // exactly — `org.sempods:sempods-media` is not `sempods-media-s3` — and one without is a
    // group, matched with the groups under it.
    val forbidden: Map<String, String>,
    val allowed: Set<String> = emptySet(),
  )

  val javaProbes = mapOf(
    ":consumer-probe:client" to JavaProbe(
      probed = ":sempods-client",
      forbidden = mapOf(
        "org.eclipse.rdf4j" to "RDF4J",
        "org.apache.jena" to "Jena",
        "com.fasterxml.jackson" to "Jackson 2",
        "org.sempods:sempods-model" to "the legacy media and RDF DTOs",
      ),
      // Jackson 3's databind depends on the 2.x annotations, which kept their coordinates and carry
      // no mapper. Jackson 3 itself, `tools.jackson`, is the core's own.
      allowed = setOf("com.fasterxml.jackson.core:jackson-annotations"),
    ),
    ":consumer-probe:client-media" to JavaProbe(
      probed = ":sempods-client-media",
      forbidden = mapOf(
        "org.eclipse.rdf4j" to "RDF4J",
        "org.apache.jena" to "Jena",
        "com.fasterxml.jackson" to "Jackson 2",
        "org.sempods:sempods-model" to "the RDF DTOs",
      ),
      // As for the core probe: Jackson 3's databind depends on the 2.x annotations.
      allowed = setOf("com.fasterxml.jackson.core:jackson-annotations"),
    ),
    ":consumer-probe:client-rdf4j" to JavaProbe(
      probed = ":sempods-client-rdf4j",
      // RDF4J's JSON-LD codec brings Jackson 2's streaming core, and no mapper.
      forbidden = mapOf(
        "org.apache.jena" to "Jena",
        "com.fasterxml.jackson.core:jackson-databind" to "Jackson 2",
        "org.sempods:sempods-model" to "the legacy media and RDF DTOs",
      ),
    ),
    ":consumer-probe:control-plane" to JavaProbe(
      probed = ":sempods-control-plane-client",
      forbidden = mapOf(
        "org.eclipse.rdf4j" to "RDF4J",
        "org.apache.jena" to "Jena",
        "com.fasterxml.jackson" to "Jackson 2",
        "org.sempods:sempods-model" to "the RDF DTOs",
      ),
      // As for the core probe: Jackson 3's databind depends on the 2.x annotations.
      allowed = setOf("com.fasterxml.jackson.core:jackson-annotations"),
    ),
    ":consumer-probe:pod-management" to JavaProbe(
      probed = ":sempods-pod-management-client",
      forbidden = mapOf(
        "org.eclipse.rdf4j" to "RDF4J",
        "org.apache.jena" to "Jena",
        "com.fasterxml.jackson" to "Jackson 2",
        "org.sempods:sempods-model" to "the RDF DTOs",
      ),
      // As for the core probe: Jackson 3's databind depends on the 2.x annotations.
      allowed = setOf("com.fasterxml.jackson.core:jackson-annotations"),
    ),
    // The OpenTelemetry SDK and its OkHttp instrumentation are this probe's point, so it may resolve
    // them; what the core probe forbids, it forbids too.
    ":consumer-probe:opentelemetry" to JavaProbe(
      probed = ":sempods-client",
      forbidden = mapOf(
        "org.eclipse.rdf4j" to "RDF4J",
        "org.apache.jena" to "Jena",
        "com.fasterxml.jackson" to "Jackson 2",
        "org.sempods:sempods-model" to "the legacy media and RDF DTOs",
      ),
      allowed = setOf("com.fasterxml.jackson.core:jackson-annotations"),
    ),
  )

  javaProbes[path]?.let { probe ->

    // The suite's runtime graph is a consumer's, plus JUnit and the test logging binding.
    val testRuntimeClasspath = configurations.named("testRuntimeClasspath")

    // Compiled for the published release and run on that JVM, the one a consumer needs. The suite is
    // handed the release, so the number has one owner.
    tasks.withType<JavaCompile>().configureEach { options.release = publishedJavaRelease }
    tasks.withType<Test>().configureEach {
      javaLauncher = javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(publishedJavaRelease) }
      systemProperty("sempods.probe.javaRelease", publishedJavaRelease)
    }

    val checkNoForbiddenDependencies = tasks.register("checkNoForbiddenDependencies") {
      group = "verification"
      description = "Fails if a consumer of ${probe.probed} would resolve ${probe.forbidden.values.distinct().joinToString()}."
      doLast {
        // Every component by its coordinates, projects included: `sempods-model` arrives here as one.
        val offenders = testRuntimeClasspath.get().incoming.resolutionResult.allComponents
          .mapNotNull { it.moduleVersion }
          .map { "${it.group}:${it.name}" }
          .filter { coordinates ->
            coordinates !in probe.allowed &&
              probe.forbidden.keys.any { if (":" in it) coordinates == it else coordinates.startsWith("$it.") || coordinates.startsWith("$it:") }
          }
          .distinct().sorted()

        if (offenders.isNotEmpty()) {
          throw GradleException(
            "A consumer of ${probe.probed} would resolve ${offenders.joinToString()}. What it may take with it: " +
              "`sempods-client/docs/client.md` §\"Consumable as an artifact\".",
          )
        }
      }
    }

    // On `test`, which is what a developer runs on every change and what `test.yml` runs.
    tasks.named("test") { dependsOn(checkNoForbiddenDependencies) }
  }

  // What a module promises a Java consumer — no value class, `suspend` function or Kotlin function
  // type on its surface, and no library it hides. The rule and its reasons:
  // `docs/concepts/modularity.md` §"Open-source readiness".
  //
  // It reads the compiled classes with `javap`: a Kotlin type can reach a signature the source never
  // names, and `javap` ships with the JDK the build already requires.
  //
  // `-protected`, not `-public`: a published `open` class hands its protected members to a subclass
  // in the consumer's own project, and `BaseEndpoint` is exactly that class. What such a subclass
  // inherits is as much the module's Java surface as what an instance can be called with.
  //
  // One owner, because `checkSignatureScanReadsProtected` runs `javap` with this same value and
  // fails when the answer holds no protected member. No published module breaks the rule on one
  // today, so narrowing this back to `-public` would leave every module green.
  val signatureScanScope = "-protected"
  //
  // Which libraries a module hides is the half that has to be said per module, and it is this map.
  // The three Java-callability rules need no input at all and hold for every published module, so
  // the check is registered from `publishedModules` rather than from here.
  val forbiddenLibraries = mapOf(
    // OkHttp is on the core's surface on purpose, so it is not listed.
    "sempods-client" to mapOf(
      "com.fasterxml.jackson." to "a JSON library",
      "tools.jackson." to "a JSON library",
      "com.nimbusds." to "the OAuth library",
      "net.minidev." to "the OAuth library's JSON library",
      "org.eclipse.rdf4j." to "an RDF library",
      "org.apache.jena." to "an RDF library",
    ),
    // Its surface is the core's and the media contract's; a JSON library is how it reads the route's
    // answer, and no RDF library is involved at all.
    "sempods-client-media" to mapOf(
      "com.fasterxml.jackson." to "a JSON library",
      "tools.jackson." to "a JSON library",
      "org.eclipse.rdf4j." to "an RDF library",
      "org.apache.jena." to "an RDF library",
    ),
    // Its surface is the core's alone; a JSON library is how it reads and writes the admin routes'
    // documents, and no RDF library is involved at all.
    "sempods-control-plane-client" to mapOf(
      "com.fasterxml.jackson." to "a JSON library",
      "tools.jackson." to "a JSON library",
      "org.eclipse.rdf4j." to "an RDF library",
      "org.apache.jena." to "an RDF library",
    ),
    // The same for the owner's grant routes.
    "sempods-pod-management-client" to mapOf(
      "com.fasterxml.jackson." to "a JSON library",
      "tools.jackson." to "a JSON library",
      "org.eclipse.rdf4j." to "an RDF library",
      "org.apache.jena." to "an RDF library",
    ),
    // RDF4J is this module's surface on purpose.
    "sempods-client-rdf4j" to mapOf(
      "com.fasterxml.jackson." to "a JSON library",
      "tools.jackson." to "a JSON library",
      "org.apache.jena." to "an RDF library",
    ),
  )

  // The published modules the callability rule does not fit, each with the reason it does not.
  // [#15](https://github.com/sempods/sempods-kotlin/issues/15) owns narrowing what can be narrowed.
  // An exempt module is scanned all the same and fails once it has stopped breaking the rule: a
  // reason nobody rechecks is how a list like this fills up with modules that would pass.
  val signatureRuleExemptions = mapOf(
    "sempods-auth" to "what it promises a Java embedder is the Guice module `:consumer-probe:auth` " +
      "installs, and `suspend` runs through the service's own surface",
    "sempods-mcp" to "the same, through `:consumer-probe:mcp`",
    "sempods-server" to "its seams take a Kotlin lambda — the graph store's SPARQL reads, the " +
      "media store's `iterate` — and every caller of them is Kotlin",
    "sempods-media-s3" to "it implements one of those seams",
    "sempods-graph-store-sail-native" to "it implements one of those seams",
    "sempods-commons" to "the helpers that scope work take a Kotlin lambda, `TraceContextHolder.with` " +
      "and `LoggingCtx.withLabels` among them",
    "sempods-auth-core" to "`OneTimeStore`, `RefreshTokenStore` and `BrowserSignIn` take a Kotlin lambda",
    "sempods-mcp-core" to "`PodToolPlan.Call` and `ReauthorizeChallengeStore` take a Kotlin lambda",
    "sempods-commons-ktor" to "its surface is a `kotlin.coroutines.CoroutineContext.Element`, whose " +
      "inherited `fold` is a Kotlin function type, and `BackgroundScope`, which takes `suspend` blocks",
  )

  if (name in publishedModules) {
    val libraries = forbiddenLibraries[name].orEmpty()
    val exemption = signatureRuleExemptions[name]
    val classesDir = layout.buildDirectory.dir("classes/kotlin/main")
    val javapLauncher = javaToolchains.launcherFor(java.toolchain)
    val modulePath = project.path

    val checkPublishedSignatures = tasks.register("checkPublishedSignatures") {
      group = "verification"
      description = when {
        exemption != null -> "Fails if $modulePath no longer needs its exemption from the Java-callability rule."
        libraries.isEmpty() -> "Fails if $modulePath publishes a surface Java cannot call."
        else -> "Fails if $modulePath publishes a surface Java cannot call, or names a library it hides."
      }
      dependsOn(tasks.named("classes"))
      inputs.dir(classesDir)
      doLast {
        val root = classesDir.get().asFile
        val classes = root.walkTopDown()
          .filter { it.extension == "class" }
          .map { it.relativeTo(root).path.removeSuffix(".class").replace(File.separatorChar, '.') }
          .sorted().toList()
        if (classes.isEmpty()) throw GradleException("$modulePath compiled to no classes to inspect.")

        val javap = javapLauncher.get().metadata.installationPath.file("bin/javap").asFile
        val output = providers.exec {
          commandLine(listOf(javap.absolutePath, signatureScanScope, "-classpath", root.absolutePath) + classes)
        }.standardOutput.asText.get()

        // A member name carrying `$` is one Kotlin mangled, or an accessor the compiler generated:
        // the module's own plumbing, and this check is about the surface someone writes against on
        // purpose. A consumer can still reach it — `internal` is public in bytecode and `$` is an
        // ordinary Java identifier character. `@JvmSynthetic` is what puts a member out of Java's
        // reach (`docs/concepts/modularity.md` §"Open-source readiness"). A `-` is the opposite —
        // Kotlin mangles that way for a value class, and the member was meant to be public.
        val offences = mutableListOf<String>()
        var inPublicClass = false
        output.lineSequence().map { it.trimEnd() }.forEach { line ->
          val trimmed = line.trim()
          val isDeclaration = !line.startsWith(" ") && trimmed.isNotEmpty() &&
            !trimmed.startsWith("Compiled from") && trimmed != "}"
          if (isDeclaration) inPublicClass = trimmed.startsWith("public ")
          if (trimmed == "}") inPublicClass = false
          val member = trimmed.substringBefore("(")
          // A mangled member's simple name carries a `$`. So do a nested type in a signature and a
          // nested class's constructor, which is named by its qualified type; neither is skipped.
          val name = member.substringAfterLast(' ')
          if (!inPublicClass || trimmed.isEmpty() || ('$' in name && '.' !in name)) return@forEach

          if (member.contains("-")) {
            offences += "$trimmed — a value class, which mangles the method name out of Java's reach"
          }
          if (trimmed.contains("kotlin.coroutines.Continuation")) {
            offences += "$trimmed — a suspend function"
          }
          if (trimmed.contains("kotlin.jvm.functions.Function")) {
            offences += "$trimmed — a Kotlin function type, which cannot declare a checked exception"
          }
          libraries.forEach { (prefix, what) ->
            if (trimmed.contains(prefix)) offences += "$trimmed — $what, which this module hides"
          }
        }

        if (exemption != null) {
          if (offences.isEmpty()) {
            throw GradleException(
              "$modulePath is exempt from the Java-callability rule because $exemption, and now " +
                "publishes nothing that breaks it. Drop its `signatureRuleExemptions` entry in the " +
                "root build.",
            )
          }
          return@doLast
        }

        if (offences.isNotEmpty()) {
          throw GradleException(
            "$modulePath publishes a surface a Java consumer cannot use as it stands:\n  " +
              offences.distinct().sorted().joinToString("\n  ") +
              "\nA callback belongs in a `fun interface` that can declare `IOException`; a value " +
              "class, a `suspend` function and a hidden library belong behind the boundary.",
          )
        }
      }
    }
    tasks.matching { it.name == "check" }.configureEach { dependsOn(checkPublishedSignatures) }

    // `BaseEndpoint` is the published `open` class a consumer subclasses, so its protected members
    // are the surface the scan above has to reach. Asserted through the scan's own window rather
    // than by reading the option, so the check fails for the reason a reader would want: the
    // members stopped being listed.
    if (name == "sempods-commons-jaxrs") {
      val checkSignatureScanReadsProtected = tasks.register("checkSignatureScanReadsProtected") {
        group = "verification"
        description = "Fails if the signature scan has stopped reading the members a subclass inherits."
        dependsOn(tasks.named("classes"))
        inputs.dir(classesDir)
        doLast {
          val javap = javapLauncher.get().metadata.installationPath.file("bin/javap").asFile
          val listed = providers.exec {
            commandLine(
              javap.absolutePath, signatureScanScope, "-classpath", classesDir.get().asFile.absolutePath,
              "org.sempods.commons.jaxrs.BaseEndpoint",
            )
          }.standardOutput.asText.get()

          if (listed.lineSequence().none { it.trim().startsWith("protected ") }) {
            throw GradleException(
              "`javap $signatureScanScope` lists no protected member of BaseEndpoint, so " +
                "`checkPublishedSignatures` is not reading what a subclass in a consumer's own " +
                "project inherits. Either `signatureScanScope` narrowed, or that class has no " +
                "protected member left and this guard needs a different one.",
            )
          }
        }
      }
      // On `checkPublishedSignatures` rather than on `check`: it guards that task, and the CI job
      // names its tasks one by one rather than running `check`.
      checkPublishedSignatures.configure { dependsOn(checkSignatureScanReadsProtected) }
    }
  }

  tasks.withType<JavaExec>().configureEach {
    // kotlin-logging prints `kotlin-logging: initializing... active logger factory: …` to
    // stdout on first use unless this is off. It fires from a static initializer, before any
    // `main` body runs, so a system property set in code is always too late — it has to be a
    // JVM flag. Documented in `docs/logging.md`.
    systemProperty("kotlin-logging.logStartupMessage", "false")
  }

  // Every test task: `test`, and `:sempods-server`'s `testCore`.
  tasks.withType<Test>().configureEach {
    useJUnitPlatform()

    // One fork per module, deliberately, and `forkEvery` stays unset for the same reason. Each
    // module's suite shares one lazily built injector and one Jetty server
    // (`SempodsIntegrationTest.sempodsInjector` and its siblings), so a second fork would pay for a
    // second boot and then collide with the first on the connector. Concurrency inside a module
    // comes from JUnit, across modules from `org.gradle.parallel`.
    maxParallelForks = 1

    // The test JVM's heap, not the daemon's. Gradle defaults to 512m, which is not much for a JVM
    // running Jetty, an RDF4J store, a Mongo driver pool and up to four Netty mock servers.
    maxHeapSize = "2g"

    // The task's own temporary directory as the JVM's `java.io.tmpdir`. Why: `docs/testing.md`
    // §"Running in parallel". Through a provider, because reading `temporaryDir` creates the
    // directory: read at execution, it exists even after a `clean` in the same invocation.
    jvmArgumentProviders.add(CommandLineArgumentProvider { listOf("-Djava.io.tmpdir=${temporaryDir.absolutePath}") })

    testLogging {
      events("passed", "skipped", "failed")
      exceptionFormat = TestExceptionFormat.FULL
      // Off by default. A full run writes ~1,700 tests' worth of log through Gradle's output
      // machinery — 23 MB of console for one run — and once classes run concurrently the lines
      // interleave, so the volume buys nothing back. Failures stay readable through
      // `exceptionFormat = FULL`, and the trace id in `gradle/logback-test.xml`'s pattern is what
      // makes an interleaved log readable at all. `-PtestStdout` brings it back for one run.
      showStandardStreams = project.hasProperty("testStdout")
    }
    // Enable experimental ByteBuddy support for Java 25 (required for MockK)
    jvmArgs("-Dnet.bytebuddy.experimental=true")

    // Classes run side by side, the methods inside one class do not, and no worker count is set.
    // Why, and what to do when a test is not safe: `docs/testing.md` §"Running in parallel".
    systemProperty("junit.jupiter.execution.parallel.enabled", "true")
    systemProperty("junit.jupiter.execution.parallel.mode.classes.default", "concurrent")

    // A project property rather than a `-D`, which would land on the Gradle daemon while the forked
    // test JVM reads this map.
    systemProperty(
      "junit.jupiter.execution.parallel.mode.default",
      if (project.hasProperty("testMethodsConcurrent")) "concurrent" else "same_thread",
    )

    // One logging configuration for every test JVM — see `gradle/logback-test.xml` for why it is
    // one file and not a `logback-test.xml` per module. Without it the suites run on Logback's
    // DEBUG fallback.
    systemProperty("kotlin-logging.logStartupMessage", "false")
    systemProperty(
      "logback.configurationFile",
      rootProject.layout.projectDirectory.file("gradle/logback-test.xml").asFile.absolutePath,
    )

    // A MockServer listens on 127.0.0.1 unless its test configures another address. Why one on the
    // wildcard address can answer for someone else, and the one test that needs it anyway:
    // `docs/testing.md` §"Stubbing an external API".
    systemProperty("mockserver.localBoundIP", "127.0.0.1")

    // Shared infrastructure, one namespace per module and per build.
    //
    // Every suite reaches the same MongoDB on 27018 and the same connector ports, because
    // `SempodsModule.config` and friends all fall back to the same development defaults. Serially
    // that only cost accumulated garbage: a shared database keeps every previous run's rows, and a
    // suite that walks a collection then spends its time reading other runs' leftovers.
    // Concurrently it would also be wrong — two module suites would race for database and port.
    //
    // `-PtestPortBase=` is the build's slot on the machine: it names the databases and moves the
    // ports, so two builds on different slots share neither. The rule, and why no build drops its
    // databases: `docs/testing.md` §"Running in parallel".
    val testPortBase = (findProperty("testPortBase") as String?)?.toInt() ?: 19000

    // `test-19000-sempods-server`, `test-19000-sempods-server-testCore`. The slot comes first, so
    // one build's databases sort together.
    //
    // `environment(..)` rather than `systemProperty(..)`: `Env.get` resolves the environment
    // before system properties, so a suite that mutates properties (`EnvTest`,
    // `SempodsMediaModuleTest`) cannot shadow these.
    environment(
      "MONGODB_DB_NAME",
      "test-$testPortBase-" + project.path.removePrefix(":").replace(':', '-') +
        if (name == "test") "" else "-$name",
    )

    // Connector ports, one range per module. Fixed rather than picked from an ephemeral socket:
    // `SempodsModule.config` is a companion `by lazy` value read at class initialization, so the
    // port has to exist before any of our code runs. A deterministic value also keeps a failure
    // reproducible.
    //
    // 8090 — the development default — is deliberately not in the table: a locally running dev
    // server does not collide with a test run.
    when (project.path) {
      ":sempods-server" -> {
        // `testCore` is a JVM of its own beside `test`, so a port of its own.
        environment("SEMPODS_HTTP_PORT", testPortBase + if (name == "testCore") 20 else 10)
        // The token endpoint's per-client budget, which defaults to off in development — and
        // `PodAuthEndpointRateLimitHttpTest` is the only thing that can show the limiter is
        // actually reached on a real connector rather than merely constructed. A small number,
        // and safe to be one: the bucket is keyed by the caller's `X-Forwarded-For`, and every
        // test that sends the header sends a fresh address, so nothing else has a bucket to exhaust.
        environment("SEMPODS_TOKEN_RATE_LIMIT_PER_MINUTE", 5)
        // Both halves, because the production defaults differ: the burst there is sized for a
        // provisioning sweep, and inheriting it here would mean 300 requests per case.
        environment("SEMPODS_TOKEN_RATE_LIMIT_BURST", 5)
        // The address tier sits in front of that one, so it has to stay out of its way here: each
        // case brings a fresh address and makes a handful of requests on it. Its own behaviour is
        // `PodTokenRateLimiterTest`'s subject, where the budget is stated per case.
        environment("SEMPODS_TOKEN_RATE_LIMIT_ADDRESS_PER_MINUTE", 60)
        environment("SEMPODS_TOKEN_RATE_LIMIT_ADDRESS_BURST", 60)
        // The registration budgets, for `PodAuthEndpointRegisterRateLimitHttpTest`. The address
        // tiers follow the rule above. The service tier is keyed by pod rather than address, so
        // every service registration case meets it; each creates its own pod and stays within 3
        // there unless it is testing the budget.
        environment("SEMPODS_REGISTER_RATE_LIMIT_PUBLIC_PER_MINUTE", 5)
        environment("SEMPODS_REGISTER_RATE_LIMIT_PUBLIC_BURST", 5)
        environment("SEMPODS_REGISTER_RATE_LIMIT_PROTECTED_PER_MINUTE", 5)
        environment("SEMPODS_REGISTER_RATE_LIMIT_PROTECTED_BURST", 5)
        environment("SEMPODS_REGISTER_RATE_LIMIT_SERVICE_PER_MINUTE", 3)
        environment("SEMPODS_REGISTER_RATE_LIMIT_SERVICE_BURST", 3)
        // Off the default of 96, so the consent dialog test can tell a configured number from one
        // written into the template. 30 is not whole days, which the dialog then has to say in hours.
        environment("SEMPODS_SESSION_CONNECTION_IDLE_HOURS", 30)
      }
      // The end-to-end suite starts a pod server composed with the NativeStore backend.
      ":sempods-graph-store-sail-native" -> environment("SEMPODS_HTTP_PORT", testPortBase + 30)
    }
  }

  // The published release for the artifacts, and for the mock pod, which their tests compile for that
  // release and resolve. Raising it breaks every consumer still on the old one. Both halves, because
  // Gradle fails a Kotlin target that disagrees with `compileJava`'s.
  if (name in publishedModules || path == ":test-support:mock-pod") {
    tasks.withType<JavaCompile>().configureEach { options.release = publishedJavaRelease }
    tasks.withType<KotlinCompile>().configureEach {
      compilerOptions {
        jvmTarget = JvmTarget.fromTarget("$publishedJavaRelease")

        // `jvmTarget` sets the class-file version but not which JDK classes are visible. On a
        // toolchain of the same release this changes nothing; on a newer one, a call to a method the
        // release lacks would compile here and die with `NoSuchMethodError` at the consumer.
        freeCompilerArgs.add("-Xjdk-release=$publishedJavaRelease")
      }
    }
  }

  if (name !in publishedModules) return@subprojects

  apply(plugin = "maven-publish")

  // Central requires both. Kotlin has no javadoc, so that jar is empty; it must merely exist.
  extensions.configure<JavaPluginExtension> {
    withSourcesJar()
    withJavadocJar()
  }

  // What this repository calls a test library, for the check further down. `libs.bundles.test` is
  // the stack every Kotlin suite takes; the libraries beside it are the ones only some source sets
  // declare, so naming the bundle alone would leave them unwatched.
  //
  // The logback binding is deliberately not here. It is the one thing on this list a *published*
  // module may legitimately declare — `sempods-auth` and `sempods-mcp` own a `main` and choose
  // one — and `checkNoLoggingBinding` above already asks that question with the exemption that
  // makes it answerable. A binding arriving through the fixtures instead is removed by the
  // `pom.withXml` block below like anything else the fixtures bring alone.
  val testLibraries = (
    catalog.findBundle("test").get().get() +
      listOf("awaitility", "mockServer", "junitJupiterApi", "junitJupiterParams", "junitPlatformLauncher")
        .map { catalog.findLibrary(it).get().get() }
    )
    .map { "${it.module.group}:${it.module.name}" }
    .toSet()

  // What a configuration *declares*, transitively through the ones it extends, by coordinates.
  // `apiElements` and `runtimeElements` are the two Gradle maps onto a POM scope, so asking them
  // is asking the same question `maven-publish` asks — including whatever the Kotlin plugin adds
  // on its own, which naming `api` and `implementation` by hand would miss.
  fun declaredIn(vararg configurationNames: String) = configurationNames
    .mapNotNull { configurations.findByName(it) }
    .flatMap { it.allDependencies }
    .map { "${it.group}:${it.name}" }
    .toSet()

  // The `<dependency>` entries of a generated POM, as `groupId:artifactId` and `<scope>`. The file is
  // generated, so its shape is fixed and a reader beats a parser here.
  fun pomDependencies(pom: File): List<Pair<String, String?>> =
    Regex("<dependency>(.*?)</dependency>", RegexOption.DOT_MATCHES_ALL).findAll(pom.readText())
      .map { dependency ->
        val block = dependency.groupValues[1]
        fun tag(name: String) = Regex("<$name>(.*?)</$name>").find(block)?.groupValues?.get(1)
        "${tag("groupId")}:${tag("artifactId")}" to tag("scope")
      }
      .toList()

  extensions.configure<PublishingExtension> {
    publications {
      // This also carries the test-fixtures variant where `java-test-fixtures` is applied, so a
      // consumer can ask for `testFixtures("org.sempods:sempods-server")`. The fixtures *jar*
      // travels in Gradle module metadata, and a plain Maven consumer never resolves it.
      //
      // Its *dependencies* are a different matter, and the trap this repository fell into: a POM
      // has one flat dependency list and no notion of a variant, so `maven-publish` folds every
      // variant of the component into it and a `testFixturesImplementation` reads as a `runtime`
      // dependency of the module itself. `org.sempods:sempods-server` handed every plain Maven
      // consumer JUnit, kotlin-test and MockK that way, and `org.sempods:commons` did the same.
      create<MavenPublication>("maven") {
        from(components["java"])

        // So they come back out here, at the one place that is only the POM.
        //
        // What goes is what the fixtures bring and the module itself does not — a rule about where
        // a dependency comes from rather than a list of libraries, so a library moving in or out
        // of `libs.bundles.test` cannot quietly widen the hole again. `sempods-commons` is why that
        // matters: its `TestUtil` takes Awaitility, which is no longer in the bundle.
        //
        // The alternative — declaring the test libraries `testFixturesCompileOnly` in the module
        // files — is the wrong half of the problem: it also takes them out of
        // `testFixturesRuntimeElements`, and the fixtures genuinely need them there.
        // `PodMediaStoreConformanceTest` calls `kotlin.test` assertions from its own bytecode in
        // the test JVM of whoever extends it, so an implementer of the media seam resolving
        // `testFixtures("org.sempods:sempods-server")` would get a `NoClassDefFoundError` the
        // first time the suite ran. Gradle module metadata is where that consumer resolves from,
        // and it stays whole; only the POM loses them.
        //
        // Computed inside `withXml` rather than captured above: this block is configured while the
        // root project is evaluated, which is before the module's own build file has declared
        // anything at all.
        //
        // `asElement()` rather than `asNode()`: the DOM is the same tree either way, and `Node`'s
        // name is a `QName` here, which reads worse than it works.
        pom.withXml {
          val fixtureOnly =
            declaredIn("testFixturesApiElements", "testFixturesRuntimeElements") -
              declaredIn("apiElements", "runtimeElements")
          val dependencies = asElement().getElementsByTagName("dependency")
          (0 until dependencies.length)
            .map { dependencies.item(it) as Element }
            .filter { dependency ->
              fun tag(name: String) =
                dependency.getElementsByTagName(name).item(0)?.textContent
              "${tag("groupId")}:${tag("artifactId")}" in fixtureOnly
            }
            // After the walk, not during it: `getElementsByTagName` hands back a live `NodeList`.
            .forEach { it.parentNode.removeChild(it) }
        }
      }
    }
  }

  // The published POM is the one artifact nothing in this build reads, so a mistake in it survives
  // a green run and surfaces at a consumer. This reads the file the block above wrote and asks the
  // question that has actually gone wrong here: does a module hand a test library to whoever
  // depends on it? Independent of the removal rather than a restatement of it — drop the
  // `pom.withXml` and this goes red.

  val generatePom = tasks.named<GenerateMavenPom>("generatePomFileForMavenPublication")

  val checkNoTestLibrariesInPom = tasks.register("checkNoTestLibrariesInPom") {
    group = "verification"
    description = "Fails if the published POM puts a test library on a consumer's classpath."
    // Explicitly: the provider below is read in `doLast` rather than declared as a task input, so
    // it carries no dependency of its own and the file would simply not be there.
    dependsOn(generatePom)
    val pomFile = generatePom.map { it.destination }
    // `project.path`, not `path`: the receiver in here is the task, whose path would name this
    // check rather than the module whose POM is wrong.
    val modulePath = project.path
    doLast {
      val offenders = pomDependencies(pomFile.get())
        .filter { (coordinates, _) -> coordinates in testLibraries }
        // No `<scope>` means `compile`, which is Maven's default and the worse of the two.
        .map { (coordinates, scope) -> "$coordinates (${scope ?: "compile"})" }

      if (offenders.isNotEmpty()) {
        throw GradleException(
          "$modulePath publishes a POM that puts test libraries on a consumer's classpath: " +
            offenders.joinToString() + ". They reach it through the test-fixtures variant, which " +
            "`from(components[\"java\"])` folds into the POM's single dependency list. The " +
            "`pom.withXml` block in the root build file is what takes back out whatever the " +
            "fixtures bring and the module itself does not — check that it is still there, and " +
            "that this library really is one the module does not declare on its own.",
        )
      }
    }
  }
  tasks.matching { it.name == "check" }.configureEach { dependsOn(checkNoTestLibrariesInPom) }

  // The same file, read for the opposite mistake.
  //
  // `checkNoTestLibrariesInPom` above asks whether the `pom.withXml` block took out too little.
  // This asks whether it took out too much, and nothing else in the build can: `buildHealth`
  // analyses Gradle configurations and runs before a POM exists, the test suite never reads one,
  // and every module's own compile classpath is whole whatever the POM says. Break the block's
  // subtraction and a module publishes a POM naming none of its dependencies — green here, and a
  // `NoClassDefFoundError` the first time a Maven consumer runs it.
  //
  // A Maven consumer resolves from this file alone. A Gradle consumer reads the module metadata
  // instead, which `maven-publish` writes from the same variants and never post-processes — so the
  // POM is the only half of a publication that can be wrong on its own.
  val checkNoMissingPomDependencies = tasks.register("checkNoMissingPomDependencies") {
    group = "verification"
    description = "Fails if the published POM omits a dependency the module declares for consumers."
    dependsOn(generatePom)
    val pomFile = generatePom.map { it.destination }
    val modulePath = project.path
    doLast {
      // `apiElements` and `runtimeElements` are the two Gradle maps onto a POM scope, so this is
      // the same question `maven-publish` answered when it wrote the file — asked again afterwards.
      // A Kotlin Multiplatform library is declared by its umbrella coordinate and published as the
      // platform one — `com.squareup.okhttp3:okhttp` is written into the POM as `okhttp-jvm`.
      // Comparing the spellings literally would report that as a missing dependency on every run.
      fun platformNeutral(coordinates: String) = coordinates.removeSuffix("-jvm")

      val expected = declaredIn("apiElements", "runtimeElements").map(::platformNeutral).toSet()
      val published = pomDependencies(pomFile.get()).map { platformNeutral(it.first) }.toSet()

      val missing = (expected - published).sorted()
      if (missing.isNotEmpty()) {
        throw GradleException(
          "$modulePath declares ${missing.joinToString()} for its consumers, and its published POM " +
            "names none of them. A Maven consumer resolves from that file alone, so what is missing " +
            "there is missing from their classpath. The `pom.withXml` block in the root build file " +
            "removes what the test fixtures bring and the module itself does not — check that its " +
            "subtraction is still a subtraction.",
        )
      }
    }
  }
  tasks.matching { it.name == "check" }.configureEach { dependsOn(checkNoMissingPomDependencies) }
}

// Central rejects a POM missing any of this. `allprojects`, because `sempods-bom` returns early
// above and still needs it.
allprojects {
  plugins.withId("maven-publish") {

    // Only when there is a key: Central requires a `.asc` on a *release* and validates nothing
    // about a snapshot, so requiring one would break `publishToMavenLocal` and CI snapshots.
    // From the environment, because a CI runner has no keyring.
    // Blank is absent. `isPresent` is true for a set-but-empty variable, and an empty string is
    // not a key. The way it goes wrong is quiet: `gpg --armor --export-secret-keys <selector>`
    // warns "nothing exported" and exits 0 when it matches nothing — a fingerprint's leading
    // characters do not select a key, only its trailing ones do — so `export SIGNING_KEY="$(…)"`
    // succeeds carrying nothing, and every `sign…Publication` task then fails inside
    // `useInMemoryPgpKeys("")` naming neither the variable nor the reason. Filtered, an empty
    // export behaves like an unset one: signing is skipped, and `checkCentralBundle` stays the
    // thing that refuses to ship an unsigned release.
    val signingKey = providers.environmentVariable("SIGNING_KEY")
      .map { it.trim() }.filter { it.isNotEmpty() }
      .orElse(providers.gradleProperty("signingKey").map { it.trim() }.filter { it.isNotEmpty() })
    val signingPassword = providers.environmentVariable("SIGNING_PASSWORD")
      .orElse(providers.gradleProperty("signingPassword"))

    if (signingKey.isPresent) {
      apply(plugin = "signing")
      extensions.configure<SigningExtension> {
        // Empty string, not null, for a key with no passphrase: a null password leaves Gradle
        // with no signatory, surfacing later as "No configured signatory".
        useInMemoryPgpKeys(signingKey.get(), signingPassword.getOrElse(""))
        sign(extensions.getByType<PublishingExtension>().publications)
      }
    }

    extensions.configure<PublishingExtension> {

      // Snapshots only; a release goes through the Portal's own upload (see `RELEASING.md`).
      // `credentials(PasswordCredentials::class)` lets Gradle derive
      // `centralSnapshotsUsername`/`centralSnapshotsPassword` from the repository name and ask
      // for them only when publishing here — so no credential is named in this file.
      repositories {
        maven {
          name = "centralSnapshots"
          url = uri("https://central.sonatype.com/repository/maven-snapshots/")
          credentials(PasswordCredentials::class)
        }

        // Where a *release* is staged. The Central Portal takes a release as a zip in Maven
        // repository layout rather than over the wire, so a release is published into a directory
        // first and uploaded as one file — see the `centralBundle` task below and `RELEASING.md`.
        //
        // A directory under the root build dir, shared by every module, because the layout Central
        // wants is one repository containing all of them and not a zip per module.
        maven {
          name = "centralBundle"
          url = rootProject.layout.buildDirectory.dir("central-bundle").get().asFile.toURI()
        }
      }

      publications.withType<MavenPublication>().configureEach {
        pom {
          name.set(project.name)
          // Lazily: a module sets `description` in its own build file, which is evaluated after
          // this callback has run.
          description.set(
            provider { project.description ?: "The ${project.name} module of sempods." },
          )
          url.set("https://github.com/sempods/sempods-kotlin")
          licenses {
            license {
              name.set("The Apache License, Version 2.0")
              url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
            }
          }
          // Central asks for an organisation and a contact. The project's, not a personal one.
          developers {
            developer {
              id.set("haed")
              name.set("Danilo Stein")
              url.set("https://github.com/haed")
              email.set("hello@sempods.org")
              organization.set("sempods")
              organizationUrl.set("https://sempods.org")
            }
          }
          scm {
            url.set("https://github.com/sempods/sempods-kotlin")
            connection.set("scm:git:https://github.com/sempods/sempods-kotlin.git")
            developerConnection.set("scm:git:ssh://git@github.com/sempods/sempods-kotlin.git")
          }
        }
      }
    }
  }
}

// The release bundle. The Portal accepts a zip in Maven repository layout, which `maven-publish`
// already writes into `centralBundle`, so this is that directory zipped plus one `curl` — see
// `RELEASING.md`. Sonatype publishes no official Gradle plugin.

val centralBundleDir = layout.buildDirectory.dir("central-bundle")

// Nothing else cleans the directory, so a second release would ship the previous version's files
// beside the new ones — and Central accepts that, a bundle being allowed many components.
val clearCentralBundle = tasks.register<Delete>("clearCentralBundle") {
  delete(centralBundleDir)
}

// Every task that writes here, not just the aggregate: `publishAllPublicationsTo…` *depends on*
// the per-publication writers, so ordering the delete against it leaves them free to start
// whenever — and with `org.gradle.parallel` they did, mid-delete.
allprojects {
  tasks.matching { it.name.endsWith("ToCentralBundleRepository") }
    .configureEach { dependsOn(clearCentralBundle) }
}

// Central validates after the upload, which is a slow way to learn that one sources jar went
// unsigned — and it rejects the deployment whole. Same questions, asked locally first, plus one
// Central cannot ask: whether a module is missing altogether.
//
// A function of its inputs rather than the body of the task, so `checkCentralBundleGuard` can put
// it to staged trees of its own.
class CentralBundleCheck(val modules: Int, val artifacts: Int, val problems: List<String>)

fun inspectCentralBundle(root: File, version: String, groupPath: String, expected: Collection<String>): CentralBundleCheck {
  val problems = mutableListOf<String>()

  // Central rejects the version outright, and a snapshot bundle means step one was skipped.
  if (version.endsWith("-SNAPSHOT")) {
    problems += "the version is $version — a release bundle cannot be built from a snapshot"
  }

  val artifacts = root.walkTopDown()
    .filter { it.isFile && (it.extension == "jar" || it.extension == "pom" || it.extension == "module") }
    .toList()

  if (artifacts.isEmpty()) problems += "the bundle contains no artifacts at all"

  // The platform constrains every expected name, so one missing here would be pinned by
  // `sempods-bom` and yet not resolve from Central — which sees only the zip and publishes it
  // without complaint. Counted from artifacts of this version, not from directories: a module
  // directory holding nothing, or only an earlier release, is still a missing module.
  val groupDir = File(root, groupPath)
  val staged = artifacts
    .filter { it.parentFile.name == version && it.parentFile.parentFile.parentFile == groupDir }
    .map { it.parentFile.parentFile.name }
    .toSet()
  (expected - staged).sorted().forEach {
    problems += "$it is published but missing from the bundle"
  }

  // Per file, not per module: the one that goes missing is a single classifier.
  artifacts.forEach { artifact ->
    listOf("asc", "md5", "sha1").forEach { suffix ->
      val companion = File(artifact.parentFile, "${artifact.name}.$suffix")
      if (!companion.isFile) {
        problems += "${artifact.relativeTo(root)} has no .$suffix"
      }
    }
  }

  // A directory named for a version other than this one is last release's leftovers.
  val versions = artifacts.map { it.parentFile.name }.toSortedSet()
  (versions - version).forEach {
    problems += "the bundle also carries version $it — stale output from an earlier release"
  }

  return CentralBundleCheck(staged.size, artifacts.size, problems)
}

// The check is the last thing between a partial bundle and a release Central never replaces, and
// nothing else exercises it: it runs once per release, against whatever that release staged. This
// stages the cases it has to refuse and fails if one of them passes.
val checkCentralBundleGuard = tasks.register("checkCentralBundleGuard") {
  group = "verification"
  description = "Fails if `checkCentralBundle` has stopped refusing a bundle it must refuse."
  val scratch = layout.buildDirectory.dir("tmp/checkCentralBundleGuard")
  doLast {
    val expected = listOf("alpha", "beta")

    // A tree in Maven repository layout under `org/example`, each file with its three companions.
    fun stage(name: String, files: Map<String, String>, companions: Boolean = true): File {
      val root = scratch.get().dir(name).asFile.apply { deleteRecursively() }
      files.forEach { (module, path) ->
        val file = File(root, "org/example/$module/$path").apply { parentFile.mkdirs(); writeText(path) }
        if (companions) listOf("asc", "md5", "sha1").forEach { File(file.parentFile, "${file.name}.$it").writeText("") }
      }
      return root
    }
    fun problems(root: File, version: String = "1.0.0") =
      inspectCentralBundle(root, version, "org/example", expected).problems

    val complete = mapOf("alpha" to "1.0.0/alpha-1.0.0.jar", "beta" to "1.0.0/beta-1.0.0.pom")
    val failures = mutableListOf<String>()
    fun expect(case: String, actual: List<String>, fragment: String?) {
      val met = if (fragment == null) actual.isEmpty() else actual.any { fragment in it }
      if (!met) failures += "$case: expected ${fragment?.let { "a problem naming '$it'" } ?: "no problem"}, got $actual"
    }

    expect("a complete bundle", problems(stage("complete", complete)), null)
    expect("a module absent", problems(stage("absent", complete - "beta")), "beta is published but missing")
    expect(
      "a module directory without artifacts",
      problems(stage("empty", complete - "beta").also { File(it, "org/example/beta/1.0.0").mkdirs() }),
      "beta is published but missing",
    )
    expect(
      "a module only in an earlier version",
      problems(stage("earlier", complete + ("beta" to "0.9.0/beta-0.9.0.pom"))),
      "beta is published but missing",
    )
    expect("a file without companions", problems(stage("unsigned", complete, companions = false)), "has no .asc")
    expect("a snapshot", problems(stage("snapshot", complete), version = "1.0.0-SNAPSHOT"), "cannot be built from a snapshot")

    if (failures.isNotEmpty()) {
      throw GradleException(failures.joinToString(prefix = "`checkCentralBundle` let through:\n  - ", separator = "\n  - "))
    }
  }
}
// On `test` rather than `check`: CI names `test` and not `check`, and the root project's own `test`
// runs nothing else.
tasks.named("test") { dependsOn(checkCentralBundleGuard) }

val checkCentralBundle = tasks.register("checkCentralBundle") {
  group = "verification"
  description = "Fails if a published module is missing, a staged file lacks its signature or checksums, or the bundle carries a snapshot or stale version."
  dependsOn(checkCentralBundleGuard)
  // On the `Project` receiver: inside `doLast`, `group` is this task's own, `verification`.
  val groupPath = project.group.toString().replace('.', '/')
  doLast {
    val root = centralBundleDir.get().asFile
    if (!root.isDirectory) {
      throw GradleException(
        "No staged bundle at $root — run `publishAllPublicationsToCentralBundleRepository` first.",
      )
    }

    val result = inspectCentralBundle(root, version.toString(), groupPath, publishedModules + "sempods-bom")
    if (result.problems.isNotEmpty()) {
      throw GradleException(
        result.problems.joinToString(
          prefix = "The staged release bundle is not fit to upload:\n  - ",
          separator = "\n  - ",
          postfix = "\n\nSee RELEASING.md. Signing needs SIGNING_KEY in the environment.",
        ),
      )
    }

    logger.lifecycle("Bundle checked: ${result.modules} modules, ${result.artifacts} artifacts, each signed and checksummed.")
  }
}

val centralBundle = tasks.register<Zip>("centralBundle") {
  group = "publishing"
  description = "Stages every publication and zips it into the bundle the Central Portal accepts."

  // A provider: these tasks are created while the modules are evaluated, after this line runs.
  dependsOn(provider {
    subprojects.mapNotNull { it.tasks.findByName("publishAllPublicationsToCentralBundleRepository") }
  })
  dependsOn(checkCentralBundle)
  checkCentralBundle.get().mustRunAfter(
    provider {
      subprojects.mapNotNull { it.tasks.findByName("publishAllPublicationsToCentralBundleRepository") }
    },
  )

  from(centralBundleDir) {
    // A repository's index of the versions it holds, written because the staging directory is a
    // Maven repository. Central maintains that index itself, across every release.
    exclude("**/maven-metadata.xml*")
  }
  archiveFileName = "central-bundle.zip"
  destinationDirectory = layout.buildDirectory
}

// A documentation set is a graph, and the one property of it that can be checked mechanically is
// whether its edges still point at something. Nothing else here reads the markdown, so a link that
// rots survives every green run and is found by a reader — usually an agent, which then follows
// it to nothing and invents the rest. When a document is retired, its incoming pointers must
// go with it. See `docs/agents/documentation-strategy.md`.
//
// Only relative links: an external URL is somebody else's uptime, and checking it would make the
// build depend on the network. Anchors are not resolved either — heading text drifts for reasons
// that are not mistakes, and a check that fires on a rename teaches people to disable it.
val checkDocLinks = tasks.register("checkDocLinks") {
  group = "verification"
  description =
    "Fails if a relative markdown link points at nothing, or if a specification requirement " +
      "cited anywhere points at an identifier the vendored index does not define."

  // Read out here rather than in `doLast`: `rootDir` on the task receiver would be the project's,
  // which is the same directory today and would quietly stop being it if this ever moved.
  val repositoryRoot = rootDir

  doLast {
    // Build output holds generated copies of documents that are checked at their source, and
    // `.git` holds every version of every document that was ever wrong.
    val skipped = setOf("build", ".git", ".gradle", ".idea", "node_modules")

    // `.claude/worktrees/` holds whole checkouts of this repository — the `.gitignore` entry is the
    // other half of the same fact. Walking into one reads a different branch's documentation, so
    // this checkout would fail for a link that is not in it, and the scan would do the work twice.
    // A path rather than a name: a directory called `worktrees` elsewhere is an ordinary directory.
    val worktrees = File(repositoryRoot, ".claude/worktrees")

    // The reference form — `[label]: target "title"` on its own line, used from `[text][label]`.
    // Nothing here writes links that way today, but it is ordinary markdown and the scanner above
    // is blind to it: the definition is the only place the path appears, and the use site never
    // names one. A stale target in that form would render as a dead link and pass this check.
    //
    // Two patterns, because the angle form exists to let a destination hold spaces — a single one
    // that excluded whitespace would simply not match it, and the definition would be skipped.
    val definition = Regex("""^ {0,3}\[[^\]]+]:\s*([^\s<>]+)(\s.*)?$""")
    val angleDefinition = Regex("""^ {0,3}\[[^\]]+]:\s*<([^>]*)>(\s.*)?$""")
    val fence = Regex("""^ {0,3}(`{3,}|~{3,})""")
    // A scheme means somewhere else: `https:`, `mailto:`, and anything else with that shape. So
    // does a leading `//`, which is a URL that borrows the page's scheme — never a path in here,
    // and the branch below would otherwise resolve it against the repository root.
    val elsewhere = Regex("""^([a-zA-Z][a-zA-Z0-9+.\-]*:|//)""")
    // A destination is a URL, so a renderer percent-decodes it: `design%20notes.md` opens
    // `design notes.md`. A run of escapes is decoded together, because one character may be
    // several bytes. Both spellings are then accepted — a file whose name really does contain a
    // literal `%20` keeps working, and the check only fails when neither exists.
    val escapes = Regex("""(?:%[0-9a-fA-F]{2})+""")

    // A backslash escapes the character after it, so `\[example](missing.md)` renders as text and
    // is not a link — checking it would fail the build for a line that documents syntax rather
    // than points anywhere. Odd is escaped: `\\[` is a literal backslash in front of a real
    // opener.
    fun escaped(line: String, at: Int): Boolean {
      var slashes = 0
      var i = at - 1
      while (i >= 0 && line[i] == '\\') {
        slashes++
        i--
      }
      return slashes % 2 == 1
    }

    // A destination may contain balanced parentheses — `docs/setup_(linux).md` is a legal target —
    // so it cannot be read by stopping at the first `)`, and a regex cannot count. This walks the
    // line instead. It is deliberately not a CommonMark parser — indented code blocks are the
    // known gap, because telling one from a nested list item needs block-level parsing and this
    // repository has three live links inside indented list items and no indented code block at
    // all. Where the two kinds of error are in tension the rule is false green over false red: a
    // missed check costs one stale link, while a red build for a link that is fine costs a guard
    // that people switch off.
    fun destinations(line: String): List<String> {
      val found = mutableListOf<String>()
      var cursor = line.indexOf("](")
      while (cursor >= 0) {
        // The label's own brackets have to be real ones. An escaped `]` closes nothing, and an
        // escaped `[` never opened a label — either way this is text that looks like a link.
        val opener = line.lastIndexOf('[', cursor - 1)
        if (escaped(line, cursor) || opener < 0 || escaped(line, opener)) {
          cursor = line.indexOf("](", cursor + 2)
          continue
        }

        var i = cursor + 2
        while (i < line.length && line[i].isWhitespace()) i++

        if (i < line.length && line[i] == '<') {
          // The angle form ends at the first `>`; it exists so a destination may hold spaces.
          val close = line.indexOf('>', i + 1)
          if (close > 0) {
            found += line.substring(i + 1, close)
            i = close
          }
        } else {
          val start = i
          var depth = 0
          while (i < line.length) {
            val c = line[i]
            // Whitespace ends the destination: what follows is the optional `"title"`.
            if (c.isWhitespace()) break
            if (c == '(') depth++
            if (c == ')') {
              if (depth == 0) break
              depth--
            }
            i++
          }
          if (i > start) found += line.substring(start, i)
        }
        cursor = line.indexOf("](", i)
      }
      return found
    }

    // A link inside an inline code span is a link being *shown*, not one being made — a renderer
    // prints it. Fences already cover the block form; this is the same thought for one line, and
    // it matters here because this repository now documents its own markdown conventions. The
    // span is replaced by a space rather than removed, so nothing on either side of it can be
    // joined into a `](` that was never written. An unterminated run of backticks is literal.
    fun withoutCodeSpans(line: String): String {
      if (!line.contains('`')) return line
      val out = StringBuilder()
      var i = 0
      while (i < line.length) {
        if (line[i] != '`') {
          out.append(line[i])
          i++
          continue
        }
        var run = 0
        while (i + run < line.length && line[i + run] == '`') run++

        // A span closes on a run of exactly the same length; a shorter one is content.
        var j = i + run
        var close = -1
        while (j < line.length) {
          if (line[j] != '`') {
            j++
            continue
          }
          var length = 0
          while (j + length < line.length && line[j + length] == '`') length++
          if (length == run) {
            close = j
            break
          }
          j += length
        }

        if (close < 0) {
          out.append("`".repeat(run))
          i += run
        } else {
          out.append(' ')
          i = close + run
        }
      }
      return out.toString()
    }

    val broken = mutableListOf<String>()

    repositoryRoot.walkTopDown()
      .onEnter { it.name !in skipped && it != worktrees }
      .filter { it.isFile && it.extension == "md" }
      .sortedBy { it.path }
      .forEach { file ->
        // Code fences can contain example links with placeholder targets; the fence marks them
        // as examples rather than claims that those paths exist. A fence opened with four backticks
        // is closed only by four, which is how a template containing a fenced block stays one block.
        var open: String? = null

        file.readLines().forEachIndexed { index, line ->
          val marker = fence.find(line)?.groupValues?.get(1)
          val current = open

          if (current != null) {
            if (marker != null && marker[0] == current[0] && marker.length >= current.length) {
              open = null
            }
            return@forEachIndexed
          }
          if (marker != null) {
            open = marker
            return@forEachIndexed
          }

          fun check(target: String) {
            if (target.startsWith("#") || elsewhere.containsMatchIn(target)) return

            // Anchors and queries are addressing inside the target, not part of the path.
            val path = target.substringBefore('#').substringBefore('?')
            if (path.isEmpty()) return

            fun resolve(candidate: String) =
              if (candidate.startsWith("/")) File(repositoryRoot, candidate.removePrefix("/"))
              else File(file.parentFile, candidate)

            val spellings = mutableListOf(path)
            if (escapes.containsMatchIn(path)) {
              spellings += escapes.replace(path) { run ->
                String(
                  run.value.chunked(3).map { it.substring(1).toInt(16).toByte() }.toByteArray(),
                  Charsets.UTF_8,
                )
              }
            }

            // A directory is a legitimate target — `docs/auth/` and `.claude/skills/` are both
            // linked as places rather than documents.
            if (spellings.none { resolve(it).exists() }) {
              broken += "${file.relativeTo(repositoryRoot)}:${index + 1} -> $target"
            }
          }

          val scannable = withoutCodeSpans(line)
          destinations(scannable).forEach { check(it) }
          // At most one per line: a definition owns its line. The angle form is tried first,
          // because the other pattern would read `<docs/a` out of it.
          val reference = angleDefinition.find(scannable) ?: definition.find(scannable)
          reference?.let { check(it.groupValues[1]) }
        }
      }

    if (broken.isNotEmpty()) {
      throw GradleException(
        broken.joinToString(
          prefix = "Markdown links that point at nothing:\n  - ",
          separator = "\n  - ",
          postfix = "\n\nFix the link, or the document it should point at now. " +
            "See `docs/agents/documentation-strategy.md`.",
        ),
      )
    }

    // ── Specification citations ────────────────────────────────────────────────────────────────
    //
    // The contract this implements is specified in `sempods/sempods-spec`, and the documents that
    // moved there are cited from here by requirement identifier — `SPS-GRANT-007` — rather than by
    // file path. That is the whole point of the identifier: it survives a chapter being renamed,
    // split or reordered, which a path does not.
    //
    // It only buys anything if a typo is distinguishable from a live identifier, so the index is
    // vendored (`gradle/spec/requirements.json`, see its README) and checked against here. Not
    // fetched: a build that reached across a network to validate a comment would fail for reasons
    // nobody in this build controls, and would fail differently depending on the day.
    //
    // Kotlin as well as markdown, because most of these citations are prose inside KDoc — which is
    // exactly the half no markdown checker has ever been able to see, and the half that rots
    // silently.
    //
    // What this cannot do, so nobody assumes more of it: it checks that an identifier *exists*,
    // never that it is the right one. Citing `SPS-CRUD-011` where `SPS-CRUD-007` was meant passes,
    // because both are live — and that mistake has already been made here once. The index carries
    // each requirement's first sentence for exactly that reading, and a reviewer is what compares
    // it against the claim beside it.
    // Absence is a failure, not a reason to skip. A guard that disables itself when its source of
    // truth is missing passes at exactly the moment it was needed — and this file is a vendored
    // build input, so it going missing is a mistake rather than a configuration.
    val index = File(repositoryRoot, "gradle/spec/requirements.json")
    if (!index.exists()) {
      throw GradleException(
        "The vendored specification index is missing: gradle/spec/requirements.json.\n" +
          "Every requirement cited in this repository is checked against it. " +
          "`gradle/spec/README.md` says where it comes from.",
      )
    }

    run {
      val text = index.readText()

      // Parsed rather than pattern-matched. The first version of this read the file with two
      // regexes and got the withdrawal one wrong: `[^}]*?` between an identifier and its
      // `withdrawn` field stops at the first `}` — and eighteen summaries contain one, because
      // they quote route templates like `{pod}`. Every citation to those would have kept passing
      // after the requirement was withdrawn, which is the single thing this check exists to catch.
      @Suppress("UNCHECKED_CAST")
      val parsed = groovy.json.JsonSlurper().parseText(text) as Map<String, Any?>
      val entries = (parsed["requirements"] as? List<Map<String, Any?>>).orEmpty()
      val known = entries.mapNotNull { it["id"] as? String }.toSet()
      val withdrawn = entries.filter { it["withdrawn"] == true }.mapNotNull { it["id"] as? String }.toSet()

      // Absence fails like a mismatch. Either value going missing leaves the claim unverified,
      // and an unverified claim that passes is the same outcome as no check at all.
      val declared = parsed["specVersion"] as? String
      val implemented = project.findProperty("specVersion")?.toString()
      if (declared.isNullOrBlank() || implemented.isNullOrBlank()) {
        throw GradleException(
          "The implemented sempods specification version is not stated on both sides: " +
            "gradle.properties says '${implemented ?: "<missing>"}', " +
            "gradle/spec/requirements.json says '${declared ?: "<missing>"}'. " +
            "Both are required — see `gradle/spec/README.md`.",
        )
      }
      if (declared != implemented) {
        throw GradleException(
          "This repository claims to implement sempods specification '$implemented' " +
            "(`specVersion` in gradle.properties), but the vendored index is '$declared' " +
            "(`gradle/spec/requirements.json`). Upgrading the specification is one change: " +
            "replace the vendored file and set that line.",
        )
      }

      // Deliberately wider than the identifier form. A pattern anchored to exactly three digits
      // matches a *prefix* of a mistyped citation — a trailing digit or letter is simply left
      // outside the match — so the typo passes as the live identifier it begins with. This
      // captures the whole identifier-shaped token instead, and the token as a whole is then either known
      // or reported. A guard meant to separate citations from typos must not accept a typo's
      // prefix.
      //
      // Which is also why this comment describes the shapes rather than spelling them: written
      // out, they would be citations in a scanned file, and the guard would report itself.
      // Deliberate — that is the check working, and the examples live in the commit message.
      // Matches anything that looks like somebody *meant* an identifier, not anything that is
      // one: the prefix followed by any run of identifier characters, separators included. Whether
      // what spells out is a live requirement is the index's question, not the pattern's — a
      // pattern that describes the valid form accepts the valid part of a malformed token, and a
      // typo that resolves to its own prefix is exactly what this exists to catch. No ordinary
      // word here starts with that prefix, so the wide net costs nothing.
      //
      // It must not swallow the notation for the form itself — the prefix, a separator and a
      // bracketed placeholder, which is how the scheme is written in prose and in `context7.json`.
      // That is a description of the shape rather than something written in it, so a token has to
      // reach an alphanumeric to count.
      //
      // The prose here never writes the prefix followed by a word, for the same reason: this
      // pattern is wide enough that describing it would be citing it.
      val citation = Regex("\\bSPS[-_]*[A-Za-z0-9][A-Za-z0-9_-]*")

      // An abbreviated range — a citation followed by a bare number stood in for the second
      // endpoint — hides that endpoint from every check above: only the first token carries the
      // prefix the scanner looks for, so the other one could be a typo or a withdrawn requirement
      // and stay green. Cheaper to refuse the shorthand than to teach the scanner to reconstruct
      // it, and spelling both out is what a reader wants anyway.
      //
      // Words count as separators, not only punctuation. "001 to 003" and "001 through 003" read
      // more naturally than an ellipsis and hide the second endpoint exactly as well — the first
      // version of this knew only punctuation, which is the kind of gap that looks closed.
      val abbreviated = Regex(
        "SPS-[A-Za-z0-9]+-[A-Za-z0-9]+`?\\s*(?:…|\\.\\.\\.|–|—|-|\\bto\\b|\\bthrough\\b)\\s*`?\\d{3}\\b",
      )

      val unknown = mutableListOf<String>()
      val retired = mutableListOf<String>()
      val shorthand = mutableListOf<String>()

      repositoryRoot.walkTopDown()
        .onEnter { it.name !in skipped && it != worktrees }
        // `context7.json` earns its place here: it carries requirement citations and is *published*
        // to agents outside this repository, so a typo there is served rather than merely stored.
        // The index itself is excluded by path — it is what defines the identifiers.
        .filter {
          it.isFile &&
            (it.extension == "md" || it.extension == "kt" || it.extension == "kts" || it.extension == "json")
        }
        .filter { it.absolutePath != index.absolutePath }
        .sortedBy { it.path }
        .forEach { file ->
          file.readLines().forEachIndexed { no, line ->
            abbreviated.find(line)?.let {
              shorthand += "${file.relativeTo(repositoryRoot)}:${no + 1} -> ${it.value}"
            }
            citation.findAll(line).forEach { hit ->
              val id = hit.value
              val where = "${file.relativeTo(repositoryRoot)}:${no + 1} -> $id"
              when {
                id !in known -> unknown += where
                id in withdrawn -> retired += where
              }
            }
          }
        }

      if (unknown.isNotEmpty() || retired.isNotEmpty() || shorthand.isNotEmpty()) {
        val parts = mutableListOf<String>()
        if (unknown.isNotEmpty()) {
          parts += unknown.joinToString(
            prefix = "Specification requirements cited here that the index does not define:\n  - ",
            separator = "\n  - ",
          )
        }
        if (retired.isNotEmpty()) {
          parts += retired.joinToString(
            prefix = "Withdrawn requirements still cited here:\n  - ",
            separator = "\n  - ",
          )
        }
        if (shorthand.isNotEmpty()) {
          parts += shorthand.joinToString(
            prefix = "Abbreviated requirement ranges — spell both endpoints out, or the second " +
              "one is checked by nothing:\n  - ",
            separator = "\n  - ",
          )
        }
        throw GradleException(
          parts.joinToString("\n\n") +
            "\n\nEither the identifier is a typo, or the specification moved on and this " +
            "repository has not. `gradle/spec/README.md` says how to upgrade the vendored index.",
        )
      }
    }
  }
}
tasks.matching { it.name == "check" }.configureEach { dependsOn(checkDocLinks) }


apply(from = "gradle/documentation-examples.gradle.kts")
