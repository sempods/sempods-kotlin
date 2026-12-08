# pods — Pod Data Layer

This package contains the per-pod data abstraction and business logic orchestration.

## Key classes

| Class | Role |
|---|---|
| `PodRepository` | Interface — the RDF store of one pod: the reads of `store.spi.PodGraphStore`, and the resource-level writes. |
| `store.spi.PodGraphStores` | The read seam: a pod's `PodGraphStore` by `PodRef`, which `SparqlQueryService` reads through. The KDoc in `store.spi` is the contract, and the [seam table](../../../../../../../docs/concepts/modularity.md#seams-that-exist) says what binds it. |
| `InMemoryPodRepository` | **Writes** go write-through against the MemoryStore (source of truth on write), then the backup sink mirrors the change into MongoDB — see `write-through.md`. **Reads** — resource reads and SPARQL — come from the MemoryStore. Domain listings (an event listing, say) are not here — they live in the consuming application as SPARQL-native queries. |
| `PodRepositoryCache` | Singleton — manages `PodRepository` lifecycle: lazy init, caching, invalidation. Entry point to get a `PodRepository` for a pod name. The lazy init rebuilds a pod's volatile store from its backup rows, and checks what it loaded against the row count the write path maintains on the pod registry row — which is what tells a pod whose durable state went missing from one that was never written to. |
| `media.PodMediaFacade` | The pod's **own** media: bytes in `PodMediaStore`, everything else in `persist.PodMediaDao`, and the rules connecting them — including `sweepUnreferenced` (the grace-period garbage collection) and `reconcile` (store↔registry drift, a report only). Bound only where a deployment configures a store; the DAO is bound always, so the lifecycle cascades in `PodFacade.removeContext` and `SempodsFacade.deletePod` keep working without one. Concept doc: `docs/media.md`. |
| `PodFacade` | Business logic orchestration — resource and slot manipulation, context lifecycle. Sits between endpoints/services and `PodRepository`. |
| `grants.PodGrantsFacade` | Single entry point for reading and mutating grants. Owns the two-level model (`granted = requested ∩ user_grants`) and the revocation cascade that re-derives app-delegated grants when an owner-level WebID grant changes — without it, revocation would never reach an app that already consented. Also owns the context-deletion revocation `PodFacade.removeContext` delegates to. |
| `ResourceBoundary` | Resource boundary invariant: a resource = its **own-subject** statements, and **blank nodes are forbidden** (pod data is fully IRI/literal-valued; a nested value is its own IRI-named resource). `requireWithinBoundary` is the persistence backstop for every in-process write path (the HTTP layer additionally rejects foreign subjects / blank nodes with 400, see `PodResourceWriteService`). |

## Call flow

```
Endpoint  (or, over HTTP, sempods-client)
    │
    ├──▶ PodFacade  (business logic: resources, slots, context lifecycle)
    │        │
    │        ▼
    │    PodRepositoryCache.get(podName) → PodRepository
    │        │
    │        ▼
    │    InMemoryPodRepository
    │        ├─ writes → MemoryStore (source of truth) → change dispatch → backup sink → MongoDB
    │        │                                                          └→ media cleanup
    │        └─ reads  → MemoryStore  (domain listings live in the consuming app as SPARQL)
    │
    └──▶ SparqlQueryService  (SPARQL, find) → PodGraphStores.forPod(pod) → the same PodRepository
```

## Method groups in PodFacade

- **Resource operations** — CRUD delegates (`getResource`, `putResourceModel`, `deleteFromContext`, `removeContext`)
- **Endpoint-facing** — `patchResource` (context-scoped merge-patch), `loadResourceStatementsInContext`
- **Slot operations** — the LOD-CRUD System layer (`getSlot`, `replaceSlot`, `addSlotValue`, …)

> There is **no view orchestration here, and none anywhere in the published tree.** Typed resource
> views are a projection an application builds over the pod's own terms, and they live with the
> application that owns the vocabulary; the server sees the RDF that arrives over the wire and
> nothing narrower. Domain listings are the same story: they are SPARQL-native queries in the
> consuming application, and sempods exposes only generic SPARQL.

## The persistence layer is module-internal

The `…Dbo` rows under `*/persist/` and the DAO functions and constructors over them are `internal`;
the DAO classes are not, because a facade taking one names its type. Guice still builds them —
`internal` mangles a function's name but not a constructor's. A facade or endpoint member that takes
or returns a row is `internal` too — giving one a public answer means giving it a row-free type. See
[`collections.md`](../../../../../../docs/collections.md) §"Conventions".

## Related docs

- Authorization model, grant vs. scope, revocation: [sempods-spec `spec/core/grants.md`](https://github.com/sempods/sempods-spec/blob/main/spec/core/grants.md)
- Write-through store, change dispatch, recovery (IST): `write-through.md`
- This module's collections — driver DAOs, which database, the updater (IST):
  [`collections.md`](../../../../../../docs/collections.md)
- The document contract the `commons-mongo` helpers implement, and the conventions over it (IST):
  [`document-contract.md`](../../../../../../../sempods-commons-mongo/docs/document-contract.md)
- Architecture: `docs/architecture/module-layering.md`
- Redesign of the store seam, store selection and the durable change record (proposed):
  [graph store proposal](../../../../../../../docs/proposals/graph-store.md), owned by
  [#531](https://github.com/sempods/sempods-kotlin/issues/531)
