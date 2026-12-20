-------------------------- MODULE TabHistorySyncTrace --------------------------
(*
 * TLA+ trace validator for real Kotlin executions of AgentsTerm's
 * AgentsTermRepository + TabMessageSyncTracker + PendingDeltaBuffer.
 *
 * A Kotlin verification test drives the real implementation, writes a
 * TraceData.tla module containing the observed state sequence `Trace`, and
 * runs TLC on this specification. TLC fails if:
 *   1. Any observed state violates a TabHistorySync safety invariant
 *      (DeletedTabClean, SelectedTabValid, NoDuplicateAndOrderedIds,
 *      NoDeltaRegression, ClientLeqEffectiveLeqServer, SettledMatchesServer).
 *   2. Any consecutive transition Trace[i] -> Trace[i+1] breaks StepAllowed
 *      (TLC reports a deadlock before reaching Len(Trace)).
 *)
EXTENDS Integers, Sequences, TraceData

VARIABLES
    idx,        \* Current 1-based position in Trace
    obsMsgId,   \* Ghost high-water streaming message ID per tab
    obsText,    \* Ghost high-water effective text length per tab
    obsThink    \* Ghost high-water effective thinking length per tab

vars == << idx, obsMsgId, obsText, obsThink >>

-----------------------------------------------------------------------------
(* Helpers *)

Max(a, b) == IF a >= b THEN a ELSE b

HasMsgId(s, id) == \E i \in 1..Len(s) : s[i].id = id

IndexOfMsgId(s, id) == CHOOSE i \in 1..Len(s) : s[i].id = id

LastMsg(s) == s[Len(s)]

Cur == Trace[idx]

NextObsForTab(prevCur, nextCur, t) ==
    IF nextCur.action = "init" \/ ~nextCur.connected \/ nextCur.gen # prevCur.gen
       \/ t \notin nextCur.clientTabs \/ Len(nextCur.effectiveMsgs[t]) = 0
    THEN [ id |-> 0, txt |-> 0, thk |-> 0 ]
    ELSE
        LET tail == LastMsg(nextCur.effectiveMsgs[t])
        IN IF tail.status # "streaming" THEN
               [ id |-> 0, txt |-> 0, thk |-> 0 ]
           ELSE IF obsMsgId[t] = tail.id THEN
               [ id  |-> tail.id,
                 txt |-> Max(obsText[t], tail.textLen),
                 thk |-> Max(obsThink[t], tail.thinkLen) ]
           ELSE
               [ id  |-> tail.id,
                 txt |-> tail.textLen,
                 thk |-> tail.thinkLen ]

ValidAction(a) ==
    a \in {
        "init",
        "server_create_tab",
        "server_create_message",
        "ws_delta",
        "server_finish_message",
        "tab_updated",
        "tab_deleted",
        "flush_pending",
        "select_tab",
        "tab_subscribe",
        "tab_sync",
        "tab_unsubscribe",
        "http_older_start",
        "http_older_ok",
        "disconnect",
        "reconnect_open",
        "ws_snapshot",
        "settle_check"
    }

StepAllowed(prev, next) ==
    /\ ValidAction(next.action)
    /\ next.step = prev.step + 1
    /\ IF next.action = "init" THEN TRUE
       ELSE
           /\ next.gen >= prev.gen
           /\ (next.action = "select_tab" /\ next.selectedTab \in next.clientTabs) =>
                  next.clientMsgs[next.selectedTab] = next.effectiveMsgs[next.selectedTab]
           /\ (next.action = "tab_deleted") =>
                  next.clientTabs \subseteq prev.clientTabs
           /\ (next.action = "disconnect") =>
                  ~next.connected
           /\ (next.action = "reconnect_open") =>
                  (next.connected /\ ~next.hasLiveSnapshot)
           /\ (next.action = "ws_snapshot") =>
                  (next.connected /\ next.hasLiveSnapshot /\ next.clientTabs = next.serverTabs)

-----------------------------------------------------------------------------
(* Spec *)

Init ==
    /\ Len(Trace) >= 1
    /\ idx = 1
    /\ obsMsgId = [ t \in TraceTabs |-> 0 ]
    /\ obsText  = [ t \in TraceTabs |-> 0 ]
    /\ obsThink = [ t \in TraceTabs |-> 0 ]

