package no.nav.sosialhjelp.upload.upload

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class UploadUtilsTest {
    @Test
    fun `keeps common extensions and normalizes case and whitespace`() {
        listOf("pdf", "JPEG", " Docx ", "heic", "zip", "msg", "mp4").forEach { extension ->
            assertEquals(extension.trim().lowercase(), extension.sanitizeExtension())
        }
    }

    @Test
    fun `groups missing extensions as none`() {
        listOf("", "  ", "none", " NONE ").forEach { extension ->
            assertEquals("none", extension.sanitizeExtension())
        }
    }

    @Test
    fun `groups arbitrary extensions as unknown`() {
        listOf("12345678901", "person@example.com", "pdf123", "pdf\nprivate", "unknown-format").forEach { extension ->
            assertEquals("unknown", extension.sanitizeExtension())
        }
    }
}
