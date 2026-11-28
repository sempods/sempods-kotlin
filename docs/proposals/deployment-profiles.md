# Additional deployment profiles and seams

> **Disposition: proposed — not implemented.** [Issue #139](https://github.com/sempods/sempods-kotlin/issues/139) owns review,
> decisions and adoption links. Current composition is documented in
> [modularity](../concepts/modularity.md); accepting a profile does not implement it.

## Proposed seams

Each row names the place that hardwires the behavior today, so the cost of introducing the
seam is visible.

| Seam | Purpose | Hardwired today in |
|---|---|---|
| **Pod resolution** | Decide which pod a request addresses: path segment (multi-pod), fixed pod (single-pod deployment), or host header. | The routing itself — `@Path("{pod}…")` plus `@PathParam("pod") pod: String` on every endpoint, carried on through `PodRequestAuthenticator` — by default into `PodDao`. A deployment that binds its own authenticator already decides which pod a segment means, but the path shape stays fixed. The most invasive seam of the set. **The service's own name falls with it**: today it hosts pods, and a single-pod deployment *is* one. The names disagree about which: the database says `sempods-server`, the docker service and its env file say `sempods`. Settling them means knowing what the service is ([`../naming.md`](../naming.md) §3, "One name is unsettled"). Renaming a docker service is cheap next to this seam, so it is not worth doing before it. |
| **Query rewriting** | Let a deployment (or an individual pod) enforce additional constraints on SPARQL before execution. | Nothing exists; the sandbox is applied directly on the query path. |
| **Store selection per pod** | Choose the store backend per pod (in-memory, file-based, remote SPARQL). The interface is there; the per-pod choice is not — and the write path still reaches through it to an RDF4J Sail for change capture, which is the actual blocker. | `PodRepositoryCache.initialize()` constructs `InMemoryPodRepository` unconditionally; `InMemoryPodRepository.doWork` casts to `NotifyingSailConnection`. Tracked in [issue #139](https://github.com/sempods/sempods-kotlin/issues/139). |
| **`_system` extensions** | Let a deployment add endpoint sets under `_system/…` without patching the module. | The endpoint list in `SempodsModule.bindEndpoints(...)` is static. Three precedents: `SempodsMediaModule` contributes a set from the deployment composition, `:sempods-context-management` adds methods to a path the server already serves, and `:sempods-pod-management` adds paths of its own ([modularity](../concepts/modularity.md#deployment-composition)) — the Multibinder behind `JaxRsApplicationModule.bindEndpoints` allows both. |
| **Transport without RDF** | Let a consumer of the host-level admin surface take the HTTP plumbing without the pod client — an operator console with no RDF anywhere. | Closed: `:sempods-control-plane-client` and the hosted MCP consumer both run on `:sempods-client` directly, so an operator console resolves no RDF library and no Jackson 2. See [Client API guide](../../sempods-client/docs/client.md). |

## Target profiles

The target profiles would use different selections; the missing seams above
prevent treating these as deployment recipes:

- **Single pod, self-hosted.** Fixed pod resolution, a single-operator admin credential,
  file-based store, no multi-tenant concerns.
- **Multi-tenant hosting.** Path-segment pod resolution and credential-checked admin
  authority exist. Per-pod store selection is proposed; app backends, operator UI and owner console are all HTTP clients of the same
  surface.
- **Embedded in an application.** The application owns the pod in its own process and the
  server is not reachable from outside it. Pod resolution is fixed. **Not shipped**: the
  server always binds an HTTP connector.

The last profile is the one that invites a mistake, which is why it has no "skip the
authority" implementation waiting for it. Dropping the credential check would be a statement
about *reachability*, not about trust, and the two look identical from inside the calling
code: an app backend that reaches the server over HTTP — including one in the same JVM — is **not** embedded and needs a credential like any
other client. If the
profile ever becomes real, the honest form of it is a server that binds no connector at all;
until something enforces that, an authority that authorizes everyone is a footgun with no
legitimate user.

## Upgrade support for a concrete profile

A possible single-pod example deployment could include tested upgrades for a fixed component
selection and a limited feature set. Its documentation would name the supported version transitions,
backup and recovery steps, and verification checks. That support would cover only this deployment's
configuration. It is a proposal, with no upgrade path implemented or release commitment.

## Owner and operator interfaces

An owner interface would use ordinary pod OAuth and the pod client across implementations.
A "create a pod here" action needs a separate, explicitly paired host authority because the
new pod cannot authorize its own creation. An operator interface is deployment-specific and
uses the control-plane client. A WebID plus operator allowlist is a proposed alternative to
sharing a static admin credential; `PodOwnerAuthority` is an existing owner-recognition
example, not an implementation of that admin policy.

The owner already registers services and replaces their grants over HTTP
([`../../sempods-server/docs/auth/service-clients.md`](../../sempods-server/docs/auth/service-clients.md#managing-service-clients)). The grants of
delegated access have no such contract yet: owner CRUD over the existing grant/replace/revoke facade
methods needs one, with owner or covering manage authorization. Review it with this interface
boundary.
