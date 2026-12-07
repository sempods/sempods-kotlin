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

A write is decided when its change record is appended to the pod's journal, under the next number of
the pod's sequence. The store applies it afterwards.

## Constraints from the specification

| Requirement | What it means for the seam |
|---|---|
| [`SPS-SPARQL-006`](https://github.com/sempods/sempods-spec/blob/main/spec/core/sparql.md#SPS-SPARQL-006), [`SPS-CRUD-056`](https://github.com/sempods/sempods-spec/blob/main/spec/core/lod-crud.md#SPS-CRUD-056) | CRUD is the only write path a client has. SPARQL Update and the Graph Store Protocol are protocols between the server and a backend, never routes. |
| [`SPS-CRUD-013`](https://github.com/sempods/sempods-spec/blob/main/spec/core/lod-crud.md#SPS-CRUD-013) | No write spans contexts in one operation, at any layer. Each change-set operation names one context. |
| [`SPS-CTX-001`](https://github.com/sempods/sempods-spec/blob/main/spec/core/contexts.md#SPS-CTX-001) | Every statement is in exactly one context, so a backend's default graph stays empty. |
| [`SPS-CTX-002`](https://github.com/sempods/sempods-spec/blob/main/spec/core/contexts.md#SPS-CTX-002), [`SPS-CTX-004`](https://github.com/sempods/sempods-spec/blob/main/spec/core/contexts.md#SPS-CTX-004) | A context IRI lives under `{pod}/_system/contexts/`, and a pod may keep one context in several internal graphs. The seam speaks in contexts; the store maps them to its graphs. |
| [`SPS-CRUD-034`](https://github.com/sempods/sempods-spec/blob/main/spec/core/lod-crud.md#SPS-CRUD-034), [`-052`](https://github.com/sempods/sempods-spec/blob/main/spec/core/lod-crud.md#SPS-CRUD-052), [`-060`](https://github.com/sempods/sempods-spec/blob/main/spec/core/lod-crud.md#SPS-CRUD-060) | A precondition and the write it guards are one step against every route. That needs one writer per pod. |
| [`SPS-CRUD-033`](https://github.com/sempods/sempods-spec/blob/main/spec/core/lod-crud.md#SPS-CRUD-033) | A `2xx` means the write is done. Nothing after the receipt undoes it. |
| [`SPS-SPARQL-007`](https://github.com/sempods/sempods-spec/blob/main/spec/core/sparql.md#SPS-SPARQL-007) to [`-013`](https://github.com/sempods/sempods-spec/blob/main/spec/core/sparql.md#SPS-SPARQL-013) | The dataset carries the sandbox, and an empty readable set reads nothing. A scope reaching a store is explicit and not empty. |
| [`SPS-CRUD-029`](https://github.com/sempods/sempods-spec/blob/main/spec/core/lod-crud.md#SPS-CRUD-029) | Tags belong to a representation. A pod-wide sequence number used as a tag would fail a precondition whenever any other resource changed. |

The specification leaves the rest to the implementation: the backend protocol, the record format,
the numbering, durability, and where a pod lives.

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
  fun create(pod: PodId)
  fun drop(pod: PodId)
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
  layer answers an empty readable set itself, before a store is asked. The store maps contexts to its
  own graphs from a mapping it trusts, and bounds an explicit scope by the same mapping, so a scope
  naming another pod's context reads nothing.
- **`ChangeSet`** says what to do in one context: replace a resource's statements in a context,
  remove a resource from a context, drop a context. Deleting a resource in all its contexts is
  `drop`'s business when a pod goes, never a client write.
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
2. The block reads the writer's current state and stages changes into a `ChangeSet`. A precondition
   is a decision inside the block.
3. The pod layer commits the change set (below) and answers with the receipt. A tag the response
   echoes, such as a slot's (`SPS-CRUD-052`), is read in the same block, after the commit.

No transaction spans several requests to a store, so plain SPARQL 1.1 Protocol is enough for a
remote backend.

## The commit

The journal is the pod's ordered list of change records. A commit runs in this order:

1. **Delta.** The writer computes the net delta of the change set against the state it holds.
2. **Append.** It appends the record under `head + 1`, on the condition that the head is still the
   one it read. The append is the decision: once it succeeds, the write happened.
3. **Apply.** The store applies the delta. Readers see the change from here on, never before the
   append.
4. **Receipt.** The pod layer answers.

If the apply fails, or its answer is lost, the writer applies the record again before the pod serves
the next request. Applying a net delta twice in order leaves the same state, so a retry is safe.

The condition on the head is what keeps a second writer out. A writer that lost its role still
holds the old head, so its append fails and it writes nothing. A unique index on `(pod, sequence)`
gives that condition to a journal kept in MongoDB.

### Per backend

| Backend | Journal | Delta from | Apply |
|---|---|---|---|
| Sail, memory | Durable log, MongoDB today | The Sail's connection listener, in the still open transaction | Commit that transaction |
| Sail, native | The same | The same | The same; a restart replays the records after the store's last applied sequence |
| SPARQL 1.1 Protocol | The same | The touched resources, read before and after | One request of `DELETE DATA` and `INSERT DATA` with the exact quads |
| Store with its own log | The store's log | The store's writer | The store's writer |

The remote backend can compute the delta exactly because a resource is its own-subject statements
and blank nodes are forbidden ([`write-through.md`](../../sempods-server/src/main/kotlin/org/sempods/pods/write-through.md#resource-boundary--no-blank-nodes-rfc-3987-iris-only)),
and its reads are current because the server is the only writer.

A store with its own log owes the same contract: the head condition, the net delta, a record only for
a commit that happened, and the sequence in its answer. A log written by recording every add and
delete call does not meet it. It repeats adds of present quads and deletes of absent ones, it
records an update even when its batch aborts afterwards, it names no pod, and its writer answers
without a position.

### One writer per pod

The server provides the single writer: the pod layer serializes a pod's write blocks, and with
several server replicas one replica holds a pod's writer role. The role moves by controlled
handover, with a write pause; there is no automatic failover. A replica that did not notice it lost
the role is stopped by the head condition.

The in-memory backend needs this anyway. Each replica would otherwise hold its own copy of the pod.

## Change records

### The record

One record per commit that changed something:

| Field | Meaning |
|---|---|
| pod | The `PodId` |
| sequence | The pod's next number, without gaps, from 1 |
| previous | The sequence before it, so a reader can check the chain |
| change | Either the net data change, as quads with their context, or a context lifecycle event: created or removed |
| time | The commit time |

A data change adds no quad that was present and deletes none that was absent. A context lifecycle
event is a record of its own, so deleting an empty context leaves a trace too. Grants and media
assignments are not in the journal; they stay in their own stores, and restoring a whole pod is the
deployment's work ([deployment responsibilities](../concepts/modularity.md#deployment-and-upgrades)).

The actor and a request id can join later; `PodChangeSet` already notes the actor as missing.

A large commit, such as dropping a big context, can be split into parts of bounded size under one
sequence. The last part closes the commit; a consumer applies the parts once the closing part has
arrived.

The sequence belongs to the pod. It survives a pod moving to another backend, and a reader sees a
missed record as a gap. A store's own position, such as a log offset, sits beside it for
checkpoints and never identifies a change.

On the wire a record can be [RDF Patch](https://jena.apache.org/documentation/rdf-patch/): `A` and
`D` rows for the quads, headers for pod and sequence. RDF Patch's own `id`/`prev` header pair links
records but does not number them, so the sequence is a header of its own.

### Recovery

A snapshot carries the sequence it was taken at and a check of its content. Recovery loads the latest
snapshot and replays the records after it. A gap in the sequence reports a lost record. A snapshot
that fails its content check reports lost snapshot rows, which `resourceRowCount` reports today; the
count can go once snapshots check their content.

### Consumers

Everything that reads the journal is a consumer: snapshots, a search index, replication. A consumer
never undoes a commit.

A write that must not answer before a consumer has its record waits until that consumer's checkpoint
reaches the receipt's sequence, up to a deadline. At the deadline the answer is "committed, consumer
pending", and the caller may wait again.

## Routing

A router implements `PodGraphStores`. Backends are named in configuration. A pod's backend name is
stored with the pod in the registry and set when the pod is created. A backend may itself hold many
pods, one dataset each or one dataset with each pod's graphs; the router does not know which.

## Remote stores over SPARQL 1.1 Protocol

- The scope travels as `default-graph-uri` and `named-graph-uri`. [`SPS-SPARQL-008`](https://github.com/sempods/sempods-spec/blob/main/spec/core/sparql.md#SPS-SPARQL-008)
  needs this dataset to win over `FROM` and `FROM NAMED` in the query text. Whether it does is
  checked per store before the store is used.
- Reads go to the store's writer, or to a replica that has applied the pod's head. A replica that
  lags behind would break a read after a write.
- [SPARQL 1.1 Update](https://www.w3.org/TR/sparql11-update/) asks a store to apply a request
  atomically, but does not require it. A store that does not can show readers half a commit until
  the apply completes. The contract test kit measures this per store.
- The time limit ([`SPS-SPARQL-019`](https://github.com/sempods/sempods-spec/blob/main/spec/core/sparql.md#SPS-SPARQL-019))
  needs a timeout against the remote store. [#404](https://github.com/sempods/sempods-kotlin/issues/404)
  owns what a timed-out query answers.
- Some stores keep literals by value. [TDB](https://jena.apache.org/documentation/tdb/value_canonicalization.html)
  returns `"01"^^xsd:integer` as `"1"`, so a representation and its tag change when a pod moves onto
  it. The contract test kit measures lexical fidelity, and a backend declares whether it keeps it.

## Open questions

- Where the pod's head is recorded apart from the journal, so that losing the journal's last records
  is visible ([#143](https://github.com/sempods/sempods-kotlin/issues/143)).
- How a controlled handover moves the writer role between replicas
  ([#534](https://github.com/sempods/sempods-kotlin/issues/534)).
- Whether a store must keep the lexical form of literals. That is a question for sempods-spec,
  together with a change feed clients can read and a `503` while a pod moves between backends.
