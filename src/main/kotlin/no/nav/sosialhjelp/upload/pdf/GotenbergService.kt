package no.nav.sosialhjelp.upload.pdf

import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.plugins.di.annotations.Property
import no.nav.sosialhjelp.upload.upload.sanitizeExtension
import java.io.IOException

class GotenbergService(
    @Property("gotenberg.url") gotenbergUrl: String,
) {
    private val gotenbergClient =
        HttpClient(CIO) {
            expectSuccess = false
            install(HttpTimeout) {
                requestTimeoutMillis = 25_000L
                connectTimeoutMillis = 10_000L
            }
            install(HttpRequestRetry) {
                maxRetries = 2
                retryIf { _, response -> response.status.value in 500..599 }
                retryOnExceptionIf { _, cause ->
                    cause is IOException || cause is HttpRequestTimeoutException
                }
                exponentialDelay(base = 2.0, baseDelayMs = 500)
            }
            defaultRequest { url(gotenbergUrl) }
        }

    private fun buildHeaders(filetype: String): Headers =
        Headers.build { append(HttpHeaders.ContentDisposition, """filename="file.$filetype"""") }

    suspend fun convertToPdf(
        data: ByteArray,
        extension: String,
    ): GotenbergConversionResult {
        val res =
            gotenbergClient
                .submitFormWithBinaryData(
                    formData { append("file", data, buildHeaders(extension)) },
                )

        if (res.status == HttpStatusCode.BadRequest) {
            return GotenbergConversionResult.UnsupportedFiletype(extension)
        }
        check(res.status.isSuccess()) {
            "Failed to convert file type ${extension.sanitizeExtension()} to PDF: ${res.status}"
        }

        return GotenbergConversionResult.Success(res.readRawBytes())
    }
}

sealed class GotenbergConversionResult {
    class UnsupportedFiletype(
        val extension: String,
    ) : GotenbergConversionResult()

    class Success(
        val bytes: ByteArray,
    ) : GotenbergConversionResult()
}
