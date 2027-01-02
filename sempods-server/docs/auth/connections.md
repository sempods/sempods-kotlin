# User connections

<!-- doc-examples: checked -->

[Delegated access](user-access.md) · [OAuth reference](oauth.md) · [Operations](operations.md)

A user can let an app stay connected after the browser closes. For example, Alice approves Notes
for a durable connection. Notes renews its tokens without another login until the connection
expires, is disconnected in the consent dialog or [revoked by a manager](service-clients.md#managing-grants),
is ended by sign-out, or ends because the app is [allowed to manage more](oauth.md#when-an-app-may-manage-more).

## `offline_access`

Ordinary authenticated consent issues a refresh token. The owner of that consent chooses the
connection lifetime. The dialog shows the selected duration and idle window. It starts with the
previous choice. On first use `scope=offline_access` visibly preselects the durable option.
The pod issues no OIDC `id_token` and advertises no `openid` scope.

| Consent choice | Idle window | Absolute ceiling |
|---|---|---|
| Shorter connection | `SEMPODS_SESSION_CONNECTION_IDLE_HOURS` (96 hours) | `SEMPODS_SESSION_CONNECTION_ABSOLUTE_DAYS` (7 days) |
| Durable connection | `SEMPODS_DURABLE_CONNECTION_IDLE_DAYS` (90 days) | `SEMPODS_DURABLE_CONNECTION_ABSOLUTE_DAYS` (180 days) |

The screen shows configured values. Refresh renews the idle window but never the absolute ceiling:
even a daily sync must ask for authorization again by day 180 under the defaults. Configuration
values must be positive, and the idle window cannot exceed the ceiling.

`offline_access` is omitted from the returned `scope`. The response exposes no connection-class
or refresh-expiry field. On refresh, `offline_access` is ignored before feature-scope downscoping.
Anonymous public-read, Client Credentials and one-hour privileged scopes have no refresh token.
Authenticated public-read and [management of areas](oauth.md#asking-for-named-areas) by an app
follow the ordinary consent lifetime.

The [JVM guide](user-access.md#stay-connected) explains the client's current refresh API limits.

## Refresh token rotation

A successful refresh replaces the refresh token. **Store the replacement and serialize refreshes
for one connection.** If its response is lost, the pod accepts one retry with the predecessor
within the [configured grace period](operations.md#refresh-rotation-grace), 60 seconds by default.
The retry gets a fresh successor in the same family and retires the original successor. Use the
retry's response and discard a late response from the original request. The retired token cannot
start a second continuing chain. Presenting it counts as reuse and ends the whole family, including
the retry's successor, with `invalid_grant` and `refresh token replaced by a retry; family revoked`.

The allowance is shared across server replicas and consumed once. It ends at the configured
deadline, when a successor starts rotating, or when the family ends. A second retry, a retry at or
after the deadline, or reuse of an older ancestor revokes the whole family. That strict detection
also applies when the request names the wrong pod, client or scopes. Within a still-eligible
window, these invalid requests are refused without consuming the retry. Two simultaneous
refreshes can receive responses, but only the retry's successor remains usable; a third ends their
connection. Using the replaced successor also ends it, including when two tabs received the two
responses. Families rotated before grace support, or while it was disabled, have no allowance.

Grace preserves the family's lifetime and checks the same pod, client, current grants and requested
scopes as an ordinary refresh. It cannot restore a signed-out, disconnected or limit-retired family.
The tradeoff is delayed reuse detection: somebody holding a stolen predecessor can also claim that
one retry during the window and take over the connection by displacing the original successor.
When the legitimate client next presents that successor, the pod detects the conflict and ends
both sides' connection. If that client never returns, the takeover can last until the family's
normal expiry or another retirement. Grace cannot distinguish a stolen predecessor from a lost
response at the time of the retry. The amendment to `SPS-AUTH-033` is proposed in
[sempods-spec#142](https://github.com/sempods/sempods-spec/issues/142); enabled grace deviates from
the current requirement to revoke on every reuse. Setting the period to zero retains strict reuse
detection.

On a [bound connection](#connections-bound-to-the-clients-key) all of this takes a valid client
assertion: a request without one is refused first, and is no reuse.

On `invalid_grant`, reconnect through authorization; do not retry indefinitely. Deleting a context
removes its grants immediately and can also end a connection when that deletion removes its last
delegation.

A refresh token the pod does not recognise is logged with a fingerprint of the token. The log
cannot name the person: no family or WebID remains, and `client_id` names an app.
Reuse and presentation of a replaced successor are logged at WARN with their cause, the stored
client ID, family ID and the presented token's fingerprint. Plaintext tokens are never logged.

The [shared refresh store](../../../sempods-auth-core/src/main/kotlin/org/sempods/auth/core/RefreshTokenStore.kt)
owns hashing and replay detection. The
[pod refresh store](../../src/main/kotlin/org/sempods/pods/oauth/PodRefreshTokenStore.kt) owns lifetime
and family-retirement rules. Deployments predating lifetime consent need the
[delegation reset](operations.md#upgrading-old-delegations).

## Connections bound to the client's key

The first valid [client assertion](oauth.md#authenticating-a-didweb-app) a `did:web` app sends binds
the connection to the app's key, whether it comes with the code exchange or with a later refresh.
Suppose Notes sends one and somebody has stolen its refresh token. Without Notes' private key, that
token renews nothing from then on.

| Refresh of a bound connection | Answer |
|---|---|
| A valid assertion from the app | New tokens. The new refresh token is bound as well |
| No assertion, or a refused one | `invalid_client` |
| The pod reads too many DID documents at once | `429 slow_down` with `Retry-After` |

Neither refusal ends the connection or spends the token, so try again with a fresh assertion. The pod
also answers `invalid_client` while it cannot read the app's DID document. An assertion is accepted
once, so the retry after a lost response needs a fresh one too.

A bound connection stays bound. An app that stops sending assertions reconnects through
authorization and exchanges that code without one. Its other connections are bound one by one, each
by its own first valid assertion.

## New consent and multiple devices

Each code exchange starts a separate refresh family. Signing in to Notes on a phone leaves the
same app's desktop connection usable. The lifetime choice applies to the new family. Choosing the
shorter connection on the phone neither shortens nor revokes the desktop's durable family.

The pod bounds live families per pod, client ID and person, including derivable WebID aliases.
After writing a new family, cleanup protects the newest live family and retires excess families
among the others in order of their last rotation, or issuance if never rotated. MongoDB assigns
an immutable issuance order shared across replicas, so simultaneous exchanges agree on the family
to keep even when clocks tie or an older connection rotates. Expired and revoked families do not
count. At limit 1, a concurrent newer exchange can displace an earlier one; the earlier exchange
checks before returning and answers `invalid_grant` if its family has already been retired. The
[family-limit setting](operations.md#connection-family-limit) controls the bound. Refreshing a
family retired by this limit returns `invalid_grant` with
`error_description=refresh token retired: connection limit`.

Family revocations are logged with their cause, client ID and family ID. Explicit disconnects
are distinguished from withdrawals of the app's last grant. Sign-out, reuse and withdrawn grants
still end the affected families. So does an approval that lets the app
[manage more than before](oauth.md#when-an-app-may-manage-more): refreshing such a family returns
`invalid_grant` with `error_description=connection ended: the app has since been given more to manage`.
A consent change during code exchange returns `invalid_grant`
with `authorization code superseded by a later consent`, including a later choice of the shorter lifetime.
The specification proposal for coexistence and
per-family lifetime choices is [sempods-spec#142](https://github.com/sempods/sempods-spec/issues/142).

## The `prompt` parameter

| Value | Behavior |
|---|---|
| Omitted | Reuse grants after the lifetime question was answered, and where they cover the [areas the app names](oauth.md#asking-for-named-areas); otherwise show consent |
| `none` | Request no interaction; requires a valid pod session and reusable consent |
| `consent` | Show consent |
| `login` or `select_account` | Authenticate again; forward to the provider where supported |
| `create` | No effect |
| Anything else | `invalid_request` |

`prompt=none` answers `login_required` without a pod session and `consent_required` when consent
cannot be reused. Both require an interactive retry. A
[`dyn:*` client](oauth.md#dyn--dynamically-registered-apps) has its own consent rule. Anonymous [public-read](oauth.md#public-read-flow) has its own silent
flow. A session avoids another identity-provider login but grants no data access by itself.
Google supports forwarded prompts; Apple does not guarantee them.

The pod session lasts twelve hours from its last authorization, capped at thirty days from sign-in.
Data requests and token refresh do not renew it. Browser cookie rules can prevent silent login
in an iframe; HTTP token refresh does not depend on a shared site.

## Signing out

“Sign out everywhere” ends sessions, authorization codes, refresh families and existing user
access tokens **on that pod**, across apps and known equivalent identities. Other pods, the
identity provider, other people and service clients keep their own sessions or credentials.

Sign-out keeps grants, so an app may reuse them after another login. Removing one app's access
also removes its grants. The calling app receives `access_denied` with `error_description=signed out`.

Sign-out is available on the consent page and the service consent page, and requires the session
cookie and that page's one-time form token.
There is no separate sign-out page or per-browser option; a person with no grants or public
contexts may never reach that screen. Replicas need synchronized clocks for the time-based cutoff.
[PodSignOut](../../src/main/kotlin/org/sempods/pods/oauth/PodSignOut.kt) owns the exact boundary,
including equivalent identities and sign-ins in the same second.
