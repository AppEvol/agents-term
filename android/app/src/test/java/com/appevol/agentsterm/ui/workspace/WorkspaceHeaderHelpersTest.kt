package com.appevol.agentsterm.ui.workspace

import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.AvailableAgentInfo
import com.appevol.agentsterm.data.PermissionMode
import com.appevol.agentsterm.data.ServerInfo
import com.appevol.agentsterm.data.ShellMode
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceHeaderHelpersTest {

    private val serverInfo =
        ServerInfo(
            version = "1.0.0",
            hostname = "dev-vm",
            agents =
                listOf(
                    AvailableAgentInfo(
                        type = AgentKind.Agy,
                        name = "Antigravity",
                        label = "Antigravity",
                        description = "Antigravity CLI",
                        binary = "agy",
                        available = true,
                    ),
                    AvailableAgentInfo(
                        type = AgentKind.Claude,
                        name = "Claude Code",
                        label = "Claude",
                        description = "Claude CLI",
                        binary = "claude",
                        available = true,
                    ),
                ),
        )

    @Test
    fun permissionModeLabelsCoverAllModesWithHumanReadableFormatting() {
        assertEquals(PermissionMode.entries.toSet(), ORDERED_PERMISSION_MODES.toSet())
        assertEquals("Full Access", PermissionMode.FULL_ACCESS.displayLabel())
        assertEquals("Accept Edits", PermissionMode.ACCEPT_EDITS.displayLabel())
        assertEquals("Plan Only", PermissionMode.PLAN.displayLabel())
        assertEquals("Ask / Safe", PermissionMode.DEFAULT.displayLabel())

        assertEquals(
            "Permission mode (Full Access)",
            formatPermissionModeMenuLabel(PermissionMode.FULL_ACCESS),
        )
        assertEquals(
            "Permission mode (Accept Edits)",
            formatPermissionModeMenuLabel(PermissionMode.ACCEPT_EDITS),
        )
        assertEquals(
            "Permission mode (Plan Only)",
            formatPermissionModeMenuLabel(PermissionMode.PLAN),
        )
        assertEquals(
            "Permission mode (Ask / Safe)",
            formatPermissionModeMenuLabel(PermissionMode.DEFAULT),
        )
        for (mode in PermissionMode.entries) {
            assertTrue(mode.displayDescription().isNotBlank())
            assertFalse(formatPermissionModeMenuLabel(mode).contains(mode.wireValue))
        }
    }

    @Test
    fun resolveTopBarSubtitleOmitsDuplicateDefaultTitleAndShowsActiveStatus() {
        val defaultTab =
            TabRecord(
                id = "tab_1",
                title = "Antigravity · agents-term",
                agent = AgentKind.Agy,
                cwd = "/home/ned/projects/agents-term",
                status = TabStatus.IDLE,
            )

        assertTrue(isTopBarTitleDuplicateOfSubtitle(defaultTab, serverInfo))
        assertTrue(isTopBarTitleDuplicateOfSubtitle(defaultTab, null))
        assertNull(resolveTopBarSubtitle(defaultTab, serverInfo, activeTabFinished = false))
        assertNull(
            resolveTopBarSubtitle(
                defaultTab.copy(status = TabStatus.DONE),
                serverInfo,
                activeTabFinished = true,
            ),
        )
        assertEquals(
            "Working",
            resolveTopBarSubtitle(
                defaultTab.copy(status = TabStatus.WORKING),
                serverInfo,
                activeTabFinished = false,
            ),
        )
        assertEquals(
            "Blocked",
            resolveTopBarSubtitle(
                defaultTab.copy(status = TabStatus.BLOCKED),
                serverInfo,
                activeTabFinished = false,
            ),
        )
        assertEquals(
            "Error",
            resolveTopBarSubtitle(
                defaultTab.copy(status = TabStatus.ERROR),
                serverInfo,
                activeTabFinished = false,
            ),
        )

        val customTab = defaultTab.copy(title = "Header Polish")
        assertFalse(isTopBarTitleDuplicateOfSubtitle(customTab, serverInfo))
        assertEquals(
            "Antigravity · agents-term",
            resolveTopBarSubtitle(customTab, serverInfo, activeTabFinished = false),
        )
        assertEquals(
            "Antigravity · agents-term",
            resolveTopBarSubtitle(
                customTab.copy(status = TabStatus.DONE),
                serverInfo,
                activeTabFinished = true,
            ),
        )

        val ptyTab =
            TabRecord(
                id = "tab_pty",
                title = "Terminal · agents-term",
                agent = AgentKind.Shell,
                shellMode = ShellMode.PTY,
                cwd = "/home/ned/projects/agents-term",
                status = TabStatus.IDLE,
            )
        assertNull(resolveTopBarSubtitle(ptyTab, serverInfo, activeTabFinished = false))
    }

    @Test
    fun stripMarkdownForPreviewRemovesCommonMarkdownAndPreservesPlainText() {
        assertEquals(
            "Markdown Stress Test Testing inline MarkdownText, parseInlineS…",
            stripMarkdownForPreview(
                "# Markdown Stress Test Testing inline `MarkdownText`, parseInlineS…",
            ),
        )
        assertEquals(
            "Updated WorkspaceTopBar and WorkspaceBanners for issue #40.",
            stripMarkdownForPreview(
                "Updated **WorkspaceTopBar** and *WorkspaceBanners* for " +
                    "[issue #40](https://github.com/AppEvol/agents-term/issues/40).",
            ),
        )
        assertEquals(
            "Nested italic bold and emphasized plus old text",
            stripMarkdownForPreview(
                "**Nested *italic* bold** and _emphasized_ plus ~~old~~ text",
            ),
        )
        assertEquals(
            "Done with icon and code",
            stripMarkdownForPreview(
                "> - [x] Done with ![icon](https://example.com/a.png) and `code`",
            ),
        )
        assertEquals(
            "See PR #40",
            stripMarkdownForPreview("See [PR #40](https://github.com/AppEvol/agents-term/pull/40…"),
        )
        assertEquals(
            "Truncated bold heading…",
            stripMarkdownForPreview("**Truncated bold heading…"),
        )
        assertEquals(
            "fun main() = Unit",
            stripMarkdownForPreview("```kotlin\nfun main() = Unit\n```"),
        )
        assertEquals(
            "Merged PR #23 and cleaned up worktree.",
            stripMarkdownForPreview("Merged PR #23 and cleaned up worktree."),
        )
        assertEquals(
            "Checked foo_bar_baz with 2 * 3 = 6",
            stripMarkdownForPreview("Checked `foo_bar_baz` with 2 * 3 = 6"),
        )
    }
}
