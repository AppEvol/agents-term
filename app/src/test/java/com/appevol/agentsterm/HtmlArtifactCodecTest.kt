package com.appevol.agentsterm

import com.appevol.agentsterm.data.ARTIFACT_VIEWER_BASE_URL
import com.appevol.agentsterm.data.HtmlArtifactCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unit tests for the Gist viewer URL builder and HTML artifact formatting helpers. */
class HtmlArtifactCodecTest {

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
        assertEquals(
            "https://example.com/view/#gist=0123456789abcdef",
            HtmlArtifactCodec.buildGistViewerUrl(
                "0123456789abcdef",
                viewerBaseUrl = "https://example.com/view#ignored",
            ),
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
