# The collection layer (IST)

What the pod server stores that is not RDF. The RDF itself lives in the pod's store. The pod's
journal (`journal`, `journal.heads`, `journal.checkpoints`) decides each write, and the in-memory
store comes back from it and the restart base in `resources` — see
[`../src/main/kotlin/org/sempods/pods/AGENTS.md`](../src/main/kotlin/org/sempods/pods/AGENTS.md) and
`write-through.md`. This document is about the others.

**`SempodsCollections` is the list**, declared in one place and pinned by
`SempodsCollectionsTest`. Naming them again here would be a second source for one fact, and the
second one is the one that goes stale.

**How a document is written is not this document's subject.** The wire contract, the query
consequences that follow from it and the conventions for writing a DAO are
[`../../sempods-commons-mongo/docs/document-contract.md`](../../sempods-commons-mongo/docs/document-contract.md),
and they are shared with the other two services rather than particular to this one.

## Hand-written DAOs on the MongoDB driver

There is no ODM. Each collection has a DAO that maps `Document` ↔ DBO by hand, using the helpers in
`sempods-commons-mongo`, and issues `com.mongodb.client.model.*` filters and updates directly. The
feature surface that turned out to be needed is small — `eq`, `in`, `set`, `multi`, sort,
projection, upsert, `setOnInsert`, `pullAll`, `size`, `or`, aggregation. No transactions, no
GridFS, no references, no lifecycle hooks. `sempods-auth` and `sempods-mcp` are written the same
way, and what it buys is in
[`../../docs/concepts/modularity.md`](../../docs/concepts/modularity.md) §"Open-source readiness".

The stores behind `oauth.authCodes`, `oauth.reauthChallenges` and `oauth.refreshTokens` belong to
`sempods-auth-core` and `sempods-mcp-core`, shared with the hosted MCP service. The first two are
named in the shared module itself and the default is what
every service gets; the third is supplied by the wrapper, because the two services store different
fields in it.

The refresh tokens are the one of the three where the two services store **different fields**, and
they are shared anyway. `RefreshTokenStore` takes the owner as a type parameter and a pair of codec
lambdas: this server's pod owner and family issuance order against the hosted service's
`(user, profile, clientId)`. The lambdas write into the same document between `familyId` and
`scopes`, which is where both collections already carried their owner, so one writer reproduces both
layouts and neither had a row rewritten. The compound index over the owner is a third parameter and
not derived from the codec — this server stores `podName` without ever querying on it.

The [pod refresh store](../src/main/kotlin/org/sempods/pods/oauth/PodRefreshTokenStore.kt) also
queries and revokes its token rows for the family limit. Revocation records carry a stable cause
and an operation identifier so overlapping writes can log their own changes. The wrapper and the
shared token mechanism use the same clock for lifetime calculations and family revocation. Its
separate issuance counter orders new families across replicas; it is retained when tokens expire. Keep the counter with the token
collection in backups so restored families and new issuances share the same order.

The shared refresh store also owns predecessor links and one-use grace bookkeeping in the token
rows, using MongoDB time for rotation and grace checks. Supersession marks individual revoked rows
so the family limit and retirement diagnostics can distinguish them from a retired family.
Legacy rows need no rewrite: an unmarked rotation has no retry allowance. Only hashes are
stored, including the predecessor link; no response token is retained for recovery.

`oauth.loginStates` and `oauth.consentTransactions` do not own their mechanism either: both are
`sempods-auth-core`'s `OneTimeStore` with a payload codec, the first through `BrowserSignIn`, which
keeps the parked request under `payload` beside the sign-in's encrypted verifier — one-time
(`findOneAndDelete`), `_id` is the SHA-256 of the value the browser holds rather than the value,
TTL index plus a check on read because the reaper runs on its own schedule. They are two rather than one because the session says
*who* is submitting a consent form and the transaction says *which screen* it is and that it has not
been submitted before, which one value cannot answer. A consent transaction also holds the request
its screen answers and the grants its rows offered; a row written without them by an older node is still
read, as `ConsentTransactionStore` describes. A service consent's row adds the registration and its
grants version, and may carry no redirect.

Both exist because nothing that authenticates a person travels through the browser any more.

`oauth.managementAuthorities` is a third `OneTimeStore`: one row per issued management token,
under the SHA-256 of that token's `jti`, read with `peek` for the bearer's hour. Its TTL is derived
from `PodTokenIssuer.USER_TOKEN_TTL_SECONDS`, so the row cannot outlive the bearer. The consent
dialog also looks it up by pod, app and person, over an index on those three, to offer a
disconnect. `consent` records the version of the consent text the person approved
(`PrivilegedAuthorityRows.consentTextOf`); a row without it reads as the first,
`PrivilegedAuthorityRows.FIRST_CONSENT`.

`oauth.consentLeases` holds one row per app and pod while a consent submission for it is saved:
`_id` is the pod's id and the client ID, `holder` the submission. The next one waits until the row is
deleted or past `expiresAt`, where a TTL index removes it. An operator may delete its rows.

`oauth.clientAssertionJtis` holds the `jti`s `did:web` services and apps spent on client assertions
and software statements. `_id` is the SHA-256 of issuer and `jti`; the insert is the check, so of two
requests with one assertion only one succeeds. A TTL index on `expiresAt` removes a row after seven
minutes, longer than an assertion is accepted.

