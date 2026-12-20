package ch.nokillswit

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import io.ktor.server.netty.EngineMain
import io.ktor.server.netty.NettyApplicationCall
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.utils.io.writeStringUtf8
import java.net.Socket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.slf4j.LoggerFactory

/**
 * A browser that leaves before its answer is no server fault (`plugins/ErrorHandling.kt`, `clientLeft`): Ktor gives up on the write
 * with "Response was cancelled", which used to be logged at ERROR as an unhandled exception. Only the real Netty engine has a
 * connection that can be gone, so this runs against it (the `RawForwardedForLinesTest` technique); a real failure stays at ERROR
 * whether or not anybody is still waiting for the answer.
 */
class ClientLeftTest {

    private class Failure : RuntimeException("a real failure")

    @Test
    fun `an answer nobody waits for is logged at DEBUG, a real failure and a live connection stay at ERROR`() {
        val server = EngineMain.createServer(
            arrayOf(
                "-port=0",
                "-P:ktor.development=true",
                "-P:postgres.jdbcUrl=${PostgresTestSupport.jdbcUrl}",
                "-P:postgres.r2dbcUrl=${PostgresTestSupport.r2dbcUrl}",
                "-P:postgres.user=${PostgresTestSupport.user}",
                "-P:postgres.password=${PostgresTestSupport.password}",
            ),
        )
        val reached = List(2) { CompletableDeferred<Unit>() }
        server.application.routing {
            get("/client-left/answer") {
                reached[0].complete(Unit)
                untilClientLeft()
                call.respondBytesWriter { writeStringUtf8("too late") }
            }
            // A cancellation on a live connection is a server fault like any other: somebody is still waiting for the answer.
            get("/client-left/still-here") { throw CancellationException("cancelled inside the server") }
            get("/client-left/failure") {
                reached[1].complete(Unit)
                untilClientLeft()
                throw Failure()
            }
        }
        val log = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
        val applicationLog = LoggerFactory.getLogger(server.environment.log.name) as Logger
        val levelBefore = applicationLog.level
        val capture = LogCapture(log.name)
        try {
            applicationLog.level = Level.DEBUG
            server.start(wait = false)
            runBlocking {
                val port = server.engine.resolvedConnectors().first().port
                listOf("answer", "failure").forEachIndexed { index, path ->
                    Socket("127.0.0.1", port).use { socket ->
                        socket.getOutputStream().write("GET /client-left/$path?q=secret HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
                        socket.getOutputStream().flush()
                        withTimeout(WAIT_MILLIS) { reached[index].await() }
                    }
                }
                val quiet = capture.awaitEvent { "The client left before its answer" in it.formattedMessage }
                assertEquals(Level.DEBUG, quiet?.level)
                assertEquals("The client left before its answer to GET /client-left/answer", quiet?.formattedMessage)
                val loud = capture.awaitEvent { it.formattedMessage == "Unhandled exception while processing GET /client-left/failure" }
                assertEquals(Level.ERROR, loud?.level)
                Socket("127.0.0.1", port).use { socket ->
                    socket.soTimeout = WAIT_MILLIS.toInt()
                    socket.getOutputStream().write("GET /client-left/still-here HTTP/1.1\r\nHost: localhost\r\n\r\n".toByteArray())
                    socket.getOutputStream().flush()
                    assertEquals("HTTP/1.1 500 Internal Server Error", socket.getInputStream().bufferedReader().readLine())
                }
                val waiting = capture.awaitEvent {
                    it.formattedMessage == "Unhandled exception while processing GET /client-left/still-here"
                }
                assertEquals(Level.ERROR, waiting?.level)
            }
            assertTrue(
                capture.events.none { it.level == Level.ERROR && "/client-left/answer" in it.formattedMessage },
                "nothing about the abandoned answer at ERROR",
            )
        } finally {
            capture.detach()
            applicationLog.level = levelBefore
            server.stop(gracePeriodMillis = 100, timeoutMillis = 1_000)
        }
    }

    private suspend fun RoutingContext.untilClientLeft() = withTimeout(WAIT_MILLIS) {
        val engineCall = call.pipelineCall.engineCall as NettyApplicationCall
        while (engineCall.context.channel().isActive) delay(5)
    }

    private companion object {
        const val WAIT_MILLIS = 10_000L
    }
}
