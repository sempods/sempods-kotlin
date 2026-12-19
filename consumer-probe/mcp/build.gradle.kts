// The `:sempods-mcp` half of the embedding probe; `:consumer-probe:auth` says why the two are
// separate modules.

dependencies {
  implementation(project(":sempods-mcp"))
  // `AsyncWork` and `ServiceLifecycle`, which an embedder names to start the token refresh.
  implementation(project(":sempods-commons"))
  implementation(libs.guice)
}
