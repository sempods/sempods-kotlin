# Service access

[Auth overview](../../../docs/auth/README.md) · [Delegated access](user-access.md) · [Client guide](../../../sempods-client/README.md)

Use **Client Credentials** for a backend or scheduled worker acting as itself. Alice connects
Notes Sync to her pod and allows it to update her notes. Once set up, the service gets tokens
with its own client ID and secret; Alice does not need to be online. Use [delegated access](user-access.md)
when an operation needs to act as a person instead.

`podUrl` is the [full pod URL](oauth.md#endpoints), such as `https://pods.example/alice`; paths
below are relative to it.

## Registration and consent

Notes Sync registers itself on Alice's pod, then asks Alice to choose its contexts. For her context
`https://pods.example/alice/_system/contexts/notes`, setup is:

| Step | Pod-relative call | What happens |
|---|---|---|
| 1. Register Notes Sync | `POST /_system/auth/register`, without a bearer | Returns a provisional `svc:…` ID, a secret and an activation deadline. Save them securely. |
| 2. Ask Alice | `GET /_system/auth/service-consent?client_id=svc%3Aabc&state=…` | Alice signs in and selects `notes` with write permission. Confirming activates the service. |
| 3. Get a token | `POST /_system/auth/token` with Client Credentials | The service authenticates with its ID and secret. |
| 4. Check access | `GET /_system/contexts` with that bearer | Notes is visible. Private contacts are not. The service can now attempt its notes operations. |

Use the returned client ID in step 2. [Registration](oauth.md#registering-a-service-client)
describes the request body, the activation deadline and what a retry creates.

The [JVM setup example](../../../sempods-client/docs/client.md#registering-a-service-client)
shows registration and a bounded wait. [ServiceConsent.java](../../src/test/java/org/sempods/example/ServiceConsent.java)
provides a complete program, including credential storage and an optional loopback callback;
its [HTTP test](../../src/test/kotlin/org/sempods/example/ServiceConsentExampleHttpTest.kt) runs against a pod.

### Consent

The same consent serves self-registered and [operator-provisioned](../host-provisioning.md)
services. The [dialog](oauth.md#authorize-flow-overview) shows existing grants first. Alice can
select other contexts or create a private one. Confirming replaces the individual context grants
and activates a provisional registration. An empty selection clears those grants and keeps the
registration active. Cancelling leaves the registration and its grants unchanged.

For management of all areas, open the service consent URL with
`authority=manage-areas`. This adds `manage**` on the context namespace on its own and keeps the
service's other grants. An ordinary selection leaves what the service holds there in place. Both changes apply to tokens
already issued. The separate [pod management authority](#managing-a-pod-as-a-service) can also
manage other people's grants and changes what the service's tokens can do.

For a worker that creates its own child
contexts, she can create `apps/notes-sync` and grant it
`https://pods.example/alice/_system/contexts/apps/notes-sync#read**` and `#write**`, which read and
write that subtree, and `#manage**`, which creates and deletes contexts in it. None of the three
implies another.

The consent URL proposes no contexts. A service name is self-declared: Alice should compare the
client ID on the consent screen with the one her program shows.

An optional `redirect_uri` must have been registered by the service. The callback carries `state`
and `iss`, the pod URL, but no code, secret or approved grants. Check both.

| Case | Answer |
|---|---|
| Confirmed | Redirect with `state` and `iss`, or a page telling Alice to return to the program |
| Cancelled | Redirect with `error=access_denied`, `state` and `iss`, or that page |
| Unknown client ID, including a `dyn:` ID or an expired registration | `400` page |
| `redirect_uri` the service did not register | `400` page |
| Signed-in person is not the owner | `403` page |
| Session ended before the form was sent | `401` page |
| Form token absent, spent or another session's | `403` page |
| Form issued for another screen | `400` page |
| Selection the dialog could not produce | `400` page; nothing changes |
| Grants changed, or registration removed, while the page was open | `409` or `404` page; contexts created stay private, without grants, and the page names them |
| Identity provider unreachable | `503` page |

Every refusal is a page for Alice; the service receives no redirect.

### Check the result

A token alone does not prove that the requested access exists. A service already reading contacts
can mint one before Alice approves notes. Check the context catalogue, then the operations the
service actually needs; catalogue visibility alone does not prove write or manage permission.
There is no per-consent status endpoint.

[SempodsServiceAccessWait](../../../sempods-client/src/main/kotlin/org/sempods/client/SempodsServiceAccessWait.kt)
waits for catalogue visibility with a time limit and defines what each token-endpoint answer means.

Registration and consent are experimental 0.2 extensions. Their portable profiles are proposed in
[sempods-spec#122](https://github.com/sempods/sempods-spec/issues/122) and
[#123](https://github.com/sempods/sempods-spec/issues/123).

## Use the JVM client

Use the `clientId` and `clientSecret` returned by registration, her `podUrl`, and an
installed OkHttp `http` client as in the [quick start](../../../sempods-client/README.md#read-public-data).

<!-- doc-example: sempods-client/src/test/kotlin/org/sempods/client/DocumentationExamplesTest.kt#service-access -->
```kotlin
val base = SempodsPodBase.of(podUrl)
val credentials = SempodsSession(base, SempodsRequestAuth.clientSecretBasic(clientId, clientSecret))
val bearer = SempodsRequestAuth.refreshable(supplier = { _, attempt ->
  val tokens = SempodsPodTokens(credentials, attempt.calls(http))
  checkNotNull(tokens.clientCredentials().body).accessToken
})
val pod = SempodsPod(SempodsSession(base, bearer), http)
val contexts = pod.contexts().listText()
```

The secret goes only to the token endpoint; data requests carry the resulting bearer.
Keep the secret on the backend. This example caches the token and renews it once after a 401;
it does not renew proactively by expiry. `attempt.calls(http)` runs token acquisition on the
original call's admission slot; cancelling that call does not cancel it. The
[example test](../../../sempods-client/src/test/kotlin/org/sempods/client/DocumentationExamplesTest.kt)
checks the credentials sent and the renewal path.

## Token exchange

For a direct HTTP call, send a form body and use `client_secret_basic`:

<!-- doc-example: illustrative; route and form checked against PodAuthEndpoint and PodAuthEndpointClientCredentialsHttpTest -->
```http
POST {podUrl}/_system/auth/token
Authorization: Basic base64(formEncode(clientId):formEncode(secret))
Content-Type: application/x-www-form-urlencoded

grant_type=client_credentials
```

Form-encode each credential before joining them for Basic authentication: `svc:…` becomes
`svc%3A…`. The JVM client handles this. Tokens last 10 minutes; request a new one with the same
service credential. Do not send `scope` in this request: token down-scoping is unsupported and
returns `invalid_scope`.

Context grants stay on the pod and are checked on each request. They never travel in the token.

## `did:web` services

A service that is the client of many pods can authenticate at every one of them with one key pair
and hold no secret. Its identity is a `did:web` identifier, such as `did:web:console.example`, and its public
keys are in the DID document at `https://console.example/.well-known/did.json`.

It [registers with a software statement](oauth.md#registering-a-didweb-service) and gets no secret.
Alice activates it in the [consent](#consent) as any other service. For a token, it signs a client
assertion (RFC 7523 §2.2, `private_key_jwt`) and sends it in the form, with no `Authorization` header:

<!-- doc-example: illustrative; route and form checked against DidWebServiceClientHttpTest -->
```http
POST {podUrl}/_system/auth/token
Content-Type: application/x-www-form-urlencoded

grant_type=client_credentials
&client_assertion_type=urn%3Aietf%3Aparams%3Aoauth%3Aclient-assertion-type%3Ajwt-bearer
&client_assertion=eyJhbGciOiJFUzI1NiIsImtpZCI6ImRpZDp3ZWI6Y29uc29sZS5leGFtcGxlI2tleS0xIn0…
```

| Assertion | Requirement |
|---|---|
| Header | `alg` RS256, PS256 or ES256; `kid` the DID URL of the key, such as `did:web:console.example#key-1` |
| `iss`, `sub` | The `did:web` identifier |
| `aud` | The token endpoint or the pod URL, as one value |
| `exp` | At most five minutes ahead |
| `jti` | Required; each value is accepted once |

The key has to be a `publicKeyJwk` method named under the document's `authentication`, with the
`did:web` identifier as its `controller`. An `alg`, `use` or `key_ops` it publishes holds. Any other
assertion, and one for a service not registered on the pod, gets `invalid_client`. HTTP Basic and
an assertion together are `invalid_request`.

The pod reads the document only for a registered service, a registration, or an
[app](oauth.md#authenticating-a-didweb-app) whose code or refresh token it holds, and keeps it for five
minutes. At most eight reads run at once. Past that, registration and token requests that need a read answer
`429 slow_down` with `Retry-After`, and nothing about the service is decided. An assertion with a key the cached document does not name reads it again, at most once a
minute, so a new key works within a minute of publishing it. A removed key stops working when the
cached document expires.

The owner manages a `did:web` service as any other. It has no secret, so rotating one answers
`409`. Each registration's grants version starts in a range no earlier one used, so an `ETag` read before
the service was removed and registered again is `412`. Registration refuses an identifier no route could name: one with a port, such as
`did:web:console.example%3A8443`, because the server refuses the `%25` its path segment would need,
and any segment of other characters than letters, digits, `.`, `-` and `_`. Development accepts a loopback
one, such as `did:web:localhost%3A5173`, which no management route can name.

## Managing a pod as a service

A service that manages pods for their owner, such as an owner console, creates and deletes
contexts, withdraws grants, sets the grants people hold, and reads no data itself. It holds a lasting authority to manage the pod, which
the owner grants once. For Alice's pod and the console `did:web:console.example`:

| Step | Pod-relative call | What happens |
|---|---|---|
| 1. Register | [As a `did:web` service](#didweb-services) | A provisional registration with no grants |
| 2. Ask Alice | `GET /_system/auth/service-consent?client_id=did%3Aweb%3Aconsole.example&state=…&authority=manage` | The owner checks the approval box and confirms the authority. This also activates the registration. |
| 3. Get a token | `POST /_system/auth/token` with Client Credentials, no `scope` | The token carries `contexts:manage grants:manage`; `grants:manage` alone where Alice approved it on a pod that serves no [context management](oauth.md#managing-contexts) |
| 4. Manage contexts | `GET`, `PUT` and `DELETE /_system/contexts…` | [Create, replace and delete](oauth.md#managing-contexts) any context; every context shows as `manage` alone |
| 5. Manage grants | `GET`, `PUT` and `DELETE /_system/auth/grants…` | [The grants on each context](#managing-grants), withdrawing a direct one, and setting a person's |

Only a service registered at the pod, `svc:` or `did:web`, is offered it; for an operator-provisioned
one the page answers `403`. A host can set it up instead when it
[creates the pod](../host-provisioning.md#creating-a-pod).
The pod advertises the scopes the authority carries as `sempods_service_management_scopes` in its
authorization-server metadata. The registration records the scopes the page listed when Alice
confirmed, and a token carries those the pod still serves: context management installed later adds
nothing to an authority granted without it.

This authority, [Managing grants](#managing-grants) and [Managing service clients](#managing-service-clients)
are the [`:sempods-pod-management`](../../../sempods-pod-management/README.md) module's. The sempods
deployment installs it. A pod without it has no `sempods_service_management_scopes` member and no
such routes. It refuses `authority=manage` with a `400` page and a host's `managementClient` with a
`400`, and `service-clients:manage` with `invalid_scope` at `/authorize` and with `403` at
`/register`. A service that held the authority gets no token.

The authority reads no data itself: while the service holds it, none of its tokens reads a context,
including one the service was granted otherwise and a token it obtained before the owner granted it. `service-clients:manage` is never part of it, because that creates services and gives them data access.
Every call checks the pod's current owner. After a change of owner, calls answer `403`, and the
token endpoint refuses the service `invalid_scope`, even where it also holds context grants. The new
owner sees the consent page as a fresh request, and confirming it grants the authority again. Calls
are recorded in the [service audit log](operations.md#service-audit-retention).

The authority lasts until the registration is removed:

| Who | How |
|---|---|
| Alice, in the pod's UI | The same consent URL shows "Remove service" while the service holds the authority |
| Alice's tool | `DELETE /_system/auth/service-clients/{clientId}`, [below](#managing-service-clients) |
| The service itself | `DELETE /_system/auth/register/{clientId}` with its own bearer; `204`, or `403` for another service's |

A token issued before the removal answers `401` on its next call. It names the registration it was
issued for, so it holds nothing of one the service makes again under the same identifier, and
cannot remove that one either.

## Managing grants

An owner console shows the grants on each context, withdraws them, sets what a person holds, and
revokes an app entirely. The routes take one of two bearers:

| Bearer | What it manages |
|---|---|
| An application holding `manage**`: the owner delegates `{pod}/_system/contexts#manage**`, the whole pod, when it [asks for that by name](oauth.md#asking-for-named-areas), or someone delegates `manage**` on a subtree. A service whose own grants include `manage**` takes the same row | The grants anchored at or below that anchor. An application also sets a person's there; a service sets none |
| A service holding the [management authority](#managing-a-pod-as-a-service), whose token carries `grants:manage`. An authorization request naming that scope is refused `invalid_scope` | Every grant. It also sets a person's |

The routes are experimental and specific to this implementation:
[sempods-spec#137](https://github.com/sempods/sempods-spec/issues/137) leaves an owner's grant
management to implementations.

Context IRIs, WebIDs and client identifiers are path segments in base64url without padding, as on
`_system/resources`. Routes are relative to `podUrl`:

| Method and path | Result |
|---|---|
| `GET /_system/auth/grants` | For every registered context, how many `people`, `apps` and `services` reach its data, and in `managers` how many only manage it |
| `GET /_system/auth/grants/{context}` | Who holds grants reaching one context, grouped |
| `PUT /_system/auth/grants/{context}/people/{webId}` | Make `{"permissions": [...]}` the person's direct grants there; answers their entry |
| `DELETE /_system/auth/grants/{context}/people/{webId}` | Withdraw the person's direct grants there, and the apps acting for them that those grants backed |
| `DELETE /_system/auth/grants/{context}/people/{webId}/apps/{clientId}` | Withdraw what the person delegated to the app there, and keep their own grants and other apps |
| `DELETE /_system/auth/grants/{context}/apps/{clientId}` | Withdraw what the owner delegated to the app there |
| `DELETE /_system/auth/grants/{context}/services/{clientId}` | Withdraw the service's direct grants there and keep its others; send `If-Match` with its `grants_version` |
| `DELETE /_system/auth/grants/apps/{clientId}` | Revoke the owner's app on every context, with its refresh tokens |
| `DELETE /_system/auth/grants/people/{webId}/apps/{clientId}` | Revoke the person's app on every context, with its refresh tokens; keep their own grants and other apps |

`{context}` may also be the context namespace `{pod}/_system/contexts`, where a `read**` or
`manage**` reaching every context is anchored (`SPS-GRANT-005`). It answers like a context: its
holders are those reading or managing every context, a withdrawal there ends those grants and keeps
the holder's others, and a set there gives a person `read**`, `manage**` or both. The counts leave
it out.

A `manage**` holder lists, counts and withdraws only the grants anchored within its reach. Bob's
console holds `family/kids#manage**`. It lists Dan's `family/kids#read` and not Carol's
`family#write**`, which reaches `family/kids` from above. On `family`, on the context
namespace and on every other context it is answered `403`, whether that context exists or not.
Only `manage**` on the namespace reaches the grants anchored there. The owner's console withdraws its
own delegation with `DELETE …/grants/{namespace}/apps/{its clientId}`, and Bob's console its own
with `DELETE …/grants/{family/kids}/people/{Bob}/apps/{its clientId}`.

The delegation holds while the person behind it holds that `manage**`. Once Alice no longer owns the
pod, her console is answered `403`, and the [context catalogue](oauth.md#managing-contexts) shows it
no `manage`. The stored delegation is not narrowed, though: if Alice is given `manage**` later, her
console reaches it again without a new consent, which `SPS-GRANT-019` rules out
([#527](https://github.com/sempods/sempods-kotlin/issues/527)). Once Bob's
`family/kids#manage**` is withdrawn, his console is answered `403`.

The answer for one context groups its holders by person. An app acting for a person is listed under
them, because withdrawing the person withdraws it too. The owner holds no grants of their own, so
the owner's apps are a group of their own:

<!-- doc-example: illustrative; answer shape checked against PodGrantsEndpoint and PodGrantsEndpointHttpTest -->
```json
{
  "context_iri": "https://pods.example/alice/_system/contexts/notes/work",
  "people": [{
    "web_id": "https://id.example/bob",
    "permissions": ["read", "write"],
    "grants": [
      {"permission": "read", "inherited_from": null},
      {"permission": "write**", "inherited_from": "https://pods.example/alice/_system/contexts/notes"}
    ],
    "delegations": [{"client_id": "dyn:k3", "client_name": "Notes", "permissions": ["read"],
                     "grants": [{"permission": "read", "inherited_from": null}],
                     "last_used_at": "2026-11-26T09:14:00Z"}]
  }],
  "apps": [],
  "services": [{"client_id": "svc:abc", "client_name": "Notes Sync", "permissions": ["read"],
                "grants": [{"permission": "read", "inherited_from": null}],
                "last_used_at": "2026-11-25T08:00:00Z", "grants_version": 3}]
}
```

Only explicit grants are listed. A public context is readable by anyone, and withdrawing grants
leaves that as it is.

`grants` are the grants reaching the context, each with one of the five permissions `read`,
`read**`, `write`, `write**` and `manage**`. `permissions` is what the holder can do with them, as the
[context catalogue](oauth.md#managing-contexts) reports it: `read`, `write` and `manage`, none of
which implies another. A grant with `inherited_from` is a subtree grant on that ancestor — the context
namespace `{pod}/_system/contexts` for one reaching every context. Here Bob's `notes#write**`
reaches `notes/work`; withdrawing Bob on `notes/work` removes his `read` there and leaves
`notes#write**` standing. Where only an inherited grant reaches the context, the pod answers `409`
with `inherited_from`: withdraw it on the ancestor, which ends it on every context it covers.

A holder whose `permissions` are `["write"]` changes the context's data and reads none of it. It
counts as reaching the data, so a console that says who reads a context looks for `read`. A holder
whose `permissions` are `["manage"]` administers the context and reaches none of its data: the counts
leave it out and count it in `managers`. A service holding the management authority is listed with
its grants and empty `permissions`, and counted nowhere:

<!-- doc-example: illustrative; answer shape checked against PodGrantManagementRoutes and PodGrantsEndpointHttpTest -->
```json
{"contexts": [{"context_iri": "https://pods.example/alice/_system/contexts/notes",
               "people": 1, "apps": 1, "services": 0,
               "managers": {"people": 1, "apps": 0, "services": 0}}]}
```

`last_used_at` is when the holder last received a token: a service through Client Credentials, an
app a refresh token for that person. A request with a token already held does not move it. The
member is absent where the pod records nothing, such as an app that never held a refresh token.

A person known by several WebIDs is one entry: the WebIDs one sign-in recognised together, which
their delegations record. A management authority approved on its own records them too, from its
approval until its record expires an hour later. An owner who approved one under a WebID linked to
theirs is known by that WebID: its delegations are listed among `apps`, and the routes under
`people` answer for it as for the owner's WebID. Withdrawing a person by any of their WebIDs
withdraws the grants under all.

A withdrawal holds on the holder's next request. Withdrawing a person's grants on a context also
narrows their delegations on that context and every context below it to what they still hold: an
app keeps no more than its person. A person who holds no grant reaching the context can still be
listed with delegations there, such as a former owner. Withdrawing them narrows those delegations
the same way; one reaching the context from an ancestor answers `409` like a grant. Their own
consent to one app changes that app's delegations alone, so their delegations to other apps stay
listed until they are withdrawn here.
Sending a withdrawal again finishes one that was interrupted. An app left holding nothing loses its
refresh tokens.

Withdrawing one delegation ends what one person gave one app on the context, and nothing else:
their own grants stay, and so do their other apps. Bob and Carol who signed in to the same app are
two delegations, one under each of them, and withdrawing Bob's leaves Carol's. A delegation reaching
the context from an ancestor answers `409`. The owner's apps are withdrawn under `apps`.

Revoking an app ends what one holder gave it on every context, the refresh tokens it holds for
them, and the consent they gave, as the consent page's "Disconnect app" does. The app's next request
reaches none of those grants, its refresh token is answered `invalid_grant`, a consent page rendered
before cannot hand the access back, and the app asks for consent again to come back. An access token
carrying `public-read` still reads the public contexts until it expires, as a request without a token
does. Revoking Bob's app leaves Carol's delegation to it. A bearer revokes an app when its `manage**`
reaches every grant the app holds. Refresh tokens and a feature scope such as `public-read` belong to
no context and end with those grants. An authority to manage the pod reaches every context, so an
app holding one takes `manage**` on every context, and so does an app holding nothing anchored at a
context, such as one with refresh tokens alone. An authority counts from its approval: revoking the
app before it exchanges the code ends the authority, and the exchange is refused. The owner may have
approved such an authority under any WebID linked to theirs: what the app holds under that WebID is
the owner's too, and the reach is checked against it. Bob's console, holding `family/kids#manage**`, revokes Dan's app that holds
`family/kids#read` alone, its refresh tokens included. It is answered `403` for an app that also
holds `notes#read` or an authority to manage the pod, and withdraws that app's grants on
`family/kids` instead; only `manage**` on every context ends the authority.

Setting a person's grants replaces their direct grants on that one context, with any of the five
permissions. Alice's console gives Bob read and write on `notes`:

<!-- doc-example: illustrative; checked against PodGrantsEndpointHttpTest -->
```http
PUT /alice/_system/auth/grants/aHR0cHM6Ly9wb2RzLmV4YW1wbGUvYWxpY2UvX3N5c3RlbS9jb250ZXh0cy9ub3Rlcw/people/aHR0cHM6Ly9pZC5leGFtcGxlL2JvYg
Content-Type: application/json

{"permissions": ["read", "write"]}
```

The answer is Bob's entry as the listing shows it. `["write"]` alone lets Bob add, replace and delete
notes without reading any (`SPS-GRANT-009`). A later `{"permissions": ["read"]}` also takes
`write` from the apps acting for Bob there; a wider set gives those apps nothing until Bob delegates
it in his own consent. A subtree grant from an ancestor stays as it is. The person is named by an
absolute `http` or `https` WebID, and not the owner's. No version is checked: two consoles setting
Bob's grants on `notes` at the same moment can leave him both sets, and the next set replaces them.
Apps and services are not granted here.

An application sets within its `manage**`, as the [consent for it](oauth.md#authorize-flow-overview)
tells the person. Bob's console holds `family/kids#manage**`, and gives Dan `read**` on `family/kids`
and Carol `write` on `family/kids/school`; on `family`, on `notes` and on the context namespace it
is answered `403`. The answer leaves out what is anchored above its reach, such as Carol's
`family#write**`. Bob's console can give Bob himself `manage**` and `write**` on `family/kids`; the
console keeps only its `manage**`. A set without `manage**` ends Bob's there, and the console's
with it. A service whose own grants include `manage**` is answered `403` here. Provisioning
and the owner's grants give it that `manage**` with no text saying it may give others access, so the
pod counts its set as a change that needs the owner's approval, and a service has no person who
could give one.

The authority sets after approval under the page that says the service may share Alice's data.
An authority approved before that text lists and withdraws as before and answers `403` here. The
same consent URL then offers "Allow again".

| Answer | When |
|---|---|
| `200` | Set; the person's entry |
| `204` | Withdrawn or revoked |
| `400` | A segment that is not base64url, `If-Match` other than one strong `ETag`, or a set naming the owner, a WebID that is no `http(s)` IRI, no permission or an unknown one such as `manage`, or on the context namespace another than `read**` and `manage**` |
| `403` | A bearer whose `manage**` does not reach the context, or no longer stands; a revocation where one of the app's grants, or its authority to manage the pod, lies outside that `manage**`; a set by a service holding `manage**`; the authority after a change of owner, or a set under an authority approved before it could share |
| `404` | No such context, or the holder reaches nothing there that the bearer's `manage**` reaches. A service holding nothing within that reach is `404` whatever `If-Match` names. A revocation of an app holding nothing within that reach, or of an app of the owner's under `people` |
| `409` | Only an inherited grant reaches the context; `inherited_from` names the ancestors |
| `412` | The service's grants changed since that `grants_version` |
| `428` | Withdrawing a service without `If-Match` |

Every call a service makes is in the [service audit log](operations.md#service-audit-retention)
with its answer, and a set or a withdrawal with the person or client, the context and the grants
before and after. A revocation records the app and every grant it held, and no context. An
application's calls are not.

Setting the grants of an app or a service is not offered. The
[pod management client](../../../sempods-pod-management-client/README.md) wraps these routes for
the JVM.

## Managing service clients

The owner's tool requests `service-clients:manage` through Authorization Code + PKCE.
[Management consent](oauth.md#managing-service-clients) describes that authority, including the
lasting data access it can create.

Routes are relative to `podUrl`; encode the client ID as a path segment, such as `svc%3Aabc`.

| Method and path | Result |
|---|---|
| `POST /_system/auth/register` with the management bearer | Register an active service, initially without grants. |
| `GET /_system/auth/service-clients` | List registrations and grants, without secrets; `management_granted_at` marks one holding the [management authority](#managing-a-pod-as-a-service), while the owner who granted it still owns the pod. |
| `GET /_system/auth/service-clients/{clientId}` | Read one registration and its grants version (`ETag`). |
| `PUT /_system/auth/service-clients/{clientId}/grants` | Replace all grants with the JSON array in the body; send the read `ETag` as `If-Match`. `[]` removes access. |
| `POST /_system/auth/service-clients/{clientId}/secret` | Rotate the secret; return the new secret once. |
| `DELETE /_system/auth/service-clients/{clientId}` | Remove the registration (`204`); keep its data and contexts. |

For example, Alice removes Notes Sync (`svc:abc`) with
`DELETE https://pods.example/alice/_system/auth/service-clients/svc%3Aabc` using that bearer.
The service can no longer obtain tokens or reach contexts. Her notes remain on the pod.

A grant replacement takes effect on the next request, including for existing tokens. Removing
the last grant keeps the registration but prevents new tokens (`invalid_scope`). Rotating a secret
stops the old secret immediately; existing tokens remain usable until expiry, with the grants the
service currently holds.

| Answer | When |
|---|---|
| `428` | `PUT …/grants` without `If-Match` |
| `400` | `If-Match` other than one strong `ETag` from a read, such as `*`, a list or a weak tag |
| `400` | A body other than a JSON array of strings |
| `400` | A scope a service cannot hold: `public-read` or another feature scope, an OIDC scope, an IRI above the context namespace, a permission other than `read**` and `manage**` on it (`SPS-GRANT-005`), or a context not registered on the pod |
| `412` | The grants changed since that `ETag`; read and review them before retrying |
| `403` | Rotating or removing an operator-provisioned registration |
| `404` | No such registration |
| `409` | Rotation or removal raced another change, or rotation for a `did:web` service, which holds no secret |

The owner can replace grants for **every service**, including operator-provisioned services. The
owner cannot rotate or remove an operator-provisioned registration; `[]` ends its access. The
operator can issue it a new secret by [provisioning again](../host-provisioning.md#provisioning-over-the-admin-surface),
which never restores grants the owner removed. The registration goes only when its pod is deleted.

## Further reading

- [Client management API](../../../sempods-client/src/main/kotlin/org/sempods/client/SempodsPodServiceClients.kt): fields, errors and retry rules.
- [Service credential store](../../src/main/kotlin/org/sempods/pods/oauth/serviceclients/PodServiceClientStore.kt): validation, secret storage and revocation contracts.
- [OAuth operations](operations.md): rate limits, discovery and audit retention.
- [Host provisioning](../host-provisioning.md): initial setup by the host operator.

<!-- doc-examples: checked -->
