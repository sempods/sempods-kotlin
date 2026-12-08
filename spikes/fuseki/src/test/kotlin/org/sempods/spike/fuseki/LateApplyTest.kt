package org.sempods.spike.fuseki

import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import kotlin.test.assertEquals

/** R3: the store applies record *n* only on top of *n* − 1, so a late apply changes nothing. */
class LateApplyTest {

  @ParameterizedTest
  @ValueSource(strings = ["shared", "mem"])
  fun `apply 18, then 19, then 18 again`(name: String) {
    val dataset = Dataset(name)
    val pod = Pod("late")
    val store = PodStore(dataset, pod).also { it.create() }
    val c = pod.context("notes")
    val r = pod.resource("notes/1")
    val version = ex("version")

    fun record(n: Long) = Record(
      sequence = n,
      deletes = if (n > 1) listOf(Quad(r, version, int(n - 1), c)) else emptyList(),
      inserts = listOf(Quad(r, version, int(n), c)),
    )
    fun state() = dataset.select("SELECT ?v WHERE { GRAPH ${nt(c)} { ${nt(r)} ${nt(version)} ?v } }")
      .map { it.getValue("v").stringValue().toLong() }

    val records = (1L..20L).associateWith(::record)
    var applied = store.apply(records.getValue(1))
    (2L..19L).forEach { applied = store.apply(records.getValue(it)) }
    assertEquals(listOf(19L), state())
    assertEquals(19, store.marker().sequence)

    val late18 = store.apply(records.getValue(18))
    val late19 = store.apply(records.getValue(19))
    val early21 = store.apply(record(21))
    assertEquals(listOf(19L), state(), "a late or early apply changes nothing")
    assertEquals(19, store.marker().sequence)

    store.apply(records.getValue(20))
    assertEquals(listOf(20L), state())

    finding(
      "late apply",
      "$name: applied answers ${applied.statusCode()} '${applied.body().trim()}', a late 18 answers " +
        "${late18.statusCode()} '${late18.body().trim()}', a repeated 19 ${late19.statusCode()}, an early 21 ${early21.statusCode()}",
    )
    assertEquals(applied.statusCode(), late18.statusCode(), "Fuseki's answer does not tell an apply from a no-op")
  }
}
