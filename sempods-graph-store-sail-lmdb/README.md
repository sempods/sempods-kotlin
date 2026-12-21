# LMDB graph store

[Repository documentation](../docs/README.md) · [Graph store seam](../docs/concepts/modularity.md#seams-that-exist)

<!-- doc-examples: checked -->

`org.sempods:sempods-graph-store-sail-lmdb` keeps a pod server's statements on disk, in RDF4J's
LmdbStore. Add it under the sempods BOM beside `sempods-server`. `SempodsModule` binds the
in-memory store, so install `LmdbGraphStoreModule` over it:

<!-- doc-example: sempods-graph-store-sail-lmdb/src/test/kotlin/org/sempods/pods/store/impls/lmdb/LmdbGraphStoreEndToEndTest.kt#install -->
```kotlin
val config = LmdbGraphStoreConfig(dataDirectory = data, partition = Partition.PER_POD)
val composition = Modules.override(SempodsModule(), ContextManagementModule).with(LmdbGraphStoreModule(config))
```

The stores open as the injector is built, and close when the server stops, after its requests and
its async work. The module reads no environment variable: the composition builds the configuration.

RDF4J marks LmdbStore experimental. It brings LMDB as a native library, through LWJGL, for Linux
(x64, arm64, ppc64le), macOS and Windows; LWJGL unpacks it into `java.io.tmpdir` on the first start.

## Configuration

| `LmdbGraphStoreConfig` | Default | Meaning |
|---|---|---|
| `dataDirectory` | — | Where the stores keep their files. One instance holds it at a time: a second start fails while the first holds `sempods-graph-store.lock` |
| `partition` | `PER_POD` | Which pods share a store, below |
| `forceSync` | `true` | Each commit waits until it is on disk. Off, a power loss can take commits a client saw succeed |
| `idleTimeout` | 10 minutes | How long a pod's store stays open after its last use, in `PER_POD` |
| `sharedTripleMapBytes`, `sharedValueMapBytes` | 1 GiB each | The most the `SHARED` store's statements and its IRIs and literals may take |

## Partitions

| | `PER_POD` | `SHARED` |
|---|---|---|
| Stores | one per pod, in `pods/{pod name}/` | one, in `shared/` |
| A pod is created | its store is made | nothing |
| A pod is deleted | its directory is deleted | its contexts and its sequence are cleared |
| Open stores | those used within `idleTimeout` | one |
| Size | grows as it fills | fixed by the two map sizes |

The data directory records its partition in `sempods-graph-store.properties` on the first start. A
start with another partition fails: changing it means moving every pod to a new directory.

Every store keeps the indexes `spoc,posc,cspo`. In `SHARED`, a read of all of a pod's contexts and
a pod's deletion list every graph of the store.

## When the shared store is full

LMDB grows a store only while no connection reads it. In `SHARED` that would hold one pod's write
until every other pod's read ended, so the shared store keeps its size. A write past it fails, and
the log shows `MDB_MAP_FULL: Environment mapsize limit reached` under the pod server's "did not
apply it". The write is in the pod's journal, so nothing is lost: the store applies it on the pod's
next request once there is room.

To make room, raise `sharedTripleMapBytes` or `sharedValueMapBytes`, or both, and restart. The maps
are address space, not disk: the files grow only with what they hold.

## A restart

Each store keeps the sequence of the last journal record it applied, in the transaction that
applies it, and the transaction is on disk when it returns. On a pod's first request after a start,
the pod server applies the records its store has not, then checks the state against the journal's
hash ([`write-through.md`](../sempods-server/src/main/kotlin/org/sempods/pods/write-through.md)).
No restart base follows these stores.

## Tests

`./gradlew :sempods-graph-store-sail-lmdb:test` runs:

- the graph store contract, in both partitions;
- a crash test: a JVM of its own writes while another connection reads, then halts, and every
  write that returned is still there;
- an end-to-end suite against a pod server composed with this module. It creates a pod, writes,
  patches and queries it, restarts on the same directory, deletes a context and the pod, and checks
  that a write decided before a crash is applied once by the restart.

The end-to-end suite needs MongoDB from the test infrastructure
([`AGENTS.md`](../AGENTS.md#quick-reference)).
