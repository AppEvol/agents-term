package com.appevol.agentsterm.ui.theme

import com.appevol.agentsterm.testing.TestIo
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM architecture guard enforcing that theme internals stay encapsulated inside `ui/theme/`.
 *
 * Complements detekt's `ForbiddenImport` rule (which blocks importing internal theme symbols
 * without type resolution) by catching in-module usages that do not require an extra import, such
 * as `AppTheme.chrome.*`, `AppTheme.spec.*`, fully-qualified palette names, or branching directly
 * on `AppThemeId` enum constants outside `ui/settings/ThemePicker.kt`.
 */
class ThemeEncapsulationTest {

    private data class Rule(
        val name: String,
        val regex: Regex,
        val allowedPaths: Set<String> = emptySet(),
    )

    private val rules =
        listOf(
            Rule(
                name = "AppTheme internal member (use semantic AppTheme.* tokens instead)",
                regex = Regex("""\bAppTheme\.(chrome|spec|inks)\b"""),
            ),
            Rule(
                name = "Legacy theme-family flag (use semantic primitives in ui/theme/)",
                regex = Regex("""\b(isRetroControls|isInkedControls|isGlassPanels)\b"""),
            ),
            Rule(
                name = "Color.solid() helper (use AppTheme.surfaces.floatingContainer)",
                regex = Regex("""\.solid\(\)"""),
            ),
            Rule(
                name = "Theme strategy or ink type (dispatch belongs inside ui/theme/)",
                regex =
                    Regex(
                        """\b(PanelStyle|PrimaryActionStyle|PanelInks|PanelFrame)\b|\bBackdrop\.""",
                    ),
            ),
            Rule(
                name = "Theme FontStyle branch (use AppTheme.markdownFonts)",
                regex = Regex("""\bFontStyle\.(BRAND|SYSTEM|MONO|COMIC|SERIF)\b"""),
            ),
            Rule(
                name = "Fully-qualified ui.theme internal symbol",
                regex =
                    Regex(
                        """\bcom\.appevol\.agentsterm\.ui\.theme\.(Retro|Comic|Brass|Steam|Hacking90s|Cyberpunk|Cyber|Christmas|GardenTea|Vacation|FeverMuseum|Paris|HalftoneJellyfish|HalftoneTrim|Halftone|Midnight|Daylight|Dark|Light|AgentsTerm(Blue|Purple|Amber|Emerald|Red|IdleSlate|Typography)|SkyTrim|GarlandTrim|BotanicalTrim|Botanical|VacationTrim|FeverMuseumTrim|ParisTrim|Gearwork|Paper|Snowfall|BandedGradient|DisplayFont|BodyFont|MonoTextFont|appTypography|AppThemeSpec|appThemeSpec|ChromeStyle|BarStyle|inkPanel|inkBorder|porcelainFrame|vacationFrame|vacationBackdrop|vacationBar|vacationHeaderBand|vacationDoublePillRim|VacationNotchedShape|feverMuseumFrame|feverMuseumBackdrop|feverMuseumBar|feverMuseumHeaderBand|feverMuseumDoublePillRim|feverMuseumBrassPlaque|FeverMuseumNotchedShape|FeverMuseumSwitch|FeverMuseumRadioIndicator|parisFrame|parisBackdrop|parisBar|parisHeaderBand|parisDoublePillRim|ParisNotchedShape|gildedSnowFrame|cyberpunkHudFrame|cyberpunkBar|cyberpunkBackdrop|halftoneJellyfishBackdrop|halftoneBar|halftoneCardFrame|panelEdges|halftoneEnds|popStrokes|retroTab|heroSky|HeroBanner|MascotRobot|CodeRain|ChristmasHeroScene|GardenTeaHeroScene|VacationHeroScene|FeverMuseumHeroScene|ParisHeroScene|CyberpunkHeroScene|HalftoneJellyfishHeroScene|barBackground)""",
                    ),
            ),
            Rule(
                name =
                    "Direct AppThemeId enum reference (allowed only in ui/settings/ThemePicker.kt)",
                regex =
                    Regex(
                        """\bAppThemeId\.(RETRO_DESKTOP|MIDNIGHT|DAYLIGHT|HACKING_90S|COMIC|STEAMPUNK|CYBERPUNK|CHRISTMAS|GARDEN_TEA|VACATION|FEVER_MUSEUM|PARIS|HALFTONE_JELLYFISH_DARK|HALFTONE_JELLYFISH_LIGHT|SYSTEM)\b""",
                    ),
                allowedPaths = setOf("ui/settings/ThemePicker.kt"),
            ),
        )

    @Test
    fun featureSourcesDoNotReachIntoThemeInternals() {
        val roots = resolveMainSourceRoots()
        val kotlinFiles =
            roots
                .flatMap { root ->
                    root
                        .walkTopDown()
                        .filter { it.isFile && it.extension == "kt" }
                        .map { file -> file to file.relativeTo(root).invariantSeparatorsPath }
                        .filterNot { (_, relativePath) -> relativePath.startsWith("ui/theme/") }
                        .toList()
                }
                .sortedBy { (_, relativePath) -> relativePath }

        assertTrue(
            "Expected to scan feature Kotlin sources under ${roots.joinToString { it.absolutePath }}, found none",
            kotlinFiles.isNotEmpty(),
        )

        val violations = kotlinFiles.flatMap { (file, relativePath) ->
            findViolations(relativePath, file.readText())
        }

        assertTrue(
            "Found ${violations.size} theme encapsulation violation(s) outside ui/theme/:\n" +
                violations.joinToString("\n"),
            violations.isEmpty(),
        )
    }

