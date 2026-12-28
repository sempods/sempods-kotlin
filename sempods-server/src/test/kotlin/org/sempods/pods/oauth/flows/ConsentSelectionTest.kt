package org.sempods.pods.oauth.flows

import com.google.inject.Inject
import org.sempods.api.pod.system.auth.ConsentLanguage
import org.sempods.pods.grants.ScopePermission
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Which choices of data access a consent row offers, and what it is preset to: in the ordinary editor
 * ([ConsentSelection.rows]) and for a named request ([ConsentSelection.additions]).
 */
internal class ConsentSelectionTest : PodBrowserFlowTest() {

  @Inject
  private lateinit var selection: ConsentSelection

  /** The row of one context, for a person and an app holding these permissions on it. */
  private fun row(person: List<String>, app: List<String> = emptyList()): PodConsentContext {
    val owned = Owned()
    val notes = owned.context("notes")
    fun on(permissions: List<String>) = permissions.mapTo(mutableSetOf()) { "$notes#$it" }
    return selection.rows(owned.pod, userGrants = on(person), existingGrants = on(app)).single { it.uri == notes }
  }

  /** The row a named request for [asked] on one context makes, for an app that holds [app] there. */
  private fun addition(asked: List<String>, app: List<String> = emptyList()): PodConsentContext {
    val owned = Owned()
    val notes = owned.context("notes")
    fun on(permissions: List<String>) = permissions.mapTo(mutableSetOf()) { "$notes#$it" }
    return selection.additions(owned.pod, offered = on(asked), existingGrants = on(app)).single()
  }

  /** What each choice of a row posts, without the context. */
  private fun posts(row: PodConsentContext) =
    row.options.associate { option -> option.choice to option.value.split(' ').filter { it.isNotEmpty() }.map { it.substringAfter('#') } }

  private fun choices(row: PodConsentContext) = row.options.map { it.choice }

  @Test
  fun `someone who reads and writes is offered editing together with reading`() {
    val offered = row(person = listOf("read**", "write**"))

    assertEquals(
      listOf(DataChoice.READ, DataChoice.READ_SUBTREE, DataChoice.WRITE, DataChoice.WRITE_READ_SUBTREE, DataChoice.WRITE_SUBTREE),
      choices(offered),
    )
    assertEquals(listOf("read", "write"), offered.options.single { it.choice == DataChoice.WRITE }.value.split(' ').map { it.substringAfter('#') })
    assertTrue(offered.noAccess)
  }

  @Test
  fun `writing without reading is offered where the person cannot give the reading`() {
    assertEquals(listOf(DataChoice.BLIND), choices(row(person = listOf("write"))))
    assertEquals(listOf(DataChoice.BLIND, DataChoice.BLIND_SUBTREE), choices(row(person = listOf("write**"))))
    assertEquals(listOf(DataChoice.READ, DataChoice.WRITE), choices(row(person = listOf("read", "write"))))
    assertEquals(
      listOf(DataChoice.READ, DataChoice.WRITE, DataChoice.WRITE_BLIND_SUBTREE),
      choices(row(person = listOf("read", "write**"))),
      "what they read here goes with the writing",
    )
    assertEquals(emptyList(), choices(row(person = listOf("manage**"))), "managing gives no data access to pass on")
  }

  @Test
  fun `a choice that reaches below is offered beside the same choice for the context alone`() {
    // The editor names a choice by what it gives on the context, and asks for the reach next to it.
    val here = mapOf(ScopePermission.readSubtree to ScopePermission.read, ScopePermission.writeSubtree to ScopePermission.write)
    for (held in DataChoice.entries) {
      val offered = choices(row(person = held.permissions.map { it.value }))

      for (choice in offered) {
        val alone = DataChoice.of(choice.permissions.mapTo(mutableSetOf()) { here[it] ?: it })
        assertTrue(alone in offered, "holding $held: $choice without $alone")
      }
    }
  }

  @Test
  fun `a row is preset to exactly what the app holds, whichever combination that is`() {
    for (choice in DataChoice.entries) {
      val row = row(person = listOf("read**", "write**", "manage**"), app = choice.permissions.map { it.value } + "manage**")

      val preset = assertNotNull(row.options.singleOrNull { it.selected }, "$choice")
      assertEquals(choice, preset.choice)
      assertEquals(choice.permissions.map { it.value }, preset.value.split(' ').map { it.substringAfter('#') }, "posting it again changes nothing")
      assertTrue(row.manageGranted)
    }
  }

  @Test
  fun `an app that writes without reading is offered the reading too`() {
    val row = row(person = listOf("read**", "write**"), app = listOf("write"))

    assertEquals(DataChoice.BLIND, row.options.single { it.selected }.choice)
    assertTrue(DataChoice.WRITE in choices(row))
  }

  @Test
  fun `a named request is offered down to its narrowest reach, and nothing beside it`() {
    assertEquals(
      mapOf(DataChoice.READ to listOf("read"), DataChoice.READ_SUBTREE to listOf("read**")),
      posts(addition(asked = listOf("read**"))),
    )
    assertEquals(mapOf(DataChoice.BLIND to listOf("write")), posts(addition(asked = listOf("write"))), "write only, as it was asked")
    val both = addition(asked = listOf("read", "write", "manage**"))
    assertEquals(mapOf(DataChoice.READ to listOf("read"), DataChoice.WRITE to listOf("read", "write")), posts(both))
    assertTrue(both.manageOffered && !both.manageGranted && both.noAccess)
    assertTrue(both.options.none { it.selected }, "the person picks every addition")
  }

  @Test
  fun `a named request beside what the app holds gives up none of it`() {
    val adds = addition(asked = listOf("write"), app = listOf("read**"))

    assertEquals(DataChoice.READ_SUBTREE, adds.options.single { it.selected }.choice)
    assertEquals(
      mapOf(DataChoice.READ_SUBTREE to emptyList(), DataChoice.WRITE_READ_SUBTREE to listOf("write")),
      posts(adds),
      "it posts what is new, and no choice reads less than before",
    )
    assertEquals(emptyList(), addition(asked = listOf("manage**"), app = listOf("read")).options)
  }

  @Test
  fun `the choice of a set of permissions is its widest reading and writing`() {
    assertNull(DataChoice.of(emptySet()))
    assertNull(DataChoice.of(setOf(ScopePermission.manageSubtree)))
    assertEquals(DataChoice.WRITE_SUBTREE, DataChoice.of(ScopePermission.entries.toSet()))
    assertEquals(DataChoice.BLIND_SUBTREE, DataChoice.of(setOf(ScopePermission.write, ScopePermission.writeSubtree)))
  }

  @Test
  fun `every choice has its words in both languages`() {
    for (language in listOf(ConsentLanguage.EN, ConsentLanguage.DE)) {
      val words = language.model()["msg"] as Map<*, *>
      for (choice in DataChoice.entries) assertTrue((words[choice.name] as String?).orEmpty().isNotBlank(), "$language $choice")
    }
  }
}
