package org.sempods.pods.contexts

import org.junit.jupiter.api.Test
import org.sempods.client.SempodsPodBaseVectors
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What a caller may name a context. Shared by the management route and the consent dialog, which is
 * the point — those two disagreed for a long time, and a live pod carried three different shapes as
 * a result.
 */
class ContextPathRulesTest {

  private fun accepted(path: String) =
    assertNull(ContextPathRules.rejectionReason(path), "'$path' should be creatable")

  private fun rejected(path: String, because: String) {
    val reason = assertNotNull(ContextPathRules.rejectionReason(path), "'$path' should be rejected")
    assertTrue(reason.contains(because), "'$path' rejected for the wrong reason: $reason")
  }

  @Test
  fun `an owner may name a context freely`() {
    // The pod's own working areas carry no type, because there is nothing delegated: the pod is
    // already the owner's. Anything else would be the server having an opinion about names.
    accepted("contacts")
    accepted("2026-sommer")
    accepted("projects/alpha")
    accepted("a/deeply/nested/one")
  }

  @Test
  fun `type names are reserved for the control plane`() {
    // `apps/<x>` is a sandbox root, handed out by provisioning — an owner claiming one would take
    // a name the control plane needs.
    rejected("apps/notes", because = "type root")
    // Below the root is the app's own business, which its `#manage**` scope covers anyway.
    accepted("apps/notes/public")
    accepted("apps/notes/connectors/gcal/123")
  }

  @Test
  fun `a reserved type without an implementation cannot be used yet`() {
    // `users` is held for the guest case. Reserving the name now costs nothing; discovering later
    // that a pod already used it would cost a migration.
    rejected("users/alice", because = "reserved for a future context type")
    rejected("users/alice/notes", because = "reserved for a future context type")
  }

  @Test
  fun `_system is reserved anywhere in the path`() {
    // Kept free so a context IRI can later carry `<context-iri>/_system/<operation>`. Context names
    // and operation names are both open sets; banning a name after the fact would break pods that
    // already used it.
    rejected("_system", because = "reserved")
    rejected("_system/apps/x", because = "reserved")
    rejected("apps/notes/_system/shape", because = "reserved")
    rejected("privat/_system", because = "reserved")
  }

  @Test
  fun `relative segments cannot be addressed`() {
    // A context IRI is an identity, not a route: `a/../b` is collapsed in transit, so a GET on the
    // stored string lands somewhere else and the row can never be reached.
    notResolvable("..", because = "relative segments")
    notResolvable("privat/../apps/notes", because = "relative segments")
    notResolvable("./contacts", because = "relative segments")
    // Only whole segments — a name that merely contains dots is an ordinary name.
    accepted("2026.sommer")
    accepted("..hidden")
    resolved("2026.sommer")
  }

  @Test
  fun `empty segments cannot be addressed`() {
    // This is the `.../focus/` shape seen in production: a trailing slash yields a context whose
    // last segment is empty, which is a path nobody meant to create.
    notResolvable("privat//notes", because = "empty segments")
    // A *typed* trailing slash is normalised away rather than refused — `public/tasks/` is what a
    // person means by `public/tasks`. It is the stored form that is the defect, which is what
    // `addressabilityProblem` is asked directly about.
    assertEquals("${podBase}_system/contexts/apps/notes", resolved("apps/notes/"))
    assertNotNull(
      ContextPathRules.addressabilityProblem(podBase, "apps/notes/"),
      "a stored path with a trailing slash is unaddressable — normalising it would hide that",
    )
  }

  // ─── resolve: what can be a context IRI at all ────────────────────────────

  private val podBase = "https://sempods.org/alice/"

  private fun resolved(path: String): String {
    val result = ContextPathRules.resolve(podBase, path)
    assertTrue(result is ContextUriResolution.Resolved, "'$path' should resolve, got: $result")
    return result.uri.toString()
  }

  private fun notResolvable(path: String, because: String) {
    val result = ContextPathRules.resolve(podBase, path)
    assertTrue(result is ContextUriResolution.Rejected, "'$path' should not resolve, got: $result")
    assertTrue(result.reason.contains(because), "'$path' rejected for the wrong reason: ${result.reason}")
  }

