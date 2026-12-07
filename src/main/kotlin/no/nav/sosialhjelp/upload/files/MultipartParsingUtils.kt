package no.nav.sosialhjelp.upload.files

import io.ktor.http.content.MultiPartData
import io.ktor.http.content.PartData
import io.ktor.server.request.receiveMultipart
import io.ktor.server.routing.RoutingContext
import io.ktor.utils.io.readBuffer
import kotlinx.io.readByteArray
import kotlinx.serialization.Serializable
import no.nav.sosialhjelp.upload.status.dto.UploadDto
import no.nav.sosialhjelp.upload.validation.MAX_FILE_SIZE
import no.nav.sosialhjelp.upload.validation.ValidationCode
import java.io.IOException

private const val FORM_HEADROOM = 64L * 1024
const val MAX_BODY = MAX_FILE_SIZE + FORM_HEADROOM
private const val MAX_FIELD_VALUE = 1024

private val ACCEPTED_FIELDS =
    setOf("contextId", "correlationId", "fiksDigisosId", "navEksternRefId", "kategori", "automaticCleanup")

@Serializable
data class FileUploadResponse(
    val upload: UploadDto,
    val submissionId: String,
)

@Serializable
data class FileValidationResponse(
    val validations: List<ValidationCode>,
)

@Serializable
data class FileFailedResponse(
    val stage: String,
)

sealed interface MultipartResult {
    class Ok(
        val fields: Map<String, String>,
        val filename: String,
        val data: ByteArray,
    ) : MultipartResult

    data object TooLarge : MultipartResult

    data object MultipleFiles : MultipartResult

    data object MissingFile : MultipartResult

    data object Malformed : MultipartResult
}

private data class UploadedFile(
    val filename: String?,
    val data: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false

        other as UploadedFile

        if (filename != other.filename) return false
        if (!data.contentEquals(other.data)) return false

        return true
    }

    override fun hashCode(): Int {
        var result = filename.hashCode()
        result = 31 * result + data.contentHashCode()
        return result
    }
}

private sealed interface ParseState {
    data class Collecting(
        val fields: Map<String, String> = emptyMap(),
        val file: UploadedFile? = null,
    ) : ParseState

    data class Failed(
        val result: MultipartResult,
    ) : ParseState
}

suspend fun RoutingContext.parseMultipart(): MultipartResult {
    val state =
        try {
            call.receiveMultipart(formFieldLimit = MAX_BODY).collectParts(ParseState.Collecting())
        } catch (e: IOException) {
            // Ktor reports an oversized part as an IOException mentioning 'formFieldLimit'.
            val limitExceeded = e.message?.contains("formFieldLimit") == true
            return if (limitExceeded) MultipartResult.TooLarge else MultipartResult.Malformed
        }

    return when (state) {
        is ParseState.Failed -> state.result
        is ParseState.Collecting ->
            state.file?.filename?.let { filename ->
                MultipartResult.Ok(
                    state.fields,
                    filename,
                    state.file.data,
                )
            } ?: MultipartResult.MissingFile
    }
}

private tailrec suspend fun MultiPartData.collectParts(state: ParseState): ParseState {
    val part = readPart() ?: return state
    val next =
        try {
            when (state) {
                is ParseState.Failed -> state
                is ParseState.Collecting -> state.withPart(part)
            }
        } finally {
            part.release()
        }
    return collectParts(next)
}

private suspend fun ParseState.Collecting.withPart(part: PartData): ParseState =
    when (part) {
        is PartData.FormItem -> withField(part)
        is PartData.FileItem -> withFile(part)
        else -> this
    }

private fun ParseState.Collecting.withField(part: PartData.FormItem): ParseState {
    if (part.value.toByteArray().size > MAX_FIELD_VALUE) {
        return ParseState.Failed(MultipartResult.TooLarge)
    }
    val name = part.name?.takeIf { it in ACCEPTED_FIELDS } ?: return this
    return copy(fields = fields + (name to part.value))
}

private suspend fun ParseState.Collecting.withFile(part: PartData.FileItem): ParseState {
    if (file != null) {
        return ParseState.Failed(MultipartResult.MultipleFiles)
    }
    val bytes = part.provider().readBuffer(MAX_BODY + 1).readByteArray()
    return if (bytes.size > MAX_BODY) {
        ParseState.Failed(MultipartResult.TooLarge)
    } else {
        copy(file = UploadedFile(part.originalFileName, bytes))
    }
}
