@file:Suppress("LongParameterList")

package no.nav.sosialhjelp.upload.action.fiks

import com.fasterxml.jackson.databind.DeserializationFeature
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.plugins.logging.LogLevel
import io.ktor.client.plugins.logging.Logger
import io.ktor.client.plugins.logging.Logging
import io.ktor.client.plugins.timeout
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.ContentConvertException
import io.ktor.serialization.jackson.jackson
import io.ktor.server.plugins.di.annotations.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import no.nav.sosialhjelp.api.fiks.DigisosSak
import no.nav.sosialhjelp.api.fiks.ErrorMessage
import no.nav.sosialhjelp.upload.action.Metadata
import no.nav.sosialhjelp.upload.common.CpuDispatcher
import no.nav.sosialhjelp.upload.common.teamLogger
import no.nav.sosialhjelp.upload.contentnegotiation.HendelseTypeSerializer
import no.nav.sosialhjelp.upload.texas.TexasClient
import org.slf4j.LoggerFactory
import java.io.IOException
import java.nio.channels.UnresolvedAddressException
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.UUID

private const val DEFAULT_REQUEST_TIMEOUT_MS = 30_000L
private const val CONNECT_TIMEOUT_MS = 10_000L
private const val UPLOAD_REQUEST_TIMEOUT_MS = 5 * 60_000L
private const val COUNTER_SUFFIX_LENGTH = 4