  @Test
  fun `a path resolves to the IRI its management route addresses`() {
    // Identity and route are one string since contexts moved into the reserved area — nothing here
    // decomposes or recomposes, which is what kept the two from drifting apart before.
    assertEquals("${podBase}_system/contexts/contacts", resolved("contacts"))
    assertEquals("${podBase}_system/contexts/apps/notes/public", resolved("apps/notes/public"))
    // Normalised first, so the same context is reachable however the caller spelled it.
    assertEquals("${podBase}_system/contexts/contacts", resolved("  /contacts/ "))
    // A `;` is part of the name: the route reads it back from the request as it was written.
    assertEquals("${podBase}_system/contexts/notes/a;b", resolved("notes/a;b"))
  }

  @Test
  fun `a fragment or query cannot be part of a context IRI`() {
    // `#` is the separator of the scope grammar `<context-iri>#<permission>`. A context named
    // `foo#bar` would make `…foo#bar#read` ambiguous, and the row would not be addressable through
    // `_system/contexts/{path}` — created once and never removable.
    notResolvable("foo#bar", because = "fragment")
    notResolvable("privat/notes#read", because = "fragment")
    // Same addressability problem, and `?context=` would carry an IRI that re-parses differently.
    notResolvable("foo?bar", because = "query")
  }

  @Test
  fun `percent-encoding cannot survive the round trip and is refused`() {
    // These pass the `URI` checks — `foo%23bar` has no fragment, `foo%2Fbar` is one segment — but
    // both producers receive their path already decoded (`@PathParam` / `@FormParam`). A stored
    // `foo%23bar` is only ever asked for as `foo#bar`, which is refused; `foo%2Fbar` as `foo/bar`,
    // which finds a different row.
    notResolvable("foo%23bar", because = "percent-encoded")
    notResolvable("foo%2Fbar", because = "percent-encoded")
    notResolvable("foo%3Fbar", because = "percent-encoded")
    // Including the escaped form of the escape itself, which is how one would try to smuggle it in.
    notResolvable("foo%2523bar", because = "percent-encoded")
  }

  @Test
  fun `an empty or syntactically broken path resolves to nothing`() {
    notResolvable("", because = "missing context path")
    notResolvable("   ", because = "missing context path")
    notResolvable("/", because = "missing context path")
    notResolvable("a b", because = "invalid context path")
  }

  @Test
  fun `a path outside RFC 3987 resolves to nothing, and one in a caller's own language resolves`() {
    // `java.net.URI` admits these; no write route would take the context they name.
    notResolvable("notes/a\uE000", because = "RFC 3987")
    notResolvable("notes/a\uFFFE", because = "RFC 3987")
    assertEquals("${podBase}_system/contexts/gr\u00FC\u00DFe/\u4F8B", resolved("gr\u00FC\u00DFe/\u4F8B"))
  }

  // ─── reservedSubjectReason: what a write may not be about ─────────────────

  private fun reserved(subject: String, podBaseUrl: String = podBase) {
    val reason = assertNotNull(ContextPathRules.reservedSubjectReason(podBaseUrl, subject), "'$subject' should be reserved")
    assertTrue(reason.contains("'${podBaseUrl}_system/contexts/'"), "the refusal names the namespace: $reason")
  }

  private fun ordinary(subject: String) =
    assertNull(ContextPathRules.reservedSubjectReason(podBase, subject), "'$subject' should be an ordinary subject")

  @Test
  fun `a subject under the context namespace is reserved, a context IRI included`() {
    reserved("${podBase}_system/contexts/tasks")
    reserved("${podBase}_system/contexts/tasks/res-1")
    reserved("${podBase}_system/contexts/apps/notes/public#it")
    reserved("${podBase}_system/contexts/")
    // Written under the namespace, whatever a URL parser makes of the rest.
    reserved("${podBase}_system/contexts/a%2Fb")
  }

  @Test
  fun `the namespace is matched under every spelling of the pod base a client binds`() {
    SempodsPodBaseVectors.respelled.forEach { (given, bound) ->
      reserved("${given.removeSuffix("/")}/_system/contexts/tasks", podBaseUrl = "${bound.removeSuffix("/")}/")
    }
    reserved("https://sempods.org/alice/%5Fsystem/contexts/tasks")
    reserved("https://sempods.org/alice/notes/../_system/contexts/tasks")
  }