`oauth.installationAuthorities` is retired with the installer authority. Its rows expired within an
hour; once every node runs a release without it, an operator may `drop()` the empty collection. A
node still on the old code recreates its indexes when it starts.

`oauth.serviceClientGrantTransactions` is retired with the grant consent; the service consent keeps
its screens in `oauth.consentTransactions`. Its rows expire within fifteen minutes, and the same
`drop()` applies once every node runs the new code. A management screen there names its
registration in `serviceManagementRegistrationId` rather than `serviceRegistrationId`, so a node
from before it refuses the form instead of reading it as a context consent that grants nothing.

A pod created with a `managementClient` gets that `oauth.serviceClients` row before its `pods` row,
under the `_id` the pod row will have. A creation that stops in between leaves a service-client row
whose `podId` names no pod. Nothing reaches it, and deleting it is safe.

## Two collections with no field order, and filters that miss rows

Each is an instance of a rule stated in the document contract, and all are this server's.

- **`grants` and `webIdGrants` have no layout to match.** Both are written by an upsert, so the
  order varies from row to row for one and the same command. What holds for them is the field
  *set*, which `PodGrantsDaoTest` and `PodWebIdGrantsDaoTest` assert.
- **`PodContextsDao`'s visibility listing misses contexts written before `isPublic` existed**, even
  though the decoder defaults them to private, because `{field: false}` does not match a missing
  field. Unchanged behaviour rather than a regression; putting them back is a `$ne: true` change and
  a product decision about pre-backfill data. See `PodContextsDaoTest`.
- **`oauth.serviceClients` spells grants version `0` as an absent `grantsVersion`**: on every row
  older than the field, and on every row whose grants were never written since. `{grantsVersion: 0}`
  matches none of them, so a replace prepared at `0` filters on the absent field as well
  (`PodServiceClientDao.replaceScopes`). No transform: the field appears with the first write. See
  `PodServiceClientDaoTest`. A `did:web` row is the exception: it is inserted at the pod's next
  `serviceClientEpoch` times 2^32, a counter on the `pods` row that outlives the registration
  (`PodDao.nextServiceClientEpoch`).
- **`oauth.serviceClients` removes a self-registered service by TTL on `pendingUntil`**, and every
  read and write filters a passed deadline out, because the TTL monitor lags. Rows without the field
  — activated, provisioned, or older than it — never expire. Activation unsets it in the update that
  writes the grants (`PodServiceClientDao.replaceScopes`). No transform. A `did:web` service that
  registers again deletes its own expired row first (`PodServiceClientDao.deleteExpired`), since
  the unique index still counts it.
- **`oauth.serviceClients` holds rows without `secretHash`**: a `did:web` service has no secret. A
  server from before 0.3 decodes the field as required and fails on the whole pod's list. Roll
  every node forward before a pod accepts a `did:web` registration; rolling back means deleting
  those rows first.

## Conventions

- **The rows, the `*DboFields` objects, the DAO functions over them and the DAO constructors are
  `internal`** — neither the document format nor the `MongoDatabase` a DAO is built from is a
  published surface. **Guice builds them anyway, and that is not the coincidence it looks like**: an
  `internal` constructor is `ACC_PUBLIC` in the bytecode with its name unchanged, where an
  `internal` *function* carries a `$org_sempods_sempods_server` suffix. So the annotation still
  finds its target — and what the modifier buys is exactly one thing: a Kotlin consumer cannot name
  the constructor. A Java one still can, because Java does not read Kotlin metadata. The DAO
  *classes* are public, because a facade taking one names its type. The shared stores in
  `sempods-auth-core` are the deliberate exception — being callable from three services is what they
  are for.
- **Do not expect `buildHealth` to hold the driver half of that.** It fails the build where a
  declared artifact's type reaches a published signature, but `mongodb` and `bson` are on a
  consumer's api classpath through `:sempods-auth-core` either way, so it has no reason to ask for
  `api` here and stays silent if one of these constructors goes public again.
  [`../../docs/concepts/modularity.md`](../../docs/concepts/modularity.md) §"Open-source readiness"
  carries the counter-test.

Everything else a DAO here follows is
[`../../sempods-commons-mongo/docs/document-contract.md`](../../sempods-commons-mongo/docs/document-contract.md)
§"Conventions".

## Which database

`MONGODB_URL` and `MONGODB_DB_NAME`, read into `SempodsConfig` at the entry point rather than looked
up where they are used. The default is `sempods-server` — this service's own, and one every
deployment can point elsewhere.

**The three services share nothing but the connection string.** `sempods-server`, `sempods-auth` and
`sempods-mcp` each have a database of their own, which is what lets the collections inside them drop
the service prefix: the signing keys are `oauth.signingKeys` in all three, because the database name
already says whose they are.

## Indexes over existing data

Each DAO builds its indexes when it is constructed
([conventions](../../sempods-commons-mongo/docs/document-contract.md#conventions)). Converting
stored rows that an index refuses is a
[deployment's job](../../docs/concepts/modularity.md#deployment-and-upgrades). On a database that
never ran 0.2 or 0.3, `oauth.clientRegistrations` can hold such rows; the
[0.4 migration guide](../../docs/migration/0.4.md) states their conversion.
