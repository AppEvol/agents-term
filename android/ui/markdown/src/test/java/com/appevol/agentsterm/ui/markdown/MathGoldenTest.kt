package com.appevol.agentsterm.ui.markdown

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import com.appevol.agentsterm.testing.RepoTestInput
import com.appevol.agentsterm.testing.TestIo
import com.appevol.agentsterm.ui.markdown.MarkdownGoldenTest.Viewport
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Focused golden image suite covering display and inline TeX math constructs across light/dark
 * themes, narrow viewports, and enlarged system font scales.
 *
 * Re-record on Linux after an intentional rendering change:
 *
 *     gradle :ui-markdown:testDebugUnitTest --tests '*MathGoldenTest*' -Pgoldens=record
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class MathGoldenTest(private val sample: String, private val viewport: Viewport) {
    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun matchesGolden() {
        RuntimeEnvironment.setQualifiers(
            "w${viewport.widthDp}dp-h${WINDOW_HEIGHT_DP}dp-${viewport.dpi}dpi",
        )
        RuntimeEnvironment.setFontScale(viewport.fontScale)
        val markdown =
            checkNotNull(javaClass.getResource("/markdown-samples/$sample.md")) {
                    "no sample $sample"
                }
                .readText()

        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    AgentsTermTheme(theme = viewport.theme) {
                        Box(
                            Modifier.testTag(ROOT_TAG)
                                .fillMaxWidth()
                                .background(MaterialTheme.colorScheme.background)
                                .padding(16.dp),
                        ) {
                            MarkdownText(markdown = markdown)
                        }
                    }
                }
            }
            compose
                .onNodeWithTag(ROOT_TAG)
                .captureRoboImage(
                    TestIo.repoFile(
                        RepoTestInput.UI_MARKDOWN_SNAPSHOTS,
                        "markdown/${sample}__${viewport.name.lowercase()}.png",
                    ),
                )
        }
    }

    companion object {
        private const val ROOT_TAG = "math-golden-root"
        private const val WINDOW_HEIGHT_DP = 3000

        private val samples =
            listOf(
                "math_boxed_aligned",
                "math_fractions_roots",
                "math_calculus_series",
                "math_matrices_cases",
                "math_annotations_accents",
                "math_limits_matrices",
                "math_issue_525",
                "math_edge_cases",
                "math_stress_inline_display",
                "math_stress_environments",
                "math_stress_contexts",
                "math_scripts_primes_roots",
            )

        private val viewports =
            listOf(
                Viewport.PIXEL_412,
                Viewport.PIXEL_412_LIGHT,
                Viewport.COMPACT_320,
                Viewport.PIXEL_412_LARGE_FONT,
            )

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0} on {1}")
        fun parameters(): List<Array<Any>> = samples.flatMap { sample ->
            viewports.map { viewport -> arrayOf(sample, viewport) }
        }
    }
}