  @Test
  fun `an encoded separator reaches the namespace as a plain one does`() {
    // A server that decodes before it routes reads `%2F` and `%5C` as separators.
    reserved("${podBase}_system%2Fcontexts/tasks")
    reserved("${podBase}_system%2fcontexts/tasks")
    reserved("${podBase}_system%5Ccontexts/tasks")
    reserved("${podBase}_system%2Fcontexts")
    reserved("${podBase}notes%2F..%2F_system%2Fcontexts/tasks")
    reserved("https://sempods.org/alice%2F_system%2Fcontexts/tasks")
    ordinary("${podBase}_system%2FcontextsX/tasks")
    ordinary("https://sempods.org/bob%2F_system%2Fcontexts/tasks")
  }

  @Test
  fun `the catalogue IRI is reserved in every spelling that reaches the catalogue route`() {
    reserved("${podBase}_system/contexts")
    SempodsPodBaseVectors.respelled.forEach { (given, bound) ->
      reserved("${given.removeSuffix("/")}/_system/contexts", podBaseUrl = "${bound.removeSuffix("/")}/")
    }
    reserved("https://sempods.org/alice/%5Fsystem/contexts")
    reserved("https://sempods.org/alice/notes/../_system/contexts")
    // The route ignores both, so these reach the catalogue as well.
    reserved("${podBase}_system/contexts?view=x")
    reserved("${podBase}_system/contexts#top")
  }

  @Test
  fun `a subject beside the namespace or in another pod stays ordinary`() {
    // Another segment than `contexts`: the route answers neither with the catalogue. A `;` stays in
    // its segment (`PathSemicolonFilter`).
    ordinary("${podBase}_system/contextsX")
    ordinary("${podBase}_system/contexts;x")
    ordinary("${podBase}_system;x/contexts/tasks")
    ordinary("${podBase}_system/contexts;x/tasks")
    ordinary("${podBase}_system/resources/abc")
    ordinary("${podBase}notes/tasks")
    ordinary("https://sempods.org/bob/_system/contexts/tasks")
    ordinary("https://sempods.org/alice-archive/_system/contexts/tasks")
    ordinary("https://example.org/alice/_system/contexts/tasks")
    ordinary("did:web:bob.example")
    ordinary("urn:isbn:0451450523")
  }

  // ─── isContextOf: which graphs of a shared store are the pod's ────────────

  @Test
  fun `a context of the pod is a canonical, addressable IRI under its context namespace`() {
    val ofPod = { iri: String -> ContextPathRules.isContextOf(podBase, iri) }

    assertTrue(ofPod("${podBase}_system/contexts/tasks"))
    assertTrue(ofPod("${podBase}_system/contexts/apps/notes/public"))
    // Beside the namespace, in another pod, or the catalogue itself.
    assertFalse(ofPod("${podBase}notes/tasks"))
    assertFalse(ofPod("https://sempods.org/bob/_system/contexts/tasks"))
    assertFalse(ofPod("https://sempods.org/alice-archive/_system/contexts/tasks"))
    assertFalse(ofPod("${podBase}_system/contexts"))
    assertFalse(ofPod("${podBase}_system/contexts/"))
    // Another spelling of the namespace, which a store keeps apart from the canonical one.
    assertFalse(ofPod("HTTPS://sempods.org/alice/_system/contexts/tasks"))
    assertFalse(ofPod("https://sempods.org/alice/%5Fsystem/contexts/tasks"))
    // A path a store could resolve into another pod's context, or no context could have.
    assertFalse(ofPod("${podBase}_system/contexts/../../bob/_system/contexts/tasks"))
    assertFalse(ofPod("${podBase}_system/contexts/a%2F..%2F..%2Fbob"))
    assertFalse(ofPod("${podBase}_system/contexts/tasks#it"))
    assertFalse(ofPod("${podBase}_system/contexts/tasks?x=1"))
    assertFalse(ofPod("${podBase}_system/contexts/a//b"))
    // A context's own operations, under `_system` (`SPS-CTX-010`), are not contexts.
    assertFalse(ofPod("${podBase}_system/contexts/tasks/_system/shapes"))
    assertFalse(ofPod("${podBase}_system/contexts/_system"))
    assertTrue(ofPod("${podBase}_system/contexts/apps"))
  }
}
