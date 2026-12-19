package ch.nokillswit.infra.validation

/**
 * The characters that can reorder or break how a text reads: the Unicode `Bidi_Control` set (U+061C, U+200E, U+200F, U+202A-U+202E,
 * U+2066-U+2069) and the line and paragraph separators (U+2028, U+2029, which `Char.isISOControl` does not catch).
 */
private val BIDI_CONTROLS: Set<Char> =
    setOf('\u061C', '\u200E', '\u200F', '\u2028', '\u2029') + ('\u202A'..'\u202E').toSet() + ('\u2066'..'\u2069').toSet()

/** Whether this character is a bidirectional control or a line or paragraph separator ([BIDI_CONTROLS]). */
internal fun Char.isBidiControlOrSeparator(): Boolean = this in BIDI_CONTROLS

/** Whether [text] holds a bidirectional control or a line or paragraph separator ([BIDI_CONTROLS]): it can reorder how the text reads. */
internal fun hasBidiControl(text: String): Boolean = text.any(Char::isBidiControlOrSeparator)
