# AGENTS.md — sempods

Scope: project-level guidance for the whole repository — everything below holds for every module
unless a narrower file says otherwise. The IST documentation is in [`docs/`](docs/).

**Three modules carry their own `AGENTS.md`**: [`sempods-auth`](sempods-auth/AGENTS.md),
[`sempods-mcp`](sempods-mcp/AGENTS.md) and [`sempods-server`](sempods-server/AGENTS.md), the last
with two more scoped to packages inside it
([`pods/`](sempods-server/src/main/kotlin/org/sempods/pods/AGENTS.md),
[`ai/`](sempods-server/src/main/kotlin/org/sempods/ai/AGENTS.md)). The others have none and take
this file directly — that is the normal case, not a gap to be filled.

**The pod server is [`sempods-server/`](sempods-server/)**, one module among many rather than the
product. It carries its own [`sempods-server/AGENTS.md`](sempods-server/AGENTS.md), which
points back here for the mission, terminology and documentation map below. This file remains the
authority where the two overlap.

## Start here

- [`docs/agents/ai-instructions.md`](docs/agents/ai-instructions.md) — how instructions are
  discovered and which file wins where two disagree. Every agent frontend routes through it.
- [`docs/agents/documentation-strategy.md`](docs/agents/documentation-strategy.md) — the three
  documentation types, and the rules for when *not* to document something. Read it before touching
  any `*.md`.
- [`CONTRIBUTING.md`](CONTRIBUTING.md) §"What this project will not change" — the non-negotiable
  invariants. Canonical there rather than here, because the same list binds contributors; see the
  section below.

`GEMINI.md`, `.github/copilot-instructions.md` and `.cursor/rules/` are compatibility pointers back
to this file — Codex, opencode and Claude Code read it directly. Everything canonical is here, under
`docs/agents/`, or — for the invariants alone — in `CONTRIBUTING.md`; a pointer that grows rules of
its own is a pointer that drifts.

## Project mission

sempods.org is a private, non-profit project that defines an open, copyable standard for self-hosted "semantic pods".
A pod is an isolated tenant (conceptually a separate store/account) that can be hosted by anyone and used by multiple
apps.

Core goals:

- Linked Data / JSON-LD CRUD over HTTP
- OAuth-based authorization for apps and agents
- Graph-based access control where the 4th RDF dimension (named graph) is called "Context"
- A SPARQL endpoint that enforces a context sandbox (read and write)
- Future: agents and dataflows/sync between pods

This is not a business idea. Optimize for openness, clarity, and interoperability.

## Terminology

- Pod: a tenant / account boundary. Implementations may use separate repositories/stores per pod.
- Context: named graph / RDF4J context. Every statement belongs to exactly one context.
- Grant: a permission on a context, written `<context-iri>#read|write|manage`. Durable server-side
  policy, resolved per request from the grant store — it never travels in an access token.
