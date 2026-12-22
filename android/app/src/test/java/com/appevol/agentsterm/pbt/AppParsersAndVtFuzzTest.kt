package com.appevol.agentsterm.pbt

import com.appevol.agentsterm.artifacts.ArtifactWebViewPolicy
import com.appevol.agentsterm.artifacts.HtmlArtifactCodec
import com.appevol.agentsterm.terminal.GhosttyTerminalEngine
import com.appevol.agentsterm.terminal.model.GhosttyKey
import com.appevol.agentsterm.terminal.model.GhosttyKeyAction
import com.appevol.agentsterm.terminal.model.GhosttyMods
import com.appevol.agentsterm.terminal.model.TerminalLinkDetector
import com.appevol.agentsterm.terminal.model.TerminalThemePalette
import java.net.URI
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Deterministic adversarial fuzzing for #346 Track 2 ("App parsers & VT engine"):
 * 1. Real host `libghostty-vt` JNI terminal engine ([GhosttyTerminalEngine]) under randomized and
 *    mutated VT escape sequences, invalid UTF-8, huge CSI repeat parameters, rapid resizes,
 *    selection/hyperlink queries, and corrupt snapshot decoding.
 * 2. HTML artifact sandbox policy ([ArtifactWebViewPolicy]) and export/Gist codec
 *    ([HtmlArtifactCodec]) under adversarial schemes, SSRF host encodings, IPv6 tricks, and
 *    path-traversal titles.
 */
class AppParsersAndVtFuzzTest {

    private sealed interface VtStep {
        data class Write(val bytes: ByteArray, val suppressReplies: Boolean) : VtStep

        data class Resize(val cols: Int, val rows: Int) : VtStep

        data class Scroll(val mode: Int, val delta: Int) : VtStep

        data class Select(val mode: Int, val c1: Int, val r1: Int, val c2: Int, val r2: Int) :
            VtStep

        data class QueryPoint(val col: Int, val row: Int) : VtStep

        data class EncodeKey(val key: Int, val mods: Int, val action: Int, val utf8: String?) :
            VtStep

        data class EncodePaste(val text: String, val allowUnsafe: Boolean) : VtStep

        data class CorruptSnapshot(val bytes: ByteArray) : VtStep

        data object SnapshotRoundTrip : VtStep

        data object Reset : VtStep
    }

    @Test
    fun ghosttyVtEngineSurvivesAdversarialEscapeSequencesAndRapidResizes() {
        // First replay a deterministic adversarial corpus covering known VT/UTF-8 edge cases.
        GhosttyTerminalEngine(initialCols = 80, initialRows = 24).use { engine ->
            engine.setThemeColors(TerminalThemePalette.Dark)
            for (payload in buildAdversarialVtCorpus()) {
                val reply = engine.writeVt(payload, suppressReplies = true)
                assertNull("suppressReplies=true must never emit outbound PTY replies", reply)
                assertValidFrameAndQueries(engine, expectedCols = 80, expectedRows = 24)
            }
        }

        forAll(
            name = "ghostty_vt_engine_adversarial_fuzz",
            config = PropertyConfig(iterations = 60, baseSeed = 0x5654_4655_5A01L),
            generate = ::generateVtSequence,
            shrink = { steps, isFailing ->
                shrinkList(steps, maxSteps = 120, isFailing = isFailing)
            },
            check = ::verifyVtSequence,
        )
    }

    @Test
    fun ghosttyVtEngineRejectsCorruptSnapshotsAndInvalidJniBoundsSafely() {
        forAll(
            name = "ghostty_vt_corrupt_snapshot_and_bounds",
            config = PropertyConfig(iterations = 100, baseSeed = 0x5654_4655_5A02L),
            generate = ::generateCorruptBytes,
            check = { garbage ->
                GhosttyTerminalEngine(initialCols = 40, initialRows = 10).use { engine ->
                    engine.writeVt("baseline-ok\r\n".encodeToByteArray())
                    // Corrupt snapshot bytes must fail cleanly without crashing or corrupting
                    // state.
                    engine.snapshotDecode(garbage)

                    // Invalid resize bounds must be rejected safely.
                    assertFalse(engine.resize(cols = 0, rows = 10))
                    assertFalse(engine.resize(cols = -5, rows = 10))
                    assertFalse(engine.resize(cols = 10, rows = 0))
                    assertFalse(engine.resize(cols = 65_536, rows = 10))
                    assertFalse(engine.resize(cols = 10, rows = 65_536))

                    // Overflowing / out-of-range writeVt slices must return null safely.
                    assertNull(engine.writeVt(garbage, offset = -1, length = 1))
                    assertNull(engine.writeVt(garbage, offset = garbage.size + 1, length = 1))
                    assertNull(engine.writeVt(garbage, offset = Int.MAX_VALUE, length = 4))
                    assertNull(engine.writeVt(garbage, offset = 0, length = garbage.size + 10))

                    // Engine remains fully functional after rejected calls.
                    engine.writeVt("post-check".encodeToByteArray())
                    val frame = engine.captureFrame(forceFull = true)
                    assertNotNull(frame)
                    assertEquals(40, frame!!.cols)
                    assertEquals(10, frame.rows)
                    assertEquals(10, frame.grid.size)
                }
            },
        )
    }

