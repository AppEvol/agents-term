package com.appevol.agentsterm.ui.workspace

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.HostHealth
import com.appevol.agentsterm.data.HostHealthDetailsResponse
import com.appevol.agentsterm.data.HostHealthLevel
import com.appevol.agentsterm.data.HostHealthSample
import com.appevol.agentsterm.data.HostProcessInfo
import com.appevol.agentsterm.data.ServerInfo
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.ui.assertAccessible
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import com.appevol.agentsterm.ui.theme.AppThemeId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class HostHealthSectionUiTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    private fun sampleHealth(nowMs: Long = 1_700_000_000_000L): HostHealth =
        HostHealth(
            cpuPercent = 94.2,
            cpuCores = 16,
            loadAvg1m = 14.2,
            cpuLevel = HostHealthLevel.CRITICAL,
            cpuLevelSince = nowMs - 42 * 60_000L,
            memoryUsedBytes = 29L * 1024 * 1024 * 1024,
            memoryTotalBytes = 32L * 1024 * 1024 * 1024,
            memoryPercent = 90.6,
            memoryLevel = HostHealthLevel.CRITICAL,
            memoryLevelSince = nowMs - 75 * 60_000L,
            historyIntervalSecs = 180,
            historyWindowSecs = 21_600,
            sampledAt = nowMs,
            history =
                listOf(
                    HostHealthSample(
                        ts = nowMs - 360_000L,
                        cpuLevel = HostHealthLevel.NORMAL,
                        memoryLevel = HostHealthLevel.ELEVATED,
                    ),
                    HostHealthSample(
                        ts = nowMs - 180_000L,
                        cpuLevel = HostHealthLevel.ELEVATED,
                        memoryLevel = HostHealthLevel.CRITICAL,
                    ),
                    HostHealthSample(
                        ts = nowMs,
                        cpuLevel = HostHealthLevel.CRITICAL,
                        memoryLevel = HostHealthLevel.CRITICAL,
                    ),
                ),
        )

    @Test
    fun formattersAndTimelineProjectionPreserveSpikesAndHandleBounds() {
        assertEquals("<1m", formatHealthDuration(15_000L))
        assertEquals("18m", formatHealthDuration(18 * 60_000L))
        assertEquals("2h", formatHealthDuration(2 * 3_600_000L))
        assertEquals("2h15m", formatHealthDuration(2 * 3_600_000L + 15 * 60_000L))
        assertEquals("1d4h", formatHealthDuration(28 * 3_600_000L))

        assertEquals("512/768M", formatMemoryUsageCompact(512L * 1024 * 1024, 768L * 1024 * 1024))
        assertEquals("6.5/16G", formatMemoryUsageCompact(6_979_321_856L, 16L * 1024 * 1024 * 1024))
        assertEquals(
            "25/32G",
            formatMemoryUsageCompact(25L * 1024 * 1024 * 1024, 32L * 1024 * 1024 * 1024),
        )
        assertEquals("-6h", formatHealthWindowLabel(21_600))
        assertEquals("22.1/20c", formatCpuQueue(22.09, 20))
        assertEquals("125/20c", formatCpuQueue(124.8, 20))
        assertEquals("0M", formatBytesCompact(0L))
        assertEquals("2.7T", formatBytesCompact(2_968_681_394_176L))
        assertEquals(7, computeDiskUsedPercent(224_412_041_216L, 2_968_681_394_176L))

        // Two samples in the same 3-minute bucket keep the worst severity.
        val now = 1_700_000_000_000L
        val slots =
            buildHealthTimelineSlots(
                history =
                    listOf(
                        HostHealthSample(
                            ts = now - 5 * 180_000L,
                            cpuLevel = HostHealthLevel.NORMAL,
                            memoryLevel = HostHealthLevel.NORMAL,
                        ),
                        HostHealthSample(
                            ts = now - 5 * 180_000L + 10_000L,
                            cpuLevel = HostHealthLevel.CRITICAL,
                            memoryLevel = HostHealthLevel.NORMAL,
                        ),
                    ),
                currentLevel = HostHealthLevel.ELEVATED,
                sampledAtMs = now,
                nowMs = now,
                intervalSecs = 180,
                windowSecs = 21_600,
                selector = { it.cpuLevel },
            )
        assertEquals(120, slots.size)
        assertNull(slots.first())
        assertEquals(HostHealthLevel.CRITICAL, slots[115])
        assertEquals(HostHealthLevel.ELEVATED, slots.last())
    }

    @Test
    fun drawerHealthRowsStayOnOneLineAcrossAllThemesAtLargeFontScaleAndTriggerDetailsOnTap() {
        val nowMs = 1_700_000_000_000L
        val health = sampleHealth(nowMs)
        val connectedState =
            WorkspaceChromeState(
                config = ConnectionConfig(host = "100.89.152.76", port = 7501, token = "tok"),
                connectionState = ConnectionState.CONNECTED,
                serverInfo = ServerInfo(version = "1.0.0", hostname = "ned-ThinkStation-P"),
            )
        var theme by mutableStateOf(AppThemeId.entries.first())
        var detailClicks = 0

        composeRule.setContent {
            val largerText = Density(LocalDensity.current.density, fontScale = 1.3f)
            CompositionLocalProvider(LocalDensity provides largerText) {
                AgentsTermTheme(theme = theme) {
                    TabDrawerContent(
                        state = connectedState,
                        nowMs = nowMs,
                        hostHealth = health,
                        onOpenHostHealthDetails = { detailClicks += 1 },
                        onSelectTab = {},
                        onNewTab = {},
                        onDeleteTab = {},
                        onOpenSettings = {},
                        onReconnect = {},
                    )
                }
            }
        }

        for (candidate in AppThemeId.entries) {
            theme = candidate
            composeRule.waitForIdle()
            val drawerBounds = composeRule.onNodeWithTag("workspace_drawer").getBoundsInRoot()
            val section =
                composeRule.onNodeWithTag("drawer_host_health_section").assertIsDisplayed()
            val cpuRow =
                composeRule.onNodeWithTag("drawer_host_health_cpu_row", useUnmergedTree = true)
            val ramRow =
                composeRule.onNodeWithTag("drawer_host_health_ram_row", useUnmergedTree = true)
            val cpuBounds = cpuRow.getBoundsInRoot()
            val ramBounds = ramRow.getBoundsInRoot()
            assertTrue(
                "CPU health row wrapped in $candidate: ${cpuBounds.height}",
                cpuBounds.height < 28.dp,
            )
            assertTrue(
                "RAM health row wrapped in $candidate: ${ramBounds.height}",
                ramBounds.height < 28.dp,
            )
            assertTrue(
                "Health section clips outside drawer in $candidate",
                section.getBoundsInRoot().right <= drawerBounds.right,
            )
        }

        composeRule.onNodeWithTag("drawer_host_health_section").performClick()
        assertEquals(1, detailClicks)
    }

    @Test
    fun drawerHealthSectionHiddenWhenDisconnected() {
        val disconnectedState =
            WorkspaceChromeState(
                config = ConnectionConfig(host = "100.89.152.76", port = 7501, token = "tok"),
                connectionState = ConnectionState.DISCONNECTED,
            )
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                TabDrawerContent(
                    state = disconnectedState,
                    hostHealth = sampleHealth(),
                    onSelectTab = {},
                    onNewTab = {},
                    onDeleteTab = {},
                    onOpenSettings = {},
                    onReconnect = {},
                )
            }
        }
        composeRule.waitForIdle()
        assertTrue(
            composeRule
                .onAllNodesWithTag("drawer_host_health_section")
                .fetchSemanticsNodes()
                .isEmpty(),
        )
    }

    @Test
    fun hostHealthDetailsSheetRendersMetricsTopProcessesAndMeetsAccessibility() {
        val nowMs = 1_700_000_000_000L
        val health = sampleHealth(nowMs)
        val details =
            HostHealthDetailsResponse(
                health = health.copy(loadAvg1m = 22.09, cpuCores = 20),
                swapUsedBytes = 1024L * 1024 * 1024,
                swapTotalBytes = 8L * 1024 * 1024 * 1024,
                diskUsedBytes = 224_412_041_216L,
                diskAvailableBytes = 2_968_681_394_176L,
                diskTotalBytes = 3_408_486_047_744L,
                uptimeSecs = 345_600L,
                topCpuProcesses =
                    listOf(
                        HostProcessInfo(
                            pid = 4242,
                            name = "cargo",
                            command = "cargo test --manifest-path daemon/Cargo.toml",
                            cpuPercent = 312.4,
                            memoryBytes = 3L * 1024 * 1024 * 1024,
                            memoryPercent = 9.4,
                        ),
                    ),
                topMemoryProcesses =
                    listOf(
                        HostProcessInfo(
                            pid = 5100,
                            name = "node",
                            command = "node /usr/local/bin/claude",
                            cpuPercent = 18.0,
                            memoryBytes = 8L * 1024 * 1024 * 1024,
                            memoryPercent = 25.0,
                        ),
                    ),
            )
        var refreshClicks = 0

        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                HostHealthDetailsContent(
                    uiState =
                        HostHealthDetailsUiState(
                            hostname = "ned-ThinkStation-P",
                            fallbackHealth = health,
                            details = details,
                            isLoading = false,
                        ),
                    onRefresh = { refreshClicks += 1 },
                    nowMs = nowMs,
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("host_health_details_sheet").assertIsDisplayed()
        composeRule.onNodeWithTag("host_health_details_header").assertIsDisplayed()
        composeRule.onNodeWithTag("host_health_details_summary_card").assertIsDisplayed()
        composeRule.onNodeWithTag("host_health_system_metrics_row").assertIsDisplayed()
        composeRule.onNodeWithTag("host_health_tile_cpu_queue").assertIsDisplayed()
        composeRule.onNodeWithTag("host_health_tile_swap").assertIsDisplayed()
        composeRule.onNodeWithTag("host_health_tile_disk").assertIsDisplayed()
        composeRule.onNodeWithText("22.1/20c", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("2.7T free", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("up 4d", substring = true).assertIsDisplayed()
        composeRule.onNodeWithTag("host_health_top_cpu_section").assertIsDisplayed()
        composeRule.onNodeWithTag("host_health_top_ram_section").assertIsDisplayed()
        composeRule.onNodeWithText("cargo", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("node", substring = true).assertIsDisplayed()

        composeRule.assertAccessible("HostHealthDetailsContent")

        composeRule.onNodeWithTag("host_health_details_refresh_button").performClick()
        assertEquals(1, refreshClicks)
    }
}
