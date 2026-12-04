package org.sempods.management

/**
 * The permission a grant names: `<context-iri>#read`, `#read**`, `#write`, `#write**` or `#manage`
 * (sempods-spec `spec/core/grants.md` §2). [value] is the spelling after the `#`; `**` is part of it,
 * not a wildcard.
 *
 * `read` and `write` reach their context alone; `read**`, `write**` and `manage` reach it and every
 * context below it ([reachesSubtree]). `write` reads too, and `manage` administers — grants and
 * contexts — without reading or writing anything (`SPS-GRANT-009`). What a holder can do as a result
 * is [org.sempods.client.SempodsPermission], as [SempodsGrantPerson.permissions] reports it.
 */
enum class SempodsGrantPermission(val value: String) {
  READ("read"),
  READ_SUBTREE("read**"),
  WRITE("write"),
  WRITE_SUBTREE("write**"),
  MANAGE("manage"),
  ;

  /** Whether it reaches the contexts below its own as well. */
  val reachesSubtree: Boolean get() = this == READ_SUBTREE || this == WRITE_SUBTREE || this == MANAGE

  companion object {

    /** The permission [value] spells, or `null` for a spelling no grant uses. */
    @JvmStatic
    fun of(value: String): SempodsGrantPermission? = entries.firstOrNull { it.value == value }
  }
}