    @Test
    fun artifactWebViewPolicyBlocksAllAdversarialSchemesDaemonAndPrivateTargets() {
        forAll(
            name = "artifact_webview_policy_blocks_adversarial_urls",
            config = PropertyConfig(iterations = 500, baseSeed = 0x4152_5450_4F01L),
            generate = ::generateBlockedArtifactCase,
            check = { (daemonHost, url) ->
                assertFalse(
                    "Subresource request MUST be blocked: url='$url' daemonHost='$daemonHost'",
                    ArtifactWebViewPolicy.shouldAllowSubresourceRequest(url, daemonHost),
                )
                assertFalse(
                    "External navigation MUST be blocked: url='$url' daemonHost='$daemonHost'",
                    ArtifactWebViewPolicy.shouldOpenExternalNavigation(url, daemonHost),
                )
            },
        )
    }

    @Test
    fun artifactWebViewPolicyUniversalAllowInvariantOnFuzzedUrls() {
        forAll(
            name = "artifact_webview_universal_allow_invariant",
            config = PropertyConfig(iterations = 500, baseSeed = 0x4152_5450_4F02L),
            generate = ::generateFuzzedPolicyCase,
            check = { (daemonHost, url) ->
                val allowSub = ArtifactWebViewPolicy.shouldAllowSubresourceRequest(url, daemonHost)
                val allowExt = ArtifactWebViewPolicy.shouldOpenExternalNavigation(url, daemonHost)
                val safeGist = ArtifactWebViewPolicy.isSafeGitHubGistUrl(url)

                if (allowExt) {
                    val parsed = URI(url.trim())
                    assertTrue(
                        "External nav must require https: $url",
                        parsed.scheme.equals("https", ignoreCase = true),
                    )
                    assertNotNull("External nav must have host: $url", parsed.host)
                    assertFalse(
                        "External nav must never target blocked/daemon host: $url (daemon=$daemonHost)",
                        ArtifactWebViewPolicy.isBlockedHost(parsed.host, daemonHost),
                    )
                }

                if (allowSub) {
                    val lower = url.trim().lowercase(Locale.US)
                    val isSafeInternal =
                        lower == "about:blank" ||
                            lower == "about:srcdoc" ||
                            lower.startsWith("data:") ||
                            lower.startsWith("blob:null/")
                    if (!isSafeInternal) {
                        val effectiveUrl =
                            if (lower.startsWith("blob:")) url.trim().substring(5) else url.trim()
                        val parsed = URI(effectiveUrl)
                        assertTrue(
                            "Allowed subresource must be https or safe internal: $url",
                            parsed.scheme.equals("https", ignoreCase = true),
                        )
                        assertFalse(
                            "Allowed subresource must never target blocked/daemon host: $url",
                            ArtifactWebViewPolicy.isBlockedHost(parsed.host, daemonHost),
                        )
                    }
                }

                if (safeGist) {
                    val parsed = URI(url.trim())
                    assertTrue(parsed.scheme.equals("https", ignoreCase = true))
                    assertEquals(
                        "gist.github.com",
                        ArtifactWebViewPolicy.normalizeHost(parsed.host),
                    )
                }
            },
        )
    }

