package ch.nokillswit

import ch.nokillswit.conformance.AttestationRequest
import ch.nokillswit.conformance.sanitizeAttestation
import io.ktor.server.plugins.BadRequestException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** One case per attestation bound (D3, D4 and choice 1 of section 6.10); pure, no database. */
class ConformanceAttestationValidationTest {
    private fun valid() = AttestationRequest(verdict = "PASS", note = "Reviewed by hand")

    private fun assertRejected(request: AttestationRequest, fragment: String) {
        val failure = assertFailsWith<BadRequestException> { sanitizeAttestation(request) }
        assertTrue(fragment in failure.message.orEmpty(), "expected '$fragment' in: ${failure.message}")
    }

    @Test
    fun `the verdict is exactly PASS or FAIL`() {
        assertEquals("PASS", sanitizeAttestation(valid()).verdict)
        assertEquals("FAIL", sanitizeAttestation(valid().copy(verdict = "FAIL")).verdict)
        listOf("ERROR", "pass", "Pass", "", " PASS", "UNKNOWN", "COMPLIANT").forEach {
            assertRejected(valid().copy(verdict = it), "verdict")
        }
    }

    @Test
    fun `the note is required, trimmed, and 1 to 2000 characters after the trim`() {
        listOf("", "   ", "\n\t \n").forEach { assertRejected(valid().copy(note = it), "note") }
        assertRejected(valid().copy(note = "a".repeat(2001)), "note")
        assertEquals("a".repeat(2000), sanitizeAttestation(valid().copy(note = "a".repeat(2000))).note)
        assertEquals("a".repeat(2000), sanitizeAttestation(valid().copy(note = "  \n" + "a".repeat(2000) + " \t ")).note)
        assertEquals("x", sanitizeAttestation(valid().copy(note = " x ")).note)
    }

    @Test
    fun `the note is plain multi-line text without other control characters`() {
        assertEquals("one\ntwo\r\n\tthree", sanitizeAttestation(valid().copy(note = "one\ntwo\r\n\tthree")).note)
        listOf("bell\u0007", "nul\u0000", "esc\u001b[0m", "del\u007f", "next\u0085line").forEach {
            assertRejected(valid().copy(note = it), "control characters")
        }
    }

    @Test
    fun `the evidence URL is optional, but when present an absolute https URL of at most 2000 characters without credentials`() {
        assertNull(sanitizeAttestation(valid()).evidenceUrl)
        val query = "https://ci.example.com/runs/1?a=b#c"
        assertEquals(query, sanitizeAttestation(valid().copy(evidenceUrl = query)).evidenceUrl)
        assertEquals("https://example.com/x", sanitizeAttestation(valid().copy(evidenceUrl = "  https://example.com/x  ")).evidenceUrl)
        sanitizeAttestation(valid().copy(evidenceUrl = "HTTPS://example.com/x"))
        val longest = "https://example.com/" + "a".repeat(2000 - "https://example.com/".length)
        assertEquals(2000, longest.length)
        sanitizeAttestation(valid().copy(evidenceUrl = longest))
        assertRejected(valid().copy(evidenceUrl = longest + "a"), "evidenceUrl")
        listOf(
            "", "   ", "http://example.com/x", "ftp://example.com/x", "javascript:alert(1)", "data:text/plain,hi", "example.com/x",
            "/runs/1", "https://", "https:///x", "https://user@example.com/x", "https://user:pw@example.com/x", "https://exa mple.com",
            "https://example.com/\u0007", "https://example.com/a\nb",
        ).forEach { assertRejected(valid().copy(evidenceUrl = it), "evidenceUrl") }
    }

    @Test
    fun `evidence URLs that parse oddly or hide something are refused`() {
        listOf(
            "https:x", "https:/x", "https://@h.example.com/", "https://a%40b@h.example.com/", "https://h.example.com%40evil.example/",
            "https://h.example.com\\@evil.example/", "https:\\\\h.example.com/x", "https://h.example.com:99999/",
            "https://h.example.com:99999999999/",
            "https://h.example.com:-1/", "https://h.example.com:abc/",
            "https://h\u00e4.example.com/x", "https://例え.example.com/x", "https://h.example.com/caf\u00e9",
            "https://h.example.com/a\u202Eb",
            "https://h.example.com/a\u200Bb", "https://h.example.com/a b",
        ).forEach { assertRejected(valid().copy(evidenceUrl = it), "evidenceUrl") }
        sanitizeAttestation(valid().copy(evidenceUrl = "https://h.example.com:443/ok"))
        sanitizeAttestation(valid().copy(evidenceUrl = "https://xn--h-via.example.com/caf%C3%A9"))
        sanitizeAttestation(valid().copy(evidenceUrl = "https://[2001:db8::1]:8443/x"))
    }

    @Test
    fun `a non-ASCII or oversized URL says why, and is refused before it is parsed`() {
        val idn = valid().copy(evidenceUrl = "https://h\u00e4.example.com/")
        val unicode = assertFailsWith<BadRequestException> { sanitizeAttestation(idn) }
        assertTrue("punycode" in unicode.message.orEmpty() && "ASCII" in unicode.message.orEmpty(), unicode.message)
        // Far over the bound, and not even parseable: the length verdict wins, the parser is never reached.
        val unparseable = valid().copy(evidenceUrl = "https://" + "%".repeat(1_000_000))
        val huge = assertFailsWith<BadRequestException> { sanitizeAttestation(unparseable) }
        assertTrue("at most 2000" in huge.message.orEmpty(), huge.message)
    }

    @Test
    fun `the note refuses bidirectional controls but keeps ordinary non-ASCII text`() {
        (('\u202A'..'\u202E') + ('\u2066'..'\u2069')).forEach {
            assertRejected(valid().copy(note = "left${it}right"), "bidirectional")
        }
        assertEquals("zażółć gęślą jaźń — 日本語", sanitizeAttestation(valid().copy(note = "zażółć gęślą jaźń — 日本語")).note)
        sanitizeAttestation(valid().copy(note = "\u200Ejust a left-to-right mark\u200F is not an override"))
    }

    @Test
    fun `an evidence refusal names the https scheme, not the rule url's http or https`() {
        assertRejected(valid().copy(evidenceUrl = "http://example.com/x"), "absolute https URL")
    }
}
