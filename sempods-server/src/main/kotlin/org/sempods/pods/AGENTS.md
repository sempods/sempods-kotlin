# pods — Pod Data Layer

This package contains the per-pod data abstraction and business logic orchestration.

## Key classes

| Class | Role |
|---|---|
| `store.spi.PodGraphStores` | The graph store seam: a pod's `PodGraphStore` by `PodRef`, and the pod's store set up (`create`) and removed (`drop`). `PodFacade` reads and writes through `JournaledStores`, and `SparqlQueryService` reads through it. The KDoc in `store.spi` is the contract, `PodGraphStoresContractTest` (test fixtures) checks it, and the [seam table](../../../../../../../docs/concepts/modularity.md#seams-that-exist) says what binds it. |
| `JournaledStores` | The pod layer's way to a pod's store: brings it to the head of the pod's journal before a read or a write, and has the journal decide each write (`journal.JournalWriter`) — see `write-through.md`. |
| `InMemoryPodRepository` | The in-memory backend's `PodGraphStore` of one pod. **Writes** are decided in the pod's journal, then applied to the MemoryStore, and the restart base follows. **Reads** — resource reads and SPARQL — come from the MemoryStore. Domain listings (an event listing, say) are not here — they live in the consuming application as SPARQL-native queries. |
| `PodRepositoryCache` | Singleton — the in-memory backend's stores: lazy init, caching, invalidation, drop. The lazy init loads a pod's volatile store from the restart base (`resources`), replays the journal up to the head, and checks the state against the head's hash. |
| `media.PodMediaFacade` | The pod's **own** media: bytes in `PodMediaStore`, everything else in `persist.PodMediaDao`, and the rules connecting them — including `sweepUnreferenced` (the grace-period garbage collection) and `reconcile` (store↔registry drift, a report only). Bound only where a deployment configures a store; the DAO is bound always, so the lifecycle cascades in `ContextRemoval` and `SempodsFacade.deletePod` keep working without one. Concept doc: `docs/media.md`. |
| `PodFacade` | Business logic orchestration — resource and slot manipulation, context lifecycle. Sits between endpoints/services and `PodGraphStores`; every write runs in the pod's write block (`PodWriteBlocks`, see `write-through.md` §"The write block"). |
| `ContextRemoval` | A context's removal: the mark, the order of its steps and the resumption of a stopped one. The steps' effects are `ContextRemovalSteps`, which a test observes to stop or pause a removal at a step. |
| `grants.PodGrantsFacade` | Single entry point for reading and mutating grants. Owns the two-level model (`granted = requested ∩ user_grants`) and the revocation cascade that re-derives app-delegated grants when an owner-level WebID grant changes — without it, revocation would never reach an app that already consented. Also owns the context-deletion revocation `ContextRemoval` delegates to. |
| `ResourceBoundary` | Resource boundary invariant: a resource = its **own-subject** statements, and **blank nodes are forbidden** (pod data is fully IRI/literal-valued; a nested value is its own IRI-named resource). `requireWithinBoundary` is `PodFacade`'s backstop on what a write adds (the HTTP layer additionally rejects foreign subjects / blank nodes with 400, see `PodResourceWriteService`). |

## Call flow

```
Endpoint  (or, over HTTP, sempods-client)
    │
    ├──▶ PodFacade  (business logic: resources, slots, context lifecycle; the write block)
    │        │
    │        ▼
    │    JournaledStores → PodGraphStores.forPod(pod) → PodGraphStore, at the journal's head
    │        │                         (in memory: PodRepositoryCache.get → InMemoryPodRepository)
    │        ├─ commit(GraphChange) → journal decides (MongoDB) → the store applies → restart base (in memory)
    │        └─ reads               → the store  (domain listings live in the consuming app as SPARQL)
    │
    └──▶ SparqlQueryService  (SPARQL, find) → JournaledStores.forPod(pod) → the same store
```

## Method groups in PodFacade

- **Resource operations** — `getResource`, `deleteFromContext`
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
- Journal, write path, recovery (IST): `write-through.md`
- This module's collections — driver DAOs, which database, the updater (IST):
  [`collections.md`](../../../../../../docs/collections.md)
- The document contract the `commons-mongo` helpers implement, and the conventions over it (IST):
  [`document-contract.md`](../../../../../../../sempods-commons-mongo/docs/document-contract.md)
- Architecture: `docs/architecture/module-layering.md`
- Store selection and the durable change record (proposed), and the seam's design:
  [graph store proposal](../../../../../../../docs/proposals/graph-store.md), owned by
  [#531](https://github.com/sempods/sempods-kotlin/issues/531)
