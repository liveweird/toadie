package ch.nokillswit

import ch.nokillswit.plugins.picksGzip
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * `plugins/ResponseEncoding.kt`'s `picksGzip` against the rule it mirrors (Ktor's Compression: accepted at the entry's quality, or the
 * `*` entry's, never at 0; ranked by quality, then priority, then its encoder map's order, where `identity` beats `gzip` at a tie).
 * `SharedGraphBodyTest` pins it against the plugin itself over HTTP.
 */
class ResponseEncodingTest {

    @Test
    fun `gzip is picked when it ranks first`() {
        val headers = listOf(
            "gzip", "GZIP", "gzip, deflate", "deflate, gzip", "gzip;q=1.0, deflate;q=0.5", "deflate;q=0.5, gzip",
            "*, identity;q=0.5", "gzip, *;q=0.5", "identity;q=0.5, gzip;q=0.9", "gzip;q=0.8, *;q=0.2",
        )
        for (header in headers) assertEquals(true, picksGzip(header), header)
    }

    @Test
    fun `gzip is not picked when refused, outranked or not offered`() {
        val headers = listOf(
            null, "", "   ", "identity", "deflate", "br", "*", "gzip, identity", "gzip;q=0", "gzip;q=0, *", "*;q=0",
            "identity, gzip;q=0.5", "deflate, gzip;q=0.5", "deflate;q=1, gzip;q=0.9", "*;q=0.1, gzip;q=0",
        )
        for (header in headers) assertEquals(false, picksGzip(header), header)
    }
}
