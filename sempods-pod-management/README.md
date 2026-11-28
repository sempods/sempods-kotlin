# sempods-pod-management

The owner's administration of the sempods pod server's grant model: the grant routes
(`{pod}/_system/auth/grants`), the service-client routes (`{pod}/_system/auth/service-clients`), and
a service's lasting authority to manage a pod. No specification module asks for them; they belong
to the default grant model, so a deployment that replaces `PodAuthorizer` leaves this module out.

A composition installs it beside `SempodsModule`:

<!-- doc-example: illustrative; deployments/sempods/image/src/main/kotlin/org/sempods/deployment/SempodsServerStarter.kt installs it -->
```kotlin
Guice.createInjector(
  SempodsModule(),
  PodManagementModule,
)
```

The sempods deployment installs it. What a pod offers with it, and what it refuses without it:
[Managing a pod as a service](../sempods-server/docs/auth/service-clients.md#managing-a-pod-as-a-service).
The [pod management client](../sempods-pod-management-client/README.md) calls these routes from the
JVM. How the module and the server split the work: [Modularity](../docs/concepts/modularity.md)
§"Deployment composition".

The server API it builds on is marked `ExperimentalSempodsServerApi` and may change with the next
module cut ([#139](https://github.com/sempods/sempods-kotlin/issues/139)).
