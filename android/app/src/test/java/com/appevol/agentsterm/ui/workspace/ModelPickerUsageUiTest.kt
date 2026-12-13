package com.appevol.agentsterm.ui.workspace

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.AgentModelOption
import com.appevol.agentsterm.data.AgentUsageItem
import com.appevol.agentsterm.data.AgentUsageResponse
import com.appevol.agentsterm.data.AgentUsageUiState
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h915dp")
class ModelPickerUsageUiTest {

    @get:Rule val composeRule = createComposeRule()

    private val sampleModels =
        listOf(
            AgentModelOption("gemini-4-neon-high", "Gemini 4 Neon (High)"),
            AgentModelOption("claude-opus-5-5-high", "Claude Opus 5.5 (High)"),
        )

    private fun sampleUsageResponse(nowMs: Long) =
        AgentUsageResponse(
            agent = AgentKind.Agy,
            fetchedAt = nowMs,
            plan = "pro",
            items =
                listOf(
                    AgentUsageItem(
                        id = "gemini-3-flash",
                        label = "Gemini Models",
                        remainingPercent = 76.0,
                        usedPercent = 24.0,
                        resetsAtMs = nowMs + (2L * 3_600_000L) + (35L * 60_000L),
                        modelPrefixes = listOf("gemini-"),
                    ),
                    AgentUsageItem(
                        id = "claude-opus-5-5-high",
                        label = "Claude Opus 5.5",
                        remainingPercent = 100.0,
                        usedPercent = 0.0,
                        resetsAtMs = nowMs + (5L * 3_600_000L),
                        modelIds = listOf("claude-opus-5-5-high"),
                    ),
                ),
        )

    @Test
    fun throughputAppearsOnTheMatchingModelWithoutCheckingQuota() {
        var rates by mutableStateOf(emptyMap<String, String>())
        composeRule.setContent {
            AgentsTermTheme {
                ModelPickerSheetContent(
                    agentLabel = "Antigravity",
                    currentModel = null,
                    defaultModel = null,
                    models = sampleModels,
                    isRefreshing = false,
                    throughput = rates,
                    onRefresh = {},
                    onSelectModel = {},
                )
            }
        }
        composeRule.runOnIdle { rates = mapOf(sampleModels.first().id to "24.5 tokens/s") }
        composeRule
            .onNodeWithTag("model_option_${sampleModels.first().id}")
            .assertTextContains("24.5 tokens/s")
        composeRule.runOnIdle { rates = emptyMap() }
        composeRule.onNodeWithText("24.5 tokens/s").assertDoesNotExist()
    }

    @Test
    fun clickingUsageButtonGeneratesUsageLeftAndResetTime() {
        val nowMs = 1_700_000_000_000L
        var checkClicks = 0
        var usageState by mutableStateOf(AgentUsageUiState())

        composeRule.setContent {
            AgentsTermTheme {
                ModelPickerSheetContent(
                    agentLabel = "Antigravity",
                    currentModel = "gemini-4-neon-high",
                    defaultModel = "gemini-4-neon-high",
                    models = sampleModels,
                    isRefreshing = false,
                    usageState = usageState,
                    onCheckUsage = {
                        checkClicks += 1
                        usageState = AgentUsageUiState(response = sampleUsageResponse(nowMs))
                    },
                    onRefresh = {},
                    onSelectModel = {},
                    nowMs = nowMs,
                )
            }
        }

        assertEquals(
            0,
            composeRule.onAllNodesWithTag("model_picker_usage_panel").fetchSemanticsNodes().size,
        )

        composeRule.onNodeWithTag("model_picker_usage_button").assertIsDisplayed().performClick()
        assertEquals(1, checkClicks)

        composeRule.onNodeWithTag("model_picker_usage_panel").assertIsDisplayed()
        composeRule.onNodeWithText("PRO").assertIsDisplayed()
        composeRule.onNodeWithText("Gemini Models").assertIsDisplayed()
        composeRule.onNodeWithText("76% left").assertIsDisplayed()
        composeRule.onNodeWithText("Resets in 2h 35m").assertIsDisplayed()
        composeRule.onNodeWithText("Claude Opus 5.5").assertIsDisplayed()
        composeRule.onNodeWithText("100% left").assertIsDisplayed()
        composeRule.onNodeWithText("Resets in 5h").assertIsDisplayed()
        composeRule.onNodeWithText("100% left · Resets in 5h").assertIsDisplayed()
    }

