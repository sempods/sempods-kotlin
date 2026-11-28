plugins {
  `java-library`
}

description = "The owner's grant and service-client administration for the sempods pod server, and a service's lasting authority to manage a pod."

dependencies {
  // `api`: the endpoints extend the server's `PodBaseEndpoint`, and the Guice module binds the
  // server's `PodManagementInstalled`. The edge runs this way so the server never names the
  // module: only a composition holding both installs it, as with `:sempods-context-management`.
  api(project(":sempods-server"))
  // `api`: `PodManagementModule` extends its `BaseModule`.
  api(project(":sempods-commons"))
  api(libs.guice)
  api(libs.jakartaWsRsApi)
  // The endpoint registration, `JaxRsApplicationModule.bindEndpoints`, named in no public signature.
  implementation(project(":sempods-commons-jaxrs"))

  testImplementation(libs.bundles.test)
}

// What the server marks `ExperimentalSempodsServerApi` is what this module is built on, knowingly.
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
  compilerOptions.optIn.add("org.sempods.ExperimentalSempodsServerApi")
}