Advance ==
    /\ idx < Len(Trace)
    /\ LET prev == Trace[idx]
           next == Trace[idx + 1]
       IN
       /\ StepAllowed(prev, next)
       /\ idx' = idx + 1
       /\ obsMsgId' = [ t \in TraceTabs |-> NextObsForTab(prev, next, t).id ]
       /\ obsText'  = [ t \in TraceTabs |-> NextObsForTab(prev, next, t).txt ]
       /\ obsThink' = [ t \in TraceTabs |-> NextObsForTab(prev, next, t).thk ]

Done ==
    /\ idx = Len(Trace)
    /\ UNCHANGED vars

Next == Advance \/ Done

Spec == Init /\ [][Next]_vars

-----------------------------------------------------------------------------
(* Safety Invariants checked on every real Kotlin state *)

DeletedTabClean ==
    \A t \in TraceTabs :
        t \notin Cur.clientTabs =>
            /\ t \notin Cur.syncedTabs
            /\ t \notin Cur.loadingTabs
            /\ Cur.clientMsgs[t] = <<>>
            /\ Cur.effectiveMsgs[t] = <<>>

SelectedTabValid ==
    Cur.selectedTab = "NONE" \/ Cur.selectedTab \in Cur.clientTabs

NoDuplicateAndOrderedIds ==
    \A t \in TraceTabs :
        /\ \A i, j \in 1..Len(Cur.clientMsgs[t]) :
               i < j => Cur.clientMsgs[t][i].id < Cur.clientMsgs[t][j].id
        /\ \A i, j \in 1..Len(Cur.effectiveMsgs[t]) :
               i < j => Cur.effectiveMsgs[t][i].id < Cur.effectiveMsgs[t][j].id

NoDeltaRegression ==
    \A t \in Cur.clientTabs :
        IF Cur.connected /\ obsMsgId[t] # 0 /\ Len(Cur.effectiveMsgs[t]) > 0 THEN
            LET tail == LastMsg(Cur.effectiveMsgs[t])
            IN (tail.id = obsMsgId[t] /\ tail.status = "streaming") =>
                   /\ tail.textLen >= obsText[t]
                   /\ tail.thinkLen >= obsThink[t]
        ELSE TRUE

ClientLeqEffectiveLeqServer ==
    \A t \in (Cur.clientTabs \cap Cur.serverTabs) :
        LET cSeq == Cur.clientMsgs[t]
            eSeq == Cur.effectiveMsgs[t]
            sSeq == Cur.serverMsgs[t]
        IN
        /\ \A i \in 1..Len(eSeq) :
               /\ HasMsgId(sSeq, eSeq[i].id)
               /\ LET sMsg == sSeq[IndexOfMsgId(sSeq, eSeq[i].id)]
                  IN /\ eSeq[i].textLen  <= sMsg.textLen
                     /\ eSeq[i].thinkLen <= sMsg.thinkLen
        /\ \A i \in 1..Len(cSeq) :
               /\ HasMsgId(eSeq, cSeq[i].id)
               /\ LET eMsg == eSeq[IndexOfMsgId(eSeq, cSeq[i].id)]
                  IN /\ cSeq[i].textLen  <= eMsg.textLen
                     /\ cSeq[i].thinkLen <= eMsg.thinkLen

ChromeSnapshotFinishedMatch ==
    Cur.clientFinishedTabs = Cur.clientChromeFinishedTabs

NeverFinishedWhenSyncUnclear ==
    \A t \in Cur.clientFinishedTabs :
        /\ Cur.connected
        /\ Cur.hasLiveSnapshot
        /\ t \in Cur.clientTabs
        /\ Cur.clientTabStatus[t] = "done"
        /\ t \notin Cur.loadingTabs
        /\ t \notin Cur.syncingTabs
        /\ (Cur.selectedTab = t =>
                /\ t \in Cur.syncedTabs
                /\ (Len(Cur.effectiveMsgs[t]) > 0 =>
                        LastMsg(Cur.effectiveMsgs[t]).status # "streaming"))

SettledMatchesServer ==
    (Cur.action = "settle_check" /\ Cur.connected) =>
        \A t \in (Cur.clientTabs \cap Cur.serverTabs) :
            /\ ((t \in Cur.clientFinishedTabs) <=> (Cur.serverTabStatus[t] = "done"))
            /\ (t \in Cur.syncedTabs =>
                    LET eff == Cur.effectiveMsgs[t]
                        srv == Cur.serverMsgs[t]
                    IN /\ t \notin Cur.loadingTabs
                       /\ t \notin Cur.syncingTabs
                       /\ Len(eff) = Len(srv)
                       /\ \A i \in 1..Len(srv) :
                              /\ eff[i].id = srv[i].id
                              /\ (srv[i].status = "done" => eff[i] = srv[i]))

=============================================================================
