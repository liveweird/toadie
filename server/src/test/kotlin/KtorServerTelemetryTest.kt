package ch.nokillswit

import ch.nokillswit.plugins.configureToadieTelemetry
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.server.application.install
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.instrumentation.ktor.v3_0.KtorServerTelemetry
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import io.opentelemetry.sdk.trace.export.SpanExporter
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * `plugins/OpenTelemetry.kt`'s HTTP server instrumentation records the `User-Agent` request header and NO other (an `Authorization`
 * header in a span would be a credential leak). Runs the application's own configuration ([configureToadieTelemetry]) against an
 * in-memory exporter, so it keeps holding across instrumentation upgrades (2.42.2 moved it off the deprecated literal-name option).
 */
class KtorServerTelemetryTest {

    private class CollectingExporter : SpanExporter {
        val spans = CopyOnWriteArrayList<SpanData>()
        override fun export(spans: MutableCollection<SpanData>): CompletableResultCode {
            this.spans.addAll(spans)
            return CompletableResultCode.ofSuccess()
        }
        override fun flush(): CompletableResultCode = CompletableResultCode.ofSuccess()
        override fun shutdown(): CompletableResultCode = CompletableResultCode.ofSuccess()
    }

    @Test
    fun `a server span records the User-Agent header and no other request header`() = testApplication {
        val exporter = CollectingExporter()
        val sdk = OpenTelemetrySdk.builder()
            .setTracerProvider(SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build())
            .build()
        application {
            install(KtorServerTelemetry) { configureToadieTelemetry(sdk) }
            routing { get("/ping") { call.respondText("pong") } }
        }
        client.get("/ping") {
            header(HttpHeaders.UserAgent, "toadie-telemetry-test/1.0")
            header(HttpHeaders.Authorization, "Bearer must-not-be-recorded")
            header("X-Other", "nope")
        }
        // The instrumentation ends the span in a send-pipeline phase that may complete after the client has the response: wait for
        // it under a bounded deadline instead of reading the exporter once.
        val span = withTimeoutOrNull(5_000) {
            var found: SpanData? = null
            while (found == null) {
                found = exporter.spans.firstOrNull { it.name.contains("/ping") }
                if (found == null) delay(25)
            }
            found
        }
        assertNotNull(span, "the request must have produced a server span: ${exporter.spans.map { it.name }}")
        assertEquals(
            listOf("toadie-telemetry-test/1.0"),
            span.attributes.get(AttributeKey.stringArrayKey("http.request.header.user-agent")),
        )
        val recordedHeaders = span.attributes.asMap().keys.map { it.key }.filter { it.startsWith("http.request.header.") }
        assertEquals(listOf("http.request.header.user-agent"), recordedHeaders)
        assertTrue(span.attributes.asMap().keys.any { it.key == "start-time" } && span.attributes.asMap().keys.any { it.key == "end-time" })
        sdk.shutdown()
    }
}
