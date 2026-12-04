package org.sempods.client

/**
 * What a caller or holder can do on a context: read it, write it, or manage it, as the context
 * catalogue reports it (sempods-spec `spec/core/contexts.md`, `SPS-CTX-034`). [value] is the
 * catalogue's spelling.
 *
 * The three are independent: `write` implies `read`, and `manage` implies neither — it administers
 * grants and contexts and reaches no data (`SPS-GRANT-009`). The permission a grant names, `read**`
 * and `write**` among them, is the pod-management client's `SempodsGrantPermission`.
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
