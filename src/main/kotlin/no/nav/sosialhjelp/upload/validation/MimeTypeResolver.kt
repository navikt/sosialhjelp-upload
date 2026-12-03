package no.nav.sosialhjelp.upload.validation

import org.apache.tika.mime.MimeTypes

private val PASSTHROUGH_EXTENSIONS =
    mapOf(
        "application/pdf" to listOf("pdf"),
        "image/jpeg" to listOf("jpg", "jpeg"),
        "image/png" to listOf("png"),
    )

val PASSTHROUGH_MIME_TYPES = PASSTHROUGH_EXTENSIONS.keys

fun canonicalExtension(
    mimeType: String,
    filenameExtension: String,
): String {
    val normalizedExtension = filenameExtension.lowercase()
    PASSTHROUGH_EXTENSIONS[mimeType]?.let { allowed ->
        return if (normalizedExtension in allowed) normalizedExtension else allowed.first()
    }
    val tikaMimeType = MimeTypes.getDefaultMimeTypes().forName(mimeType)
    val suppliedExtension = ".$normalizedExtension"
    return when {
        suppliedExtension in tikaMimeType.extensions -> normalizedExtension
        tikaMimeType.extension.isNotEmpty() -> tikaMimeType.extension.removePrefix(".")
        else -> normalizedExtension
    }
}
