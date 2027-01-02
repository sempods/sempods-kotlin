# OAuth operations

<!-- doc-examples: checked -->

[Pod authentication](README.md) · [OAuth reference](oauth.md) · [Connection lifetimes](connections.md)

## Connection family limit

`SEMPODS_CONNECTION_MAX_FAMILIES` defaults to **10** and must be positive; zero and negative values
fail startup. It bounds live refresh families for one app and person on one pod. The
[connection rules](connections.md#new-consent-and-multiple-devices) describe which family is retired
when the limit is exceeded and the resulting refresh error. A lowered limit takes effect at the
next successful code exchange for that authorization.

## Refresh rotation grace

`SEMPODS_REFRESH_REUSE_GRACE_SECONDS` defaults to **60 seconds**. Zero disables grace; values
outside **0–120** fail startup. The period runs from the original rotation and is not extended by
a retry. Deploy replicas with the same setting. MongoDB timestamps rotations and checks grace
eligibility with its own clock, so application-clock skew does not move this window. The
[rotation rules](connections.md#refresh-token-rotation) describe which retry qualifies, replacement
of the original successor and the reuse-detection tradeoff.

The setting applies to the pod server. The hosted MCP service keeps strict refresh reuse detection.

**Known conformance deviation — `SPS-AUTH-033`:** the default follows the
[maintainer decision in #447](https://github.com/sempods/sempods-kotlin/issues/447#issuecomment-6654605982).
Until [sempods-spec#142](https://github.com/sempods/sempods-spec/issues/142) is adopted, deployments
with a positive setting do not satisfy the current requirement to revoke on every reuse. This is
an experimental implementation choice, not specification adoption or a conformance claim. Operators
requiring the current contract set `0`; the specification's
[governance](https://github.com/sempods/sempods-spec/blob/main/GOVERNANCE.md#what-the-tag-changes-and-what-it-no-longer-does)
continues to govern adoption.

## Rate limit

`/token` charges an address budget before a finer address-and-client budget. The address is the
rightmost `X-Forwarded-For` entry appended by the trusted reverse proxy. Without that header,
`/token` has no rate limit. The client identity is the Basic username or the client assertion's
`sub` for Client Credentials. For other grants it is the form `client_id`, or the assertion's `sub`
where the form names none. The pod is not part of either key, so cycling through pods or
inventing client IDs cannot multiply the address budget.

| Setting | Deployment default |
|---|---|
| `SEMPODS_TOKEN_RATE_LIMIT_PER_MINUTE` | 20 |
| `SEMPODS_TOKEN_RATE_LIMIT_BURST` | 300 |
| `SEMPODS_TOKEN_RATE_LIMIT_ADDRESS_PER_MINUTE` | 100 |
| `SEMPODS_TOKEN_RATE_LIMIT_ADDRESS_BURST` | 1000 |

The burst accommodates provisioning sweeps; the refill rate bounds sustained retry loops. A
refusal returns `429`, `Retry-After: 60` and `slow_down`, before any pod lookup. Logging identifies
the refusing tier once per address per minute. Terminal `invalid_grant` requires reauthorization;
other retryable errors need backoff.

A per-client rate of zero disables both tiers while the address rate keeps its default; an
explicit positive address rate beside it fails startup. An address rate of zero disables only that
tier. Limits default to off outside a deployment. Negative settings fail startup. Buckets are
per process, so replicas multiply capacity. Bounded key maps evict entries rather than refusing
new callers because the map is full. Rate limits do not prevent refresh-token replay: a reuse
outside the single grace allowance is enough to revoke a family.

## Registration rate limit

`/register` uses three budgets:

| Budget | Key | Checked when | Default rate/min, burst |
|---|---|---|---|
| Public | Address | No bearer, before pod lookup | 10, 30 |
| Protected | Address | Bearer present, before pod lookup | 10, 20 |
| Service | Pod | Valid self-registration body, before creating a secret; for a `did:web` service, any body with a statement, before its DID document is read | 2, 5 |

Address handling matches `/token`; without the header, only the service budget applies. Each
address budget spans pods. Repeat public DCR spends a request even when it returns an existing
client ID. A hosted service registering many users' connections shares an address budget; size
`SEMPODS_REGISTER_RATE_LIMIT_PUBLIC_*` accordingly.

The service budget bounds secret creation and DID document reads on one pod. Invalid `svc:` bodies
do not spend it; a `did:web` statement spends it whether or not it verifies. Registration
with the owner's management bearer skips this budget and uses the protected address budget.

Configure `SEMPODS_REGISTER_RATE_LIMIT_{PUBLIC,PROTECTED,SERVICE}_PER_MINUTE` and `_BURST`. A zero
rate disables that budget; a zero burst follows its rate. Negative values fail startup. Refusals
return `429`, `Retry-After: 60`, `Cache-Control: no-store` and `slow_down`. Budgets are per process.
Provisional services expire at their activation deadline. Unused public registrations are never
removed ([#251](https://github.com/sempods/sempods-kotlin/issues/251)).

## Protected Resource Metadata (RFC 9728)

Both pod-relative metadata endpoints exist: `/{pod}/.well-known/oauth-protected-resource` and
`/{pod}/.well-known/oauth-authorization-server`. This host also serves the origin-rooted forms
used by generic discovery. [MCP discovery](../../../docs/mcp/endpoint.md#oauth-discovery-routes)
lists all routes.

Protected-resource metadata includes `resource`, `authorization_servers`, `bearer_methods_supported`
and `scopes_supported`. Extensions follow: the count `public_contexts`, always present, and a
human-readable `name` and `description` where the pod has them, which the host
[sets](../host-provisioning.md#naming-and-describing-a-pod). The count exposes no context IRIs. Authorization-server
metadata advertises the same scope list; its issuer is the pod base URL. It also advertises
`sempods_service_consent_endpoint` for service consent.

## Sharp edges

There is no application-level rate limit on `/authorize`; use deployment infrastructure where
one is needed. Signing keys persist, but nothing rotates them automatically. DPoP is not implemented
([#112](https://github.com/sempods/sempods-kotlin/issues/112)).

Pod access tokens carry no `aud` claim. A pod accepts every token it signed on all its routes: a
token an app obtained for the REST API also works at the pod's MCP endpoint. This is a
[specification deviation](oauth.md#specification-deviations).

An owner console lists, sets and withdraws people's grants through
[grant management](service-clients.md#managing-grants). Public-context visibility is held in the
operational store, not in RDF. [User connections](connections.md) covers sign-out and refresh limits.

| OIDC leg | Deadline | Implementation |
|---|---|---|
| Pod → identity service | 10 s whole call | Explicit OkHttp `callTimeout`; cancels the socket as well as the wait |
| Identity service → Google/Apple token exchange | 15 s whole request, 5 s connect | Ktor CIO defaults; one attempt |
| Identity service → Google/Apple JWKS | 500 ms connect and read | Nimbus defaults; five-minute cache and refresh ahead of expiry |

The first login after startup is particularly sensitive to the JWKS deadline. These budgets
are not configurable. [CommonsHttpTransportTest](../../src/test/kotlin/org/sempods/auth/CommonsHttpTransportTest.kt)
and [OidcHttpTimeoutsTest](../../../sempods-auth/src/test/kotlin/org/sempods/auth/oidc/OidcHttpTimeoutsTest.kt)
verify them.

Pod OAuth fetches one address a caller names: the DID document of a
[`did:web` service](service-clients.md#didweb-services), or of an
[app that authenticates](oauth.md#authenticating-a-didweb-app). Any app can cause that read with a
code of its own, an anonymous `public-read` one included; the `/token` budgets above bound it. The
fetch goes through the outbound guard: public addresses only outside development, no redirects, 3 s
connect, 5 s whole call, 64 KiB, at most eight reads at once per process. Its five-minute cache holds
at most 1,000 documents per process.
[OkHttpDidDocumentFetcher](../../src/main/kotlin/org/sempods/pods/oauth/didweb/OkHttpDidDocumentFetcher.kt)
and [DidWebKeys](../../src/main/kotlin/org/sempods/pods/oauth/didweb/DidWebKeys.kt) own the figures.

## Service audit retention

Service-authenticated requests are recorded in `oauth.serviceAuditLog`. Retention defaults to
90 days, configured by `SEMPODS_SERVICE_AUDIT_RETENTION_DAYS`. Each new row gets an `expiresAt`
value from its timestamp and that setting. Changing retention affects only newly written rows.
Pod deletion also removes its audit records.

Rows without `expiresAt` do not expire. An operator can backfill them using the deployment's
retention period (`90` days in this example):

<!-- doc-example: illustrative; maintenance command reviewed against PodServiceAuditLogDbo and DAO TTL index -->
```js
db.getCollection("oauth.serviceAuditLog").updateMany(
  { expiresAt: { $exists: false } },
  [{ $set: { expiresAt: { $add: ["$ts", 90 * 24 * 60 * 60 * 1000] } } }],
)
```

Rows already older than that period become eligible for deletion by MongoDB's TTL index.
The [audit row contract](../../src/main/kotlin/org/sempods/pods/oauth/serviceclients/persist/PodServiceAuditLogDbo.kt)
describes the stored fields: each row has the answer's status, and a grant change also the person or
client, the context and the grants before and after. An app revoked on every context has no context:
its grants each name their own, and a feature scope it held, such as `public-read`, stands as it is.
Rows written before the status was recorded have no status.

## Consent and grant updates

Service consent and the management API check the grants version they read. Their answers are in
[Consent](service-clients.md#consent) and [Managing service clients](service-clients.md#managing-service-clients).

The pod saves one consent submission for an app at a time, across replicas. Of two ordinary dialogs
confirmed at once, one selection stands as a whole; one for [named areas](oauth.md#asking-for-named-areas)
adds to what stands at that moment. A submission waits up to ten seconds for the one before it, then
answers `temporarily_unavailable`. A node that stops while saving blocks the app's consent for at
most thirty seconds. A 0.3 node neither waits nor
[ends earlier connections](oauth.md#when-an-app-may-manage-more), so both guarantees start once every
node runs 0.4.

During a mixed rollout, an old consent token without a bound request stays valid for its remaining
fifteen minutes. Its posted rows are taken as offered; only rows the person can still delegate are
granted. Bound screens store their pod under `consentPod`, those for named areas under
`namedConsentPod`. A node that does not read the field rejects them as expired. Restart authorization on a current node. This prevents an older node
from removing management along with individual grants or misreading the shorter duration.
0.3 still accepts these tokens; [#341](https://github.com/sempods/sempods-kotlin/issues/341) removes them.
A page a 0.3 node rendered recorded its rows without their permissions. A 0.4 node refuses a
submission from it that ticks an existing context, and authorization restarts. Data access on a
context the page creates still applies. A box for managing is refused the same way from every page
that did not say what it lets the app do with others' access. An open page from before the
[grant conversion](../../../docs/migration/0.4.md#operator-actions) posts "Read and edit" as writing
alone, which is why the conversion deletes the open pages.

## Upgrading old delegations

A deployment upgraded from a release without the connection-lifetime question holds delegations
with no stored answer. The pod refuses their codes until consent answers the lifetime question.
Existing refresh families keep their terms; a family without an absolute deadline takes its
current token expiry as that deadline on rotation. To require fresh consent for all old
delegations, clear them once; this affects **every pod on the server**:

<!-- doc-example: illustrative; destructive operator maintenance, reviewed against PodTokenExchange and consent-generation checks -->
```js
db.grants.deleteMany({})
db["oauth.refreshTokens"].deleteMany({})
db["oauth.authCodes"].deleteMany({})
```

Use `deleteMany`: the stores create their indexes when the server starts, so `drop()` on a running
server leaves the collections unindexed until the next start. Clear the codes too: a code issued
just before the reset still matches its consent generation and would redeem against grants that
are gone.
