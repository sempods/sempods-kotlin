plugins {
  application
  id("com.google.cloud.tools.jib") version "3.5.6"
}

dependencies {

  // dependent projects — the pod server alone. The applications that consume a pod are
  // deliberately absent: they ship as their own artifacts and reach this server over HTTP.
  // No application framework either, and that is the whole decoupling: this image ships the pod server
  // without an application framework behind it.
  implementation(project(":sempods-commons"))
  implementation(project(":sempods-server"))
  implementation(libs.guice)
  implementation(libs.bundles.logging)
  // The starter closes the MongoDB client as the last step of a stop.
  implementation(libs.mongodb)
  // The logback binding, `runtimeOnly` because no source here names it. This artifact owns a
  // `main`, so it is the one that gets to choose a binding — and its `logback.xml` is the
  // configuration that ships with that choice.
  runtimeOnly(libs.bundles.loggingBinding)

  // The S3-backed media store. On the classpath *here* and nowhere else, which is what lets
  // `SempodsMediaModule` select it while `:sempods-server` still has no idea it exists — the
  // dependency runs sibling→seam, so the choice can only be made by whoever holds both.
  implementation(project(":sempods-media-s3"))

  // Context creation and deletion, the spec's optional `context-management` module. This deployment
  // serves it; one that leaves it out serves the registry's reads alone.
  implementation(project(":sempods-context-management"))

  // The owner's grant and service-client administration, and a service's lasting authority to
  // manage a pod. This deployment serves it; one that leaves it out offers none of them.
  implementation(project(":sempods-pod-management"))

  // implementation libs
  // `SempodsServerStarter` builds and starts the Jetty `Server` itself; Jersey rides on that
  // connector without this composition naming a Jersey type. `:sempods-commons-jaxrs` is absent because
  // `:sempods-server` exports it.
  implementation(libs.jettyServer)
  runtimeOnly(libs.jerseyJettyHttp)

  // `LoggingAssertions`, for the configuration test every artifact with a `main` runs.
  testImplementation(testFixtures(project(":sempods-commons")))

  // The media store is selected here and nowhere else — `:sempods-server` cannot name a store
  // that ships as its own sibling module — so this is the only place a test can see that
  // selection.
  testImplementation(libs.bundles.test)
}

application {

  val defaultJvmArgs = mutableListOf(
    "-server",
    "-XX:+ShowCodeDetailsInExceptionMessages",
    // Silences kotlin-logging's stdout startup line; see `docs/logging.md`.
    "-Dkotlin-logging.logStartupMessage=false",
  )
  applicationDefaultJvmArgs = defaultJvmArgs

  mainClass = "org.sempods.deployment.SempodsServerStarter"
}

jib {
  from {
    image = "ghcr.io/sempods/java-base:latest"
  }
  to {
    image = "ghcr.io/haed/sempods"
    // `latest` is what the deployment pulls; the revision tag is what makes a clean build
    // addressable afterwards, since `latest` moves and cannot say which one it is now.
    @Suppress("UNCHECKED_CAST")
    tags = setOf("latest") + (rootProject.extra["revisionTags"] as Set<String>)
  }
  container {
    val additionalJvmFlags = application.applicationDefaultJvmArgs.toMutableList()
    additionalJvmFlags.addAll(
      listOf(
        "-XX:+UseG1GC",
        "-XX:+CrashOnOutOfMemoryError",
        "-XX:+PrintCommandLineFlags",
        "-XX:+DisableExplicitGC",
      ),
    )
    jvmFlags = additionalJvmFlags

    // SEMPODS_HTTP_PORT. The image used to declare 8888 — a second connector, which never ran
    // here alone; compose covered the mismatch with an explicit `expose`.
    ports = listOf("8090")
    labels = mapOf(
      "org.opencontainers.image.revision" to rootProject.extra["gitRevision"] as String,
      "org.opencontainers.image.version" to project.version.toString(),
    )
    environment = buildMap {
      put("PRODUCTION", "true")
    }
  }
}
