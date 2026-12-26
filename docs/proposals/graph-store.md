# Graph store seam

> **Disposition: proposed — the seam and the write block are implemented, and every write is
> decided in the pod layer's journal: the in-memory backend recovers from the restart base, a store
> that keeps its statements applies each record with its marker and replays from it; split records
> and records deleted behind the store are implemented, and so is the LMDB backend
> (`sempods-graph-store-sail-lmdb`); other consumers are not.** [Issue #531](https://github.com/sempods/sempods-kotlin/issues/531)
> owns the decisions, the iterations and the adoption links; [#532](https://github.com/sempods/sempods-kotlin/issues/532)
> adopted the reads, [#540](https://github.com/sempods/sempods-kotlin/issues/540) the writes,
> [#143](https://github.com/sempods/sempods-kotlin/issues/143) the journal, and
> [#535](https://github.com/sempods/sempods-kotlin/issues/535) moved it to the pod layer and added the
> LMDB backend. Current behaviour is in
> [`write-through.md`](../../sempods-server/src/main/kotlin/org/sempods/pods/write-through.md) and the
> [seam table](../concepts/modularity.md#seams-that-exist).

The design targets persistent stores such as RDF4J's LmdbStore or a remote SPARQL store.
The in-memory Sail exercises the same write path and also needs a way to reconstruct its
data on restart.

Every live commit that changes state takes a record, even on a pod with no subscribers
([D5 in #531](https://github.com/sempods/sempods-kotlin/issues/531)). The sempods journal
provides the default implementation. A write is decided when the pod's head moves to its
change record. A persistent store can apply that record directly with no registered consumers.
How far back a new consumer can read depends on
[retention](#consumers). The pod layer can share ordering, replay and checkpoint handling
across adapters. The backend must read a consistent state and apply a change with its marker.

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
4. **Apply.** The primary store applies the record and advances its marker atomically (R3).
5. **Receipt.** The pod layer answers.

If the apply fails or its answer is lost, the writer checks the marker and replays any missing
records before serving the next request. With asynchronous apply, the pod layer may issue the
receipt after the decision if the writer can still read at the head
(see [Reads behind the head](#reads-behind-the-head)).
Either approach can use the sempods journal.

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
| R7 | A context's removal takes effect with one record that carries the removed quads. | One record carries the removal and the removed quads. The registry row goes after it, and a removal that stops before then is resumed. The row notes the decided drop, and a resumed removal skips it; a stop between the two leaves a second record that removes nothing ([#541](https://github.com/sempods/sempods-kotlin/issues/541)). | A crash between the head's move and the registry ([#143](https://github.com/sempods/sempods-kotlin/issues/143), [#541](https://github.com/sempods/sempods-kotlin/issues/541)) |

### A store's own log

A backend can replicate its data and marker internally while sempods decides the write.
Only a backend that takes over the decision needs the extension in
[#538](https://github.com/sempods/sempods-kotlin/issues/538). Its log then serves as the pod's
sole journal. The same R1–R7 tests apply. The log must decide against the expected head and
writer, expose the committed net change for that pod and return its sequence. A log of individual
add and delete calls can include operations from a batch that later aborts. Replaying those
operations would break R2.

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

The actor can join later.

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

A persistent store checks that its marker and the records up to the head connect without
gaps, then replays the unapplied records (R3). The marker protects these records from
deletion even when the pod has no consumers. A full hash check can run periodically against
a consistent snapshot at a known sequence. That saves a scan on each load at the cost of
detecting some damage later.

A store that loses its data on restart, such as the in-memory one, starts from its **restart base**:
a consumer (§"Consumers") that keeps the pod's quads as rows, one per resource and context, with the
sequence it has applied as its checkpoint. Recovery loads the rows, replays the records after the
checkpoint up to the head, and checks the state it reached against the head's hash. The rows may
already hold part of the record after the checkpoint, when the base crashed before it moved the
checkpoint. Replaying that record leaves the same state, so the check waits for the head.

**Record 0** carries the hash of the starting state. An ordinary new pod starts empty.
For an existing pod entering the journal, the first load checks its rows against
`resourceRowCount` before making them the restart base at 0. Record 0 keeps the shortfall, and
every load reports it again. For a populated new pod see
[Initial data before activation](#initial-data-before-activation).

The head's own hash can verify state at the head. Checking that its record exists separately
detects a lost tail for consumers. A checkpoint ahead of the head, or evidence of earlier
commits with no head, signals an inconsistent restore. Starting again at 0 could overwrite
those commits. The highest surviving record could have been staged without a decision.

Recovery reports the pod and sequence, tries a verified copy with contiguous replay and checks
the result against the head. A copy at 43 can restore the data even if record 42 is missing.
A consumer that needs 42 still has a gap.

**Option for irreparable loss.** With a trusted head and a deployment policy that authorizes
acceptance, recovery could decide a `Loss` record at the next sequence. If the head is 43 and
the last recoverable state is 41, record 44 would identify the lost interval 42–43 and the
hash of the accepted state. Recovery would also need a durable copy of that state. Temporary
unavailability alone cannot establish loss.

A consumer at 41 stops before 42. It needs to discover the loss independently of sequential
replay, even after old records have been deleted. A request requiring 42 cannot count 44 as
proof that 42 survived. So `Loss` records stay, as record 0 does. A consumer that finds 42
missing looks for the first `Loss` record whose interval covers 42 and reports the break at
once. A read whose minimum falls in a lost interval is checked against the same records and
answered as one that cannot be met. Nothing deletes a `Loss` record, so both checks hold after
retention and after a restart.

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

The restart base, a backup, a replica and a domain listener can share one ordered reader
([#533](https://github.com/sempods/sempods-kotlin/issues/533)). Each has a checkpoint per pod.
The reader delivers complete, decided records in sequence after that checkpoint. Delivery is
at least once. A crash after applying a record and before advancing the checkpoint causes
redelivery. The consumer must either commit both together or make the effect safe to repeat.
It can use the pod and record identity to deduplicate a notification. A consumer never undoes
a commit.

**Retention** determines how long the journal must wait. Required consumers hold records from
their checkpoint until they advance. Optional consumers hold them up to a bound. Delete a
regular change record only once the store's marker and every required checkpoint are past it
and no optional consumer still holds it. Keep record 0 and the hash at each protected checkpoint.
The restart base is required for the in-memory store. An optional backup can keep its own copies
in a separate store much longer.

**Recovery after a gap** depends on what the consumer promises. Report the pod and first missing
sequence before taking either path.

- A replica or an index that needs only the current state can install a verified image, report
  the new checkpoint and resume after it.
- A listener that needs every change must raise an alert and keep its last good checkpoint
  while the missing records are sought. If 42 adds a member and 43 removes them, an image
  at 43 cannot tell the listener to send both notifications. If replay is impossible, end that
  subscription with a reported gap. A fresh subscription can explicitly start at a later image.

Take an image from the primary store. Protect the journal tail before copying and capture the
statements and their exact applied sequence *c* together, under the write lock for the
in-memory store or in one consistent snapshot for a persistent store. Verify the image and
the availability of the tail before resuming at *c* + 1.

| Counterexample | Issue |
|---|---|
| A crash after the restart base wrote a record's rows and before it moved its checkpoint: the restart reaches the head's state | [#143](https://github.com/sempods/sempods-kotlin/issues/143) |
| A row deleted from the restart base: recovery reports it against the hash | [#143](https://github.com/sempods/sempods-kotlin/issues/143) |
| An existing pod's first load with a row missing against `resourceRowCount`: record 0 keeps the shortfall, and every load reports it | [#143](https://github.com/sempods/sempods-kotlin/issues/143) |
| A literal written as `"é"` and as `"\u00E9"`: one hash | [#143](https://github.com/sempods/sempods-kotlin/issues/143) |
| A store without consumers at marker 10 while the head moves to 11: record 11 stays until the store has applied it | [#535](https://github.com/sempods/sempods-kotlin/issues/535) |
| An index and a listener both miss 42. The index rebuilds at 43. The listener reports 42 and keeps its checkpoint at 41. | [#533](https://github.com/sempods/sempods-kotlin/issues/533) |
| A write arrives during an image copy. The image and replay from the next sequence reach the head's state. | [#533](https://github.com/sempods/sempods-kotlin/issues/533) |

A write that must not answer before a consumer has its record waits until that consumer's checkpoint
reaches the receipt's sequence, up to a deadline. At the deadline the answer is "committed, consumer
pending", and the caller may wait again.

## Reads behind the head

**Proposed refinement of [D8](https://github.com/sempods/sempods-kotlin/issues/531).**
The default client guarantee is read-your-writes. A write returns its record's sequence,
or the head for a no-op. Within a session the client keeps the highest confirmed write
position for each pod and sends it as the minimum on subsequent reads. A later reply to
an earlier write cannot lower that minimum.

- **The write block reads at the head.** It reads the store's applied state and adds the writer's
  records that the store has not applied yet. An `If-Match` that fails against the current
  representation returns `412`, even if the tag still matches a replica.
- **A normal read reports a lower bound.** The server can read the applied marker before
  querying the same replica if it cannot regress or switch histories between the two reads.
  A retry on another replica must check its marker again. A marker read afterwards could
  overstate the result.
- **A minimum constrains routing.** Any reader, including the writer's store, must have
  applied the requested position in the same history. If the readers are behind, wait up
  to a deadline and then answer `503` with `Retry-After`. An ordinary read without a minimum
  may see an older complete state.
- **A write may ask to wait** with a [`Prefer`](https://www.rfc-editor.org/rfc/rfc7240) preference.
  It answers once every store that serves reads has applied the record, as in §"Consumers". At the
  deadline it answers as every finished write does
  ([`SPS-CRUD-033`](https://github.com/sempods/sempods-spec/blob/main/spec/core/lod-crud.md#SPS-CRUD-033)),
  without `Preference-Applied`.
- **The read seam takes the sequence** as an argument of each read.

The first reader has no minimum. The writer's client requires at least 43.

```text
PUT …/notes/1                    → 201  committed at 43
GET …/notes/1                    → 200  at least 41
GET …/notes/1   at least 43      → 200  at least 43
```

The first read could already include 43. A later read with a minimum of 41 could then
return 41. Monotonic reads would need a stronger guarantee. [Consumer images](#consumers)
always need an exact position, since replay starts at the next record.

## Routing

A router implements `PodGraphStores` ([#537](https://github.com/sempods/sempods-kotlin/issues/537)).
A deployment names backend instances. Two names can address separate Fuseki installations and a
third a different engine with an adapter that passes the same tests. The registry records a pod's
placement at creation. Changing the default affects new pods only. If a placement is unavailable,
the router reports the failure. Falling back to an empty store would hide the pod's data.
If a deletion cannot reach the store, keep the pod identity and placement until cleanup
is confirmed. Moving a pod requires a separate transfer.

Placement distributes pods. Within one placement, a backend can distribute a single pod's reads
across replicas under the [same freshness rules](#reads-behind-the-head). The pod still has one
writer. The deployment owns endpoint configuration, capacity and
[upgrades](../concepts/modularity.md#deployment-and-upgrades).

## Initial data before activation

[#573](https://github.com/sempods/sempods-kotlin/issues/573) explores an optional lifecycle
operation alongside `PodGraphStores.create`. The proposed first version covers pods that have
never been active. A deployment supplies a consistent starting state
and handles changes at the source during cutover. The store loads bounded batches into an
isolated target, one context per write, without a sempods record per resource. The backend
can still replicate those writes. Give each attempt an identity and condition activation
on the prepared attempt still owning the target. Requests cannot see a partial import.

For a new pod, verify the stored quads and the context inventory, including empty contexts.
Bind the inventory and the quad hash to record 0 before activation. A volatile store also
needs its restart base at 0. A replica has no marker until it installs the verified image.
Only then can it publish marker 0. Record 0 can verify a copy but cannot reconstruct it.
Consumers can start from that image and follow live changes from 1, with no events for the
initial contents. Every live write uses the regular commit path.

## Remote stores over SPARQL 1.1 Protocol

- The scope travels as `default-graph-uri` and `named-graph-uri`. [`SPS-SPARQL-008`](https://github.com/sempods/sempods-spec/blob/main/spec/core/sparql.md#SPS-SPARQL-008)
  needs this dataset to win over `FROM` and `FROM NAMED` in the query text. Whether it does is
  checked per store before the store is used.
- The writer reads a change set's prior state at the head (R2). A resource is its own-subject
  statements and blank nodes are forbidden
  ([`write-through.md`](../../sempods-server/src/main/kotlin/org/sempods/pods/write-through.md#resource-boundary--no-blank-nodes-rfc-3987-iris-only)),
  so the writer can read the exact set of statements for each resource.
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

- How much history should a deployment retain beyond the positions needed for recovery
  and registered consumers ([#533](https://github.com/sempods/sempods-kotlin/issues/533))?
- What evidence distinguishes irreparable loss from a temporarily unavailable copy, and which
  deployment policy may accept it ([#143](https://github.com/sempods/sempods-kotlin/issues/143))?
  Until then the pod answers `503`
  ([`write-through.md`](../../sempods-server/src/main/kotlin/org/sempods/pods/write-through.md#when-the-store-is-not-at-the-head)).
- Can a previously active pod use the import path? How would its existing consumers and
  receipts survive a replacement of its data
  ([#573](https://github.com/sempods/sempods-kotlin/issues/573))?
- How requests reach a pod's writer, and how the write pause of a handover works
  ([#534](https://github.com/sempods/sempods-kotlin/issues/534)).
- Whether a store must keep the lexical form of literals. That is a question for sempods-spec,
  together with a change feed clients can read and a `503` while a pod moves between backends.
- What the sequence, the sequence a read names and the wait preference are called on the wire.
  Until sempods-spec takes them up, they are this server's extension, and a client that relies on
  one checks the sequence the response carries.
