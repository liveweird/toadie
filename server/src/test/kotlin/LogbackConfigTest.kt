package ch.nokillswit

import ch.nokillswit.audit.audit
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.Appender
import ch.qos.logback.core.status.Status
import io.opentelemetry.instrumentation.logback.appender.v1_0.OpenTelemetryAppender
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.logs.SdkLoggerProvider
import io.opentelemetry.sdk.logs.data.LogRecordData
import io.opentelemetry.sdk.logs.export.LogRecordExporter
import io.opentelemetry.sdk.logs.export.SimpleLogRecordProcessor
import java.util.concurrent.CopyOnWriteArrayList
import org.slf4j.LoggerFactory
import org.slf4j.MDC
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * `server/src/main/resources/logback.xml` configures the OpenTelemetry appender with the current option names
 * (`mdcAttributesIncluded`, `keyValuePairAttributesIncluded`); the deprecated `captureMdcAttributes` /
 * `captureKeyValuePairAttributes` made the appender add a WARN status at every boot (2.42.2 moved off them).
 */
class LogbackConfigTest {

    private val context get() = LoggerFactory.getILoggerFactory() as LoggerContext

    @Test
    fun `logback reports no deprecation or warning while configuring the OpenTelemetry appender`() {
        val logger = LoggerFactory.getLogger("ch.nokillswit.LogbackConfigTest") // forces the configuration to load
        assertNotNull(logger)
        val appender: Appender<ILoggingEvent> = context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).getAppender("OTEL")
        assertNotNull(appender, "the OTEL appender is the sole root appender")
        assertTrue(appender.isStarted, "the OTEL appender must have started")
        val problems = context.statusManager.copyOfStatusList
            .filter { it.level >= Status.WARN }
            .map { it.message }
        val deprecated = problems.filter { it.contains("deprecated", ignoreCase = true) }
        assertEquals(emptyList(), deprecated, "deprecated appender settings: $problems")
    }

    /** The SDK logs the caller's text raw ("Tool not found: <name>" at ERROR), which the console exporter prints as it is. */
    @Test
    fun `the MCP SDK writes no log line of its own`() {
        assertFalse(LoggerFactory.getLogger("io.modelcontextprotocol.kotlin.sdk.server.Server").isErrorEnabled)
        assertFalse(LoggerFactory.getLogger("io.modelcontextprotocol.kotlin.sdk.shared.Protocol").isErrorEnabled)
    }

    private class CollectingLogExporter : LogRecordExporter {
        val records = CopyOnWriteArrayList<LogRecordData>()
        override fun export(logs: MutableCollection<LogRecordData>): CompletableResultCode {
            records.addAll(logs)
            return CompletableResultCode.ofSuccess()
        }
        override fun flush(): CompletableResultCode = CompletableResultCode.ofSuccess()
        override fun shutdown(): CompletableResultCode = CompletableResultCode.ofSuccess()
    }

    /**
     * The `*` globs of `mdcAttributesIncluded` / `keyValuePairAttributesIncluded` replace the deprecated "capture everything"
     * switches: an `audit(...)` event's key/values and an MDC entry must still reach the OTel log record, which is what the
     * audit trail and the request-id correlation ride on in production.
     */
    @Test
    fun `an audit event's key values and the MDC still reach the OpenTelemetry log record`() {
        LoggerFactory.getLogger("ch.nokillswit.LogbackConfigTest") // forces the configuration to load
        val exporter = CollectingLogExporter()
        val sdk = OpenTelemetrySdk.builder()
            .setLoggerProvider(SdkLoggerProvider.builder().addLogRecordProcessor(SimpleLogRecordProcessor.create(exporter)).build())
            .build()
        OpenTelemetryAppender.install(sdk)
        try {
            MDC.put("probeMdc", "mdc-value")
            audit("probe.logback_attributes", "probeKey" to 7L, "probeText" to "text-value")
            val record = exporter.records.firstOrNull { it.bodyValue?.asString() == "probe.logback_attributes" }
            assertNotNull(record, "the audit event must reach the OTel log pipeline")
            val attributes = record.attributes.asMap().mapKeys { it.key.key }
            assertEquals(7L, attributes["probeKey"])
            assertEquals("text-value", attributes["probeText"])
            assertEquals("mdc-value", attributes["probeMdc"], "attributes were: ${attributes.keys}")
        } finally {
            MDC.remove("probeMdc")
            sdk.shutdown()
        }
    }
}