class FiksClient(
    @Property("fiks.baseUrl") private val fiksBaseUrl: String,
    @Property("fiks.integrasjonsid") private val integrasjonsid: String?,
    @Property("fiks.integrasjonspassord") private val integrasjonspassord: String?,
    private val texasClient: TexasClient,
    private val cpuDispatcher: CpuDispatcher = CpuDispatcher(),
) {
    private val logger = LoggerFactory.getLogger(this::class.java.name)
    private val teamLogger = teamLogger(this::class)

    private fun ettersendelseUrl(
        fiksDigisosId: String,
        navEksternRefId: String,
        mottaker: EttersendelseMottaker,
    ) = when (mottaker) {
        is EttersendelseMottaker.Soknad ->
            "$fiksBaseUrl/digisos/api/v2/soknader/${mottaker.kommunenummer}/$fiksDigisosId/$navEksternRefId"
        is EttersendelseMottaker.Klage ->
            "$fiksBaseUrl/digisos/klage/api/v1/$fiksDigisosId/$navEksternRefId/${mottaker.klageId}/vedlegg"
    }

    private fun digisosSakUrl(fiksDigisosId: String) = "$fiksBaseUrl/digisos/api/v1/soknader/$fiksDigisosId"

    private val client by lazy {
        HttpClient(CIO) {
            expectSuccess = false
            install(HttpTimeout) {
                requestTimeoutMillis = DEFAULT_REQUEST_TIMEOUT_MS
                connectTimeoutMillis = CONNECT_TIMEOUT_MS
            }
            install(ContentNegotiation) {
                jackson {
                    configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
                }
            }
            install(Logging) {
                logger =
                    object : Logger {
                        override fun log(message: String) = this@FiksClient.logger.info(message)
                    }
                level = LogLevel.INFO
            }
        }
    }

    private val certCacheTtlMs = 3_600_000L // 1 hour
    private val certCacheMutex = Mutex()

    @Volatile
    private var cachedCert: Pair<X509Certificate, Long>? = null

    suspend fun fetchPublicKey(): X509Certificate {
        val cached = cachedCert
        if (cached != null && System.currentTimeMillis() - cached.second < certCacheTtlMs) {
            return cached.first
        }
        return certCacheMutex.withLock {
            // Re-check inside lock — another coroutine may have refreshed while we waited
            val cachedNow = cachedCert
            if (cachedNow != null && System.currentTimeMillis() - cachedNow.second < certCacheTtlMs) {
                return@withLock cachedNow.first
            }
            val cert = fetchPublicKeyFromNetwork()
            cachedCert = cert to System.currentTimeMillis()
            cert
        }
    }

    private suspend fun fetchPublicKeyFromNetwork(): X509Certificate {
        val publicKeyBytes =
            client
                .get("$fiksBaseUrl/digisos/api/v1/dokumentlager-public-key") {
                    headers {
                        integrasjonsid?.let { append("IntegrasjonId", integrasjonsid) }
                        integrasjonspassord?.let { append("IntegrasjonPassord", integrasjonspassord) }
                    }
                    bearerAuth(texasClient.getMaskinportenToken())
                }.apply {
                    if (!status.isSuccess()) {
                        logger.error("Feil ved henting av public key fra dokumentlager: $status")
                        throw FiksException("Feil ved henting av public key fra dokumentlager: $status")
                    }
                }.bodyAsBytes()
                .also { logger.info("Hentet public key fra dokumentlager") }
        return withContext(cpuDispatcher) {
            try {
                val certificateFactory = CertificateFactory.getInstance("X.509")
                certificateFactory.generateCertificate(publicKeyBytes.inputStream()) as X509Certificate
            } catch (e: CertificateException) {
                throw IllegalStateException(e)
            }
        }
    }

    suspend fun uploadEttersendelse(
        fiksDigisosId: String,
        navEksternRefId: String,
        mottaker: EttersendelseMottaker,
        metadata: Metadata,
        token: String,
        filer: List<Fil>,
    ): HttpResponse {
        val vedleggJson =
            VedleggSpesifikasjon(
                vedlegg =
                    listOf(
                        Vedlegg(
                            type = metadata.type,
                            tilleggsinfo = metadata.tilleggsinfo,
                            hendelseType = metadata.hendelsetype?.let { Vedlegg.HendelseType.fromValue(it) },
                            hendelseReferanse = metadata.hendelsereferanse,
                            status = Vedlegg.Status.LastetOpp,
                            filer = filer,
                            klageId = (mottaker as? EttersendelseMottaker.Klage)?.klageId?.toString(),
                        ),
                    ),
            )
        val formData =
            formData {
                append(
                    "vedlegg.json",
                    Json.encodeToString(vedleggJson),
                    Headers.build {
                        append(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                    },
                )
            }
        runCatching {
            return client
                .submitFormWithBinaryData(
                    ettersendelseUrl(fiksDigisosId, navEksternRefId, mottaker),
                    formData,
                ) {
                    timeout { requestTimeoutMillis = UPLOAD_REQUEST_TIMEOUT_MS }
                    headers {
                        integrasjonsid?.let { append("IntegrasjonId", integrasjonsid) }
                        integrasjonspassord?.let { append("IntegrasjonPassord", integrasjonspassord) }
                    }
                    bearerAuth(token)
                    contentType(ContentType.MultiPart.FormData)
                }.also {
                    if (!it.status.isSuccess()) {
                        val body = it.body<ErrorMessage>()
                        if (it.status == HttpStatusCode.BadRequest && body.message?.contains("finnes all") ?: false) {
                            throw EttersendelseAlreadyExistsException(navEksternRefId, fiksDigisosId)
                        }
                        logger.error("Feil ved opplasting til fiks: ${it.status}: ${sanitizeFiksError(body)}")
                        teamLogger.error("Feil ved opplasting til fiks: ${it.status}: $body")
                    } else {
                        logger.info("Opplasting til fiks vellykket: ${it.status}")
                    }
                }
        }.onFailure {
            logger.error("Feil ved opplasting til fiks: ${it.message}", it)
        }.getOrThrow()
    }

    suspend fun getSak(
        id: String,
        token: String,
    ): DigisosSak {
        val response =
            client.get(digisosSakUrl(id)) {
                headers {
                    integrasjonsid?.let {
                        append("IntegrasjonId", integrasjonsid)
                    }
                    integrasjonspassord?.let { append("IntegrasjonPassord", integrasjonspassord) }
                }
                accept(ContentType.Application.Json)
                bearerAuth(token)
            }
        if (!response.status.isSuccess()) {
            // Error body may not be JSON (e.g. gateway errors), so don't let parsing mask the real status.
            val error = runCatching { response.body<ErrorMessage>() }.getOrNull()
            val sanitized = error?.let(::sanitizeFiksError).orEmpty()
            logger.error("Feil ved henting av DigisosSak fra Fiks: ${response.status}: $sanitized")
            teamLogger.error("Feil ved henting av DigisosSak fra Fiks: ${response.status}: $error")
            throw FiksGetSakException(response.status, id, sanitized)
        }
        return response.body()
    }

    suspend fun getKlager(
        digisosId: String,
        token: String,
    ): List<KlageNAV> =
        try {
            val response =
                client.get("$fiksBaseUrl/digisos/klage/api/v1/klager") {
                    parameter("digisosId", digisosId)
                    headers {
                        integrasjonsid?.let { append("IntegrasjonId", it) }
                        integrasjonspassord?.let { append("IntegrasjonPassord", it) }
                    }
                    accept(ContentType.Application.Json)
                    bearerAuth(token)
                }
            if (!response.status.isSuccess()) throw FiksGetKlagerException()
            response.body()
        } catch (e: IOException) {
            throw FiksGetKlagerException(e)
        } catch (e: UnresolvedAddressException) {
            throw FiksGetKlagerException(e)
        } catch (e: ContentConvertException) {
            throw FiksGetKlagerException(e)
        } catch (e: NoTransformationFoundException) {
            throw FiksGetKlagerException(e)
        }

    suspend fun getNewNavEksternRefId(
        fiksDigisosId: String,
        token: String,
        localMax: String? = null,
    ): String {
        val digisosSak = getSak(fiksDigisosId, token)
        return lagNavEksternRefId(digisosSak, localMax)
    }
}

internal fun sanitizeFiksError(error: ErrorMessage): String {
    val message =
        error.message
            ?.lineSequence()
            // Fiks lists filenames on indented lines. Keep the reason and counts, not filenames.
            ?.filterNot { it.startsWith(' ') || it.startsWith('\t') }
            ?.joinToString(" | ") { it.trim() }
    return listOfNotNull(
        error.errorId?.let { "errorId=$it" },
        message?.takeIf { it.isNotBlank() }?.let { "message=$it" },
    ).joinToString(", ")
}

/**
 * Destination for an ettersendelse in Fiks. Søknad and klage use different endpoints
 * and need different data, so the choice is modelled as a type rather than a nullable flag.
 */
sealed interface EttersendelseMottaker {
    data class Soknad(
        val kommunenummer: String,
    ) : EttersendelseMottaker

    data class Klage(
        val klageId: UUID,
    ) : EttersendelseMottaker
}

/**
 * True if [navEksternRefId] has the søknad ettersendelse format: a prefix followed by a
 * 4-digit counter. Refs in other formats (e.g. UUIDs used for klage) must not affect the
 * counter used by [lagNavEksternRefId]. A UUID can end in four digits, so it is excluded explicitly.
 */
internal fun isSoknadEttersendelseRef(navEksternRefId: String): Boolean =
    navEksternRefId.length > COUNTER_SUFFIX_LENGTH &&
        navEksternRefId.takeLast(COUNTER_SUFFIX_LENGTH).all { it.isDigit() } &&
        runCatching { UUID.fromString(navEksternRefId) }.isFailure

internal fun lagNavEksternRefId(
    digisosSak: DigisosSak,
    localMax: String? = null,
): String {
    val remoteMax: String? =
        digisosSak.ettersendtInfoNAV
            ?.ettersendelser
            ?.map { it.navEksternRefId }
            ?.filter { isSoknadEttersendelseRef(it) }
            ?.maxByOrNull { it.takeLast(COUNTER_SUFFIX_LENGTH).toLongOrNull() ?: 0L }

    // Take the highest counter across remote Fiks state and local in-flight submissions.
    // This ensures concurrent submissions that haven't been submitted to Fiks yet (and
    // therefore don't appear in ettersendtInfoNAV.ettersendelser) are still accounted for.
    val previousId: String =
        listOfNotNull(remoteMax, localMax)
            .maxByOrNull { it.takeLast(COUNTER_SUFFIX_LENGTH).toLong() }
            ?: digisosSak.originalSoknadNAV?.navEksternRefId?.plus("0000")
            ?: digisosSak.fiksDigisosId.plus("0000")

    val nesteSuffix = lagIdSuffix(previousId)
    return previousId.dropLast(COUNTER_SUFFIX_LENGTH).plus(nesteSuffix)
}

internal fun lagIdSuffix(previousId: String): String {
    val suffix = (previousId.takeLast(COUNTER_SUFFIX_LENGTH).toLongOrNull() ?: 0L) + 1
    return suffix.toString().padStart(4, '0')
}

class EttersendelseAlreadyExistsException(
    val navEksternRefId: String,
    val fiksDigisosId: String,
) : RuntimeException("Ettersendelse $navEksternRefId already exists for fiksDigisosId $fiksDigisosId")

class FiksGetSakException(
    val status: HttpStatusCode,
    val fiksDigisosId: String,
    sanitizedError: String,
) : RuntimeException(
        "Henting av DigisosSak $fiksDigisosId feilet: $status" +
            if (sanitizedError.isNotBlank()) " ($sanitizedError)" else "",
    )

class FiksGetKlagerException(
    cause: Throwable? = null,
) : RuntimeException("Henting av klager fra Fiks feilet", cause)

@Serializable
data class Fil(
    val filnavn: String,
    val sha512: String,
)

@Serializable
data class Vedlegg(
    val type: String,
    val tilleggsinfo: String,
    val klageId: String? = null,
    val status: Status?,
    val filer: List<Fil>,
    @Serializable(with = HendelseTypeSerializer::class) val hendelseType: HendelseType?,
    val hendelseReferanse: String?,
) {
    enum class Status {
        LastetOpp,
        VedleggKreves,
        VedleggAlleredeSendt,
    }

    enum class HendelseType(
        val value: String,
    ) {
        DOKUMENTASJON_ETTERSPURT("dokumentasjonEtterspurt"),
        DOKUMENTASJONKRAV("dokumentasjonkrav"),
        SOKNAD("soknad"),
        BRUKER("bruker"),
        ;

        companion object {
            fun fromValue(value: String): HendelseType =
                when (value) {
                    "dokumentasjonEtterspurt" -> DOKUMENTASJON_ETTERSPURT
                    "dokumentasjonkrav" -> DOKUMENTASJONKRAV
                    "soknad" -> SOKNAD
                    "bruker" -> BRUKER
                    else -> error("Unknown hendelse type: $value")
                }
        }
    }
}

@Serializable
data class VedleggSpesifikasjon(
    val vedlegg: List<Vedlegg>,
)

class FiksException(
    message: String,
) : RuntimeException(message)