    @Test
    fun usageErrorIsDisplayedInPanel() {
        composeRule.setContent {
            AgentsTermTheme {
                ModelPickerSheetContent(
                    agentLabel = "Claude",
                    currentModel = null,
                    defaultModel = "opus",
                    models = listOf(AgentModelOption("opus", "Opus")),
                    isRefreshing = false,
                    usageState = AgentUsageUiState(error = "Claude OAuth token expired"),
                    onCheckUsage = {},
                    onRefresh = {},
                    onSelectModel = {},
                )
            }
        }

        composeRule.onNodeWithTag("model_picker_usage_panel").assertIsDisplayed()
        composeRule.onNodeWithTag("model_picker_usage_error").assertIsDisplayed()
        composeRule.onNodeWithText("Claude OAuth token expired").assertIsDisplayed()
    }

    @Test
    fun searchInputShowsClearButtonWhenNonEmptyAndResetsFilter() {
        val largeCatalog =
            (1..7).map { idx ->
                AgentModelOption(id = "model-$idx", name = "Model $idx")
            }

        composeRule.setContent {
            AgentsTermTheme {
                ModelPickerSheetContent(
                    agentLabel = "Antigravity",
                    currentModel = null,
                    defaultModel = "model-1",
                    models = largeCatalog,
                    isRefreshing = false,
                    onRefresh = {},
                    onSelectModel = {},
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("model_picker_search_input").assertIsDisplayed()
        composeRule.onNodeWithTag("model_picker_search_clear_button").assertDoesNotExist()
        composeRule.onNodeWithTag("model_option_model-1").assertIsDisplayed()

        // Filter to a non-matching query: clear button appears and catalog entries filter out.
        composeRule.onNodeWithTag("model_picker_search_input").performTextReplacement("zzz-none")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("model_picker_search_clear_button").assertIsDisplayed()
        composeRule.onNodeWithTag("model_option_model-1").assertDoesNotExist()
        composeRule.onNodeWithText("No models match \"zzz-none\"").assertIsDisplayed()

        // Tapping clear restores the full catalog and hides the clear button.
        composeRule.onNodeWithTag("model_picker_search_clear_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("model_picker_search_clear_button").assertDoesNotExist()
        composeRule.onNodeWithTag("model_option_model-1").assertIsDisplayed()
    }

    @Test
    fun customModelPlaceholderStaysSingleLineAndAlignsWithApplyButton() {
        var appliedModel: String? = null
        composeRule.setContent {
            AgentsTermTheme {
                Box(modifier = Modifier.width(320.dp)) {
                    ModelPickerSheetContent(
                        agentLabel = "Claude",
                        currentModel = null,
                        defaultModel = "opus",
                        models = sampleModels,
                        isRefreshing = false,
                        onRefresh = {},
                        onSelectModel = { appliedModel = it },
                    )
                }
            }
        }

        composeRule.waitForIdle()
        val inputNode = composeRule.onNodeWithTag("custom_model_input").performScrollTo()
        val applyNode = composeRule.onNodeWithTag("custom_model_apply_button").performScrollTo()
        inputNode.assertIsDisplayed()
        applyNode.assertIsDisplayed()

        val inputBounds = inputNode.getBoundsInRoot()
        val applyBounds = applyNode.getBoundsInRoot()
        val emptyInputHeight = inputBounds.bottom - inputBounds.top
        val applyHeight = applyBounds.bottom - applyBounds.top

        inputNode.performTextReplacement("  my-custom-model  ")
        composeRule.waitForIdle()
        val filledInputBounds = inputNode.getBoundsInRoot()
        val filledInputHeight = filledInputBounds.bottom - filledInputBounds.top
        assertEquals(
            "Expected placeholder not to stretch custom_model_input taller than single-line input (empty=$emptyInputHeight, filled=$filledInputHeight, apply=$applyHeight)",
            filledInputHeight.value,
            emptyInputHeight.value,
            1f,
        )
        applyNode.performClick()
        composeRule.waitForIdle()
        assertEquals("my-custom-model", appliedModel)
    }
}
