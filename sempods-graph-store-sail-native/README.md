# NativeStore graph store

[Repository documentation](../docs/README.md) · [Graph store seam](../docs/concepts/modularity.md#seams-that-exist)

<!-- doc-examples: checked -->

`org.sempods:sempods-graph-store-sail-native` keeps a pod server's statements on disk, in RDF4J's
NativeStore. Add it under the sempods BOM beside `sempods-server`. `SempodsModule` binds the
in-memory store, so install `NativeGraphStoreModule` over it:

<!-- doc-example: sempods-graph-store-sail-native/src/test/kotlin/org/sempods/pods/store/impls/nativestore/NativeGraphStoreEndToEndTest.kt#install -->
```kotlin
val config = NativeGraphStoreConfig(dataDirectory = data, partition = Partition.PER_POD)
val composition = Modules.override(SempodsModule(), ContextManagementModule).with(NativeGraphStoreModule(config))
```

The stores open as the injector is built, and close when the server stops, after its requests and
its async work. The module reads no environment variable: the composition builds the configuration.

## Configuration

| `NativeGraphStoreConfig` | Default | Meaning |
|---|---|---|
| `dataDirectory` | — | Where the stores keep their files. One process opens it at a time: NativeStore locks it |
| `partition` | `PER_POD` | Which pods share a store, below |
| `forceSync` | `true` | Each commit waits until it is on disk. Off, a power loss can take commits a client saw succeed |
| `idleTimeout` | 10 minutes | How long a pod's store stays open after its last use, in `PER_POD` |

## Partitions

| | `PER_POD` | `SHARED` |
|---|---|---|
| Stores | one per pod, in `pods/{pod name}/` | one, in `shared/` |
| A pod is created | its store is made | nothing |
| A pod is deleted | its directory is deleted | its contexts and its sequence are cleared |
| Open stores | those used within `idleTimeout` | one |

The data directory records its partition in `sempods-graph-store.properties` on the first start. A
start with another partition fails: changing it means moving every pod to a new directory.

Every store keeps the indexes `spoc,posc,cspo`. In `SHARED`, a read of all of a pod's contexts and
a pod's deletion list every graph of the store.

## A restart

Each store keeps the sequence of the last journal record it applied, in the transaction that
applies it. On a pod's first request after a start, the pod server applies the records its store
has not, then checks the state against the journal's hash
([`write-through.md`](../sempods-server/src/main/kotlin/org/sempods/pods/write-through.md)). No
restart base follows these stores.

## Tests

`./gradlew :sempods-graph-store-sail-native:test` runs the graph store contract in both partitions
and an end-to-end suite against a pod server composed with this module. The suite creates a pod,
writes, patches and queries it, restarts on the same directory, deletes a context and the pod, and
checks that a write decided before a crash is applied once by the restart. It needs MongoDB from
the test infrastructure ([`AGENTS.md`](../AGENTS.md#quick-reference)).