    @Test
    fun checkerFlagsEachForbiddenPatternAndIgnoresComments() {
        val syntheticViolations =
            listOf(
                "ui/chat/Fake.kt" to "val panels = AppTheme.chrome.panels",
                "ui/chat/Fake.kt" to "val fonts = AppTheme.spec.fonts",
                "ui/chat/Fake.kt" to "val ink = AppTheme.inks.ink",
                "ui/chat/Fake.kt" to "if (isRetroControls) Unit",
                "ui/chat/Fake.kt" to "if (isInkedControls) Unit",
                "ui/chat/Fake.kt" to "if (isGlassPanels) Unit",
                "ui/chat/Fake.kt" to "val color = surface.solid()",
                "ui/chat/Fake.kt" to "val style: PanelStyle = error(\"x\")",
                "ui/chat/Fake.kt" to "val backdrop = Backdrop.Plain",
                "ui/chat/Fake.kt" to "if (f == FontStyle.MONO) Unit",
                "ui/chat/Fake.kt" to "val c = com.appevol.agentsterm.ui.theme.RetroBeige",
                "ui/chat/Fake.kt" to
                    "val j = com.appevol.agentsterm.ui.theme.HalftoneJellyfishDarkBg",
                "ui/chat/Fake.kt" to "val comic = theme == AppThemeId.COMIC",
                "ui/chat/Fake.kt" to "val jelly = theme == AppThemeId.HALFTONE_JELLYFISH_DARK",
                "ui/chat/Fake.kt" to "val url = \"https://example.com\" + AppTheme.chrome",
            )
        for ((path, line) in syntheticViolations) {
            val found = findViolations(path, line)
            assertTrue("Expected violation for `$line` in $path", found.isNotEmpty())
        }

        val allowed =
            """
            // AppTheme.chrome.panels and isRetroControls in a line comment
            /* Multi-line /* nested AppTheme.spec */ comment with isGlassPanels and .solid() */
            val quote = '"'
            val ok = AppTheme.surfaces.floatingContainer
            val pickerChoice = AppThemeId.COMIC
            """
                .trimIndent()
        assertEquals(
            emptyList<String>(),
            findViolations("ui/settings/ThemePicker.kt", allowed),
        )
    }

    private fun resolveMainSourceRoots(): List<File> = TestIo.themeEncapsulationMainSourceRoots()

    private fun findViolations(relativePath: String, source: String): List<String> {
        val stripped = stripComments(source)
        val rawLines = source.lines()
        val strippedLines = stripped.lines()
        val findings = mutableListOf<String>()
        for (index in strippedLines.indices) {
            val codeLine = strippedLines[index]
            if (codeLine.isBlank()) continue
            val rawLine = rawLines.getOrElse(index) { codeLine }.trim()
            for (rule in rules) {
                if (relativePath in rule.allowedPaths) continue
                if (rule.regex.containsMatchIn(codeLine)) {
                    findings += "$relativePath:${index + 1}: ${rule.name} — $rawLine"
                }
            }
        }
        return findings
    }

    private fun stripComments(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        while (i < source.length) {
            i =
                when {
                    source.startsWith("\"\"\"", i) -> copyTripleQuoted(source, i, out)
                    source[i] == '"' -> copyQuoted(source, i, out)
                    source[i] == '\'' -> copyCharLiteral(source, i, out)
                    source.startsWith("//", i) -> skipLineComment(source, i)
                    source.startsWith("/*", i) -> skipBlockComment(source, i, out)
                    else -> {
                        out.append(source[i])
                        i + 1
                    }
                }
        }
        return out.toString()
    }

    private fun copyTripleQuoted(source: String, start: Int, out: StringBuilder): Int {
        out.append("\"\"\"")
        var i = start + 3
        while (i < source.length) {
            if (source.startsWith("\"\"\"", i)) {
                while (i < source.length && source[i] == '"') {
                    out.append(source[i])
                    i++
                }
                return i
            }
            out.append(source[i])
            i++
        }
        return i
    }

    private fun copyQuoted(source: String, start: Int, out: StringBuilder): Int {
        out.append('"')
        var i = start + 1
        while (i < source.length) {
            val c = source[i]
            out.append(c)
            i++
            if (c == '\\' && i < source.length) {
                out.append(source[i])
                i++
            } else if (c == '"') {
                return i
            }
        }
        return i
    }

    private fun copyCharLiteral(source: String, start: Int, out: StringBuilder): Int {
        out.append('\'')
        var i = start + 1
        while (i < source.length) {
            val c = source[i]
            out.append(c)
            i++
            if (c == '\\' && i < source.length) {
                out.append(source[i])
                i++
            } else if (c == '\'' || c == '\n') {
                return i
            }
        }
        return i
    }

    private fun skipLineComment(source: String, start: Int): Int {
        var i = start + 2
        while (i < source.length && source[i] != '\n') {
            i++
        }
        return i
    }

    private fun skipBlockComment(source: String, start: Int, out: StringBuilder): Int {
        var i = start + 2
        var depth = 1
        while (i < source.length && depth > 0) {
            when {
                source.startsWith("/*", i) -> {
                    depth++
                    i += 2
                }
                source.startsWith("*/", i) -> {
                    depth--
                    i += 2
                }
                source[i] == '\n' -> {
                    out.append('\n')
                    i++
                }
                else -> i++
            }
        }
        out.append(' ')
        return i
    }
}
