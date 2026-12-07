# Graph store seam

> **Disposition: proposed — not implemented.** [Issue #531](https://github.com/sempods/sempods-kotlin/issues/531)
> owns the decisions, the iterations and the adoption links. Current behaviour is in
> [`write-through.md`](../../sempods-server/src/main/kotlin/org/sempods/pods/write-through.md) and the
> [seam table](../concepts/modularity.md#seams-that-exist).

A pod's store can be any of these backends:

- an RDF4J Sail, in memory or native;
- a remote store reached over SPARQL 1.1 Protocol;
- a store whose single writer publishes each commit to a log;
- a router that sends each pod to one of the others.

Every commit returns a per-pod sequence number. One change record per commit carries the net change
under that number.

## Constraints from the specification

| Requirement | What it means for the seam |
|---|---|
| [`SPS-SPARQL-006`](https://github.com/sempods/sempods-spec/blob/main/spec/core/sparql.md#SPS-SPARQL-006), [`SPS-CRUD-056`](https://github.com/sempods/sempods-spec/blob/main/spec/core/lod-crud.md#SPS-CRUD-056) | CRUD is the only write path a client has. SPARQL Update and the Graph Store Protocol are protocols between the server and a backend, never routes. |
| [`SPS-CTX-001`](https://github.com/sempods/sempods-spec/blob/main/spec/core/contexts.md#SPS-CTX-001) | Every statement is in exactly one context, so a backend's default graph stays empty. |
| [`SPS-CRUD-034`](https://github.com/sempods/sempods-spec/blob/main/spec/core/lod-crud.md#SPS-CRUD-034), [`-052`](https://github.com/sempods/sempods-spec/blob/main/spec/core/lod-crud.md#SPS-CRUD-052), [`-060`](https://github.com/sempods/sempods-spec/blob/main/spec/core/lod-crud.md#SPS-CRUD-060) | A precondition and the write it guards are one step against every route. That needs one writer per pod. |
| [`SPS-CRUD-033`](https://github.com/sempods/sempods-spec/blob/main/spec/core/lod-crud.md#SPS-CRUD-033) | A `2xx` means the write is done. The commit is the point of visibility, and nothing after it undoes the write. |
| [`SPS-SPARQL-007`](https://github.com/sempods/sempods-spec/blob/main/spec/core/sparql.md#SPS-SPARQL-007) to [`-013`](https://github.com/sempods/sempods-spec/blob/main/spec/core/sparql.md#SPS-SPARQL-013) | The dataset carries the sandbox, and an empty readable set reads nothing. A scope reaching a store is explicit and not empty. |
| [`SPS-CRUD-029`](https://github.com/sempods/sempods-spec/blob/main/spec/core/lod-crud.md#SPS-CRUD-029) | Tags belong to a representation. A pod-wide sequence number used as a tag would fail a precondition whenever any other resource changed. |

The specification leaves the rest to the implementation: the backend protocol, the record format,
the numbering, durability after the commit, and where a pod lives.

## The seam

### Operations with an explicit scope

Today `PodRepository.withConnection` and `PodConnections` hand out an RDF4J `RepositoryConnection`. A
remote store answers the same calls differently. On a store whose default graph is empty,
`getStatements(s, null, null)` without a context returns nothing, so a delete that reads first deletes
nothing. A caller can also write through the connection past the change capture.

The seam offers what the pod layer uses, with the scope explicit. A sketch; names and types are open:

```kotlin
interface PodGraphStores {
  /** The pod's store. Throws when this deployment holds none for [pod]; the server answers 404. */
  fun forPod(pod: PodId): PodGraphStore
}

interface PodGraphStore {
  fun resource(subject: IRI, scope: GraphScope): Model
  fun exists(subject: IRI, types: Set<IRI>?, scope: GraphScope): Boolean
  fun referencing(target: IRI, context: IRI): Set<IRI>
  fun <T> query(query: ParsedQuery, scope: GraphScope, timeout: Duration, result: (QueryResult) -> T): T
  fun commit(changes: ChangeSet): CommitReceipt
}
```

- **`GraphScope`** is either "all of this pod's contexts" or a non-empty set of context IRIs. The pod
  layer answers an empty readable set itself, before a store is asked. "All of this pod's contexts"
  is the store's to resolve, and never reaches another pod: a store per pod reads everything, a shared
  store reads the graphs under the pod's URI.
- **`ChangeSet`** says what to do, the way the current write methods do: replace a resource, remove
  it from a context, drop a context, delete it. A remote backend turns one change set into one
  request.
- **`CommitReceipt`** carries the net delta and the sequence number. An empty delta takes no number
  and reports "unchanged", which is today's `false`.
- The read-only check, the `SERVICE` check
  ([`SPS-SPARQL-005`](https://github.com/sempods/sempods-spec/blob/main/spec/core/sparql.md#SPS-SPARQL-005))
  and the time limit stay in `SparqlQueryService`, above every backend.

### The write block

`PodFacade` reads a resource, decides, and writes it back while no other write to the pod runs
(`PodRepository.exclusively` today). That block stays in the pod layer, and a store only sees its
result:

1. The pod layer takes the pod's writer role.
2. The block reads through the store and stages changes into a `ChangeSet`. A precondition is a
   decision inside the block.
3. The pod layer commits the change set and answers with the receipt.

No transaction spans several requests to a store, so plain SPARQL 1.1 Protocol is enough for a
remote backend.

### One writer per pod

The server provides the single writer: the pod layer serializes a pod's write blocks, and with
several server replicas one replica writes a given pod. No store evaluates preconditions.

The in-memory backend needs this anyway. Each replica would otherwise hold its own copy of the pod.

## Change records

### The record

One record per commit that changed something:

| Field | Meaning |
|---|---|
| pod | The `PodId` |
| sequence | The pod's next number, without gaps, from 1 |
| previous | The sequence before it, so a reader can check the chain |
| added, removed | The net change as quads, each with its context. No add of a quad that was present, no delete of one that was absent |
| time | The commit time |

The actor and a request id can join later; `PodChangeSet` already notes the actor as missing.

The sequence belongs to the pod. It survives a pod moving to another backend, and a reader sees a
missed record as a gap. A store's own position, such as a log offset, sits beside it for
checkpoints and never identifies a change.

On the wire a record can be [RDF Patch](https://jena.apache.org/documentation/rdf-patch/): `A` and
`D` rows for the quads, headers for pod and sequence. RDF Patch's own `id`/`prev` header pair links
records but does not number them, so the sequence is a header of its own.

### Phase 1 and phase 2

Phase 1 is the commit. From the receipt on, every route of the pod sees the write. A backend whose
read replicas lag serves a pod's reads from its writer, or from a replica that has reached the
receipt's sequence.

Phase 2 is everything that reads the records: snapshots, a search index, replication. It never undoes
a commit. A write that must not answer before a consumer has its record waits until that consumer's
checkpoint reaches the receipt's sequence.

### Durability per backend

| Backend | Durable at commit through | Where the net delta comes from |
|---|---|---|
| Sail, memory | The record, written to a durable log before the receipt. Recovery loads a snapshot and replays the records after it | The Sail's connection listener |
| Sail, native | The store. The record may follow the commit | The Sail's connection listener |
| SPARQL 1.1 Protocol | The remote store | The backend, from the touched resources before and after the commit |
| Store with its own log | The log | The store's writer |

The remote backend can compute the delta exactly because a resource is its own-subject statements
and blank nodes are forbidden ([`write-through.md`](../../sempods-server/src/main/kotlin/org/sempods/pods/write-through.md#resource-boundary--no-blank-nodes-rfc-3987-iris-only)).
Reading the touched resources before and after is consistent because the server is the only writer.

For the in-memory backend, one record per commit replaces one backup row per resource and context.
That closes the partial application `write-through.md` describes. A lost record shows up as a gap
in the sequence, which takes over from `resourceRowCount`.

A store that publishes its own log owes the same record. A log written by recording every add and
delete call does not meet it: it repeats adds of present quads and deletes of absent ones, it names
no pod, and its writer answers an update without a position.

## Routing

A router implements `PodGraphStores`. Backends are named in configuration. A pod's backend name is
stored with the pod in the registry and set when the pod is created. A backend may itself hold many
pods, one dataset each or one dataset with each pod's graphs; the router does not know which.

## Remote stores over SPARQL 1.1 Protocol

- The scope travels as `default-graph-uri` and `named-graph-uri`. [`SPS-SPARQL-008`](https://github.com/sempods/sempods-spec/blob/main/spec/core/sparql.md#SPS-SPARQL-008)
  needs this dataset to win over `FROM` and `FROM NAMED` in the query text. Whether it does is
  checked per store before the store is used.
- Each commit is one SPARQL Update request, and the store must apply it atomically.
- The time limit ([`SPS-SPARQL-019`](https://github.com/sempods/sempods-spec/blob/main/spec/core/sparql.md#SPS-SPARQL-019))
  needs a timeout against the remote store. [#404](https://github.com/sempods/sempods-kotlin/issues/404)
  owns what a timed-out query answers.
- Some stores keep literals by value. [TDB](https://jena.apache.org/documentation/tdb/value_canonicalization.html)
  returns `"01"^^xsd:integer` as `"1"`, so a representation and its tag change when a pod moves onto it.

## Open questions

- Where the pod's head sequence is recorded, so a lost tail of records is visible
  ([#143](https://github.com/sempods/sempods-kotlin/issues/143)).
- Which mechanism holds one writer per pod across replicas: routing by pod at the ingress, a writer
  lease in the registry, or both ([#534](https://github.com/sempods/sempods-kotlin/issues/534)).
- Whether a store must keep the lexical form of literals. That is a question for sempods-spec,
  together with a change feed clients can read and a `503` while a pod moves between backends.
