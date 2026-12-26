# The pod's journal and write path (IST)

Current pod write behavior. [#531](https://github.com/sempods/sempods-kotlin/issues/531) owns the
graph store's redesign; the design is the
[graph store proposal](../../../../../../../docs/proposals/graph-store.md).

## Principle

A pod's **journal** decides each write. A write happened once the pod's head moved to its change
record; the store applies it afterwards. Three collections hold it (package `journal`):

- `journal` — the change records, one per commit that changed something and one per context's
  removal, numbered per pod without gaps. Record 0 starts the chain. A record over 15 MiB of N-Quads
  is stored in parts, one document each. Only record 0 and the records from the store's position up
  to the head are kept: from the restart base's checkpoint for the in-memory store, from the
  sequence it applied for a kept store.
- `journal.heads` — one document per pod: the sequence decided last, the write id of its record, the
  pod's writer and the state hash after it.
- `journal.checkpoints` — how far each consumer of the journal has applied it.

Every write to them waits for a majority's on-disk journal (`WriteConcern.MAJORITY` with `j`),
whatever the connection string asks for. A decided write has been answered, so it has to survive a
crash of MongoDB.

A pod's store is one of two kinds:

- **The in-memory store** (`MemoryStore` behind each `InMemoryPodRepository`) is volatile. It comes
  back from the **restart base**: the consumer of the journal that keeps the pod's quads as
  `resources` rows, one per `(resource, context)`, with its checkpoint.
- **A kept store**, such as `LmdbGraphStores` in
  [`sempods-graph-store-sail-lmdb`](../../../../../../../sempods-graph-store-sail-lmdb/README.md), keeps its statements and, beside them, the
  sequence of the last record it applied (`PodGraphStore.applied`). It moves both in one transaction
  (`apply`), so it needs no restart base. `ConnectionGraphStore` keeps the sequence as
  `<{pod}/_system/journal> rdf:value 7` in the graph of that IRI, outside the pod's contexts.

`JournaledStores` is the pod layer's way to either: it brings the store to the head before it is
read or written, and has the journal decide each write.

Pod media assignments, grants and the context registry are outside the journal. Their cascades live
in `ContextRemoval` and `SempodsFacade.deletePod`.

## Write flow

A write passes two layers: the pod layer decides what changes, the store applies it.

### The write block

A write runs in its pod's **write block** (`PodWriteBlocks`, one per process): a pod's blocks run
one at a time in this process, blocks of different pods side by side. The pod's create and delete
run in it too (see "Pod deletion" below). Inside it `PodFacade`:

1. reads the subject's statements in the one context the write names;
2. checks the write's preconditions against that read;
3. stages the net `GraphChange.Delta`: what the target state adds to the read, and what it drops;
4. asks the registry about the context: one being removed answers `409`, and a delta that adds
   statements also needs the context registered;
5. commits the delta, and moves the pod's `lastModifiedAt` when the receipt says the store changed.

An empty delta ends the write there, with no commit. A tag the response echoes is read in the same
block, after the commit. Where the store could not apply the write, that read can fail, and the tag
then comes from the first read and the receipt.

Without the block, two writes computed from the same read would each drop what the other changed,
and two conditional writes could both pass a precondition only one may. A store therefore sees one
commit at a time per pod. One process is the pod's one writer; with several replicas, the writer
role is [#534](https://github.com/sempods/sempods-kotlin/issues/534).

Every change names one context
([`SPS-CRUD-013`](https://github.com/sempods/sempods-spec/blob/main/spec/core/lod-crud.md#SPS-CRUD-013)).
Deleting a context (`ContextRemoval`) commits a `GraphChange.DropContext`; deleting a pod
goes through `PodGraphStores.drop` (see "Pod deletion" below).

### The commit

`JournaledStores.commit` hands the change to `JournalWriter`, in the pod's write block, and on the
in-memory store under its write lock:

1. **Net.** The store says what the change changes now (`PodGraphStore.net`): the statements of
   `added` it does not hold and those of `removed` it holds, or every statement of a dropped
   context. A delta that changes nothing ends here, with no record. On the in-memory store, a delta
   that would leave a restart base row over 15 MiB fails here too: the base could never write that
   row, and would stop at its record for good. A kept store that applied no record yet starts the
   pod's chain here: record 0 carries the hash of what it holds, and the store applies it. Where
   that fails, the write is not decided and answers `503`
   ([When the store is not at the head](#when-the-store-is-not-at-the-head)).
2. **Stage.** The writer writes the record under `head + 1`, with the state hash moved by the net
   delta. A large record goes in parts, part 0 first; each names its index and how many there are.
   A record above the head is not decided.
3. **Decide.** It moves the head to `head + 1` in one update of the head document, on the condition
   that the head still names the sequence it read and this writer. Once the head moved, the write
   happened.
4. **Apply.** The store applies the record, in one `SNAPSHOT` transaction, only on top of the record
   before it (R3): a kept store moves its sequence in the same transaction. Readers see the change
   from here on.
5. **Retention.** On the in-memory store, the restart base rewrites the rows of the resources and
   contexts the record touches, then moves its checkpoint and deletes the records below it. It takes
   the record as the writer holds it, and reads from the journal only the records below it that it
   has not applied yet. With the head at 9 and the checkpoint at 7, the journal holds records 0, 7,
   8 and 9. A kept store holds the record now, and the journal deletes the records below it: with
   the store at 9, records 0 and 9 stay. Record 0 stays, and so does the record at the store's
   position: a load at the head checks it is there.

Dropping a context always takes a record, so removing an empty context leaves a trace. One record
carries the removal and the quads it removes; the registry row goes after it. The commit holds those
quads once, as one model that the record, the receipt and the restart base share, beside their
N-Quads text while the record is staged. The in-memory store checks them against the context
statement by statement as it applies the record; a kept store checks that its receipt names them.

**A context's removal can be resumed.** `ContextRemoval` first marks the registry row
(`removingSince`), then runs the steps of `ContextRemovalSteps`: it revokes the grants, pulls the
media assignments, drops the context, revokes late grants and deletes the row. Every step is safe
to repeat. The whole removal runs in the pod's write block, so a write either commits before the mark or meets it, and a second `DELETE` of the
context waits until the first is done. It removes the row it found when it arrived, marked by its id,
so it then answers `404`, and a context created again under the IRI while it waited stays. While the mark stands, the context reads as gone, and a
creation under its IRI or any write to its statements answers `409`. A removal that stops halfway is
finished by the next `DELETE` of the context, or at the next start (`ContextRemovalResumption`, a
task of the server's `AsyncWork`), which resumes each marked row by its id: a context created
again under the IRI since is a new row and stays. Where a removal fails again, or the scan itself
fails, the task is scheduled again after 10 seconds, a minute and ten minutes. For example, a crash after the grants are revoked leaves the statements and the marked row;
the next start drops the statements and deletes the row.

Once the drop is decided, the row notes it (`statementsRemovedAt`), and a resumed removal skips the
drop. So the journal holds one record of the removal, however late it resumes. A stop between the
drop and that note leaves a second record, which removes nothing.

**One record per commit** is what makes a write all or nothing. Before the journal, one commit
became one row write per `(resource, context)`, and a failure part-way left the durable state a mix
of before and after. Now the head's one update decides the whole change, and every row follows from
the record.

### Failure semantics

| Where it fails | What happened | What follows |
|---|---|---|
| Before the head moved | Nothing. A staged record, or some of its parts, is above the head | The writer deletes it. The next write first looks for any part at its sequence: this writer's leftovers go, another writer's refuse the write |
| The head's answer is lost | Unknown until the head is read | The writer reads the head: its write id there means decided. Where that read fails too, the store is brought to the head again |
| The head names another writer | Nothing | The write fails (R1) |
| The apply | The write happened, and answers its success status | The pod's next request brings the store to the head with the record: the in-memory store is dropped and loads again, a kept store replays it. With a kept store at 8 and the head at 9, the journal keeps records 8 and 9 until then. Where the store fails again, the request answers `503` ([When the store is not at the head](#when-the-store-is-not-at-the-head)) |
| The restart base | The write happened | The base catches up with the next commit or the next load. It stops before a missing record or one with a part missing, so its checkpoint never passes one |

A record has no size limit of its own. One quad over 15 MiB fails before it is staged, as does a
row over the limit at step 1.

A caller that still holds a store the cache dropped goes on in the store loaded after it, for the
same pod. A closed Sail would open again empty.

`PodJournalFaultTest` makes each of these fail as a crash or a lost answer would, and
`KeptStoreJournalTest` does so over a kept store.

### Resource boundary — no blank nodes, RFC 3987 IRIs only

A resource is exactly its **own-subject** statements, and **blank nodes are forbidden** (see
`ResourceBoundary`): pod data is fully IRI/literal-valued, a nested value must be its own IRI-named
resource, and an RDF 1.2 triple term is refused like a blank node. The HTTP layer rejects a
violation with 400; the in-process write path has two backstops:

- `GraphChange.Delta` refuses a blank-node subject, an object it adds that is neither an IRI nor a
  literal, and a statement of another context, when it is built. Any value it removes passes, so one
  stored before the rule can go.
- `PodFacade` holds what a write **adds** to `ResourceBoundary`: the resource's own subject, and
  every IRI — subject, predicate, object, a literal's datatype, the context — an absolute RFC 3987
  IRI (`IriSyntax`), and a literal's language tag a tag or a private use tag by RFC 5646's grammar
  (`languageTagRejectionReason`). What a write removes is not judged, so a statement stored before a
  rule can always be removed and does not block a write beside it. A merge patch is the exception:
  it sends the statements it keeps through the JSON-LD processor again. `PodFacadeBoundaryTest`
  covers both.

This is the de-facto state — the canonical JSON-LD CRUD API cannot express anonymous nested
objects — made explicit; external RDF carrying blank nodes would be skolemized at the import
boundary (future). Because there is no blank-node closure, a resource = `getStatements(subject)`,
owner = subject, and context removal is a single `clear(context)` (no orphan pruning).

### Context awareness

Context (named graph) is first-class in sempods (it carries authorization). The journal keeps it:
every quad of a record keeps its graph, and records and rows are context-aware N-Quads, so a
consumer of the journal, such as the ChangeStreams of the
[vision](../../../../../../../docs/vision.md#future-directions), can follow one context.

This covers context as the **data dimension** of statements. Context as a **lifecycle entity** —
creating a context, flipping its public flag, the grant and service-client revocations of its
removal — leaves no record: a removal's record carries the quads it removes, and the registry and
the grants keep the rest in their own stores. The comment at the end of `ContextRemoval`'s steps
names what a record of the lifecycle would need.

## Reads

Reads are served from the **store**, through the `PodGraphStore` that `JournaledStores.forPod`
hands out once the store is at the head: resource reads and SPARQL alike run over a read
connection. They enter **no** write block and take **no** write lock — the store serves concurrent
reads while a record is applied, and a reader sees the state before the apply or after it (SNAPSHOT
isolation). The in-memory store holds this pod alone, so a read of all contexts reads the whole
store. What each read returns is on `PodGraphStore`.

Domain listings such as `findEvents` are not a sempods concern: they live in the consuming
application as SPARQL-native queries over the pod — sempods exposes only generic SPARQL.

## When the store is not at the head

Until a pod's store holds the state at the head of its journal, every request that needs the store
answers `503`, reads and writes alike (`PodStoreUnavailableException`):

| | The store is behind | The store does not match the journal |
|---|---|---|
| Example | Its disk is full, and it cannot apply a decided record | Its data directory was put back from an older copy |
| `Retry-After` | 10 seconds | None: waiting does not help |
| Ends | With the pod's first request once the store can apply again | With a repair and a restart ([Ways out](#ways-out)) |
| Logged at ERROR | The pod and the record | The pod and the [finding](#recovery) |

The response names neither the record nor the finding. Other pods answer as usual, and so do the
pod's requests that need no store, such as the context list, a sign-in or the pod's deletion.

A read after a finding could show another pod's statements. For example, a pod is deleted, its name
goes to another owner, and the data directory is put back from a copy made before: the store then
holds the first owner's notes, and the finding looks like that of a damaged store. A write would move
the head's hash by a delta against the wrong state, and the hash would never match again, even after
the repair.

## Recovery

On first access to a pod (`PodRepositoryCache.get`, and after `invalidate`), the cache loads its
store:

1. the restart base's rows, parsed and added;
2. the journal's records after the base's checkpoint up to the head, each applied only with all
   its parts;
3. a check of the state reached against the head's hash.

The rows may already hold part of the record after the checkpoint, when the base stopped before it
moved the checkpoint. Replaying that record leaves the same state, because the store and the base
both apply a record as `state − removed + added`. The base computes each row from the row and the
record alone: a retry never writes a resource's state from an earlier read over a newer write.

The base applies the replayed records only after the load passes its checks, because it deletes
the records it passes. After a finding that refuses requests, the records may be the only copy of what
the rows lack, and they stay. A base that fails a record applies no later one, so its checkpoint
never passes a record it missed. It catches up with the next commit.

**The state hash** is the sum, modulo 2²⁵⁶, of the SHA-256 of each quad's line in canonical N-Quads
(`StateHash`). The writer moves it with the net delta. `"é"` and `"\u00E9"` parse to one literal and
give one line.

**Record 0.** On first load, the pod's rows are the state at sequence 0, and record 0 carries
their hash. A pod whose rows predate the journal has a
`resourceRowCount` on its registry row. Record 0 keeps how many rows fell short of it
(`missingRows`), and every load reports them again; the chain starts from the rows that are there.
Nothing maintains the count any more.

**Partial restores.** A missing head permits initialization only if there is no restart checkpoint
and no record above 0. Record 0 alone can be left by an interrupted first load. If a checkpoint
survives a missing head or exceeds the restored head, or a later record survives a missing head,
recovery leaves the journal untouched. The highest record could still be staged. Starting at 0
would let the next write discard decided records.

The load reports, at ERROR and with pod and sequence (`RecoveryFinding`):

| Finding | Example |
|---|---|
| An inconsistent head | The checkpoint is 2 and the head is missing or at 1 |
| A gap below the head | Record 5 is gone while 4 and 6 are there |
| An incomplete record | Record 5 has parts 0 and 2 of 3 |
| A lost tail | The head is at 9, the last record is 8; or the record at the head is gone |
| A state that fails the head's hash | A row was deleted from `resources` |
| Rows short of the old count | Record 0 says 2 rows were missing |

After an inconsistent head, a gap, an incomplete record, a lost tail or a failed hash the pod answers
`503` ([When the store is not at the head](#when-the-store-is-not-at-the-head)). Rows short of the
old count refuse nothing, since record 0 accepted the state without them. Recovery leaves the store,
the rows and the journal as it found them, for the repair.

### Ways out

A pod that answers `503` after a finding does so until the server restarts and recovery finds nothing
wrong. What to do first:

- **Accept the rows as they stand**, on the in-memory store: delete the pod's documents in `journal`
  and `journal.checkpoints` (`podId`) and in `journal.heads` (`_id`). The next load starts the pod's
  journal again at record 0, and what the rows lack is gone.
- **Restore a backup**, on a kept store: its data and MongoDB, both from the same backup.
- **Delete the pod**, on either. This needs no restart, and a pod created again under the name reads
  and writes.
- **Go back to the previous version**, where several pods fail their hash after an upgrade. The new
  version may read or hash a value differently, and nothing is lost then. A pod is checked on its
  first request, so look for these ERROR lines after each upgrade once the pods are in use.

### A kept store

`JournaledStores` brings a kept store to the head on the pod's first request in a process, in the
pod's write block, and again after an apply failed:

1. the journal's records after the sequence the store applied, up to the head, each applied with
   all its parts as `PodGraphStore.apply` applies a record;
2. a check of the state reached, every quad written to the pod's contexts and none the store
   infers, against the head's hash.

Then the journal deletes the records below the store's sequence. A store that applied none while
the pod has a head replays from record 0, and finds a gap where the records it needs were deleted:
a store emptied or replaced after it applied them. A head that is missing while the store applied
records or the journal holds some, or a store ahead of the head, is an inconsistent head. The
findings are those of the table above, rows short of the old count aside, and after each the pod
answers `503` ([When the store is not at the head](#when-the-store-is-not-at-the-head)).

## Pod deletion

A pod's store is set up through `PodGraphStores.create` before its registry row is written
(`AdminPodsEndpoint`). The in-memory backend starts a new pod's chain at its first load, a kept
store at the pod's first write.

`SempodsFacade.deletePod` drops the pod's store through `PodGraphStores.drop` while the registry row
is still there: here the restart base's rows, the journal and the cached `MemoryStore`. A kept store
drops its sequence with its statements, so a pod created again under the name starts on a store
that applied none. It removes the
rows and the journal by the pod's id as well, whatever the binding, since a deployment that moved to
a store of its own can still hold them from before. The rest of the cascade, and its order, are the facade's.

Both run in the pod's write block, the create from its existence check on. A write that holds the
block finishes before the delete starts; one that waits for it finds no pod afterwards and answers
`404`. And no create or delete of the name runs meanwhile, so `create` and `drop` reach the pod
they were called for even in a store that resolves pods by name.

The pod's own media are the one thing it does **not** drop: after the contexts are gone, it stamps
the pod's rows `unreferencedSince` through `PodMediaDao.markPodUnreferenced` and leaves the bytes to
the host-level sweep, so the grace period cushions an accidental pod deletion. The ordering and the
one-statement-wide gap that remains are argued at the call site.
