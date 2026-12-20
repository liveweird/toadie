package ch.nokillswit.infra.validation

import io.ktor.server.config.ApplicationConfig

/*
 * Whole-number readers for `application.yaml` properties. A malformed value (a typo in an environment variable) must refuse the boot
 * naming the KEY, not die with a bare `NumberFormatException: For input string: "..."`. The message never carries the value: the
 * same readers serve keys next to secrets, and the key alone tells the operator what to fix. The exception stays a
 * [NumberFormatException] (an `IllegalArgumentException`, like the range `require`s that follow), so a caller that already
 * catches either keeps working. Range checks stay with the caller, each in its own words.
 */

/** [raw] as an [Int], or a [NumberFormatException] saying that [key] must be a whole number (the value is never echoed). */
internal fun wholeInt(key: String, raw: String): Int = raw.toIntOrNull() ?: throw NumberFormatException("$key must be a whole number")

/** [raw] as a [Long], or a [NumberFormatException] saying that [key] must be a whole number (the value is never echoed). */
internal fun wholeLong(key: String, raw: String): Long = raw.toLongOrNull() ?: throw NumberFormatException("$key must be a whole number")

/** The required property [key] as an [Int]; a missing key keeps Ktor's own error, a non-integer value names [key]. */
internal fun ApplicationConfig.intProperty(key: String): Int = wholeInt(key, property(key).getString())

/** The required property [key] as a [Long]; a missing key keeps Ktor's own error, a non-integer value names [key]. */
internal fun ApplicationConfig.longProperty(key: String): Long = wholeLong(key, property(key).getString())

/** The optional property [key] as an [Int]: `null` when the key is absent, or blank if [blankIsAbsent]; a non-integer value names [key]. */
internal fun ApplicationConfig.intPropertyOrNull(key: String, blankIsAbsent: Boolean = false): Int? =
    propertyOrNull(key)?.getString()?.takeUnless { blankIsAbsent && it.isBlank() }?.let { wholeInt(key, it) }

/** The optional property [key] as a [Long]: `null` when the key is absent; a non-integer value names [key]. */
internal fun ApplicationConfig.longPropertyOrNull(key: String): Long? = propertyOrNull(key)?.getString()?.let { wholeLong(key, it) }
