package org.sempods.client

/**
 * What a caller or holder can do on a context: read it, write it, or manage it, as the context
 * catalogue reports it (sempods-spec `spec/core/contexts.md`, `SPS-CTX-034`). [value] is the
 * catalogue's spelling.
 *
 * The three are independent (`SPS-GRANT-009`): a caller may write a context it cannot read, and
 * `manage` administers grants and contexts and reaches no data. The permission a grant names, such as
 * `read**` or `manage**`, is the pod-management client's `SempodsGrantPermission`.
 */
enum class SempodsPermission(val value: String) {
  READ("read"),
  WRITE("write"),
  MANAGE("manage"),
  ;

  companion object {

    /** The permission [value] spells, or `null` for a spelling no grant uses. */
    @JvmStatic
    fun of(value: String): SempodsPermission? = entries.firstOrNull { it.value == value }
  }
}