    @Test
    fun htmlArtifactCodecSanitizesArbitraryTitlesAndValidatesGistIdsStrictly() {
        forAll(
            name = "html_artifact_codec_fuzz",
            config = PropertyConfig(iterations = 350, baseSeed = 0x4152_5450_4F03L),
            generate = { rng ->
                Triple(
                    generateArbitraryString(rng, maxLen = 120),
                    generateArbitraryString(rng, maxLen = 64),
                    rng.nextLong(),
                )
            },
            check = { (title, id, size) ->
                val filename = HtmlArtifactCodec.sanitizeFilename(title, id)
                assertTrue(
                    "Sanitized filename violated safe pattern: '$filename' (title='$title', id='$id')",
                    SAFE_EXPORT_FILENAME.matches(filename),
                )
                assertTrue("Sanitized filename too long: $filename", filename.length <= 53)
                assertFalse(filename.contains(".."))
                assertFalse(filename.contains('/'))
                assertFalse(filename.contains('\\'))

                val formatted = HtmlArtifactCodec.formatByteSize(size)
                assertTrue("Formatted byte size must not be blank", formatted.isNotBlank())

                val isValid = HtmlArtifactCodec.isValidGistId(id)
                val viewerUrl = HtmlArtifactCodec.buildGistViewerUrl(id)
                if (isValid) {
                    assertNotNull(viewerUrl)
                    val trimmed = id.trim()
                    assertTrue(trimmed.length in 10..64)
                    assertTrue(trimmed.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' })
                    assertTrue(viewerUrl!!.endsWith("#gist=$trimmed"))
                } else {
                    assertNull(viewerUrl)
                }
            },
        )
    }

    private class VtDims(var cols: Int, var rows: Int)

    private fun verifyVtSequence(steps: List<VtStep>) {
        val startNs = System.nanoTime()
        val dims = VtDims(cols = 40, rows = 12)
        GhosttyTerminalEngine(initialCols = dims.cols, initialRows = dims.rows).use { engine ->
            engine.setThemeColors(TerminalThemePalette.Dark)
            for (step in steps) {
                applyVtStep(engine, step, dims)
            }
            assertValidFrameAndQueries(engine, expectedCols = dims.cols, expectedRows = dims.rows)
        }
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
        assertTrue("VT fuzz sequence hung (${elapsedMs}ms > 5000ms)", elapsedMs <= 5_000L)
    }

    private fun applyVtStep(engine: GhosttyTerminalEngine, step: VtStep, dims: VtDims) {
        when (step) {
            is VtStep.Write -> applyVtWrite(engine, step)
            is VtStep.Resize -> applyVtResize(engine, step, dims)
            is VtStep.Scroll -> applyVtScroll(engine, step)
            is VtStep.Select -> applyVtSelect(engine, step)
            is VtStep.QueryPoint -> applyVtQueryPoint(engine, step)
            is VtStep.EncodeKey ->
                engine.encodeKey(
                    key = step.key,
                    mods = step.mods,
                    action = step.action,
                    utf8 = step.utf8,
                )
            is VtStep.EncodePaste -> applyVtPaste(engine, step)
            is VtStep.CorruptSnapshot -> engine.snapshotDecode(step.bytes)
            VtStep.SnapshotRoundTrip -> {
                val snap = engine.snapshotEncode()
                assertNotNull("Valid engine must encode snapshot", snap)
                assertTrue("Valid snapshot must decode cleanly", engine.snapshotDecode(snap!!))
            }
            VtStep.Reset -> engine.reset()
        }
    }

    private fun applyVtWrite(engine: GhosttyTerminalEngine, step: VtStep.Write) {
        val reply = engine.writeVt(step.bytes, suppressReplies = step.suppressReplies)
        if (step.suppressReplies) {
            assertNull("suppressReplies=true must suppress all PTY replies", reply)
        }
    }

    private fun applyVtResize(engine: GhosttyTerminalEngine, step: VtStep.Resize, dims: VtDims) {
        val resized = engine.resize(step.cols, step.rows)
        if (step.cols in 1..65_535 && step.rows in 1..65_535 && resized) {
            dims.cols = step.cols
            dims.rows = step.rows
        }
    }

    private fun applyVtScroll(engine: GhosttyTerminalEngine, step: VtStep.Scroll) {
        when (step.mode) {
            0 -> engine.scrollViewportTop()
            1 -> engine.scrollViewportBottom()
            else -> engine.scrollViewportDelta(step.delta)
        }
    }

    private fun applyVtSelect(engine: GhosttyTerminalEngine, step: VtStep.Select) {
        when (step.mode) {
            0 -> engine.selectWord(step.c1, step.r1)
            1 -> engine.selectLine(step.c1, step.r1)
            2 -> engine.selectAll()
            3 -> engine.setSelectionRange(step.c1, step.r1, step.c2, step.r2)
            4 -> {
                engine.beginSelectionHandleDrag(step.c1 % 2 == 0)
                engine.extendSelection(step.c2, step.r2)
            }
            else -> engine.clearSelection()
        }
        engine.getSelectionText()
    }

    private fun applyVtQueryPoint(engine: GhosttyTerminalEngine, step: VtStep.QueryPoint) {
        engine.getHyperlinkUri(step.col, step.row)
        val line = engine.getLogicalLineAtViewport(step.col, step.row) ?: return
        assertTrue(line.text.isNotEmpty())
        assertTrue(line.charOffset in line.text.indices)
        val url = TerminalLinkDetector.extractUrlAtCharOffset(line.text, line.charOffset)
        if (url != null) {
            assertTrue(TerminalLinkDetector.isSafeTerminalLinkUrl(url))
        }
    }

    private fun applyVtPaste(engine: GhosttyTerminalEngine, step: VtStep.EncodePaste) {
        val encoded = engine.encodePaste(step.text, allowUnsafe = step.allowUnsafe) ?: return
        if (!step.allowUnsafe && !engine.isPasteSafe(step.text)) {
            val str = encoded.decodeToString()
            assertTrue(
                "Unsafe paste without allowUnsafe must be bracketed: $str",
                str.startsWith("\u001B[200~") && str.endsWith("\u001B[201~"),
            )
        }
    }

    private fun assertValidFrameAndQueries(
        engine: GhosttyTerminalEngine,
        expectedCols: Int,
        expectedRows: Int,
    ) {
        val frame = engine.captureFrame(forceFull = true)
        assertNotNull("forceFull frame must not be null", frame)
        assertEquals(expectedCols, frame!!.cols)
        assertEquals(expectedRows, frame.rows)
        assertEquals(expectedRows, frame.grid.size)
        for (row in frame.grid) {
            assertTrue(
                "Row cell count ${row.cells.size} exceeded cols $expectedCols",
                row.cells.size <= expectedCols,
            )
        }
        frame.toPlainText()
        engine.getViewportPlainText()
        val links = TerminalLinkDetector.detectLinks(frame)
        for (match in links) {
            assertTrue(
                "Detected terminal link must be safe: ${match.url}",
                TerminalLinkDetector.isSafeTerminalLinkUrl(match.url),
            )
            for (span in match.spans) {
                assertTrue(span.row in 0 until frame.rows)
                assertTrue(span.startCol in 0..span.endCol)
            }
        }
    }

    private fun buildAdversarialVtCorpus(): List<ByteArray> =
        listOf(
            // Huge CSI repeat counts / cursor jumps / line inserts
            "\u001B[999999999b\u001B[2147483647@\u001B[65535L\u001B[999999A\u001B[999999;999999H"
                .encodeToByteArray(),
            // Malformed & extreme SGR color/underline combinations
            "\u001B[38;2;999;999;999;48;5;999;4:99;58:2::255:0:255mstyled\u001B[0m"
                .encodeToByteArray(),
            // DSR / DA / XTVERSION queries (must be suppressed when suppressReplies=true)
            "\u001B[6n\u001B[c\u001B[>c\u001B[>q\u001B]10;?\u0007\u001B]11;?\u001B\\"
                .encodeToByteArray(),
            // Adversarial OSC 8 hyperlinks (huge URI, javascript:, unterminated, control chars)
            ("\u001B]8;;javascript:alert(1)\u0007link\u001B]8;;\u0007" +
                    "\u001B]8;;https://example.com/" +
                    "a".repeat(12_000) +
                    "\u001B\\huge\u001B]8;;\u001B\\")
                .encodeToByteArray(),
            // DCS / APC / PM / SOS + unterminated ESC sequences
            "\u001BP+q544e\u001B\\\u001B_Ga=T,f=32;AAAA\u001B\\\u001B^pm\u001B\\\u001BXsos\u001B\\"
                .encodeToByteArray(),
            // Alternate screen thrash + bracketed paste toggles + DECCKM
            "\u001B[?1049h\u001B[?2004h\u001B[?1hALT\u001B[?1049l\u001B[?2004l\u001B[?1l"
                .encodeToByteArray(),
            // Invalid UTF-8: overlong encodings, UTF-8 surrogates (ED A0 80), truncated sequences,
            // 0xFE/0xFF, C1 8-bit controls (0x9B CSI, 0x9D OSC)
            byteArrayOf(
                0xC0.toByte(),
                0xAF.toByte(),
                0xE0.toByte(),
                0x80.toByte(),
                0xAF.toByte(),
                0xED.toByte(),
                0xA0.toByte(),
                0x80.toByte(),
                0xED.toByte(),
                0xBF.toByte(),
                0xBF.toByte(),
                0xF4.toByte(),
                0x90.toByte(),
                0x80.toByte(),
                0x80.toByte(),
                0xFE.toByte(),
                0xFF.toByte(),
                0x9B.toByte(),
                '3'.code.toByte(),
                '1'.code.toByte(),
                'm'.code.toByte(),
                0x9D.toByte(),
                '2'.code.toByte(),
                ';'.code.toByte(),
                'T'.code.toByte(),
                0x9C.toByte(),
            ),
            // Emoji ZWJ + combining diacritics + CJK wide characters at column edges
            ("A" + "\u0301".repeat(80) + "👨‍👩‍👧‍👦".repeat(12) + "漢字テスト".repeat(20) + "\r\n")
                .encodeToByteArray(),
        )

    private fun generateVtSequence(rng: PbtRng): List<VtStep> {
        val count = rng.nextInt(6, 26)
        return List(count) {
            rng.weighted(
                listOf(
                    45 to { VtStep.Write(generateVtPayload(rng), rng.nextBoolean()) },
                    14 to
                        {
                            val validResize = rng.chance(3, 4)
                            val c =
                                if (validResize) rng.nextInt(2, 120)
                                else rng.pick(listOf(-1, 0, 70_000))
                            val r =
                                if (validResize) rng.nextInt(1, 40)
                                else rng.pick(listOf(-1, 0, 70_000))
                            VtStep.Resize(c, r)
                        },
                    8 to { VtStep.Scroll(rng.nextInt(3), rng.nextInt(-50, 51)) },
                    8 to
                        {
                            VtStep.Select(
                                mode = rng.nextInt(6),
                                c1 = rng.nextInt(-5, 130),
                                r1 = rng.nextInt(-5, 50),
                                c2 = rng.nextInt(-5, 130),
                                r2 = rng.nextInt(-5, 50),
                            )
                        },
                    6 to { VtStep.QueryPoint(rng.nextInt(-3, 130), rng.nextInt(-3, 50)) },
                    5 to
                        {
                            VtStep.EncodeKey(
                                key =
                                    rng.pick(
                                        listOf(
                                            GhosttyKey.A,
                                            GhosttyKey.ARROW_UP,
                                            GhosttyKey.ENTER,
                                            GhosttyKey.ESCAPE,
                                            -1,
                                            9999,
                                        ),
                                    ),
                                mods = rng.nextInt(0, GhosttyMods.SUPER * 2),
                                action =
                                    rng.pick(
                                        listOf(
                                            GhosttyKeyAction.PRESS,
                                            GhosttyKeyAction.RELEASE,
                                            GhosttyKeyAction.REPEAT,
                                        ),
                                    ),
                                utf8 = if (rng.nextBoolean()) rng.nextAsciiWord(1, 4) else null,
                            )
                        },
                    5 to
                        {
                            val text =
                                rng.pick(
                                    listOf(
                                        "hello",
                                        "echo hi\nrm -rf /",
                                        "a\u001B[201~injected",
                                        "漢字",
                                        "",
                                    ),
                                )
                            VtStep.EncodePaste(text, rng.nextBoolean())
                        },
                    4 to { VtStep.CorruptSnapshot(generateCorruptBytes(rng)) },
                    3 to { VtStep.SnapshotRoundTrip },
                    2 to { VtStep.Reset },
                ),
            )
        }
    }

    private fun generateVtPayload(rng: PbtRng): ByteArray {
        val parts = rng.nextInt(1, 8)
        val out = ArrayList<Byte>(256)
        repeat(parts) {
            val chunk: ByteArray =
                when (rng.nextInt(10)) {
                    0 ->
                        "\u001B[${rng.nextInt(0, 999_999)}${rng.pick(CSI_FINALS)}"
                            .encodeToByteArray()
                    1 ->
                        "\u001B[?${rng.pick(listOf(1, 25, 1000, 1049, 2004))}${if (rng.nextBoolean()) "h" else "l"}"
                            .encodeToByteArray()
                    2 ->
                        "\u001B[38;2;${rng.nextInt(0, 300)};${rng.nextInt(0, 300)};${rng.nextInt(0, 300)}m${rng.nextAsciiWord()}\u001B[0m"
                            .encodeToByteArray()
                    3 ->
                        "\u001B]${rng.pick(listOf("0", "2", "8;;https://example.com/${rng.nextAsciiWord()}", "8;;javascript:alert(1)", "52;c;YQ=="))};${rng.nextAsciiWord()}\u0007"
                            .encodeToByteArray()
                    4 -> "\u001B[6n\u001B[c".encodeToByteArray()
                    5 -> "\u001BP${rng.nextAsciiWord()}\u001B\\".encodeToByteArray()
                    6 ->
                        "https://${rng.nextAsciiWord()}.example.com/${rng.nextAsciiWord()} \r\n"
                            .encodeToByteArray()
                    7 -> ("漢字" + "\u0301".repeat(rng.nextInt(1, 16)) + "🚀\r\n").encodeToByteArray()
                    8 -> ByteArray(rng.nextInt(1, 32)) { rng.nextInt(0, 256).toByte() }
                    else -> "${rng.nextAsciiWord(1, 16)}\r\n".encodeToByteArray()
                }
            for (b in chunk) out.add(b)
        }
        return out.toByteArray()
    }

    private fun generateCorruptBytes(rng: PbtRng): ByteArray {
        val len = rng.nextInt(0, 128)
        return ByteArray(len) { rng.nextInt(0, 256).toByte() }
    }

    private fun generateBlockedArtifactCase(rng: PbtRng): Pair<String, String> {
        val daemonHost =
            rng.pick(
                listOf(
                    "100.64.12.34",
                    "my-vm.example.com",
                    "HTTPS://My-VM.Example.COM:7501/",
                    "HTTP://daemon.internal.org:7501",
                    "peer.tail1234.ts.net",
                    "[fd7a:115c:a1e0::1]",
                ),
            )
        val url =
            when (rng.nextInt(10)) {
                // Direct daemon host hits (with case, port, trailing dot)
                0 -> {
                    val base =
                        ArtifactWebViewPolicy.normalizeHost(daemonHost) ?: "my-vm.example.com"
                    val hostPart =
                        if (':' in base) "[$base]"
                        else if (rng.nextBoolean()) "${base.uppercase(Locale.US)}." else base
                    "https://$hostPart:${rng.pick(listOf(443, 7501))}/api/tabs"
                }
                // Dangerous non-HTTPS schemes
                1 -> {
                    val scheme =
                        rng.pick(
                            listOf(
                                "http",
                                "HTTP",
                                "file",
                                "FILE",
                                "content",
                                "javascript",
                                "JAVASCRIPT",
                                "vbscript",
                                "intent",
                                "agentsterm",
                                "ftp",
                                "ws",
                                "wss",
                                "chrome",
                            ),
                        )
                    "$scheme://example.com/resource"
                }
                // Private & reserved IPv4 ranges
                2 -> {
                    val ip =
                        when (rng.nextInt(7)) {
                            0 -> "0.${rng.nextInt(256)}.${rng.nextInt(256)}.${rng.nextInt(256)}"
                            1 -> "10.${rng.nextInt(256)}.${rng.nextInt(256)}.${rng.nextInt(256)}"
                            2 ->
                                "100.${rng.nextInt(64, 128)}.${rng.nextInt(256)}.${rng.nextInt(256)}"
                            3 -> "127.${rng.nextInt(256)}.${rng.nextInt(256)}.${rng.nextInt(256)}"
                            4 -> "169.254.${rng.nextInt(256)}.${rng.nextInt(256)}"
                            5 ->
                                "172.${rng.nextInt(16, 32)}.${rng.nextInt(256)}.${rng.nextInt(256)}"
                            else -> "192.168.${rng.nextInt(256)}.${rng.nextInt(256)}"
                        }
                    "https://$ip/api/tabs"
                }
                // Non-canonical IPv4 encodings (decimal int, hex, octal, shorthand)
                3 ->
                    "https://" +
                        rng.pick(
                            listOf(
                                "2130706433",
                                "0x7f000001",
                                "0X7F.0.0.1",
                                "0177.0.0.1",
                                "0177.0000.0000.0001",
                                "127.1",
                                "10.1",
                                "100.64.1",
                                "192.168.1",
                                "0x64.0x40.0.1",
                            ),
                        ) +
                        "/secret"
                // Localhost, .local, .ts.net with case & trailing dot tricks
                4 ->
                    "https://" +
                        rng.pick(
                            listOf(
                                "localhost",
                                "LOCALHOST.",
                                "api.localhost",
                                "vm.tail1234.ts.net",
                                "VM.TAIL1234.TS.NET..",
                                "printer.local",
                                "dev.LOCAL.",
                            ),
                        ) +
                        "/api"
                // IPv6 loopback, link-local, ULA, IPv4-mapped/compat/SIIT/NAT64, multicast
                5 ->
                    "https://[" +
                        rng.pick(
                            listOf(
                                "::1",
                                "0:0:0:0:0:0:0:1",
                                "::",
                                "fe80::1",
                                "fe80::1%25eth0",
                                "fc00::1",
                                "fd7a:115c:a1e0::1",
                                "::ffff:127.0.0.1",
                                "::ffff:7f00:1",
                                "::ffff:100.64.1.2",
                                "::127.0.0.1",
                                "::ffff:0:127.0.0.1",
                                "64:ff9b::127.0.0.1",
                                "ff02::1",
                            ),
                        ) +
                        "]/api"
                // Userinfo / backslash / authority confusion
                6 ->
                    rng.pick(
                        listOf(
                            "https://cdn.jsdelivr.net@127.0.0.1/api",
                            "https://example.com@localhost/api",
                            "https://example.com@100.64.0.1/api",
                            "https://example.com\\@127.0.0.1/api",
                            "https://127.0.0.1\\@example.com/api",
                            "https:///no-host",
                            "https://",
                            "",
                            "   ",
                        ),
                    )
                // Unsafe blob: targeting daemon/loopback/cleartext origins
                7 ->
                    rng.pick(
                        listOf(
                            "blob:http://127.0.0.1:7501/1234-5678",
                            "blob:https://100.64.12.34/1234-5678",
                            "blob:https://localhost/uuid",
                            "blob:file:///etc/passwd",
                            "blob:javascript:alert(1)",
                        ),
                    )
                // Multicast & reserved >= 224.0.0.0 IPv4
                8 ->
                    "https://${rng.nextInt(224, 256)}.${rng.nextInt(256)}.${rng.nextInt(256)}.${rng.nextInt(256)}/"
                // about: variants other than blank/srcdoc
                else ->
                    rng.pick(
                        listOf(
                            "about:settings",
                            "about:config",
                            "about:chrome",
                            "file:///etc/passwd",
                        ),
                    )
            }
        return daemonHost to url
    }

    private fun generateFuzzedPolicyCase(rng: PbtRng): Pair<String?, String> {
        if (rng.chance(1, 2)) return generateBlockedArtifactCase(rng)
        val daemonHost = if (rng.nextBoolean()) "my-vm.example.com" else null
        val url =
            when (rng.nextInt(5)) {
                0 -> "https://cdn.jsdelivr.net/npm/${rng.nextAsciiWord()}.js"
                1 -> "https://gist.github.com/${rng.nextAsciiWord()}/${rng.nextAsciiWord()}"
                2 -> "blob:null/${rng.nextAsciiWord()}"
                3 -> "data:image/png;base64,iVBORw0KGgo="
                else -> generateArbitraryString(rng, maxLen = 80)
            }
        return daemonHost to url
    }

    private fun generateArbitraryString(rng: PbtRng, maxLen: Int): String {
        val len = rng.nextInt(0, maxLen + 1)
        val pool = "abcXYZ019abcdefABCDEF-._/\\:?!@#%&*()[]{}~ \t\n\r\u0000"
        return buildString(len) {
            repeat(len) { append(pool[rng.nextInt(pool.length)]) }
        }
    }

    private companion object {
        val SAFE_EXPORT_FILENAME = Regex("^[a-z0-9][a-z0-9-]*\\.html$")
        val CSI_FINALS =
            listOf("A", "B", "C", "D", "H", "J", "K", "L", "M", "P", "@", "b", "m", "n")
    }
}
