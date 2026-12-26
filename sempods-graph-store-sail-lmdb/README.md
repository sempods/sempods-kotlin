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
its async work. A read that still runs when the time to stop is over is cut off. The module reads no
environment variable: the composition builds the configuration.

RDF4J marks LmdbStore experimental. It brings LMDB as a native library, through LWJGL, for Linux
(x64, arm64, ppc64le), macOS and Windows; LWJGL unpacks it into `java.io.tmpdir` on the first start.

## Configuration

| `LmdbGraphStoreConfig` | Default | Meaning |
|---|---|---|
| `dataDirectory` | — | Where the stores keep their files, the only copy of the pods' statements: see [Backup](#backup). One instance holds it at a time: a second start fails while the first holds `sempods-graph-store.lock` |
| `partition` | `PER_POD` | Which pods share a store, below |
| `forceSync` | `true` | Each commit waits until it is on disk. Off, a power loss or a crash of the operating system can leave a store that does not open again, and every statement in it is lost. Turn it off for tests, and for data you can load again |
| `idleTimeout` | 10 minutes | How long a pod's store stays open after its last use, in `PER_POD` |
| `maxOpenStores` | 64 | How many pods' stores stay open at a time, in `PER_POD`: [Open stores](#open-stores) |
| `sharedTripleMapBytes`, `sharedValueMapBytes` | 1 GiB each | The most the `SHARED` store's statements and its IRIs and literals may take |

The server makes `dataDirectory` where it is not there, open to its own account alone. A directory
that is there keeps its permissions, and whoever can enter it can read every pod's statements: give it
to the server's account alone.

## Partitions

| | `PER_POD` | `SHARED` |
|---|---|---|
| Stores | one per pod, in `pods/{pod name}/` | one, in `shared/` |
| A pod is created | its store is made | nothing |
| A pod is deleted | its directory is deleted | its contexts and its sequence are cleared |
| Open stores | those used within `idleTimeout`, up to `maxOpenStores` | one |
| Size | grows as it fills, [from 1 GiB on in steps](#when-a-pods-store-grows) | fixed by the two map sizes |

A data directory keeps the partition of its first start, whose `pods/` or `shared/` it holds. A start
with the other fails: changing it means moving every pod to a new data directory.

Every store keeps the indexes `spoc,posc,cspo`. In `SHARED`, a read of all of a pod's contexts and
a pod's deletion list every graph of the store.

## Open stores

An open store takes about 2.4 MiB of heap, 12 file descriptors and a thread, so the default of 64
takes about 150 MiB and 770 descriptors. Opening one more closes the longest unused, which opens again
on its next use, in about 10 ms. A store in use is never closed: requests to more pods at the same
moment open more stores. Raise `maxOpenStores` where more pods are in steady use and the heap and the
descriptor limit have room.

## When a pod's store grows

A pod's store has room for 1 GiB of statements and 1 GiB of IRIs and literals. The files take only
what they hold. Past three quarters of either, RDF4J at least doubles it. For that it waits up to
five seconds until no read of the pod is open, and the pod's other requests wait with it. A read
still open then fails.

## When the shared store is full

The shared store does not grow: it keeps the two map sizes it was opened with. A write it has no
room for is already decided in the pod's journal, so its client is told that it succeeded. The log
shows `MDB_MAP_FULL: Environment mapsize limit reached` under the pod server's "did not apply it".
From then on every request that needs the pod's store answers `503` with `Retry-After`, reads
included, until the store has applied the write
([`write-through.md`](../sempods-server/src/main/kotlin/org/sempods/pods/write-through.md#when-the-store-is-not-at-the-head)).
Other pods still answer reads, and each ends the same way once it writes.

To make room, raise `sharedTripleMapBytes` or `sharedValueMapBytes`, or both, and restart. The pod's
next request applies the write. The maps are address space, not disk: the files grow only with what
they hold.

Deleting a pod does not make room in a full store: the deletion itself needs some, and fails with the
same `MDB_MAP_FULL` for all but small pods. Raise the sizes first, then delete.

## Backup

The data directory needs a backup of its own. The journal in MongoDB cannot restore a store: it
deletes the records a store has applied, but for the last.

Stop the server, copy the data directory and dump MongoDB, then start it. Restore both from the same
backup. A pod whose store does not match its journal answers `503` to reads and writes until it is
repaired ([Ways out](../sempods-server/src/main/kotlin/org/sempods/pods/write-through.md#ways-out)).
The log names why: `INCONSISTENT_HEAD` where the store is ahead, `GAP` where it is more than one
record behind, `STATE_MISMATCH` where it holds an earlier pod's statements.

## A pod created over an old store

A store can outlive its pod: MongoDB was set up anew beside the old data directory, or the pod was
deleted while the server ran with another store. Creating a pod of that name then answers `409`, so
its new owner does not read the old statements. `DELETE` on the name removes the old store
([Deleting a pod](../sempods-server/docs/host-provisioning.md#deleting-a-pod)).

## Language tags

LmdbStore keeps a language tag in lower case: `"Colour"@en-GB` reads back as `"Colour"@en-gb`. The
in-memory store keeps it as written. In a query, compare with `langMatches(lang(?name), "en-GB")`,
which ignores the case; `lang(?name) = "en-GB"` finds nothing.

## A restart

On a pod's first request after a start, the pod server brings its store to the head of the pod's
journal ([`write-through.md`](../sempods-server/src/main/kotlin/org/sempods/pods/write-through.md)).
