plugins {
  `java-library`
}

dependencies {

  // dependent projects — the graph store seam. This module depends on `:sempods-server`, so only a
  // composition that has both on its classpath installs `NativeGraphStoreModule`.
  // `api`: `NativeGraphStores` implements `PodGraphStores`, which lives there.
  api(project(":sempods-server"))
  // `api`: `PodGraphStores` names a pod by `PodRef`.
  api(project(":sempods-model"))
  // `api`: `NativeGraphStoreModule` extends `BaseModule`.
  api(project(":sempods-commons"))

  // implementation libs
  implementation(libs.guice)
  implementation(libs.bundles.logging)
  implementation(libs.rdf4jModelApi)
  implementation(libs.rdf4jRepositoryApi)
  implementation(libs.rdf4jSailApi)
  implementation(libs.rdf4jSailNativerdf)
  implementation(libs.rdf4jRepoSail)

  // The graph store contract, a test fixture of `:sempods-server`: the same assertions the
  // server's own stores pass.
  testImplementation(testFixtures(project(":sempods-server")))
  testImplementation(libs.bundles.test)
  testImplementation(libs.junitJupiterParams)
  testImplementation(libs.rdf4jModel)
  testImplementation(libs.rdf4jQuery)
  // The end-to-end suite: a pod server composed with this module, driven as a host and an
  // application drive it.
  testImplementation(project(":sempods-client"))
  testImplementation(project(":sempods-control-plane-client"))
  testImplementation(project(":sempods-context-management"))
  // The key for stored secrets, which the suite sets as a deployment sets it from its environment.
  testImplementation(project(":sempods-auth-core"))
  testImplementation(libs.okhttp)
  // The connector the server's requests come in on, which the suite stops as the deployment does.
  testImplementation(libs.jettyServer)
  // The journal's head, read where the pod server keeps it.
  testImplementation(libs.mongodb)
  testImplementation(libs.bson)
}
