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
  naming another pod's context reads nothing. A query sees context IRIs only: `GRAPH ?g` binds
  contexts, and `GRAPH <c>` sees all of a context's internal graphs.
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

1. **Delta.** The writer computes the net delta of the change set against the store's state at the
   head.
2. **Append.** It appends the record under `head + 1`, on the condition that the head is still the
   one it read. The append is the decision: once it succeeds, the write happened.
3. **Apply.** The store applies the record. Readers see the change from here on.
4. **Receipt.** The pod layer answers.

A failed or unanswered apply is repeated before the pod serves the next request. A store that
applies by consuming the journal ([#538](https://github.com/sempods/sempods-kotlin/issues/538))
applies on its own: the receipt follows the append, and §"Reads behind the head" says what a reader
sees.

### Invariants

Every backend keeps these. The known way is one way to keep an invariant, and the Fuseki spike in
[#536](https://github.com/sempods/sempods-kotlin/issues/536) tries it before an iteration builds it.
Each counterexample is a test that every backend passes, in the contract test kit or in the issue
named.

| | Invariant | Known way | Counterexample |
|---|---|---|---|
| R1 | A replaced writer appends nothing more. | A handover appends a record that names the new writer. The old writer's next append then collides on the unique index `(pod, sequence)`, and a writer that reads a handover it did not make stops. | The old writer's first append after a handover ([#534](https://github.com/sempods/sempods-kotlin/issues/534), [#143](https://github.com/sempods/sempods-kotlin/issues/143)) |
| R2 | The store holds what the journal says. | The writer reads the touched resources at the head and computes their target state itself; a Sail does both in its open transaction. A backend on a store that keeps literals by value canonicalizes the delta before the append. | Writing `"01"^^xsd:integer` to a store that keeps `"1"` (kit, [#536](https://github.com/sempods/sempods-kotlin/issues/536)) |
| R3 | A late apply changes nothing. | The store keeps the last applied sequence with its data and applies record *n* only on top of *n* − 1. Over SPARQL that is one `DELETE … INSERT … WHERE` request conditioned on that marker. | Apply 18, then 19, then 18 again (kit) |
| R4 | Readers see only complete states ([RFC 5789 §2](https://www.rfc-editor.org/rfc/rfc5789#section-2)). | The store applies a record atomically. A store that cannot is not eligible as a backend. | A GET while a PATCH applies (kit, [#536](https://github.com/sempods/sempods-kotlin/issues/536)) |
| R5 | A write is decided at most once. | Each record carries an internal id of the write. A writer whose append answer was lost looks the record up by that id. | The append's answer is lost ([#143](https://github.com/sempods/sempods-kotlin/issues/143)) |
| R6 | A large commit is applied whole or not at all. | Dropping a context is one pattern `DELETE` conditioned on the marker, so the apply stays small. Replay applies a split record only when all its parts are there. | A middle part is missing while the closing part is there ([#143](https://github.com/sempods/sempods-kotlin/issues/143)) |
| R7 | A context's removal takes effect with exactly one record. | One record carries the removal and the removed quads. The registry row goes after it, and [#541](https://github.com/sempods/sempods-kotlin/issues/541) makes that step resumable. | A crash between the append and the registry ([#143](https://github.com/sempods/sempods-kotlin/issues/143), [#541](https://github.com/sempods/sempods-kotlin/issues/541)) |

A store with its own log is the journal itself and keeps the same invariants. It also names the pod
and answers each write with its sequence. A log that records every add and delete call is not net
(§"Change records"), and it keeps the record of an update whose batch aborts afterwards, which breaks
R2.

### One writer per pod

The server provides the single writer: the pod layer serializes a pod's write blocks, and with
several server replicas one replica holds a pod's writer role. The role moves by controlled
handover with a write pause (R1); there is no automatic failover.

The in-memory backend needs this anyway. Each replica would otherwise hold its own copy of the pod.

## Change records

### The record

One record per commit that changed something, and one per handover:

| Field | Meaning |
|---|---|
| pod | The `PodId` |
| sequence | The pod's next number, without gaps, from 1 |
| previous | The sequence before it, so a reader can check the chain |
| write id | An internal id of the write (R5) |
| change | One of: the net data change as quads with their context; a context created; a context removed, with the quads it removes (R7); a handover naming the new writer (R1) |
| time | The commit time |

A data change adds no quad that was present and deletes none that was absent. Creating or removing
a context is a record, so removing an empty context leaves a trace too. Grants and media
assignments are not in the journal; they stay in their own stores, and restoring a whole pod is the
deployment's work ([deployment responsibilities](../concepts/modularity.md#deployment-and-upgrades)).

The actor can join later; `PodChangeSet` already notes it as missing.

A large record, such as a big context's removal, is split into parts of bounded size under one
sequence. Appending the closing part decides the commit, and the closing part holds the count and a
checksum of the parts (R6).

The sequence belongs to the pod. It survives a pod moving to another backend, and a reader sees a
missed record as a gap. A store's own position, such as a log offset, sits beside it for
checkpoints and never identifies a change.

On the wire a record can be [RDF Patch](https://jena.apache.org/documentation/rdf-patch/): `A` and
`D` rows for the quads, headers for pod and sequence. RDF Patch's own `id`/`prev` header pair links
records but does not number them, so the sequence is a header of its own.

### Recovery

A snapshot carries the sequence it was taken at and a check of its content. Recovery loads the latest
snapshot and replays the records after it; a store that keeps its data, such as the native Sail,
replays only the records after its marker (R3). A gap in the sequence reports a lost record. A snapshot
that fails its content check reports lost snapshot rows, which `resourceRowCount` reports today; the
count can go once snapshots check their content.

### Consumers

Everything that reads the journal is a consumer: snapshots, a search index, replication. A consumer
never undoes a commit.

A write that must not answer before a consumer has its record waits until that consumer's checkpoint
reaches the receipt's sequence, up to a deadline. At the deadline the answer is "committed, consumer
pending", and the caller may wait again.

## Reads behind the head

A store that applies a record after the receipt can answer a read from a state behind the pod's
head: a replica of a remote store, or a store that consumes the journal. It keeps each pod's last
applied sequence with its data (R3), so the server knows how far behind it is.

- **The write block reads at the head.** It reads the store's applied state and adds the writer's
  records that the store has not applied yet. A precondition is decided on that state. A client that
  read an older state gets `412` and reads again.
- **Every response carries a sequence:** a write its record's, or the head when nothing changed; a
  read the one its store had applied.
- **A read may name a sequence.** It is then served from a state at or past it. The server waits up
  to a deadline and then answers `503` with `Retry-After`. A read that names none may see an older
  state.
- **A write may ask to wait** with a [`Prefer`](https://www.rfc-editor.org/rfc/rfc7240) preference.
  It answers once every store that serves reads has applied the record, as in §"Consumers". At the
  deadline it answers as every finished write does
  ([`SPS-CRUD-033`](https://github.com/sempods/sempods-spec/blob/main/spec/core/lod-crud.md#SPS-CRUD-033)),
  without `Preference-Applied`.
- **The read seam takes the sequence** as an argument of each read.

A client writes, and two readers follow:

```text
PUT …/notes/1                    → 201  sequence 43
GET …/notes/1                    → 200  sequence 41   a reader that names no sequence
GET …/notes/1   at least 43      → 200  sequence 43   the client that wrote, once the store has 43
```

A client that sends back the last sequence it saw never reads an older state again. A store that
applies before the receipt, such as a Sail, reads at the head and meets every named sequence at
once.

## Routing

A router implements `PodGraphStores`. Backends are named in configuration. A pod's backend name is
stored with the pod in the registry and set when the pod is created. A backend may itself hold many
pods, one dataset each or one dataset with each pod's graphs; the router does not know which.

## Remote stores over SPARQL 1.1 Protocol

- The scope travels as `default-graph-uri` and `named-graph-uri`. [`SPS-SPARQL-008`](https://github.com/sempods/sempods-spec/blob/main/spec/core/sparql.md#SPS-SPARQL-008)
  needs this dataset to win over `FROM` and `FROM NAMED` in the query text. Whether it does is
  checked per store before the store is used.
- The writer reads a change set's prior state from the store (R2). That read is exact because a
  resource is its own-subject statements and blank nodes are forbidden
  ([`write-through.md`](../../sempods-server/src/main/kotlin/org/sempods/pods/write-through.md#resource-boundary--no-blank-nodes-rfc-3987-iris-only)),
  and current because the server is the only writer.
- A read goes to the store's writer or to a replica. A read that names a sequence goes to one that
  has applied it (§"Reads behind the head").
- [SPARQL 1.1 Update](https://www.w3.org/TR/sparql11-update/) asks a store to apply a request
  atomically without requiring it. A backend must (R4).
- The time limit ([`SPS-SPARQL-019`](https://github.com/sempods/sempods-spec/blob/main/spec/core/sparql.md#SPS-SPARQL-019))
  needs a timeout against the remote store. [#404](https://github.com/sempods/sempods-kotlin/issues/404)
  owns what a timed-out query answers.
- Some stores keep literals by value: [TDB](https://jena.apache.org/documentation/tdb/value_canonicalization.html)
  returns `"01"^^xsd:integer` as `"1"`. A backend on such a store canonicalizes the delta (R2) and
  declares it. Clients then read the canonical form, and a representation and its tag change when a
  pod moves onto that store.

## Open questions

- Where the pod's head is recorded apart from the journal, so that losing the journal's last records
  is visible ([#143](https://github.com/sempods/sempods-kotlin/issues/143)).
- How requests reach a pod's writer, and how the write pause of a handover works
  ([#534](https://github.com/sempods/sempods-kotlin/issues/534)).
- Whether a store must keep the lexical form of literals. That is a question for sempods-spec,
  together with a change feed clients can read and a `503` while a pod moves between backends.
- What the sequence, the sequence a read names and the wait preference are called on the wire.
  Until sempods-spec takes them up, they are this server's extension, and a client that relies on
  one checks the sequence the response carries.
