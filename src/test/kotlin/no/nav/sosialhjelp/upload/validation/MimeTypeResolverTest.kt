package no.nav.sosialhjelp.upload.validation

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class MimeTypeResolverTest {
    @Test
    fun `uses canonical extension when filename disagrees with detected type`() {
        assertEquals("bmp", canonicalExtension("image/bmp", "jpg"))
    }

    @Test
    fun `preserves a valid alternative extension`() {
        assertEquals("jpeg", canonicalExtension("image/jpeg", "jpeg"))
    }

    @Test
    fun `normalizes uncommon JPEG extensions`() {
        for (extension in listOf("jfif", "JFIF", "jpe", "jif", "jfi")) {
            assertEquals("jpg", canonicalExtension("image/jpeg", extension), extension)
        }
    }

    @Test
    fun `preserves common JPEG extensions case insensitively`() {
        assertEquals("jpg", canonicalExtension("image/jpeg", "JPG"))
        assertEquals("jpeg", canonicalExtension("image/jpeg", "JPEG"))
    }

    @Test
    fun `normalizes mismatched extensions for passthrough formats`() {
        assertEquals("jpg", canonicalExtension("image/jpeg", "png"))
        assertEquals("png", canonicalExtension("image/png", "jpg"))
        assertEquals("pdf", canonicalExtension("application/pdf", "jpg"))
    }

    @Test
    fun `preserves filename extension for generic MIME types`() {
        assertEquals("docx", canonicalExtension("application/x-tika-ooxml", "docx"))
    }
}
