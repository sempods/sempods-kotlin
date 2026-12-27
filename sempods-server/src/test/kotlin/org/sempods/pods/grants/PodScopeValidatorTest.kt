package org.sempods.pods.grants

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PodScopeValidatorTest {

  private val validator = PodScopeValidator()
  private val podBaseUrl = "https://sempods.org/my-pod/"

  @Test
  fun `should accept context read scope inside pod`() {
    val result = validator.validate(
      scope = "https://sempods.org/my-pod/_system/contexts/apps/todo/tasks#read",
      podBaseUrl = podBaseUrl,
    )

    val context = assertIs<ScopeValidationResult.Context>(result)
    assertEquals(ScopePermission.read, context.permission)
  }

  @Test
  fun `the context namespace takes read and manage subtree grants, and nothing above it anchors a grant`() {
    // `SPS-GRANT-005`, `SPS-GRANT-007`: both reach every context on the pod. The namespace is no
    // context itself, so an exact right has nothing to reach there.
    val namespace = "https://sempods.org/my-pod/_system/contexts"
    for (permission in listOf("read**", "manage**")) {
      assertIs<ScopeValidationResult.Context>(validator.validate(scope = "$namespace#$permission", podBaseUrl = podBaseUrl))
    }
    for (permission in listOf("read", "write", "write**", "manage")) {
      assertIs<ScopeValidationResult.Invalid>(
        validator.validate(scope = "$namespace#$permission", podBaseUrl = podBaseUrl),
        "'$namespace#$permission'",
      )
    }
    for (root in listOf(
      "$namespace/",
      "https://sempods.org/my-pod/_system",
      "https://sempods.org/my-pod",
      "https://sempods.org/my-pod/",
    )) {
      for (permission in listOf("read**", "write**", "manage**")) {
        assertIs<ScopeValidationResult.Invalid>(
          validator.validate(scope = "$root#$permission", podBaseUrl = podBaseUrl),
          "'$root#$permission' is at or above the context namespace",
        )
      }
    }
  }

  @Test
  fun `a permission outside the vocabulary is refused`() {
    // `SPS-GRANT-006`. `manage` exists as `manage**` alone.
    val family = "https://sempods.org/my-pod/_system/contexts/family"
    for (permission in listOf("manage", "*", "append", "manage*", "Read", "read**/", "")) {
      assertIs<ScopeValidationResult.Invalid>(validator.validate(scope = "$family#$permission", podBaseUrl = podBaseUrl), "'$permission'")
    }
  }

  @Test
  fun `a sibling of the namespace is still a context, because only ancestors are wildcards`() {
    // The rule is "no ancestor of the context namespace", not "must be under it". A URI beside the
    // namespace reaches nothing below the namespace, so refusing it would narrow what a context may
    // be named — a different change, and one that would retire the older shapes
    // `ContextPathRules` records. Pinned so the rule is not quietly widened later.
    assertIs<ScopeValidationResult.Context>(
      validator.validate(scope = "https://sempods.org/my-pod/_system/media#read", podBaseUrl = podBaseUrl),
    )
    assertIs<ScopeValidationResult.Context>(
      validator.validate(scope = "https://sempods.org/my-pod/contexts/legacy#read", podBaseUrl = podBaseUrl),
    )
  }

  @Test
  fun `should accept oidc scope`() {
    val result = validator.validate(
      scope = "openid",
      podBaseUrl = podBaseUrl,
    )

    val oidc = assertIs<ScopeValidationResult.Oidc>(result)
    assertEquals("openid", oidc.scope)
  }

  @Test
  fun `should reject scope without permission separator`() {
    val result = validator.validate(
      scope = "https://sempods.org/my-pod/_system/contexts/apps/todo/tasks",
      podBaseUrl = podBaseUrl,
    )

    assertIs<ScopeValidationResult.Invalid>(result)
  }

  @Test
  fun `should reject context outside pod`() {
    val result = validator.validate(
      scope = "https://sempods.org/other-pod/_system/contexts/apps/todo/tasks#write",
      podBaseUrl = podBaseUrl,
    )

    assertIs<ScopeValidationResult.Invalid>(result)
  }

  @Test
  fun `should accept the management scope as a feature scope`() {
    val result = validator.validate(scope = SERVICE_CLIENTS_MANAGE_SCOPE, podBaseUrl = podBaseUrl)

    val feature = assertIs<ScopeValidationResult.Feature>(result)
    assertEquals(SERVICE_CLIENTS_MANAGE_SCOPE, feature.scope)
  }

  @Test
  fun `a context whose path reads like the management scope is still a context`() {
    // The literal has no `#`, so the grammar keeps the two apart on its own. Pinned because a
    // classification that reached for the substring instead would silently widen a context grant
    // into a management authority.
    val result = validator.validate(
      scope = "https://sempods.org/my-pod/_system/contexts/$SERVICE_CLIENTS_MANAGE_SCOPE#read",
      podBaseUrl = podBaseUrl,
    )

    assertIs<ScopeValidationResult.Context>(result)
  }

  @Test
  fun `the privileged feature scopes are feature scopes`() {
    // The narrower set is read where a rule has to name it; a value in it that the validator did
    // not recognise would be dropped from every token before that rule ever ran.
    assertTrue(PodScopeValidator.featureScopes.containsAll(PodScopeValidator.privilegedFeatureScopes))
  }
}
