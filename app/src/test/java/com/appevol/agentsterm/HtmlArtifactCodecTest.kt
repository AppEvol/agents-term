package com.appevol.agentsterm

import com.appevol.agentsterm.data.ARTIFACT_SHARE_LINK_SOFT_MAX_CHARS
import com.appevol.agentsterm.data.ARTIFACT_SHARE_LINK_WARNING_CHARS
import com.appevol.agentsterm.data.ARTIFACT_VIEWER_BASE_URL
import com.appevol.agentsterm.data.HtmlArtifactCodec
import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unit tests for the backend-less URL-hash codec, Gist URL builder, and formatting helpers. */
class HtmlArtifactCodecTest {

    @Test
    fun matchesViewerSpecTestVectorsByteForByte() {
        val vector1 = HtmlArtifactCodec.encodeUrlHashLink("<h1>Hi</h1>")
        assertEquals(
            "${ARTIFACT_VIEWER_BASE_URL}#v1.s8kwtPPItNEHUgA",
            vector1.url,
        )
        assertFalse(vector1.isLongUrl)
        assertFalse(vector1.exceedsRecommendedLimit)
        assertEquals("<h1>Hi</h1>", HtmlArtifactCodec.decodeUrlHash(vector1.url))

        val vector2Html = "<!doctype html><title>Hello</title><h1>Hello</h1>"
        val vector2 = HtmlArtifactCodec.encodeUrlHashLink(vector2Html)
        assertEquals(
            "${ARTIFACT_VIEWER_BASE_URL}#v1.s1FMyU8uqSxIVcgoyc2xsynJLMlJtfNIzcnJt9GHcGwyDGECQBYA",
            vector2.url,
        )
        assertEquals(vector2Html, HtmlArtifactCodec.decodeUrlHash(vector2.url))
    }

    @Test
    fun roundTripsUnicodeEmojiAndInteractiveHtmlWithoutPadding() {
        val html =
            """
            <!doctype html>
            <html lang="en">
            <head><meta charset="utf-8"><title>🚀 Dashboard — Café</title></head>
            <body>
              <h1>日本語 &amp; Ελληνικά</h1>
              <script>console.log("hello + / = world");</script>
            </body>
            </html>
            """
                .trimIndent()

        val encoded = HtmlArtifactCodec.encodeUrlHashLink(html)
        assertTrue(encoded.url.startsWith("${ARTIFACT_VIEWER_BASE_URL}#v1."))
        val payload = encoded.url.substringAfter("#v1.")
        assertFalse("Base64URL payload must not have '=' padding", '=' in payload)
        assertFalse("Base64URL payload must not contain '+'", '+' in payload)
        assertFalse("Base64URL payload must not contain '/'", '/' in payload)
        assertFalse("Base64URL payload must not contain newlines", '\n' in payload)
        assertEquals(html, HtmlArtifactCodec.decodeUrlHash(encoded.url))
    }

    @Test
    fun flagsLongUrlsAbove4KbAndExceeding32KbSoftCap() {
        // High-entropy HTML (incompressible payload) to reliably exceed 4 KB and 32 KB URLs.
        val rng = Random(42L)
        fun randomHtml(bodyChars: Int): String {
            val alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
            val sb = StringBuilder(bodyChars + 64)
            sb.append("<!doctype html><body><pre>")
            repeat(bodyChars) { sb.append(alphabet[rng.nextInt(alphabet.length)]) }
            sb.append("</pre></body>")
            return sb.toString()
        }

        val medium = HtmlArtifactCodec.encodeUrlHashLink(randomHtml(6_000))
        assertTrue(
            "Expected URL > $ARTIFACT_SHARE_LINK_WARNING_CHARS chars, got ${medium.urlChars}",
            medium.urlChars > ARTIFACT_SHARE_LINK_WARNING_CHARS,
        )
        assertTrue(medium.isLongUrl)
        assertFalse(medium.exceedsRecommendedLimit)

        val huge = HtmlArtifactCodec.encodeUrlHashLink(randomHtml(48_000))
        assertTrue(
            "Expected URL > $ARTIFACT_SHARE_LINK_SOFT_MAX_CHARS chars, got ${huge.urlChars}",
            huge.urlChars > ARTIFACT_SHARE_LINK_SOFT_MAX_CHARS,
        )
        assertTrue(huge.isLongUrl)
        assertTrue(huge.exceedsRecommendedLimit)
    }

    @Test
    fun decoderRejectsDeflateBombsAndCorruptPayloads() {
        val repetitive = "a".repeat(50_000)
        val encoded = HtmlArtifactCodec.encodeUrlHashLink(repetitive)
        assertThrows(IllegalArgumentException::class.java) {
            HtmlArtifactCodec.decodeUrlHash(encoded.url, maxDecompressedBytes = 1024)
        }
        assertThrows(IllegalArgumentException::class.java) {
            HtmlArtifactCodec.decodeUrlHash("#v2.invalid")
        }
        assertThrows(IllegalArgumentException::class.java) {
            HtmlArtifactCodec.decodePayload("!!!not-base64url!!!")
        }
    }

    @Test
    fun validatesGistIdsAndBuildsViewerUrls() {
        assertTrue(HtmlArtifactCodec.isValidGistId("a1b2c3d4e5"))
        assertTrue(HtmlArtifactCodec.isValidGistId("0123456789abcdefABCDEF0123456789"))
        assertFalse(HtmlArtifactCodec.isValidGistId("short"))
        assertFalse(HtmlArtifactCodec.isValidGistId("not-hex-characters!!"))
        assertFalse(HtmlArtifactCodec.isValidGistId("../escape"))
        assertFalse(HtmlArtifactCodec.isValidGistId(""))
        assertFalse(HtmlArtifactCodec.isValidGistId(null))

        assertEquals(
            "${ARTIFACT_VIEWER_BASE_URL}#gist=0123456789abcdef",
            HtmlArtifactCodec.buildGistViewerUrl("0123456789abcdef"),
        )
        assertNull(HtmlArtifactCodec.buildGistViewerUrl("bad/id"))
    }

    @Test
    fun formatsByteSizesAndSanitizesFilenames() {
        assertEquals("0 B", HtmlArtifactCodec.formatByteSize(0))
        assertEquals("512 B", HtmlArtifactCodec.formatByteSize(512))
        assertEquals("4.7 KB", HtmlArtifactCodec.formatByteSize(4820))
        assertEquals("1.5 MB", HtmlArtifactCodec.formatByteSize(1_572_864))

        assertEquals(
            "interactive-sales-chart.html",
            HtmlArtifactCodec.sanitizeFilename("Interactive Sales Chart!", "art_1234"),
        )
        assertEquals(
            "art-1234.html",
            HtmlArtifactCodec.sanitizeFilename("   !!!   ", "art_1234"),
        )
    }
}
