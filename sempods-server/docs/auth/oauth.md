# OAuth reference

[Pod authentication](README.md) · [Delegated walkthrough](user-access.md) · [Service walkthrough](service-clients.md)

Use this page for the pod's client identities, request rules and consent behavior. Start with the
walkthroughs for complete examples. The [specification](https://github.com/sempods/sempods-spec/blob/main/spec/core/auth.md)
owns the protocol; this page describes the current implementation and its extensions.

## Endpoints

All paths are relative to the **full pod URL**, such as `https://pods.example/alice`: the token
endpoint is `https://pods.example/alice/_system/auth/token`. Use advertised endpoint URLs from
discovery where available.

| Method and path | Purpose |
|---|---|
| `GET /_system/auth/authorize` | Start Authorization Code authorization, for areas the person picks or [areas the app names](#asking-for-named-areas) |
| `POST /_system/auth/authorize/consent` | Submit the pod's consent form |
| `POST /_system/auth/token` | Exchange a code, refresh token or service credential |
| `GET /_system/auth/jwks.json` | Read the pod's public signing keys |
| `POST /_system/auth/register` | Register a public client or service |
| `DELETE /_system/auth/register/{client_id}` | [Remove the calling service's own registration](service-clients.md#managing-a-pod-as-a-service) |
| `GET /_system/auth/service-consent` | Decide a service's [context grants](service-clients.md#consent) or, with `authority=manage` its [management authority](service-clients.md#managing-a-pod-as-a-service) |
| `POST /_system/auth/service-consent` | Submit the service consent form |
| `GET /_system/auth/oidc/callback` | Receive the identity provider's login response |
| `/_system/auth/service-clients` | [List and manage service registrations](service-clients.md#managing-service-clients) |
| `GET /.well-known/oauth-protected-resource` | Discover the resource and its authorization server |
| `GET /.well-known/oauth-authorization-server` | Discover authorization endpoints and supported capabilities |

Implicit and password grants are unsupported. Browser clients use Authorization Code with
S256 PKCE; services use Client Credentials.

## Client identity: `did:web:*`, `dyn:*` and `svc:*`

| Client | Setup | Authentication |
|---|---|---|
| `did:web:*` | Use a stable application origin; no registration | Authorization Code; PKCE strongly recommended. `private_key_jwt` is [optional](#authenticating-a-didweb-app) |
| `dyn:*` | Public Dynamic Client Registration (DCR) | Authorization Code; PKCE required |
| `svc:*` | Service registration, followed by owner consent | Client Credentials with `client_secret_basic` |
| `did:web:*` service | [Registration with a software statement](#registering-a-didweb-service), followed by owner consent | Client Credentials with `private_key_jwt` |

Public DCR never returns a service secret. Service IDs cannot use `/authorize`. A `did:web`
identifier names an origin-bound app at `/authorize` and a service at `/token` independently: the
service registration does not change what the app may do.
[Host provisioning](../host-provisioning.md) is a separate setup path.

### Redirect rules

Redirects must be absolute, have no fragment, and contain no `code`, `response` or `state` query
parameter. HTTPS is required except on loopback. The client-specific restrictions below also apply.
Invalid redirects receive a direct error; the pod never redirects an error to an unverified address.

Display URLs (`client_uri`, `logo_uri`, `tos_uri`, `policy_uri`) must also be absolute HTTPS URLs,
with HTTP permitted on loopback. Exact validation is owned by
[RedirectUri](../../../sempods-auth-core/src/main/kotlin/org/sempods/auth/core/RedirectUri.kt) and
[ClientMetadataUri](../../../sempods-auth-core/src/main/kotlin/org/sempods/auth/core/ClientMetadataUri.kt).

### `did:web:*` — origin-bound apps

For example, `did:web:notes.example` permits a callback on `https://notes.example` with a matching
port. `did:web:notes.example:app` also restricts callbacks to `/app` and its descendants:
`/app/callback` matches, `/app-other/callback` does not. Dot segments are refused.

`/authorize` checks the identifier locally and fetches nothing. The pod reads an app's DID document
only when the app [authenticates](#authenticating-a-didweb-app) at `/token`. Loopback identifiers and
redirect exceptions for these clients require development configuration. See
[DidWeb](../../../sempods-auth-core/src/main/kotlin/org/sempods/auth/core/DidWeb.kt) for the contract.

### `dyn:*` — dynamically registered apps

Desktop and MCP clients register their callback at `/_system/auth/register`. Loopback ports may
vary; other callbacks remain port-strict. Repeat registrations with the same
[fingerprint](../../../docs/mcp/authentication.md#dcr-fingerprint) reuse the client ID.

Interactive authorization always shows consent, with existing grants preselected. A
[silent request](connections.md#the-prompt-parameter) cannot reuse that consent. Token refresh
stays silent.

### `svc:*` — registered services

The pod assigns these IDs during [registration](#registering-a-service-client). The resulting
service uses [Client Credentials](service-clients.md#token-exchange), with no browser login.

## Authorize flow (overview)

The [Delegated walkthrough](user-access.md) shows the client calls. An authorization request sends
`response_type=code`, `client_id`, `redirect_uri`, a fresh `state`, and S256 PKCE parameters.
The pod signs the person in if needed, then reuses or asks for consent according to
[`prompt`](connections.md#the-prompt-parameter).

On approval, the callback carries `code` and the supplied `state`. On refusal, it carries `error`,
`error_description` and `state`; an `error_uri` may be configured. Either way it carries `iss`, the
pod URL (RFC 9207), as the metadata's `authorization_response_iss_parameter_supported` announces.
Check `state` and `iss` before redeeming the code. An omitted or empty `state` is not returned.

The app and service dialogs use the browser's preferred supported language from `Accept-Language`
and fall back to English. A switch between English and German keeps the current selection on the
page. The initial comes from the displayed name. The pod loads no remote logo. The app dialog
shows where the browser will return. The pod name opens the account and client details.

The consent form requires the pod session cookie and a single-use token bound to that screen's
client, callback, `state`, PKCE parameters, `authorization_details` and the grants its rows offered.
An ordinary dialog replaces what the app holds for the person, under
[each of their WebIDs](identity.md#equivalent-identities). One for
[named areas](#asking-for-named-areas) only adds to it:

| Submission | Result |
|---|---|
| A selection in the ordinary dialog | Replace the app's grants and `public-read` with it. A grant on all areas has its own box, ticked until the person clears it. Return a code. |
| A selection for named areas | Add it to what the app holds. Return a code. |
| Nothing selected in the ordinary dialog, or "Disconnect app" | Disconnect the app and remove its grants and refresh tokens under [every WebID that names the person](service-clients.md#managing-grants). `consent_required` for the empty selection, `access_denied` for the button. |
| Nothing selected for named areas | Leave grants unchanged; `consent_required`. |
| Cancel, or "Sign out everywhere" | Leave grants unchanged; `access_denied`. |
| No selected row the person can still delegate | `consent_required`. An ordinary dialog still disconnects the app, one for named areas leaves grants unchanged. Contexts created stay private, without grants. |
| Something the dialog did not offer, or a new context the pod refuses | A `400` page, with no redirect; nothing is written. |
| No session, a spent, foreign or outdated form token, a form for another request, or an unknown client or redirect | A `400`, `401` or `403` page, with no redirect. |

[OAuth errors](../../../docs/auth/oauth-errors.md) lists each `error_description` and its recovery.

The dialog shows existing grants first. "Add area" searches the remaining contexts. The owner
can also name a new private context, which the pod creates on confirmation. Each row starts with
"Read only", which grants `read`. "Read and edit" grants `read` and `write`. "Advanced" covers
sub-contexts, with the `**` forms of the same grants, and the separate `#manage**`. A person can
grant management alone. It includes present and future sub-contexts and confers no read access of
its own.

A third choice, "Edit without reading", grants `write` alone: the app adds, replaces and deletes
content and reads none of it, not even its own. The page says so. It appears where the app
[asks for that by name](#asking-for-named-areas), where it holds that already, so that confirming an
unchanged page keeps it, and where the person can write the context and not read it. Someone with `read` and `write**` gives both: under "Read and edit",
"Advanced" then offers sub-contexts "Edit without reading". The owner's console can
[set such a grant](service-clients.md#managing-grants) for a person.

Where the pod serves [grant management](service-clients.md#managing-grants), the dialog explains
that an app with `#manage**` can give others access that outlasts the app's own connection. A service
with the same grant can see and withdraw others' access. The pod intersects the selection with
what the person can delegate per permission and reach (`SPS-GRANT-013`, `SPS-GRANT-028`).
[Operational limits](operations.md#consent-and-grant-updates) cover concurrent changes and rollout.

Context IRIs in this request's `scope` grant no access: the person picks the areas, or the app
[names them](#asking-for-named-areas). Feature scopes select these other capabilities:

| Scope | Effect |
|---|---|
| `public-read` | [Public-context access](#public-read-flow) |
| `offline_access` | Suggest the [durable connection option](connections.md#offline_access) |
| `service-clients:manage` | Register services and decide their context access. Only where the pod [serves that](service-clients.md#managing-a-pod-as-a-service) |

`contexts:manage` and `grants:manage` are refused here with `invalid_scope`: only a service's
[management authority](service-clients.md#managing-a-pod-as-a-service) carries them.

### Asking for named areas

An app that knows which areas it needs names them in `authorization_details` (RFC 9396), a JSON
array sent as one URL-encoded query parameter. A task app asks to read, edit and manage its area:

<!-- doc-example: illustrative; the accepted and refused forms are tested in NamedConsentHttpTest -->
```json
[{
  "type": "https://schema.sempods.org/authorization/context-access",
  "identifier": "https://pods.example/alice/_system/contexts/tasks",
  "actions": ["read**", "write**", "manage**"]
}]
```

An owner console asks for every area with `identifier` `https://pods.example/alice/_system/contexts`
and `actions` `["manage**"]`. That identifier takes `read**` and `manage**` only. Discovery lists the
type in `authorization_details_types_supported`. A malformed value is
[`invalid_authorization_details`](../../../docs/auth/oauth-errors.md#invalid_authorization_details).

The dialog shows what the app already has and, apart from it, what it asks for. It offers only what
the person can delegate, down to the narrowest reach, with a separate decision for all areas.
The rest is left out without a word on why: an area may not exist, or be out of the person's reach.
The dialog creates no areas and takes nothing away.

**Compare the grants the token response reports with what you asked for.** A code only says that the
person approved something. Alice may approve `tasks` and decline all areas.

| The app returns and | Answer |
|---|---|
| Its own grants cover the request | A code, with no dialog |
| They do not | The dialog; with `prompt=none`, `consent_required` |

The second answer is the same whether the area does not exist, is out of the person's reach or was
not approved yet. [`prompt=consent`](connections.md#the-prompt-parameter) and
[`dyn:*` clients](#dyn--dynamically-registered-apps) show the dialog for a covered request too.
`scope=offline_access` and `scope=public-read` can go along; a privileged scope cannot.

### When an app may manage more

Grants belong to the app and the person, so they apply on every device at once. An approval that lets
an app manage more than before therefore ends its earlier connections, in either dialog, and the
dialog says so. For example, Alice reads Notes on a borrowed computer and later lets Notes manage
`family` on her phone. The computer's access token is answered `401 invalid_token` and its refresh
token `invalid_grant`, from the approval on. The phone connects with its new code.

More data access, another lifetime and management the app already had end nothing. `family/kids` is
covered by `family`; all areas are more than every area that exists today. Other apps, other people
and the pod session stay as they are.

## Token exchange

Send a form body to `/_system/auth/token`:

| Grant | Form fields |
|---|---|
| Authorization Code | `grant_type=authorization_code`, `code`, `redirect_uri`, `client_id`, `code_verifier` |
| Refresh | `grant_type=refresh_token`, `refresh_token`, `client_id`, optional feature `scope` subset |
| Client Credentials | `grant_type=client_credentials`; authenticate with [HTTP Basic](service-clients.md#token-exchange), or a `did:web` service with a [client assertion](service-clients.md#didweb-services) |

Delegated access tokens last at most one hour, capped by the remaining connection lifetime. Their
subject is the person's WebID; the issuer is the pod URL. Context grants are resolved on every
request and never appear in the token. Refresh down-scoping applies only to feature scopes.

Every code exchange and refresh reports the app's current context grants in
`authorization_details`, one object per area in the form [above](#asking-for-named-areas), and `[]`
where it holds none. A withdrawn grant is missing from the next refresh. A request may send the
parameter too, and is refused with `invalid_authorization_details` unless it names exactly the
grants the token acts with: the current ones, or `[]` for a code of
[`service-clients:manage`](#managing-service-clients), whose token reaches no data. A service's
response carries it only where the request did.

Pod tokens are RS256-signed; public keys are at `/_system/auth/jwks.json`.
[PodTokenIssuer](../../src/main/kotlin/org/sempods/pods/oauth/PodTokenIssuer.kt) owns the claim contract.

### Authenticating a `did:web` app

A `did:web` app is a public client unless it sends a client assertion. It can send one with the
Authorization Code and Refresh grants, under the [rules for a service's](service-clients.md#didweb-services):

<!-- doc-example: illustrative; form checked against ClientAuthenticatedConnectionHttpTest -->
```http
POST {podUrl}/_system/auth/token
Content-Type: application/x-www-form-urlencoded

grant_type=refresh_token
&refresh_token=…
&client_assertion_type=urn%3Aietf%3Aparams%3Aoauth%3Aclient-assertion-type%3Ajwt-bearer
&client_assertion=eyJhbGciOiJFUzI1NiIsImtpZCI6ImRpZDp3ZWI6bm90ZXMuZXhhbXBsZSNrZXktMSJ9…
```

The pod checks every assertion it is sent. A refused one answers `invalid_client` and leaves the
code or refresh token usable. `client_id` is optional beside an assertion. The code or refresh token
of another client answers `invalid_grant`.

An app that has authenticated once in a connection has to at every later refresh of it:
[connections bound to the client's key](connections.md#connections-bound-to-the-clients-key).

## Protocol messages

The pod reads and writes these messages at its HTTP edge (`api/pod/system/auth`) and, signing a
person in, as a relying party. Where Nimbus (`oauth2-oidc-sdk`, `nimbus-jose-jwt`) does not build
one on purpose, the second column says why.

| Message | Read or written by | Code |
|---|---|---|
| Registration request (RFC 7591) | SDK `ClientMetadata` | [PodRegistrationMessages](../../src/main/kotlin/org/sempods/api/pod/system/auth/PodRegistrationMessages.kt) |
| Registration answer and error | SDK `ClientInformationResponse`, `ClientRegistrationErrorResponse` | [PodRegistrationResponses](../../src/main/kotlin/org/sempods/api/pod/system/auth/PodRegistrationResponses.kt) |
| Token answer and error | SDK `AccessTokenResponse`, `TokenErrorResponse`; status and headers by hand | [PodTokenResponses](../../src/main/kotlin/org/sempods/api/pod/system/auth/PodTokenResponses.kt) |
| `authorization_details`, read and written | SDK `AuthorizationDetail`; the exact fields, identifiers and actions by hand, because the SDK passes over a member it cannot read | [PodAuthorizationDetailsMessages](../../src/main/kotlin/org/sempods/api/pod/system/auth/PodAuthorizationDetailsMessages.kt) |
| Authorization request | SDK `AuthorizationRequest`; the address, `state` and `code_challenge` by hand, as sent, because the flow validates the first and returns `state` exactly | [PodAuthorizeMessages](../../src/main/kotlin/org/sempods/api/pod/system/auth/PodAuthorizeMessages.kt) |
| Code redirect | By hand: the SDK trims `state` and refuses a blank one | [PodAuthorizeResponses](../../src/main/kotlin/org/sempods/api/pod/system/auth/PodAuthorizeResponses.kt) |
| Authorization error redirect | By hand: the SDK cannot remove an `error_uri` the client's redirect already carries, and refuses the blank `state` this echoes | [PodOAuthErrorResponses](../../src/main/kotlin/org/sempods/api/pod/system/auth/PodOAuthErrorResponses.kt) |
| Token request: `authorization_code` and `refresh_token`, alone or with `private_key_jwt`; `client_credentials` with `client_secret_basic` or `private_key_jwt` | SDK `GrantType`, `AuthorizationCodeGrant`, `RefreshTokenGrant`, `ClientSecretBasic`; repeated parameters, the choice of grant and the assertion parameters by hand, where `TokenRequest.parse` holds a different profile | [PodTokenMessages](../../src/main/kotlin/org/sempods/api/pod/system/auth/PodTokenMessages.kt) |
| Client assertion of a `did:web` service or app, and a service's software statement | SDK `ClientAuthenticationVerifier`; the `did:web` issuer, algorithms, `kid`, one audience and a `jti` spent after the checks on top | [DidWebClientAuthentication](../../src/main/kotlin/org/sempods/pods/oauth/didweb/DidWebClientAuthentication.kt) |
| The DID document of a `did:web` service or app | Fetched behind the outbound guard, read by hand: `authentication` methods with a `publicKeyJwk` | [DidWebKeys](../../src/main/kotlin/org/sempods/pods/oauth/didweb/DidWebKeys.kt) |
| The pod's signing keys (JWKS) | `JWKSet` | [SigningKeys](../../../sempods-auth-core/src/main/kotlin/org/sempods/auth/core/SigningKeys.kt) |
| The pod's discovery documents | By hand: the map is the contract ([modularity](../../../docs/concepts/modularity.md)) | [PodOAuthMetadataEndpoint](../../src/main/kotlin/org/sempods/api/pod/system/auth/PodOAuthMetadataEndpoint.kt) |
| The provider's discovery document | By hand: the members this client needs, read from its JSON, fetched over the pod's `HttpTransport` | [OidcProviderMetadata](../../../sempods-auth-core/src/main/kotlin/org/sempods/auth/core/OidcProviderMetadata.kt) |
| The provider's signing keys | Fetched over `HttpTransport` by a `ResourceRetriever`, again after a key rotation; read by the SDK's `IDTokenValidator` | [OidcRelyingParty](../../../sempods-auth-core/src/main/kotlin/org/sempods/auth/core/OidcRelyingParty.kt) |
| Sign-in request to the identity provider | SDK `AuthenticationRequest` | [OidcRelyingParty](../../../sempods-auth-core/src/main/kotlin/org/sempods/auth/core/OidcRelyingParty.kt) |
| The provider's answer at `oidc/callback` | By hand: five query parameters, `state`, `iss`, `code`, `error` and `error_description`, none trusted before `state` finds the parked sign-in. `iss` (RFC 9207) is checked before an error is believed | [PodAuthEndpoint](../../src/main/kotlin/org/sempods/api/pod/system/auth/PodAuthEndpoint.kt), [BrowserSignIn](../../../sempods-auth-core/src/main/kotlin/org/sempods/auth/core/BrowserSignIn.kt) |
| Code exchange with the provider | Request by hand: the pod's `HttpTransport.postForm` takes a form, not an SDK request; answer and ID token by the SDK's `OIDCTokenResponseParser` and `IDTokenValidator` | [OidcRelyingParty](../../../sempods-auth-core/src/main/kotlin/org/sempods/auth/core/OidcRelyingParty.kt) |

The use cases in `pods/oauth/flows` name no SDK type; `PodOAuthFlowsBoundaryTest` checks it.

## Public-read flow

Ordinary public resource reads need no token. For a client that needs a bearer, `scope=public-read`
can issue one limited to public contexts. For a signed-in app with context grants, `public-read`
adds the public contexts to those grants (`SPS-GRANT-020`).

An interactive request for `public-read` signs the person in if needed, even on a pod with
no public contexts. The person can delegate private access or reuse an existing grant.
`prompt=consent` always asks for the dialog. The person selects "All public areas" explicitly on
first use. The dialog offers it when the pod has public contexts, the client asks for it or the app
already holds it. When no context is public, `public-read` alone yields `consent_required`
(`SPS-GRANT-014`). A person can approve it alongside a context grant for access to future
publications. The token's subject is the person's WebID.

Anonymous authorization requires `prompt=none`, only `public-read`, and no valid pod session.
It also works for a `dyn:*` client, and its token has a new synthetic subject. A failed provider
login is returned as an error and does not resume as anonymous authorization. With no public
contexts, the result is `consent_required`.

[PodAuthorizeFlow](../../src/main/kotlin/org/sempods/pods/oauth/flows/PodAuthorizeFlow.kt) owns the
validation order and authorization decisions.

## Registering a service client

Send this body to `POST /_system/auth/register` without a bearer for self-registration:

<!-- doc-example: illustrative; metadata checked against PodClientRegistration and ServiceConsentHttpTest -->
```json
{
  "client_name": "Notes Sync",
  "grant_types": ["client_credentials"],
  "token_endpoint_auth_method": "client_secret_basic",
  "redirect_uris": ["http://127.0.0.1/callback"]
}
```

The response carries a `svc:` ID, a one-time secret and `activation_expires_at` in epoch seconds.
The registration has no grants and is removed after 24 hours unless the owner activates it. With a
valid `service-clients:manage` bearer, registration is active immediately and has no deadline; it
still starts without grants. Another bearer is refused. The [service walkthrough](service-clients.md#registration-and-consent)
covers activation, consent callbacks and checking access.

| Member | Handling |
|---|---|
| `grant_types`, `token_endpoint_auth_method` | Exactly `["client_credentials"]` and `client_secret_basic`; another secret-holding shape is `invalid_client_metadata` |
| `client_name` | Required; `invalid_client_metadata` without it |
| `redirect_uris` | Optional; omit it for a headless service. Each follows the [redirect rules](#redirect-rules), else `invalid_redirect_uri` |
| A non-empty `scope`, `jwks`, `jwks_uri` or `response_types` | `invalid_client_metadata` |
| Any other member, display metadata included | Neither stored nor echoed |

The [registration contract](../../src/main/kotlin/org/sempods/pods/oauth/flows/PodClientRegistration.kt)
owns validation. On a lost response, a retry creates another registration; a provisional one
expires, and an active one needs [removal](service-clients.md#managing-service-clients).
This profile is experimental; the [service guide](service-clients.md#consent) links the proposed
portable profiles.

### Registering a `did:web` service

A service with a `did:web` identity registers under that identifier and gets no secret. It sends
`"token_endpoint_auth_method": "private_key_jwt"` and a `software_statement` (RFC 7591 §2.3):

<!-- doc-example: illustrative; checked against DidWebServiceClientHttpTest -->
```json
{
  "client_name": "Owner Console",
  "grant_types": ["client_credentials"],
  "token_endpoint_auth_method": "private_key_jwt",
  "software_statement": "eyJhbGciOiJFUzI1NiIsImtpZCI6ImRpZDp3ZWI6Y29uc29sZS5leGFtcGxlI2tleS0xIn0…"
}
```

The statement is a JWT signed with a key from the service's DID document. Its `iss` and `sub` are
the `did:web` identifier, its `aud` is the registration endpoint `{podUrl}/_system/auth/register`
as one value, and it carries a `jti`. The pod checks it like a
[client assertion](service-clients.md#didweb-services), so it is accepted once. The two audiences
are disjoint, so a statement is never a client assertion. A `client_name` or `redirect_uris` the
statement states takes precedence over the body's. Each segment of the identifier is letters, digits, `.`, `-`
and `_`, so no port and no `/`: the owner could not name it in a management route otherwise.
Development accepts a loopback one with a port.

The response carries the identifier as `client_id`, `token_endpoint_auth_method: "private_key_jwt"`
and no `client_secret`. Activation, the `service-clients:manage` bearer and the members in the table
above work as for a `svc:` service. A repeat registration answers the registration that stands,
unchanged.

| Case | Answer |
|---|---|
| No `software_statement` | `invalid_software_statement` |
| A statement that does not verify, has another or more than one audience, or was used before | `invalid_software_statement` |
| A statement stating another `token_endpoint_auth_method` or `grant_types`, a member the table above refuses, or a `client_name` or `redirect_uris` that is `null` or of another type | `invalid_software_statement` |
| An identifier with a port, such as `did:web:console.example%3A8443`, or another character outside letters, digits, `.`, `-` and `_` | `invalid_software_statement` |
| The pod reads too many DID documents at once | `429 slow_down` with `Retry-After` |

## Managing service clients

Request `service-clients:manage` through owner consent. The bearer lasts one hour and can register
services, replace their grants, and manage their credentials. It resolves no context permissions
itself. **It can create lasting data access:** the tool can obtain a service secret, grant contexts
and use that service after its own authority expires. The consent asks for that authority explicitly.

Request one privileged scope at a time; combining it with ordinary access scopes is refused.
`offline_access` is ignored. Approval is required each time; `prompt=none` cannot obtain it.
Declining this screen leaves existing access unchanged. Disconnecting the management app revokes
its authority. Each management call checks the current pod owner.

An authority stored under consent version 1 may only narrow the grants of an active `svc:`
registration. Registration, and a replacement that widens grants or targets a provisional or
operator-provisioned registration, return `403 insufficient_scope`; request fresh owner consent.
The [management API](service-clients.md#managing-service-clients) and
[authority contract](../../src/main/kotlin/org/sempods/pods/oauth/flows/PodServiceClientManagement.kt)
describe operations and version checks.

## Managing contexts

Creating, replacing and deleting contexts is the specification's optional
[`context-management` module](https://github.com/sempods/sempods-spec/blob/main/spec/modules/context-management.md),
served by the `:sempods-context-management` module beside the server. The sempods deployment installs it.
A pod without it serves the catalogue and the descriptions alone: `PUT` and `DELETE` on a context
answer `405`, and `contexts:manage` is not in `sempods_service_management_scopes`. The catalogue still
reports a context a `#manage**` grant reaches as `manageableContext` (`SPS-CTX-034`).
The rest of this section describes a pod that serves it.

An app, including the owner's, creates, replaces and deletes the contexts its `#manage**` grants
cover with `PUT` or `DELETE /_system/contexts/{path}`, while the person who delegated them still holds
that `manage**` ([Managing grants](service-clients.md#managing-grants) has the case). For example,
authority over `apps/notes` does not authorize deletion of `contacts`.

A service can hold `contexts:manage` instead, the authority over every context; see
[Managing a pod as a service](service-clients.md#managing-a-pod-as-a-service). Neither reads data, but
deleting a context deletes its data. The catalogue reports such a context as `manage` alone.

## Specification deviations

| Behavior | Deviates from | Tracked in |
|---|---|---|
| Pod access tokens carry no `aud` claim ([sharp edge](operations.md#sharp-edges)) | `SPS-MCP-038` | — |
| A [`did:web` service](service-clients.md#didweb-services) registers, and the pod reads its DID document for its keys. It reads an app's where the [app authenticates](#authenticating-a-didweb-app) | `SPS-AUTH-003`, `SPS-AUTH-007` | [sempods-spec#154](https://github.com/sempods/sempods-spec/issues/154) |

## What lives elsewhere

- [Identity and trust](identity.md): WebIDs and pod login.
- [User connections](connections.md): lifetime, refresh and sign-out.
- [Operations](operations.md): rate limits, discovery, sharp edges, audit retention and maintenance.

<!-- doc-examples: checked -->
