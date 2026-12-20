----------------------- MODULE OptimisticSendQueueTrace -----------------------
(*
 * TLA+ trace validator for real Kotlin executions of AgentsTerm's
 * OutgoingPromptController + WorkspaceStore + PendingOutgoingMessage
 * reconciliation against a simulated daemon Turn Queue + TabMutationDedup.
 *
 * A Kotlin verification test drives the real Android implementation across
 * adversarial and seeded randomized HTTP/WS interleavings, writes a
 * TraceData.tla module containing `Trace`, and runs TLC on this spec.
 *)
EXTENDS Integers, Sequences, FiniteSets, TraceData

VARIABLES
    idx,            \* Current 1-based index into Trace
    everConfirmed   \* Ghost set of mutations that reached CONFIRMED or reconciled

vars == << idx, everConfirmed >>

-----------------------------------------------------------------------------
(* Helpers *)

Cur == Trace[idx]

SeqToSet(s) == { s[i] : i \in 1..Len(s) }

MsgMutUnion(msgs) == UNION { msgs[i].muts : i \in 1..Len(msgs) }

ReconciledOnClient(st) ==
    MsgMutUnion(st.clientMsgs) \cup SeqToSet(st.clientQueue)

ConfirmedPendingOnClient(st) ==
    { st.clientPending[i].mut : i \in { j \in 1..Len(st.clientPending) :
                                          st.clientPending[j].status = "confirmed" } }

PendingMuts(st) ==
    { st.clientPending[i].mut : i \in 1..Len(st.clientPending) }

ValidAction(a) ==
    a \in {
        "init",
        "client_start_send",
        "client_start_interrupt",
        "client_retry",
        "client_dismiss",
        "server_handle_send",
        "server_handle_interrupt",
        "server_complete_turn",
        "http_ok",
        "http_fail",
        "ws_deliver",
        "tab_sync",
        "settle_check"
    }

FailedNeverAutoRetries(prev, next) ==
    \A i \in 1..Len(prev.clientPending) :
        prev.clientPending[i].status = "failed" =>
            \A j \in 1..Len(next.clientPending) :
                (next.clientPending[j].mut = prev.clientPending[i].mut /\
                 next.clientPending[j].status = "sending") =>
                    next.action = "client_retry"

StepAllowed(prev, next) ==
    /\ ValidAction(next.action)
    /\ next.step = prev.step + 1
    /\ (next.action = "init" \/ FailedNeverAutoRetries(prev, next))

-----------------------------------------------------------------------------
(* Spec *)

Init ==
    /\ Len(Trace) >= 1
    /\ idx = 1
    /\ everConfirmed = ReconciledOnClient(Trace[1]) \cup ConfirmedPendingOnClient(Trace[1])

Advance ==
    /\ idx < Len(Trace)
    /\ LET prev == Trace[idx]
           next == Trace[idx + 1]
       IN
       /\ StepAllowed(prev, next)
       /\ idx' = idx + 1
       /\ everConfirmed' =
              IF next.action = "init" THEN
                  ReconciledOnClient(next) \cup ConfirmedPendingOnClient(next)
              ELSE
                  everConfirmed \cup ReconciledOnClient(next) \cup ConfirmedPendingOnClient(next)

Done ==
    /\ idx = Len(Trace)
    /\ UNCHANGED vars

Next == Advance \/ Done

Spec == Init /\ [][Next]_vars

-----------------------------------------------------------------------------
(* Safety Invariants checked on every real Kotlin state *)

ServerMutationDedup ==
    /\ \A i, j \in 1..Len(Cur.serverMsgs) :
           i # j => (Cur.serverMsgs[i].muts \cap Cur.serverMsgs[j].muts = {})
    /\ \A i, j \in 1..Len(Cur.serverQueue) :
           i # j => Cur.serverQueue[i] # Cur.serverQueue[j]
    /\ (MsgMutUnion(Cur.serverMsgs) \cap SeqToSet(Cur.serverQueue)) = {}

NoDuplicateVisibleMutation ==
    /\ \A i, j \in 1..Len(Cur.clientMsgs) :
           i # j => (Cur.clientMsgs[i].muts \cap Cur.clientMsgs[j].muts = {})
    /\ \A i, j \in 1..Len(Cur.clientQueue) :
           i # j => Cur.clientQueue[i] # Cur.clientQueue[j]
    /\ \A i, j \in 1..Len(Cur.clientPending) :
           i # j => Cur.clientPending[i].mut # Cur.clientPending[j].mut
    /\ (PendingMuts(Cur) \cap ReconciledOnClient(Cur)) = {}

ConfirmedNeverRegressesToFailed ==
    \A i \in 1..Len(Cur.clientPending) :
        Cur.clientPending[i].mut \in everConfirmed =>
            Cur.clientPending[i].status # "failed"

ClientMsgsSubsetOfServer ==
    \A i \in 1..Len(Cur.clientMsgs) :
        \E j \in 1..Len(Cur.serverMsgs) :
            /\ Cur.serverMsgs[j].id = Cur.clientMsgs[i].id
            /\ Cur.serverMsgs[j].muts = Cur.clientMsgs[i].muts

ServerNeverDoneWhileWorkingOrQueued ==
    Cur.serverDone => (~Cur.serverWorking /\ Len(Cur.serverQueue) = 0)

NeverFinishedWhileWorkingOrPending ==
    /\ Cur.clientFinished = Cur.clientChromeFinished
    /\ Cur.clientFinished =>
           /\ Cur.clientDone
           /\ ~Cur.clientWorking
           /\ Len(Cur.clientQueue) = 0
           /\ Len(Cur.clientPending) = 0
    /\ (Cur.clientFinished /\ ~Cur.hasUnreadWorkingWs) =>
           /\ Cur.serverDone
           /\ ~Cur.serverWorking
           /\ Len(Cur.serverQueue) = 0

SettledMatchesServer ==
    (Cur.action = "settle_check") =>
        /\ Cur.clientPending = <<>>
        /\ Cur.clientMsgs = Cur.serverMsgs
        /\ Cur.clientQueue = Cur.serverQueue
        /\ Cur.clientWorking = Cur.serverWorking
        /\ Cur.clientDone = Cur.serverDone
        /\ Cur.clientFinished = Cur.serverDone

=============================================================================
