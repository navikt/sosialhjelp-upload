@file:Suppress("TooGenericExceptionCaught")

package no.nav.sosialhjelp.upload.validation

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.cio.CIO
import io.ktor.client.engine.cio.FailToConnectException
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestRetry
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.timeout
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.utils.unwrapCancellationException
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.plugins.di.annotations.Property
import io.ktor.util.AttributeKey
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNames
import org.slf4j.LoggerFactory
import java.io.IOException
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

private const val REQUEST_TIMEOUT_MS = 30_000L
private const val CONNECT_TIMEOUT_MS = 10_000L
private const val MAX_RETRIES = 2
private val RETRY_COUNT = AttributeKey<AtomicInteger>("virusScanRetryCount")

private enum class ScanErrorReason {
    TIMEOUT,
    IO_ERROR,
    HTTP_5XX,
    HTTP_4XX,
    OTHER,
    ;

    val tag = name.lowercase()
}

private fun errorReason(cause: Throwable): ScanErrorReason =
    when (cause.unwrapCancellationException()) {
        is HttpRequestTimeoutException, is ConnectTimeoutException, is SocketTimeoutException -> ScanErrorReason.TIMEOUT
        is IOException, is FailToConnectException -> ScanErrorReason.IO_ERROR
        else -> ScanErrorReason.OTHER
    }

class VirusScanner(
    @Property("virus.scanner.url") val url: String,
    private val meterRegistry: MeterRegistry,
) {
    private val logger = LoggerFactory.getLogger(this::class.java)

    // Overridden by tests to exercise timeouts without waiting 30 seconds.
    internal var requestTimeoutMillis = REQUEST_TIMEOUT_MS

    private val timers =
        Result.entries.associateWith { result ->
            Timer
                .builder("virus.scan")
                .tag("result", result.name.lowercase())
                .publishPercentileHistogram()
                .maximumExpectedValue(Duration.ofMinutes(2))
                .register(meterRegistry)
        }

    init {
        val retryReasons =
            listOf(ScanErrorReason.TIMEOUT, ScanErrorReason.IO_ERROR, ScanErrorReason.HTTP_5XX, ScanErrorReason.OTHER)
        for (reason in retryReasons) {
            for (attempt in 1..MAX_RETRIES) {
                meterRegistry.counter("virus.scan.retry", "reason", reason.tag, "attempt", attempt.toString())
            }
        }
        for (reason in ScanErrorReason.entries) {
            meterRegistry.counter("virus.scan.error", "reason", reason.tag)
        }
        for (attempt in 1..MAX_RETRIES) {
            meterRegistry.counter("virus.scan.recovered", "attempt", attempt.toString())
        }
    }

    private val httpClient =
        HttpClient(CIO) {
            expectSuccess = false
            install(HttpRequestRetry) {
                maxRetries = MAX_RETRIES
                retryIf { _, response -> response.status.value in 500..599 }
                retryOnExceptionIf { _, cause ->
                    when (cause) {
                        is CancellationException -> errorReason(cause) == ScanErrorReason.TIMEOUT
                        else -> cause is IOException || cause is FailToConnectException
                    }
                }
                exponentialDelay(base = 2.0, baseDelayMs = 500, respectRetryAfterHeader = false)
                modifyRequest {
                    val reason = cause?.let(::errorReason) ?: ScanErrorReason.HTTP_5XX
                    meterRegistry
                        .counter("virus.scan.retry", "reason", reason.tag, "attempt", retryCount.toString())
                        .increment()
                    logger.info("Virus scanner request retry #$retryCount due to ${reason.tag}")
                    request.attributes[RETRY_COUNT].set(retryCount)
                }
            }
            install(HttpTimeout) {
                requestTimeoutMillis = REQUEST_TIMEOUT_MS
                connectTimeoutMillis = CONNECT_TIMEOUT_MS
                socketTimeoutMillis = REQUEST_TIMEOUT_MS
            }
            install(ContentNegotiation) {
                json()
            }
        }

    suspend fun scan(data: ByteArray): Result {
        if (url.isEmpty()) {
            meterRegistry.counter("virus.scan.skipped", "reason", "not_configured").increment()
            return Result.OK
        }
        val start = System.nanoTime()
        val retries = AtomicInteger()
        val result =
            try {
                val response =
                    httpClient
                        .put(url) {
                            contentType(ContentType.Application.OctetStream)
                            setBody(data)
                            attributes.put(RETRY_COUNT, retries)
                            timeout { requestTimeoutMillis = this@VirusScanner.requestTimeoutMillis }
                        }
                if (!response.status.isSuccess()) {
                    val reason =
                        when (response.status.value) {
                            in 400..499 -> ScanErrorReason.HTTP_4XX
                            in 500..599 -> ScanErrorReason.HTTP_5XX
                            else -> ScanErrorReason.OTHER
                        }
                    logger.warn("Virus scanner returned HTTP {}, treating file as unverified", response.status.value)
                    recordError(reason)
                    Result.ERROR
                } else {
                    val body = response.body<List<ScanResult>>()
                    if (body.all { it.result == Result.OK }) Result.OK else Result.FOUND
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                logger.warn("Virus scanner error: ${e.message}, treating file as unverified", e)
                recordError(errorReason(e))
                Result.ERROR
            }
        timers.getValue(result).record(System.nanoTime() - start, TimeUnit.NANOSECONDS)
        if (result != Result.ERROR && retries.get() > 0) {
            meterRegistry.counter("virus.scan.recovered", "attempt", retries.get().toString()).increment()
        }
        return result
    }

    private fun recordError(reason: ScanErrorReason) {
        meterRegistry.counter("virus.scan.error", "reason", reason.tag).increment()
        meterRegistry.counter("virus.scan.skipped", "reason", "error").increment()
    }
}

enum class Result {
    FOUND,
    OK,
    ERROR,
}

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class ScanResult(
    @JsonNames("filename", "Filename")
    val filename: String,
    @JsonNames("result", "Result")
    val result: Result,
)