- Scope: an OAuth scope in the RFC 6749 sense — a coarse feature capability such as `public-read`.
  These *do* travel in the token. See [sempods-spec `spec/core/grants.md`](https://github.com/sempods/sempods-spec/blob/main/spec/core/grants.md)
  §1; parts of the code still say "scope" where "grant" is meant. Ask `PodScopeValidator` which
  shape a string is.

## Non-negotiable invariants

The list is [`CONTRIBUTING.md`](CONTRIBUTING.md) §"What this project will not change" — the public
statement of what the model is, and the one every feature request is made to confirm against
(`.github/ISSUE_TEMPLATE/feature_request.yml`). It is **not** restated here; a second copy is how
the two came to disagree about what an invariant even was.

It binds code exactly as it binds contributions. A change that breaks one of those properties is
declined however well it is implemented, and the way to challenge one is an issue against that
list, not a pull request here.

## Security stance

- Enforce the sandbox server-side — concretely, do not trust client-supplied FROM/FROM NAMED.
- Forbid or strictly gate risky SPARQL features (e.g., SERVICE / federated queries) unless explicitly supported.
- Always return deterministic HTTP errors (401/403/400/429/500).

## Documentation

[`docs/agents/documentation-strategy.md`](docs/agents/documentation-strategy.md) is the authority:
the document types, the writing rules and the definition of done. Read it before touching any
`*.md`. [`docs/agents/doc-review.md`](docs/agents/doc-review.md) checks a change, a pull request or
a path against it.

## Auth layer (sempods-auth)

The `sempods-auth` module is a **standalone Ktor service** (port 8091) implementing the WebID identity
registry and the OIDC bridge that turns a provider login into a sempods JWT — see `sempods-auth/AGENTS.md`.

Key design choices:
- No application-framework dependency. It builds on the `sempods-commons` family directly: `sempods-commons`
  for configuration (`Env`), logging, `BaseModule`, WebID derivation (`WebIdUriDeriver`), URL
  handling (`UrlUtil`) and HTML escaping; `sempods-commons-ktor` for the trace binding;
  `sempods-commons-mongo` for the document helpers — plus `sempods-auth-core` for the OAuth
  machinery all three services share
- Separate MongoDB database (`sempods-auth`), raw driver (no Morphia)
- Ktor routing: extension functions in `api/` packages
- WebID URI space: `id.sempods.org/e/<sha256(email)>` (EMAIL) and `id.sempods.org/oidc/<sha256(iss+sub)>` (OIDC)
- Live: WebID profiles + content negotiation (Turtle / JSON-LD / HTML), the OIDC bridge with
  Google and Apple, and a standard provider surface (`/.well-known/openid-configuration`,
  `/authorize`, `/token`) that the pod server and the hosted MCP service sign in against. Tokens
  from the removed `GET /login`: [current limits](sempods-auth/docs/identity-service.md#current-limits)

## Documentation map

Agent instructions: `docs/agents/` — the hub, documentation strategy,
[issue-work procedure](docs/agents/issue-work.md), [doc-review procedure](docs/agents/doc-review.md)
and [release procedure](docs/agents/release.md).

Vision and architecture:

- Vision: `docs/vision.md`
- Architecture: [docs/concepts/](docs/concepts/README.md) — deployment seams, graph retrieval,
  hosted MCP and service access
- Proposals: [docs/proposals/](docs/proposals/README.md) — unimplemented designs with owning issues;
  module-local proposals are linked from their module instructions

IST documentation:

- Testing (IST): [`docs/testing.md`](docs/testing.md) — how the integration suites are composed,
  and the **test observer**: each test run changes or watches a seam for its own trace alone, in the
  injector every test shares. Read it before writing a test double, a fake or a fixture
- Naming (IST): `docs/naming.md` — the authority for how "sempods" is written in prose and
  in code, the package namespace, and the names that are frozen because a deployed host, a database
  or a published IRI depends on them
- Client family: [sempods-client/README.md](sempods-client/README.md) — quick start and module choice;
  [client API guide](sempods-client/docs/client.md) and [transport](sempods-client/docs/transport.md);
  [RDF4J](sempods-client-rdf4j/README.md), [media](sempods-client-media/README.md),
  [host administration](sempods-control-plane-client/README.md) and
  [pod management](sempods-pod-management-client/README.md)
- Authentication: [docs/auth/README.md](docs/auth/README.md) — cross-module overview;
  [pod OAuth](sempods-server/docs/auth/README.md), [identity service](sempods-auth/README.md)
  and [shared auth library](sempods-auth-core/README.md)
- Pod data layer (PodFacade, the graph store seam): `sempods-server/src/main/kotlin/org/sempods/pods/AGENTS.md`
- MongoDB document contract (IST): `sempods-commons-mongo/docs/document-contract.md` — what a row written through these helpers looks like (null and empty omitted, `Instant` at milliseconds, `_id`), the two query asymmetries that follow from it, and the conventions for writing a DAO on them. It sits at the module whose helpers implement it because it holds for all three services
- Collection layer (IST): `sempods-server/docs/collections.md` — the pod server's collections: hand-written driver DAOs, the three whose store belongs to a shared module instead, which database, and indexes over existing data
- Java base image (IST): `deployments/java-base/README.md` — what the service images inherit, and the weekly rebuild that publishes it
- AI layer (IST): `docs/ai-layer.md`
- MCP per-pod surface (IST): `docs/mcp/` — JSON-RPC endpoint, tools, OAuth-gated access, client behavioral clusters
- LOD/REST/CRUD layer: **not here** — it is [sempods-spec `spec/core/lod-crud.md`](https://github.com/sempods/sempods-spec/blob/main/spec/core/lod-crud.md). Two-layer model, context rules, base64url convention. Cited from this code by requirement identifier
- Context namespace: **not here** — [sempods-spec `spec/core/contexts.md`](https://github.com/sempods/sempods-spec/blob/main/spec/core/contexts.md). Where context IRIs live, what a context may be called, and why a `_system` IRI is protected but still describable
- Text2Model endpoint (IST): `docs/ai/semweb/text2model.md`
- Task use-case playbook (IST, includes `model2model` examples): `docs/ai/semweb/use-cases/tasks.md`
- What agents may be told about this project: `context7.json` — its `rules` array asserts facts
  about grants, contexts, SPARQL, client identity and trademark language, and is served to agents
  outside this repository. A behaviour change can turn one of them into a lie

## Working rules

- Any behavior change must come with tests (prefer HTTP-level conformance tests). A test changes a
  seam through its test observer ([`docs/testing.md`](docs/testing.md)), and a new seam brings one.
- Prefer explicit specs + conformance tests over clever query rewriting. This is a working rule
  rather than a property of the model, which is why it is here and not in the list above.
- Be conservative with backward-incompatible changes.
- Upgrade orchestration belongs to the concrete deployment; add no migration framework to shared
  modules ([deployment responsibilities](docs/concepts/modularity.md#deployment-and-upgrades)).
- Most modules here are published. An artifact whose types appear in a module's public signatures
  is declared by that module, on `api` — not inherited from a sibling that brings it, and not the
  artifact one level up from the one the type is in. `./gradlew buildHealth` checks this against
  the bytecode and fails the build; `:consumer-probe:auth` and `:consumer-probe:mcp` cover the
  embedding contract of the two services the plugin structurally cannot see — that contract only,
  not their wider accidental surface. `:consumer-probe:client`, `:consumer-probe:client-media`,
  `:consumer-probe:client-rdf4j`, `:consumer-probe:control-plane`, `:consumer-probe:pod-management`
  and `:consumer-probe:opentelemetry` check the client artifacts from outside. See
  `docs/concepts/modularity.md` §"Open-source readiness".

## Quick reference

| | |
|---|---|
| Infrastructure for tests | `docker compose -f deployments/local/compose.yaml -f deployments/test/compose.test.yaml up -d` then `deployments/test/garage/init.sh` |
| Full suite | `./gradlew test` |
| Everything CI runs | `./gradlew test checkNoLoggingBinding checkNoTestLibrariesInPom checkNoMissingPomDependencies checkDocLinks checkImageMetadata checkPublishedSignatures` |
| Dependency boundary | `./gradlew buildHealth` → `build/reports/dependency-analysis/build-health-report.txt` |
| Run the pod server | `./gradlew :deployments:sempods:image:run` → `http://localhost:8090` |
| Publish a snapshot | `./gradlew publishAllPublicationsToCentralSnapshotsRepository` |

The infrastructure step is not optional and not obvious: without it `S3PodMediaStoreTest` **skips
silently** and the Mongo-backed suites fail in ways that read like product bugs.

Test flags: `-PtestStdout` restores standard streams for one run, `-PtestMethodsConcurrent` runs
methods concurrently as well as classes, `-PtestPortBase=<n>` gives a second build on the machine
its own ports and databases.

Java 25 is required to build; published bytecode targets Java 21. **A JDK 21 has to be installed
beside it**, or `./gradlew test` fails in `:consumer-probe:client`.

## What this repository deliberately does not have

**No formatter and no linter** — no ktlint, no detekt, no spotless, no `.editorconfig`. Do not
introduce one, and do not assume one has run. Style comes from the surrounding file:

- two-space indentation, in Kotlin and in `.kts`
- trailing commas in parameter lists, named arguments at call sites
- backtick test method names, written as sentences
- no file-level licence headers — a file starts with `package`
- KDoc on interfaces and DTOs carries the field-level contract; most files open with one

Comments in build files, workflow files and `gradle.properties` follow writing rule 3 in
[`docs/agents/documentation-strategy.md`](docs/agents/documentation-strategy.md#the-writing-rules).

## Before you commit

1. `./gradlew test checkNoLoggingBinding checkNoTestLibrariesInPom checkNoMissingPomDependencies checkDocLinks checkImageMetadata checkPublishedSignatures` — after the
   infrastructure step above.
2. `./gradlew buildHealth` — the `api`/`implementation` boundary. A dependency in the wrong
   configuration fails a separate CI job, not this one.
3. Documentation, in this same change: run
   [`doc-review`](docs/agents/doc-review.md) on your change. It walks §"Definition of
   done" in [`docs/agents/documentation-strategy.md`](docs/agents/documentation-strategy.md).
4. `git commit -s`. The DCO workflow fails the pull request without a `Signed-off-by` line. Work
   done with an AI assistant also carries `Co-Authored-By` for the model —
   [`CONTRIBUTING.md`](CONTRIBUTING.md) §"AI-assisted contributions" is the policy, and it is the
   human who signs off who is the author.
5. Commit messages are **full imperative sentences in plain English**, not Conventional Commits —
   "Take MongoDB's key type out of the seams, and check that it stayed out", not `refactor: …`.
   The subject names the change directly, in the fewest words that stay correct: "Correct the
   pod-connect flow documentation", not "Describe the flow as what it does, not as what it still
   needs" (writing rule 7 in
   [`docs/agents/documentation-strategy.md`](docs/agents/documentation-strategy.md)). The body
   explains what was wrong and why the fix has the shape it does.

## Code Review Rules

When asked to review a GitHub pull request, post each actionable finding in
English as an inline review comment on the relevant lines of the current diff.

Codex's pull-request review reads this section for every changed file, so it stands on its own.

### Marking and rating

An agent may post under a maintainer's GitHub account. Its findings must not read as that
maintainer's decisions.

Begin every review comment, reply and review summary you post with two lines that name you, for
example:

```text
<!-- agent-review: codex -->
🤖 Codex review
```

Rate each finding by the project's state today. Work merged but not released has no deployment to
migrate. Use these three ratings:

| Rating | Finding |
|---|---|
| P1 | Wrong behaviour, a security hole or a crash on a released or deployed path |
| P2 | The same on a merged but unreleased path, or a broken contract between modules |
| P3 | Hardening for a state that does not exist yet: compatibility with unreleased or snapshot builds, a crash between two writes, a rare race. Documentation drift |

When unsure, say so and keep the lower rating.

### Documentation

The canonical procedure is [`docs/agents/doc-review.md`](docs/agents/doc-review.md); this is its
registered subset (see [`docs/agents/ai-instructions.md`](docs/agents/ai-instructions.md)
§"Auto-injection constraints").

Flag a pull request whose documentation no longer matches its code. These are the checks that
fail quietly:

- Behaviour, a public signature, a stored shape or an HTTP surface changed; the IST document or
  KDoc describing it did not.
- A documented special case became ordinary; its section or comment is still there.
- The change restates a fact another document or KDoc already owns.
- A fact about the code landed in an `AGENTS.md`.
- The change contradicts a sempods-spec requirement (`SPS-…`, cited in the changed code, its tests
  or its documents), and no companion change is linked.
- A `context7.json` rule is no longer true.
- The description has no documentation evidence: the updates, or why none were needed.

## Naming conventions

[`docs/naming.md`](docs/naming.md) is the authority — spelling, code identifiers, the package
namespaces, and the list of values that are frozen because something outside this repository
depends on them. The short version:

- Official product name: **sempods** (all lowercase) — in prose, log messages, env vars, package
  names, collection names. Never "SemPods" and never "Sempods" when writing the name itself.
- Kotlin class/interface names: **`Sempods`** prefix (e.g. `SempodsClient`) — the product name in
  PascalCase, not a camel hump. The older `SemPods…` spelling is gone from code, build files,
  configuration and current documentation; it survives only where a document records a type that
  was retired under that name (see `docs/naming.md` §2).
- A pod is not the product: `newPod()`, "a pod", "the pod owner" take no brand prefix.
- Before renaming anything that already reads `sempods`, check §3 "Frozen" in `docs/naming.md`.
  `SEMPODS_*` variables, `sempods.*` collections, `urn:sempods:` and the vocabulary IRIs are
  contracts, not spellings.
