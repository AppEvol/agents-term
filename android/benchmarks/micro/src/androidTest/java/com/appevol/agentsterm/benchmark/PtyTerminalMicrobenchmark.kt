package com.appevol.agentsterm.benchmark

import androidx.benchmark.ExperimentalBenchmarkConfigApi
import androidx.benchmark.MicrobenchmarkConfig
import androidx.benchmark.junit4.BenchmarkRule
import androidx.benchmark.junit4.measureRepeated
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.appevol.agentsterm.terminal.model.GhosttyCellWide
import com.appevol.agentsterm.terminal.model.GhosttyCursorStyle
import com.appevol.agentsterm.terminal.model.GhosttyStyleFlags
import com.appevol.agentsterm.terminal.model.TerminalFrame
import com.appevol.agentsterm.terminal.model.TerminalFrameDecoder
import com.appevol.agentsterm.terminal.model.TerminalLinkDetector
import java.io.ByteArrayOutputStream
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalBenchmarkConfigApi::class)
@RunWith(AndroidJUnit4::class)
class PtyTerminalMicrobenchmark {

    @get:Rule
    val benchmarkRule = BenchmarkRule(config = MicrobenchmarkConfig(traceAppTagEnabled = true))

    @Test
    fun decodeFrameFull100x40() {
        val decoder = TerminalFrameDecoder(initialCols = COLS, initialRows = ROWS)
        val raw = FULL_DIRTY_PAYLOAD
        benchmarkRule.measureRepeated {
            decoder.decode(raw)
        }
    }

    @Test
    fun decodeFramePartial5Rows100x40() {
        val decoder = TerminalFrameDecoder(initialCols = COLS, initialRows = ROWS)
        decoder.decode(FULL_DIRTY_PAYLOAD)
        val partialRaw = PARTIAL_5_ROW_PAYLOAD
        benchmarkRule.measureRepeated {
            decoder.decode(partialRaw)
        }
    }

    @Test
    fun detectLinksUrlFree100x40() {
        val frame = URL_FREE_FRAME
        benchmarkRule.measureRepeated {
            TerminalLinkDetector.detectLinks(frame)
        }
    }

    @Test
    fun detectLinksWithWrappedUrls100x40() {
        val frame = WITH_URLS_FRAME
        benchmarkRule.measureRepeated {
            TerminalLinkDetector.detectLinks(frame)
        }
    }

    @Test
    fun frameToPlainText100x40() {
        val frame = URL_FREE_FRAME
        benchmarkRule.measureRepeated {
            frame.toPlainText()
        }
    }

    private companion object {
        const val COLS = 100
        const val ROWS = 40
        const val DIRTY_PARTIAL = 1
        const val DIRTY_FULL = 2
        const val DEFAULT_FG = 0xFFE6EDF3.toInt()
        const val DEFAULT_BG = 0xFF0D1117.toInt()
        const val CURSOR_ARGB = 0xFF58A6FF.toInt()

        val FULL_DIRTY_PAYLOAD: ByteArray =
            encodeSyntheticFrame(
                dirty = DIRTY_FULL,
                rowsToEmit = (0 until ROWS).map { r -> r to buildLogLine(r) },
            )

        val PARTIAL_5_ROW_PAYLOAD: ByteArray =
            encodeSyntheticFrame(
                dirty = DIRTY_PARTIAL,
                rowsToEmit = (35 until ROWS).map { r -> r to buildLogLine(r + 100) },
            )

        val URL_FREE_FRAME: TerminalFrame =
            TerminalFrameDecoder(initialCols = COLS, initialRows = ROWS).decode(FULL_DIRTY_PAYLOAD)

        val WITH_URLS_FRAME: TerminalFrame =
            TerminalFrameDecoder(initialCols = COLS, initialRows = ROWS)
                .decode(encodeFrameWithWrappedUrls())

        private fun buildLogLine(rowIdx: Int): RowSpec =
            RowSpec(
                text =
                    "[row %02d/40] Compiling module_$rowIdx (src/worker_$rowIdx.rs:${rowIdx * 17}:9) ${12 + (rowIdx % 9)}ms ok"
                        .format(rowIdx % 40)
                        .take(COLS),
            )

        private fun encodeFrameWithWrappedUrls(): ByteArray {
            val rows =
                (0 until ROWS).map { r ->
                    when (r) {
                        10 ->
                            RowSpec(
                                text =
                                    "trace: https://ui.perfetto.dev/#!/?url=https://example.com/builds/run-123456/pty-frame-10-very-long-"
                                        .take(COLS),
                                isWrapped = true,
                            )
                        11 ->
                            RowSpec(
                                text = "wrapped-continuation-path/profile.pftrace done",
                                isWrapContinuation = true,
                            )
                        26 ->
                            RowSpec(
                                text =
                                    "docs: https://appevol.github.io/agents-term/benchmarks/run-987654/pty-high-throughput-details.html"
                                        .take(COLS),
                                isWrapped = true,
                            )
                        27 ->
                            RowSpec(
                                text = "?compare=main&metric=frameDurationCpuMs ok",
                                isWrapContinuation = true,
                            )
                        else -> buildLogLine(r)
                    }
                }
            return encodeSyntheticFrame(
                dirty = DIRTY_FULL,
                rowsToEmit = rows.mapIndexed { idx, spec -> idx to spec },
            )
        }

        private class RowSpec(
            val text: String,
            val isWrapped: Boolean = false,
            val isWrapContinuation: Boolean = false,
        )

        private fun encodeSyntheticFrame(
            dirty: Int,
            rowsToEmit: List<Pair<Int, RowSpec>>,
        ): ByteArray {
            val out = ByteArrayOutputStream(rowsToEmit.size * COLS * 14 + 64)
            out.writeU16(COLS)
            out.writeU16(ROWS)
            out.write(dirty)
            out.writeI32(DEFAULT_FG)
            out.writeI32(DEFAULT_BG)
            out.writeI32(CURSOR_ARGB)
            out.write(0x03) // visible + inViewport
            out.write(GhosttyCursorStyle.BLOCK)
            out.writeU16(0)
            out.writeU16(ROWS - 1)
            out.writeI32(ROWS + 200)
            out.writeI32(200)
            out.writeI32(ROWS)
            out.write(0) // no selection
            out.writeU16(rowsToEmit.size)

            for ((rowY, spec) in rowsToEmit) {
                val flags =
                    (if (spec.isWrapped) 0x01 else 0) or (if (spec.isWrapContinuation) 0x02 else 0)
                out.writeU16(rowY)
                out.write(flags)
                out.writeU16(COLS)
                for (c in 0 until COLS) {
                    val ch = if (c < spec.text.length) spec.text[c] else '\u0000'
                    val fg = if (c < 10) 0xFF3FB950.toInt() else DEFAULT_FG
                    val style = if (c < 10) GhosttyStyleFlags.BOLD else 0
                    out.writeI32(fg)
                    out.writeI32(0)
                    out.writeU16(style)
                    out.write(GhosttyCellWide.NARROW)
                    if (ch == '\u0000') {
                        out.write(0)
                    } else {
                        out.write(1)
                        out.write(ch.code)
                    }
                }
            }
            return out.toByteArray()
        }

        private fun ByteArrayOutputStream.writeU16(v: Int) {
            write((v ushr 8) and 0xFF)
            write(v and 0xFF)
        }

        private fun ByteArrayOutputStream.writeI32(v: Int) {
            write((v ushr 24) and 0xFF)
            write((v ushr 16) and 0xFF)
            write((v ushr 8) and 0xFF)
            write(v and 0xFF)
        }
    }
}
