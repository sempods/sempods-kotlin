# Fuseki spike for #536

A spike, on a branch that is never merged. It tries the known ways of the invariants R1–R7 in
[`docs/proposals/graph-store.md`](../../docs/proposals/graph-store.md) against Apache Jena Fuseki
6.3.0 over SPARQL 1.1 Protocol, before #540 and #536 build on them. The findings are recorded on
[#536](https://github.com/sempods/sempods-kotlin/issues/536).

## Running it

```bash
spikes/fuseki/docker/fetch-jar.sh
docker build -t sempods-spike-fuseki spikes/fuseki/docker
docker run -d --name sempods-spike-fuseki --memory 1600m -p 3330:3030 sempods-spike-fuseki
./gradlew :spikes:fuseki:test
```

`fetch-jar.sh` downloads the Fuseki server jar from Maven Central and checks its SHA-256; the image
copies it in. Each run prints its findings as `FINDING [...]` lines. `-PfusekiUrl=…` points the
tests at another port. `-PspikeCrash=true` adds the case that kills Fuseki's JVM during an apply;
the container's `run.sh` starts it again (`-PcontainerCli=podman` where `docker` is not the CLI).
The memory limit keeps a large case from pushing a shared container machine into its OOM killer.
The databases live in the container: removing it starts the next run from empty stores.

## What is in it

| Dataset | Store | For |
|---|---|---|
| `/shared` | TDB2 | several pods in one dataset, each pod's contexts as named graphs |
| `/pod-a`, `/pod-b` | TDB2 | one dataset per pod |
| `/replica` | TDB2 | a store that applies the same records later |
| `/mem` | in-memory (TIM) | telling Fuseki from TDB2 |

The apply is the known way of R3: the store's marker — the last applied sequence and the write it
came from — is a statement in the dataset's default graph, and record *n* is one
`DELETE … INSERT … WHERE` request conditioned on the marker holding *n* − 1 (`Journal.kt`). The
journal itself is not part of the spike; a `Record` stands for what it would hold.

| Case | Test |
|---|---|
| two pods, the dataset override (`SPS-SPARQL-008`) | `TwoPodsTest`, `ScopeSizeTest` |
| a lagging reader (D8) | `LaggingReaderTest` |
| concurrent `If-Match` | `ConcurrentIfMatchTest` |
| a lost answer | `LostAnswerTest` |
| a late apply (R3) | `LateApplyTest` |
| a GET while a PATCH applies (R4) | `AtomicApplyTest`, `CrashTest` |
| `"01"^^xsd:integer` (R2) | `LiteralFormTest` |
| a large context (R6) | `LargeContextTest` |
| a timeout mid-result (`SPS-SPARQL-019`, #404) | `TimeoutTest` |
