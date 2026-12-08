// The Fuseki spike of #536: tests that try the known ways of the invariants R1–R7
// (`docs/proposals/graph-store.md`) against Apache Jena Fuseki over SPARQL 1.1 Protocol. Lives on an
// unmerged branch; `spikes/fuseki/README.md` says how to run it and what it found.
description = "A spike against Apache Jena Fuseki. Never merged."

dependencies {
  // `GraphScope` and `SparqlRead`, the read seam's own types.
  testImplementation(project(":sempods-server"))
  testImplementation(libs.rdf4jModelApi)
  testImplementation(libs.rdf4jModel)
  testImplementation(libs.rdf4jModelVocabulary)
  testImplementation(libs.rdf4jQuery)
  testImplementation(libs.rdf4jQueryresultioApi)
  testImplementation(libs.rdf4jSparqlJson)
  testImplementation(libs.rdf4jRioApi)
  testImplementation(libs.rdf4jRioNtriples)
  testImplementation(libs.rdf4jRioNquads)
  testImplementation(libs.bundles.test)
}

tasks.test {
  // The cases time what they do, and one of them restarts the container: one case at a time.
  systemProperty("junit.jupiter.execution.parallel.enabled", "false")
  systemProperty("spike.fuseki.url", providers.gradleProperty("fusekiUrl").getOrElse("http://localhost:3330"))
  systemProperty("spike.container", providers.gradleProperty("fusekiContainer").getOrElse("sempods-spike-fuseki"))
  systemProperty("spike.containerCli", providers.gradleProperty("containerCli").getOrElse("docker"))
  providers.gradleProperty("spikeCrash").orNull?.let { systemProperty("spike.crash", it) }
  // A finding is what a run prints; an up-to-date task prints nothing.
  outputs.upToDateWhen { false }
  testLogging { showStandardStreams = true }
  maxHeapSize = "3g"
}
