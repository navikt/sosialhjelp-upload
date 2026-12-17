package no.nav.sosialhjelp.upload.validation

import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class VirusScannerTest {
    private lateinit var server: MockWebServer
    private lateinit var scanner: VirusScanner
    private val meterRegistry = SimpleMeterRegistry()

    @BeforeEach
    fun setUp() {
        server = MockWebServer()
        server.start()
        scanner =
            VirusScanner(
                url = server.url("/scan").toString(),
                meterRegistry = meterRegistry,
            )
    }

    @AfterEach
    fun tearDown() {
        server.close()
    }

    @Test
    fun `registers all metric series before the first scan`() {
        for (result in listOf("ok", "found", "error")) {
            assertEquals(0L, timerCount(result))
        }
        for (reason in listOf("timeout", "io_error", "http_5xx", "other")) {
            for (attempt in listOf("1", "2")) {
                assertEquals(0.0, retryCount(reason, attempt))
            }
        }
        for (reason in listOf("timeout", "io_error", "http_5xx", "http_4xx", "other")) {
            assertEquals(0.0, errorCount(reason))
        }
        for (attempt in listOf("1", "2")) {
            assertEquals(0.0, recoveredCount(attempt))
        }
    }

    @Test
    fun `returns OK when scanner reports no virus`() =
        runTest {
            server.enqueue(
                MockResponse()
                    .newBuilder()
                    .code(200)
                    .addHeader("Content-Type", "application/json")
                    .body("""[{"Filename":"test.pdf","Result":"OK"}]""")
                    .build(),
            )
            assertEquals(Result.OK, scanner.scan("hello".toByteArray()))
            assertEquals(1L, timerCount("ok"))
        }

    @Test
    fun `returns FOUND when scanner reports virus`() =
        runTest {
            server.enqueue(
                MockResponse()
                    .newBuilder()
                    .code(200)
                    .addHeader("Content-Type", "application/json")
                    .body("""[{"Filename":"test.pdf","Result":"FOUND"}]""")
                    .build(),
            )
            assertEquals(Result.FOUND, scanner.scan("eicar".toByteArray()))
            assertEquals(1L, timerCount("found"))
        }

    @Test
    fun `returns ERROR when scanner returns HTTP 500`() =
        runTest {
            repeat(3) { server.enqueue(MockResponse().newBuilder().code(500).build()) }
            assertEquals(Result.ERROR, scanner.scan("data".toByteArray()))
            assertEquals(3, server.requestCount)
            assertEquals(1.0, retryCount("http_5xx", "1"))
            assertEquals(1.0, retryCount("http_5xx", "2"))
            assertEquals(1.0, errorCount("http_5xx"))
            assertEquals(1.0, skippedCount("error"))
            assertEquals(1L, timerCount("error"))
        }

    @Test
    fun `retries server errors and resends the same data`() =
        runTest {
            repeat(2) { server.enqueue(MockResponse().newBuilder().code(503).build()) }
            server.enqueue(cleanResponse())

            assertEquals(Result.OK, scanner.scan("data".toByteArray()))
            repeat(3) {
                val request = assertNotNull(server.takeRequest(1, TimeUnit.SECONDS))
                assertEquals("PUT", request.method)
                assertEquals("data", assertNotNull(request.body).utf8())
            }
            assertEquals(1.0, retryCount("http_5xx", "1"))
            assertEquals(1.0, retryCount("http_5xx", "2"))
            assertEquals(1.0, recoveredCount("2"))
            assertEquals(0.0, errorCount("http_5xx"))
        }

    @Test
    fun `does not retry client errors`() =
        runTest {
            server.enqueue(MockResponse().newBuilder().code(400).build())
            assertEquals(Result.ERROR, scanner.scan("data".toByteArray()))
            assertEquals(1, server.requestCount)
            assertEquals(1.0, errorCount("http_4xx"))
        }

    @Test
    fun `retries a request timeout and records recovery`() =
        runTest {
            scanner.requestTimeoutMillis = 300
            server.enqueue(MockResponse().newBuilder().headersDelay(1, TimeUnit.SECONDS).build())
            server.enqueue(cleanResponse())

            assertEquals(Result.OK, scanner.scan("data".toByteArray()))
            assertEquals(2, server.requestCount)
            assertEquals(1.0, retryCount("timeout", "1"))
            assertEquals(1.0, recoveredCount("1"))
            repeat(2) {
                val request = assertNotNull(server.takeRequest(1, TimeUnit.SECONDS))
                assertEquals("data", assertNotNull(request.body).utf8())
            }
        }

    @Test
    fun `records timeout after retries are exhausted`() =
        runTest {
            scanner.requestTimeoutMillis = 200
            repeat(3) { server.enqueue(MockResponse().newBuilder().headersDelay(1, TimeUnit.SECONDS).build()) }

            assertEquals(Result.ERROR, scanner.scan("data".toByteArray()))
            assertEquals(3, server.requestCount)
            assertEquals(1.0, retryCount("timeout", "1"))
            assertEquals(1.0, retryCount("timeout", "2"))
            assertEquals(1.0, errorCount("timeout"))
        }

    @Test
    fun `cancellation propagates without recording an error`() =
        runTest {
            server.enqueue(MockResponse().newBuilder().headersDelay(1, TimeUnit.SECONDS).build())
            val job = launch(Dispatchers.IO) { scanner.scan("data".toByteArray()) }
            assertNotNull(server.takeRequest(3, TimeUnit.SECONDS))
            job.cancelAndJoin()
            assertEquals(1, server.requestCount)
            for (reason in listOf("timeout", "io_error", "http_5xx", "http_4xx", "other")) {
                assertEquals(0.0, errorCount(reason))
            }
            for (reason in listOf("timeout", "io_error", "http_5xx", "other")) {
                assertEquals(0.0, retryCount(reason, "1"))
                assertEquals(0.0, retryCount(reason, "2"))
            }
        }

    @Test
    fun `cancellation caused by an IO error does not trigger a retry`() =
        runTest {
            server.enqueue(MockResponse().newBuilder().headersDelay(1, TimeUnit.SECONDS).build())
            val job = launch(Dispatchers.IO) { scanner.scan("data".toByteArray()) }
            assertNotNull(server.takeRequest(3, TimeUnit.SECONDS))
            job.cancel(CancellationException("cancelled").apply { initCause(IOException("cancel cause")) })
            job.join()
            assertEquals(1, server.requestCount)
            assertEquals(0.0, retryCount("io_error", "1"))
            assertEquals(0.0, errorCount("io_error"))
        }

    @Test
    fun `returns ERROR when scanner is unreachable`() =
        runTest {
            // Point at a closed server
            val closedScanner =
                VirusScanner(
                    url = "http://localhost:1",
                    meterRegistry = meterRegistry,
                )
            assertEquals(Result.ERROR, closedScanner.scan("data".toByteArray()))
            assertEquals(1.0, retryCount("io_error", "1"))
            assertEquals(1.0, retryCount("io_error", "2"))
            assertEquals(1.0, errorCount("io_error"))
        }

    @Test
    fun `returns OK when URL is empty (scanner not configured)`() =
        runTest {
            val unconfiguredScanner = VirusScanner(url = "", meterRegistry = meterRegistry)
            assertEquals(Result.OK, unconfiguredScanner.scan("data".toByteArray()))
        }

    private fun retryCount(
        reason: String,
        attempt: String,
    ) = meterRegistry
        .get("virus.scan.retry")
        .tags("reason", reason, "attempt", attempt)
        .counter()
        .count()

    private fun errorCount(reason: String) =
        meterRegistry
            .get("virus.scan.error")
            .tag("reason", reason)
            .counter()
            .count()

    private fun recoveredCount(attempt: String) =
        meterRegistry
            .get("virus.scan.recovered")
            .tag("attempt", attempt)
            .counter()
            .count()

    private fun skippedCount(reason: String) =
        meterRegistry
            .get("virus.scan.skipped")
            .tag("reason", reason)
            .counter()
            .count()

    private fun timerCount(result: String) =
        meterRegistry
            .get("virus.scan")
            .tag("result", result)
            .timer()
            .count()

    private fun cleanResponse() =
        MockResponse()
            .newBuilder()
            .code(200)
            .addHeader("Content-Type", "application/json")
            .body("""[{"Filename":"test.pdf","Result":"OK"}]""")
            .build()
}
