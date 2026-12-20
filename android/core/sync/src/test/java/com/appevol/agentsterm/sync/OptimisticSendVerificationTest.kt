package com.appevol.agentsterm.sync

import com.appevol.agentsterm.data.OutgoingDeliveryState
import kotlin.random.Random
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * TLA+ trace-validation and stateful fuzz verification suite for AgentsTerm's Turn Queue &
 * Optimistic Send Reconciliation protocol ([OutgoingPromptController], [WorkspaceStore], and
 * `PendingOutgoingMessage.kt`).
 *
 * Each test drives the real Kotlin implementation across adversarial and seeded randomized HTTP/WS
 * interleavings and validates the recorded trace against `specs/tla/OptimisticSendQueueTrace.tla`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OptimisticSendVerificationTest {

    @Test
    fun delayedQueuedHttpResponseDoesNotResurrectDrainedQueueItem() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val harness = OptimisticSendVerificationHarness(this, dispatcher)
        try {
            harness.connectInitial()

            // Turn 1 starts via m1.
            harness.clientStartSend("m1")
            val c1 = harness.inFlightCalls.single()
            harness.serverHandleCall(c1)
            harness.deliverHttpOk(c1)
            harness.deliverAllWs()

            // User sends m2 while working; server queues m2, WS delivers queued m2, then turn 1
            // completes and drains m2 into msg_2 BEFORE m2's HTTP response arrives!
            harness.clientStartSend("m2")
            val c2 = harness.inFlightCalls.single()
            harness.serverHandleCall(c2)
            harness.deliverAllWs()
            harness.serverCompleteTurn()
            harness.deliverAllWs()

            // Late HTTP response carrying the older queued tab snapshot must NOT resurrect m2!
            harness.deliverHttpOk(c2)
            harness.settleAndCheck()

            val ui = harness.repo.snapshotState()
            assertTrue(
                "Delayed queued HTTP response must not resurrect already-drained queued message",
                ui.tabs.single().queuedMessages.isEmpty(),
            )
            assertEquals(2, ui.messagesByTab[harness.tabId]?.size)
            TlcTraceValidator.validateTrace(
                harness.recorder.toTlaModule(),
                label = "delayed-queued-http-no-resurrection",
                specName = "OptimisticSendQueueTrace",
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun failedPostCommitSendAutoHealsViaMergedQueueDrainAndRetryIsIdempotent() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val harness = OptimisticSendVerificationHarness(this, dispatcher)
        try {
            harness.connectInitial()

            harness.clientStartSend("m1")
            val c1 = harness.inFlightCalls.single()
            harness.serverHandleCall(c1)
            harness.deliverHttpOk(c1)
            harness.deliverAllWs()

            // Queue m2 and m3 while working; m2's HTTP times out AFTER server already queued it.
            harness.clientStartSend("m2")
            val c2 = harness.inFlightCalls.single()
            harness.serverHandleCall(c2)
            harness.deliverHttpFail(c2)

            harness.clientStartSend("m3")
            val c3 = harness.inFlightCalls.single()
            harness.serverHandleCall(c3)
            harness.deliverHttpOk(c3)

            // Turn 1 finishes -> drains m2 + m3 into one combined message carrying merged IDs.
            harness.serverCompleteTurn()
            harness.deliverAllWs()
            harness.settleAndCheck()

            assertTrue(harness.repo.tabStore(harness.tabId)?.pendingOutgoing?.value.isNullOrEmpty())
            assertEquals(2, harness.repo.snapshotState().messagesByTab[harness.tabId]?.size)
            TlcTraceValidator.validateTrace(
                harness.recorder.toTlaModule(),
                label = "failed-post-commit-auto-heals-merged-drain",
                specName = "OptimisticSendQueueTrace",
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun interruptWithPromptRacesWithQueuedMessagesValidatedByTlc() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val harness = OptimisticSendVerificationHarness(this, dispatcher)
        try {
            harness.connectInitial()

            harness.clientStartSend("m1")
            val c1 = harness.inFlightCalls.single()
            harness.serverHandleCall(c1)
            harness.deliverAllWs()
            harness.deliverHttpOk(c1)

            // Queue m2, then trigger interrupt-with-prompt (processQueue=true) with m3.
            harness.clientStartSend("m2")
            val c2 = harness.inFlightCalls.single()
            harness.serverHandleCall(c2)

            harness.clientStartInterrupt("m3", processQueue = true)
            val c3 = harness.inFlightCalls.last()
            harness.serverHandleCall(c3)

            // Deliver WS first, then HTTP responses out-of-order (c3 then stale c2).
            harness.deliverAllWs()
            harness.deliverHttpOk(c3)
            harness.deliverHttpOk(c2)
            harness.settleAndCheck()

            assertTrue(harness.repo.snapshotState().tabs.single().queuedMessages.isEmpty())
            assertTrue(harness.repo.tabStore(harness.tabId)?.pendingOutgoing?.value.isNullOrEmpty())
            TlcTraceValidator.validateTrace(
                harness.recorder.toTlaModule(),
                label = "interrupt-prompt-races-with-queue",
                specName = "OptimisticSendQueueTrace",
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun followUpSendAndPostCommitTimeoutNeverLeaveTabMarkedFinished() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val harness = OptimisticSendVerificationHarness(this, dispatcher)
        try {
            harness.connectInitial()

            // Turn 1 completes cleanly -> tab is marked finished.
            harness.clientStartSend("m1")
            val c1 = harness.inFlightCalls.single()
            harness.serverHandleCall(c1)
            harness.deliverHttpOk(c1)
            harness.deliverAllWs()
            harness.serverCompleteTurn()
            harness.deliverAllWs()
            assertTrue(harness.tabId in harness.repo.chromeState.value.finishedTabIds)

            // User sends follow-up m2 on the DONE tab -> immediately clears finished BEFORE HTTP
            // returns.
            harness.clientStartSend("m2")
            assertTrue(harness.repo.chromeState.value.finishedTabIds.isEmpty())

            // Server commits m2 and starts working, then HTTP times out -> FAILED pending item
            // still
            // blocks finished even before WS catches up!
            val c2 = harness.inFlightCalls.single()
            harness.serverHandleCall(c2)
            harness.deliverHttpFail(c2)
            assertTrue(harness.repo.chromeState.value.finishedTabIds.isEmpty())

            // Deliver MessageCreated(USER) BEFORE TabUpdated(WORKING): pending item reconciles, yet
            // unanswered user message STILL prevents a 1-frame Finished flash!
            harness.deliverNextWs()
            assertTrue(harness.repo.chromeState.value.finishedTabIds.isEmpty())

            harness.deliverAllWs()
            harness.serverCompleteTurn()
            harness.deliverAllWs()
            harness.settleAndCheck()

            assertTrue(harness.tabId in harness.repo.chromeState.value.finishedTabIds)
            TlcTraceValidator.validateTrace(
                harness.recorder.toTlaModule(),
                label = "followup-send-timeout-never-marked-finished",
                specName = "OptimisticSendQueueTrace",
            )
        } finally {
            harness.close()
        }
    }

    @Test
    fun randomizedHttpWsInterleavingsAcrossSeedsValidatedByTlc() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val combinedRecorder = OptimisticSendTraceRecorder()

        for (seed in 1..25) {
            val rng = Random(seed * 7919)
            val harness =
                OptimisticSendVerificationHarness(
                    testScope = this,
                    dispatcher = dispatcher,
                    recorder = combinedRecorder,
                )
            try {
                harness.connectInitial()
                runRandomizedSendScenario(harness, rng, steps = 28)
                harness.settleAndCheck()
            } finally {
                harness.close()
            }
        }

        TlcTraceValidator.validateTrace(
            combinedRecorder.toTlaModule(),
            label = "optimistic-send-randomized-25-seeds",
            specName = "OptimisticSendQueueTrace",
        )
    }

    private fun runRandomizedSendScenario(
        harness: OptimisticSendVerificationHarness,
        rng: Random,
        steps: Int,
    ) {
        var nextMut = 1
        val maxMuts = 4
        repeat(steps) {
            val actions =
                buildList<() -> Unit> {
                    if (nextMut <= maxMuts) {
                        add { harness.clientStartSend("m${nextMut++}") }
                        val clientWorking =
                            harness.repo.snapshotState().tabs.single().status.name == "WORKING"
                        if (clientWorking) {
                            val pq = rng.nextBoolean()
                            add { harness.clientStartInterrupt("m${nextMut++}", processQueue = pq) }
                        }
                    }
                    val unhandled = harness.inFlightCalls.filter { !it.serverHandled }
                    if (unhandled.isNotEmpty()) {
                        val chosen = unhandled[rng.nextInt(unhandled.size)]
                        add { harness.serverHandleCall(chosen) }
                    }
                    val handled = harness.inFlightCalls.filter { it.serverHandled }
                    if (handled.isNotEmpty()) {
                        val chosen = handled[rng.nextInt(handled.size)]
                        add { harness.deliverHttpOk(chosen) }
                    }
                    if (harness.inFlightCalls.isNotEmpty()) {
                        val chosen = harness.inFlightCalls[rng.nextInt(harness.inFlightCalls.size)]
                        add { harness.deliverHttpFail(chosen) }
                    }
                    if (harness.serverWorking) {
                        add { harness.serverCompleteTurn() }
                    }
                    if (harness.pendingWsCount() > 0) {
                        add { harness.deliverNextWs() }
                    } else {
                        add { harness.deliverTabSync() }
                    }
                    val failedPending =
                        harness.repo
                            .tabStore(harness.tabId)
                            ?.pendingOutgoing
                            ?.value
                            .orEmpty()
                            .filter {
                                it.deliveryState == OutgoingDeliveryState.FAILED
                            }
                    if (failedPending.isNotEmpty()) {
                        val chosen = failedPending[rng.nextInt(failedPending.size)]
                        val alreadyInFlight =
                            harness.inFlightCalls.any { it.mutationId == chosen.clientMutationId }
                        if (!alreadyInFlight) {
                            add { harness.clientRetryFailed(chosen.clientMutationId) }
                            add { harness.clientDismissFailed(chosen.clientMutationId) }
                        }
                    }
                }
            if (actions.isNotEmpty()) {
                actions[rng.nextInt(actions.size)].invoke()
            }
        }
    }
}
