# Graph store seam

> **Disposition: proposed — the seam and the write block are implemented, and the in-memory
> backend's commits are decided in the journal and recovered from the restart base; split records,
> deleting records, other consumers and the other backends are not.** [Issue #531](https://github.com/sempods/sempods-kotlin/issues/531)
> owns the decisions, the iterations and the adoption links; [#532](https://github.com/sempods/sempods-kotlin/issues/532)
> adopted the reads, [#540](https://github.com/sempods/sempods-kotlin/issues/540) the writes,
> [#143](https://github.com/sempods/sempods-kotlin/issues/143) the journal. Current behaviour is in
> [`write-through.md`](../../sempods-server/src/main/kotlin/org/sempods/pods/write-through.md) and the
> [seam table](../concepts/modularity.md#seams-that-exist).

A pod's store can be any of these backends:

- an RDF4J Sail, in memory or native;
- a remote store reached over SPARQL 1.1 Protocol;
- a store whose single writer publishes each commit to a log;
- a router that sends each pod to one of the others.

A write is decided when the pod's head moves to its change record, the next number of the pod's
sequence. The store applies it afterwards.

## Constraints from the specification

| Requirement | What it means for the seam |
|---|---|
| [`SPS-SPARQL-006`](https://github.com/sempods/sempods-spec/blob/main/spec/core/sparql.md#SPS-SPARQL-006), [`SPS-CRUD-056`](https://github.com/sempods/sempods-spec/blob/main/spec/core/lod-crud.md#SPS-CRUD-056) | CRUD is the only write path a client has. SPARQL Update and the Graph Store Protocol are protocols between the server and a backend, never routes. |
| [`SPS-CRUD-013`](https://github.com/sempods/sempods-spec/blob/main/spec/core/lod-crud.md#SPS-CRUD-013) | No write spans contexts in one operation, at any layer. Each change names one context. |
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

The seam is in place: `PodGraphStores.forPod` hands out a pod's `PodGraphStore`, each read takes an
explicit `GraphScope`, and `commit` applies one `GraphChange` — a net `Delta` of one context, or a
`DropContext` — and answers with a `CommitReceipt` of what changed. `create` and `drop` set a pod's
store up and remove it. The KDoc in `org.sempods.pods.store.spi` is the contract,
`PodGraphStoresContractTest` checks it, and the [seam table](../concepts/modularity.md#seams-that-exist)
says who binds it. The seam is keyed by `PodRef`: the callers hold the pod the credentials carry,
and a deployment's own store may address its pods by name.

What remains is the sequence: the receipt carries it once the journal exists
([#143](https://github.com/sempods/sempods-kotlin/issues/143)), and an empty delta takes no number.

### The write block

The write block is in place
([`write-through.md`](../../sempods-server/src/main/kotlin/org/sempods/pods/write-through.md#the-write-block)):
the pod layer reads at the head, decides, stages the net delta and commits it, while no other write
to the pod runs. What remains is the writer role across replicas (§"One writer per pod").

No transaction spans several requests to a store, so plain SPARQL 1.1 Protocol is enough for a
remote backend.

## The commit

The journal is the pod's ordered list of change records, and the head names the last one decided
(§"The head"). A commit runs in this order:

1. **Delta.** The write block computes the net delta against the state it read at the head.
2. **Stage.** It writes the record under `head + 1`. A record above the head is not decided, so
   the pod's one writer (§"One writer per pod") replaces a record it finds staged there.
3. **Decide.** It moves the head to `head + 1` in one atomic update, on the condition that the head
   still names the sequence it read and this writer. Once the head has moved, the write happened.
4. **Apply.** The store applies the record. Readers see the change from here on.
5. **Receipt.** The pod layer answers.

A failed or unanswered apply is repeated before the pod serves the next request. A store that
applies by consuming the journal ([#538](https://github.com/sempods/sempods-kotlin/issues/538))
applies on its own: the receipt follows the decision, and §"Reads behind the head" says what a reader
sees.

### Invariants

Every backend keeps these. The known way is one way to keep an invariant, and the Fuseki spike in
[#536](https://github.com/sempods/sempods-kotlin/issues/536) tries it before an iteration builds it.
Each counterexample is a test that every backend passes, in the contract test kit or in the issue
named.

| | Invariant | Known way | Counterexample |
|---|---|---|---|
| R1 | A replaced writer decides nothing more. | A handover moves the head to a record that names the new writer. The old writer's next decision then fails on the head's condition, whenever its staged record arrives, and a writer that reads a handover it did not make stops. | The old writer's first decision after a handover, also when its staged record arrives after the records around the handover were deleted ([#534](https://github.com/sempods/sempods-kotlin/issues/534), [#143](https://github.com/sempods/sempods-kotlin/issues/143)) |
| R2 | The store holds what the journal says. | The writer reads the touched resources at the head and computes their target state itself; a Sail does both in its open transaction. A backend on a store that keeps literals by value canonicalizes the delta before the record is staged. | Writing `"01"^^xsd:integer` to a store that keeps `"1"` (kit, [#536](https://github.com/sempods/sempods-kotlin/issues/536)) |
| R3 | A late apply changes nothing. | The store keeps the last applied sequence with its data and applies record *n* only on top of *n* − 1. Over SPARQL that is one `DELETE … INSERT … WHERE` request conditioned on that marker. | Apply 18, then 19, then 18 again (kit) |
| R4 | Readers see only complete states ([RFC 5789 §2](https://www.rfc-editor.org/rfc/rfc5789#section-2)). | The store applies a record atomically. A store that cannot is not eligible as a backend. | A GET while a PATCH applies (kit, [#536](https://github.com/sempods/sempods-kotlin/issues/536)) |
| R5 | A write is decided at most once. | Each record carries an internal id of the write, and the head names the id of the record at it. A writer that lost the answer to its decision reads the head. | The answer to the head's move is lost ([#143](https://github.com/sempods/sempods-kotlin/issues/143)) |
| R6 | A large commit is applied whole or not at all. | Dropping a context is one pattern `DELETE` conditioned on the marker, so the apply stays small. Every part is staged before the head moves, and replay applies a split record only when all its parts are there. | A middle part is missing from a record the head has passed ([#143](https://github.com/sempods/sempods-kotlin/issues/143)) |
| R7 | A context's removal takes effect with exactly one record. | One record carries the removal and the removed quads. The registry row goes after it, and [#541](https://github.com/sempods/sempods-kotlin/issues/541) makes that step resumable. | A crash between the head's move and the registry ([#143](https://github.com/sempods/sempods-kotlin/issues/143), [#541](https://github.com/sempods/sempods-kotlin/issues/541)) |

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
| sequence | The pod's next number, without gaps. Record 0 starts the chain (§"Recovery") |
| previous | The sequence before it, so a reader can check the chain |
| write id | An internal id of the write (R5) |
| change | One of: the net data change as quads with their context; a context created; a context removed, with the quads it removes (R7); a handover naming the new writer (R1) |
| state | A hash of all the pod's quads after this record (§"Recovery") |
| time | The commit time |

A data change adds no quad that was present and deletes none that was absent. Creating or removing
a context is a record, so removing an empty context leaves a trace too. Grants and media
assignments are not in the journal; they stay in their own stores, and restoring a whole pod is the
deployment's work ([deployment responsibilities](../concepts/modularity.md#deployment-and-upgrades)).

The actor can join later; `PodChangeSet` already notes it as missing.

A large record, such as a big context's removal, is split into parts of bounded size under one
sequence. All parts are staged before the head moves, and each names how many there are (R6).

The sequence belongs to the pod. It survives a pod moving to another backend, and a reader sees a
missed record as a gap. A store's own position, such as a log offset, sits beside it for
checkpoints and never identifies a change.

On the wire a record can be [RDF Patch](https://jena.apache.org/documentation/rdf-patch/): `A` and
`D` rows for the quads, headers for pod and sequence. RDF Patch's own `id`/`prev` header pair links
records but does not number them, so the sequence is a header of its own.

### The head

One document per pod, apart from the journal, holds the head: the sequence decided last, the write
id of its record, the pod's writer and the state hash after it. One atomic update of that document decides a write
(§"The commit"), so no transaction spans two documents. A head above the last record in the journal
reports a lost tail.

### Recovery

A store that keeps its data, such as the native Sail, replays the records after its marker (R3).

A store that loses its data on restart, such as the in-memory one, starts from its **restart base**:
a consumer (§"Consumers") that keeps the pod's quads as rows, one per resource and context, with the
sequence it has applied as its checkpoint. Recovery loads the rows, replays the records after the
checkpoint up to the head, and checks the state it reached against the head's hash. The rows may
already hold part of the record after the checkpoint, when the base crashed before it moved the
checkpoint. Replaying that record leaves the same state, so the check waits for the head.

**Record 0** starts a pod's chain. It changes nothing and carries the hash of the state the pod
starts from, empty for a new pod. The rows the server writes today become the restart base at
sequence 0: the first load checks them against `resourceRowCount` as today, then writes record 0
with their hash and sets the head to it. From then on the hash replaces the count.

A gap below the head reports a lost record, and a record above the head is not decided and is
deleted. A state that does not match its record's hash reports lost or changed rows. Both name pod
and sequence.

The hash is the sum, modulo 2²⁵⁶, of the SHA-256 of each quad's line in canonical N-Quads
([RDF Dataset Canonicalization](https://www.w3.org/TR/rdf-canon/)). A pod has no blank nodes, so no
quad needs a new label. Two spellings of one literal, such as `"é"` and `"\u00E9"`, give one line
and one hash. The writer updates the sum from the net delta alone, since a record adds only absent
quads and removes only present ones. The hash finds loss and damage; it does not stop someone who
can write rows.

The restart base, a backup and a replica keep all of a pod's quads and check their state this way.
A consumer that keeps a projection, such as a search index, cannot rebuild the quads from it. It
checks itself by its own means, or it is rebuilt from an image.

### Consumers

Everything that reads the journal is a consumer: the restart base, a backup, a replica, a search
index. A consumer reads a pod's records in order from its checkpoint, applies each, and then moves
the checkpoint. After a crash between the two it receives those records again. So a consumer stores
its effect and its checkpoint together, or keeps an effect that is safe to repeat. A set of quads is
safe: records are net, so applying them again in order up to the head reaches the same state. A
count of terms is not. A consumer never undoes a commit.

A consumer is required or optional. The restart base of a store that loses its data is required. A
backup, a replica or an index is optional.

- A record is deleted once the store's marker (R3) and every required consumer's checkpoint are
  past it. The record a checkpoint names stays, so a consumer that has applied everything still has
  the hash to check against.
- An optional consumer holds deletion back up to a bound. Behind the bound it starts again from an
  image of the pod at a sequence and reports that it did.
- An image is taken at a sequence *c*. The new consumer holds deletion from *c* on before the image
  is read, so the records after *c* stay for it. From the restart base, the base applies nothing
  while its rows are read, so they are exactly the state at *c*. From a store that keeps its data,
  the statements and the marker are read in one request.

A backup is an optional consumer that writes to another place and keeps states longer than the
journal does. It reads the journal the way the restart base does; where it writes and how long it
keeps a state are its own.

| Counterexample | Issue |
|---|---|
| A crash after the restart base wrote a record's rows and before it moved its checkpoint: the restart reaches the head's state | [#143](https://github.com/sempods/sempods-kotlin/issues/143) |
| A row deleted from the restart base: recovery reports it against the hash | [#143](https://github.com/sempods/sempods-kotlin/issues/143) |
| An existing pod's first load with a row missing against `resourceRowCount`: reported before record 0 is written | [#143](https://github.com/sempods/sempods-kotlin/issues/143) |
| A literal written as `"é"` and as `"\u00E9"`: one hash | [#143](https://github.com/sempods/sempods-kotlin/issues/143) |
| A store without consumers at marker 10 while the head moves to 11: record 11 stays until the store has applied it | [#535](https://github.com/sempods/sempods-kotlin/issues/535) |
| An optional consumer behind the bound: it starts again from an image, reports it, and reaches the head's state | [#533](https://github.com/sempods/sempods-kotlin/issues/533) |
| An image taken while the restart base applies records: the new consumer reaches the head's state | [#533](https://github.com/sempods/sempods-kotlin/issues/533) |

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

- What a pod does once recovery reports a gap, a lost tail or a state that fails its hash: serve
  reads and refuse writes until an operator resolves it, or refuse both
  ([#143](https://github.com/sempods/sempods-kotlin/issues/143)).
- How requests reach a pod's writer, and how the write pause of a handover works
  ([#534](https://github.com/sempods/sempods-kotlin/issues/534)).
- Whether a store must keep the lexical form of literals. That is a question for sempods-spec,
  together with a change feed clients can read and a `503` while a pod moves between backends.
- What the sequence, the sequence a read names and the wait preference are called on the wire.
  Until sempods-spec takes them up, they are this server's extension, and a client that relies on
  one checks the sequence the response carries.
