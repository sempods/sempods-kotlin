package org.sempods.api.pod.system.auth

import org.sempods.pods.oauth.ConnectionTerms
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.Properties

/** The browser chooses the first rendering. The form carries a manual change through to its answer. */
internal enum class ConsentLanguage(val tag: String) {
  EN("en"), DE("de");

  private val strings = Properties().apply {
    checkNotNull(ConsentLanguage::class.java.getResourceAsStream("/templates/consent_$tag.properties"))
      .bufferedReader(Charsets.UTF_8).use { load(it) }
  }.let { bundle -> bundle.stringPropertyNames().associateWith { bundle.getProperty(it) } }

  operator fun get(key: String) = strings.getValue(key)

  fun model(
    session: ConnectionTerms? = null,
    durable: ConnectionTerms? = null,
    registered: Instant? = null,
    expires: Instant? = null,
  ): Map<String, Any> {
    fun messages(language: ConsentLanguage) = buildMap {
      putAll(language.strings)
      fun terms(key: String, terms: ConnectionTerms) {
        put(key, language["upTo"].replace("{time}", language.duration(terms.absolute)))
        put(key + "Idle", language["idle"].replace("{time}", language.duration(terms.idle, idle = true)))
      }
      session?.let { terms("session", it) }
      durable?.let { terms("durable", it) }
      registered?.let { put("registeredTime", language.date(it)) }
      expires?.let { put("expiryTime", language.date(it)) }
    }
    return mapOf(
      "language" to tag,
      "msg" to messages(this),
      "other" to messages(if (this == DE) EN else DE),
    )
  }

  private fun date(instant: Instant): String =
    DateTimeFormatter.ofPattern(this["date"], Locale.forLanguageTag(tag)).withZone(ZoneOffset.UTC).format(instant)

  fun duration(value: Duration, idle: Boolean = false): String {
    val days = value.toHours() % 24 == 0L
    val count = if (days) value.toDays() else value.toHours()
    val key = when {
      !days -> if (count == 1L) "hour" else "hours"
      count == 1L -> "day"
      idle -> "daysIdle"
      else -> "days"
    }
    return "$count ${this[key]}"
  }

  companion object {
    fun choose(header: String?, selected: String? = null): ConsentLanguage {
      entries.firstOrNull { it.tag == selected }?.let { return it }
      if (header.isNullOrBlank()) return EN
      val ranges = try {
        Locale.LanguageRange.parse(header)
      } catch (_: IllegalArgumentException) {
        return EN
      }
      return ranges.firstNotNullOfOrNull { range ->
        entries.firstOrNull { range.weight > 0 && range.range.substringBefore('-') == it.tag }
      } ?: EN
    }
  }
}
