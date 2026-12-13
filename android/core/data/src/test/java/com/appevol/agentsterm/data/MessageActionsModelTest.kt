package com.appevol.agentsterm.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageActionsModelTest {
    @Test
    fun previewTextCoversTextAttachmentsArtifactsErrorAndToolFallbacks() {
        val textMsg = ChatMessage(id = "m1", text = "  hello \n\t  world  ")
        assertEquals("hello world", textMsg.previewText())
        assertEquals("hello…", textMsg.previewText(maxChars = 6))

        val attachmentMsg =
            ChatMessage(
                id = "m2",
                attachments = listOf(MessageAttachment(id = "a1"), MessageAttachment(id = "a2")),
            )
        assertEquals("[2 images]", attachmentMsg.previewText())

        val fileAttachmentMsg =
            ChatMessage(
                id = "m2b",
                attachments =
                    listOf(
                        MessageAttachment(
                            id = "f1",
                            name = "report.pdf",
                            mimeType = "application/pdf",
                        ),
                    ),
            )
        assertEquals("[1 file]", fileAttachmentMsg.previewText())

        val artifactMsg =
            ChatMessage(
                id = "m3",
                artifacts = listOf(HtmlArtifact(id = "art1", title = "Latency Chart")),
            )
        assertEquals("Artifact: Latency Chart", artifactMsg.previewText())

        val errorMsg = ChatMessage(id = "m4", error = "Command exited with 1")
        assertEquals("Command exited with 1", errorMsg.previewText())

        val toolMsg =
            ChatMessage(
                id = "m5",
                toolCalls =
                    listOf(ToolCallItem(id = "t1", name = "Bash", status = ToolCallStatus.DONE)),
            )
        assertEquals("1 tool call · 1 done", toolMsg.previewText())
    }

    @Test
    fun copyableTextFormatMessagesForForwardAndAppendDraftText() {
        val u1 = ChatMessage(id = "u1", role = MessageRole.USER, text = "Line 1\nLine 2")
        val a1 = ChatMessage(id = "a1", role = MessageRole.ASSISTANT, text = "Answer body")
        val errOnly = ChatMessage(id = "a2", role = MessageRole.ASSISTANT, error = "Timed out")

        assertEquals("Line 1\nLine 2", u1.copyableText())
        assertEquals("Timed out", errOnly.copyableText())
        assertEquals("Line 1\nLine 2", formatMessagesForForward(listOf(u1), agentLabel = "Claude"))
        assertEquals(
            "You:\nLine 1\nLine 2\n\nClaude:\nAnswer body",
            formatMessagesForForward(listOf(u1, a1), agentLabel = "Claude"),
        )

        assertEquals("Forwarded text", appendDraftText("", "  Forwarded text  "))
        assertEquals("Forwarded text", appendDraftText("   \n ", "Forwarded text"))
        assertEquals(
            "Existing draft\n\nForwarded text",
            appendDraftText("Existing draft  ", "Forwarded text"),
        )
        assertEquals("Keep me", appendDraftText("Keep me", "   "))
    }

    @Test
    fun reconcilePinnedMessagesMaintainsOrderAndReferenceEqualityOnNoOp() {
        val m1 =
            ChatMessage(id = "m1", text = "First", createdAt = 100L, pinned = true, pinnedAt = 200L)
        val m2 =
            ChatMessage(
                id = "m2",
                text = "Second",
                createdAt = 150L,
                pinned = true,
                pinnedAt = 300L,
            )
        val m3 = ChatMessage(id = "m3", text = "Third", createdAt = 180L, pinned = false)

        val initial = reconcilePinnedMessages(emptyList(), m1)
        assertEquals(listOf("m1"), initial.map { it.id })

        // No-op update on unpinned message returns identical list reference (0 allocations).
        assertSame(initial, reconcilePinnedMessages(initial, m3))

        // No-op update on already-pinned message returns identical list reference.
        assertSame(initial, reconcilePinnedMessages(initial, m1))

        // Pinning m2 with newer pinnedAt places m2 first.
        val withTwo = reconcilePinnedMessages(initial, m2)
        assertEquals(listOf("m2", "m1"), withTwo.map { it.id })

        // Unpinning m2 removes it cleanly.
        val afterUnpin = reconcilePinnedMessages(withTwo, m2.copy(pinned = false, pinnedAt = null))
        assertEquals(listOf("m1"), afterUnpin.map { it.id })
    }

    @Test
    fun workspaceStoreHandlesOlderUnloadedPinUpdateAndStreamingPinRaceCleanly() {
        val tab = TabRecord(id = "t1", title = "Claude", agent = AgentKind.Claude, cwd = "/repo")
        val m10 = ChatMessage(id = "m10", tabId = "t1", text = "Newer 1", createdAt = 1_000L)
        val m11 =
            ChatMessage(
                id = "m11",
                tabId = "t1",
                text = "Streaming start",
                status = MessageStatus.STREAMING,
                createdAt = 1_100L,
            )
        val store = WorkspaceStore(WorkspaceChromeState(tabs = listOf(tab), selectedTabId = "t1"))
        store.applyTabMessagesLoaded(
            tabId = "t1",
            res =
                TabMessagesResponse(
                    tab = tab,
                    messages = listOf(m10, m11),
                    hasMore = true,
                    totalCount = 12,
                ),
        )

        // Pinning an older unloaded message (m1, createdAt=100) via WS MessageUpdated must NOT
        // corrupt chronological order by appending m1 to the tail, yet MUST populate
        // pinnedMessages.
        val oldPinned =
            ChatMessage(
                id = "m1",
                tabId = "t1",
                role = MessageRole.USER,
                text = "Very old prompt",
                createdAt = 100L,
                pinned = true,
                pinnedAt = 2_000L,
            )
        store.applyEvent(WsServerEvent.MessageUpdated(tabId = "t1", seq = 1L, message = oldPinned))
        assertEquals(listOf("m10", "m11"), store.activeMessages.value.map { it.id })
        assertEquals(listOf("m1"), store.activePinnedMessages.value.map { it.id })
        assertEquals("Very old prompt", store.activePinnedMessages.value.single().preview)

        // Simulate live streaming delta arriving before an out-of-band PATCH response returns.
        store.applyEvent(
            WsServerEvent.MessageDelta(
                tabId = "t1",
                seq = 2L,
                messageId = "m11",
                textDelta = " + newer delta",
            ),
        )
        val stalePatchResponse =
            m11.copy(text = "Streaming start", pinned = true, pinnedAt = 2_500L)
        store.applyMessagePinState("t1", stalePatchResponse)

        // Streaming text MUST NOT be rolled back, while pin metadata and activePinnedMessages
        // update.
        val liveM11 = store.activeMessages.value.last()
        assertEquals("Streaming start + newer delta", liveM11.text)
        assertTrue(liveM11.pinned)
        assertEquals(2_500L, liveM11.pinnedAt)
        assertEquals(listOf("m11", "m1"), store.activePinnedMessages.value.map { it.id })

        // Snapshot round-trip preserves pinnedMessagesByTab (including unloaded m1).
        val snap = store.snapshot()
        assertEquals(listOf("m11", "m1"), snap.activePinnedMessages.map { it.id })
        val restored = WorkspaceStore.fromSnapshot(snap)
        assertEquals(listOf("m11", "m1"), restored.activePinnedMessages.value.map { it.id })
        assertFalse(ChatMessage(id = "pending:mut1").isCommitted)
        assertTrue(ChatMessage(id = "msg_1").isCommitted)
    }
}
