------------------------- MODULE OptimisticSendQueue -------------------------
(*
 * Formal TLA+ specification of AgentsTerm's Turn Queue & Optimistic Send
 * Reconciliation protocol (#450 Track 6C):
 *   - daemon/src/runner/control.rs (submit_message, interrupt_request)
 *   - daemon/src/runner/queue.rs (drain_and_start_queued)
 *   - daemon/src/store/tab_messages.rs (TabMutationDedup, merged_client_mutation_ids)
 *   - android/core/data/src/main/java/com/appevol/agentsterm/data/PendingOutgoingMessage.kt
 *   - android/core/sync/src/main/java/com/appevol/agentsterm/sync/AgentsTermRepository.kt
 *     (OutgoingPromptController + applySendMessageResponse)
 *   - android/core/data/src/main/java/com/appevol/agentsterm/data/WorkspaceStore.kt
 *
 * Models:
 *   1. Two asynchronous channels: HTTP POST (/messages, /interrupt) and an ordered
 *      WebSocket FIFO (`wsFifo`) carrying `message_created` and `tab_updated`.
 *   2. Idle/working races where a client optimistically targets `MESSAGE` or `QUEUE`,
 *      while the daemon authoritatively either starts a turn immediately or enqueues.
 *   3. Daemon turn completion draining all queued prompts into a single combined
 *      user `ChatMessage` whose `mergedClientMutationIds` reconciles every merged
 *      pending mutation (including falsely-failed ones).
 *   4. Network failures both before and after daemon commit, manual retries reusing
 *      the exact same `clientMutationId` (daemon idempotent dedup), and `tab_sync`
 *      reconciliation.
 *)
EXTENDS Integers, Sequences, FiniteSets, TLC

CONSTANTS
    Mutations,      \* Finite set of clientMutationIds, e.g. {"m1", "m2"}
    MaxQueue,       \* Maximum queued prompts on the tab
    MaxInFlightWs,  \* Maximum queued WebSocket frames in flight
    MaxRetries      \* Maximum manual retries per failed mutation

MutationSymmetry == Permutations(Mutations)

NONE == "NONE"
MaxMsgs == Cardinality(Mutations)

VARIABLES
    \* Daemon (authoritative) state for a single active tab
    serverWorking,  \* BOOLEAN (FALSE = idle/done, TRUE = working)
    serverDone,     \* BOOLEAN (TRUE iff daemon explicitly marked tab DONE with empty queue)
    serverMsgs,     \* Seq([ id: 1..MaxMsgs, muts: SUBSET Mutations ])
    serverQueue,    \* Seq(Mutations)
    serverTabRev,   \* Monotonic daemon tab revision (models TabRecord.(seq, updatedAt))

    \* In-flight HTTP call state per mutation
    httpState,      \* [ Mutations -> HttpState ]

    \* Ordered WebSocket FIFO from daemon -> client
    wsFifo,         \* Seq(WsFrame), Len(wsFifo) <= MaxInFlightWs

    \* Client (WorkspaceStore + OutgoingPromptController) state
    clientWorking,       \* BOOLEAN
    clientDone,          \* BOOLEAN (mirrors TabRecord.status == DONE on client)
    clientUnansweredMsg, \* BOOLEAN (TRUE after msg_created(USER) before tab_updated/turn finish)
    clientMsgs,          \* Seq([ id: 1..MaxMsgs, muts: SUBSET Mutations ])
    clientQueue,         \* Seq(Mutations)
    clientTabRev,        \* Highest daemon tab revision applied on client
    clientPending,       \* [ Mutations -> PendingEntry ]
    usedMutations,       \* SUBSET Mutations
    retryCount,          \* [ Mutations -> 0..MaxRetries ]

    \* Ghost variable: mutations that reached CONFIRMED_AWAITING_SYNC or were
    \* reconciled into authoritative clientMsgs / clientQueue.
    everConfirmed        \* SUBSET Mutations

vars == <<
    serverWorking, serverDone, serverMsgs, serverQueue, serverTabRev,
    httpState, wsFifo,
    clientWorking, clientDone, clientUnansweredMsg, clientMsgs, clientQueue,
    clientTabRev, clientPending, usedMutations, retryCount, everConfirmed
>>

-----------------------------------------------------------------------------
(* Pure helpers *)

EmptyPending ==
    [ status |-> "none", target |-> "none", op |-> "none", serverMsgId |-> 0 ]

SeqToSet(s) == { s[i] : i \in 1..Len(s) }

MsgMutUnion(msgs) == UNION { msgs[i].muts : i \in 1..Len(msgs) }

HasMsgId(msgs, id) == \E i \in 1..Len(msgs) : msgs[i].id = id

FindMsgWithMut(msgs, m) ==
    IF \E i \in 1..Len(msgs) : m \in msgs[i].muts
    THEN CHOOSE i \in 1..Len(msgs) : m \in msgs[i].muts
    ELSE 0

InQueue(q, m) == \E i \in 1..Len(q) : q[i] = m

AppendMsgIfAbsent(msgs, msg) ==
    IF HasMsgId(msgs, msg.id) THEN msgs ELSE Append(msgs, msg)

(* reconcilePendingOutgoingForTab in PendingOutgoingMessage.kt *)
ReconcilePending(pending, msgs, q) ==
    LET confirmedMuts == MsgMutUnion(msgs) \cup SeqToSet(q)
        confirmedIds  == { msgs[i].id : i \in 1..Len(msgs) }
    IN [ m \in Mutations |->
           LET p == pending[m]
           IN IF p.status = "none" THEN p
              ELSE IF m \in confirmedMuts \/ (p.serverMsgId # 0 /\ p.serverMsgId \in confirmedIds)
                   THEN EmptyPending
                   ELSE p ]

ReconciledSet(msgs, q) == MsgMutUnion(msgs) \cup SeqToSet(q)

ClientMarksFinished ==
    /\ clientDone
    /\ ~clientWorking
    /\ ~clientUnansweredMsg
    /\ Len(clientQueue) = 0
    /\ \A m \in Mutations : clientPending[m].status = "none"

HasUnreadWorkingWs ==
    \E i \in 1..Len(wsFifo) :
        (wsFifo[i].kind = "msg_created")
        \/ (wsFifo[i].kind = "tab_updated" /\ (wsFifo[i].working \/ Len(wsFifo[i].queue) > 0))

-----------------------------------------------------------------------------
(* Initial state *)

Init ==
    /\ serverWorking       = FALSE
    /\ serverDone          = FALSE
    /\ serverMsgs          = <<>>
    /\ serverQueue         = <<>>
    /\ serverTabRev        = 0
    /\ httpState           = [ m \in Mutations |-> [ kind |-> "none" ] ]
    /\ wsFifo              = <<>>
    /\ clientWorking       = FALSE
    /\ clientDone          = FALSE
    /\ clientUnansweredMsg = FALSE
    /\ clientMsgs          = <<>>
    /\ clientQueue         = <<>>
    /\ clientTabRev        = 0
    /\ clientPending       = [ m \in Mutations |-> EmptyPending ]
    /\ usedMutations       = {}
    /\ retryCount          = [ m \in Mutations |-> 0 ]
    /\ everConfirmed       = {}

-----------------------------------------------------------------------------
(* Client Actions *)

(* 1. User submits a new prompt (POST /messages) with a fresh clientMutationId. *)
ClientStartSend(m) ==
    /\ m \notin usedMutations
    /\ httpState[m].kind = "none"
    /\ clientPending[m].status = "none"
    /\ LET target == IF clientWorking THEN "queue" ELSE "message"
       IN
       /\ usedMutations' = usedMutations \cup {m}
       /\ httpState'     = [ httpState EXCEPT ![m] = [ kind |-> "req", op |-> "send" ] ]
       /\ clientPending' = [ clientPending EXCEPT ![m] =
                               [ status |-> "sending", target |-> target,
                                 op |-> "send", serverMsgId |-> 0 ] ]
    /\ UNCHANGED << serverWorking, serverDone, serverMsgs, serverQueue, serverTabRev, wsFifo,
                    clientWorking, clientDone, clientUnansweredMsg, clientMsgs, clientQueue,
                    clientTabRev, retryCount, everConfirmed >>

(* 2. User triggers interrupt-with-prompt (POST /interrupt) targeting the queue tray. *)
ClientStartInterruptPrompt(m, processQueue) ==
    /\ m \notin usedMutations
    /\ httpState[m].kind = "none"
    /\ clientPending[m].status = "none"
    /\ clientWorking
    /\ LET op == IF processQueue THEN "interrupt_drain" ELSE "interrupt_queue"
       IN
       /\ usedMutations' = usedMutations \cup {m}
       /\ httpState'     = [ httpState EXCEPT ![m] = [ kind |-> "req", op |-> op ] ]
       /\ clientPending' = [ clientPending EXCEPT ![m] =
                               [ status |-> "sending", target |-> "queue",
                                 op |-> op, serverMsgId |-> 0 ] ]
    /\ UNCHANGED << serverWorking, serverDone, serverMsgs, serverQueue, serverTabRev, wsFifo,
                    clientWorking, clientDone, clientUnansweredMsg, clientMsgs, clientQueue,
                    clientTabRev, retryCount, everConfirmed >>

(* 3. User manually retries a FAILED pending item reusing the exact same clientMutationId. *)
ClientRetryFailed(m) ==
    /\ clientPending[m].status = "failed"
    /\ httpState[m].kind = "none"
    /\ retryCount[m] < MaxRetries
    /\ LET prev == clientPending[m]
       IN
       /\ retryCount'    = [ retryCount EXCEPT ![m] = @ + 1 ]
       /\ httpState'     = [ httpState EXCEPT ![m] = [ kind |-> "req", op |-> prev.op ] ]
       /\ clientPending' = [ clientPending EXCEPT ![m] = [ prev EXCEPT !.status = "sending" ] ]
    /\ UNCHANGED << serverWorking, serverDone, serverMsgs, serverQueue, serverTabRev, wsFifo,
                    clientWorking, clientDone, clientUnansweredMsg, clientMsgs, clientQueue,
                    clientTabRev, usedMutations, everConfirmed >>

(* 4. User dismisses a FAILED pending item. *)
ClientDismissFailed(m) ==
    /\ clientPending[m].status = "failed"
    /\ httpState[m].kind = "none"
    /\ clientPending' = [ clientPending EXCEPT ![m] = EmptyPending ]
    /\ UNCHANGED << serverWorking, serverDone, serverMsgs, serverQueue, serverTabRev, httpState,
                    wsFifo, clientWorking, clientDone, clientUnansweredMsg, clientMsgs,
                    clientQueue, clientTabRev, usedMutations, retryCount, everConfirmed >>

(* 5. Client receives HTTP 200 response for mutation m (may arrive before OR after WS!). *)
ClientReceiveHttpOk(m) ==
    /\ httpState[m].kind \in {"resp_msg", "resp_queued", "resp_cleared"}
    /\ LET resp == httpState[m]
       IN
       /\ httpState' = [ httpState EXCEPT ![m] = [ kind |-> "none" ] ]
       /\ IF resp.kind = "resp_msg" THEN
              LET mid     == resp.msgId
                  already == m \in ReconciledSet(clientMsgs, clientQueue)
                             \/ HasMsgId(clientMsgs, mid)
                  cur     == clientPending[m]
                  nextP   ==
                      IF cur.status = "none" THEN cur
                      ELSE IF already THEN EmptyPending
                      ELSE [ cur EXCEPT !.status = "confirmed", !.serverMsgId = mid ]
              IN
              /\ clientPending' = [ clientPending EXCEPT ![m] = nextP ]
              /\ everConfirmed' = everConfirmed \cup {m}
              /\ UNCHANGED << clientWorking, clientDone, clientUnansweredMsg,
                              clientMsgs, clientQueue, clientTabRev >>
          ELSE
              \* resp_queued or resp_cleared: applyTabReplaced(resp.tab) guarded by tab revision
              \* (so a delayed HTTP response never resurrects already-drained queued messages!).
              LET isStale     == resp.tabRev < clientTabRev
                  nextQueue   == IF isStale THEN clientQueue ELSE resp.queue
                  nextWorking == IF isStale THEN clientWorking ELSE resp.working
                  nextDone    == IF isStale THEN clientDone ELSE resp.done
                  nextRev     == IF isStale THEN clientTabRev ELSE resp.tabRev
                  reconciled  == ReconcilePending(clientPending, clientMsgs, nextQueue)
                  cleared     == [ reconciled EXCEPT ![m] = EmptyPending ]
              IN
              /\ clientWorking'       = nextWorking
              /\ clientDone'          = nextDone
              /\ clientUnansweredMsg' = IF ~isStale /\ nextDone THEN FALSE ELSE clientUnansweredMsg
              /\ clientQueue'         = nextQueue
              /\ clientTabRev'        = nextRev
              /\ clientPending'       = cleared
              /\ everConfirmed'       = everConfirmed \cup {m} \cup ReconciledSet(clientMsgs, nextQueue)
              /\ UNCHANGED << clientMsgs >>
    /\ UNCHANGED << serverWorking, serverDone, serverMsgs, serverQueue, serverTabRev, wsFifo,
                    usedMutations, retryCount >>

(* 6. Client observes HTTP network error / timeout (may happen before OR after server commit!). *)
ClientReceiveHttpFail(m) ==
    /\ httpState[m].kind \in {"req", "resp_msg", "resp_queued", "resp_cleared"}
    /\ httpState' = [ httpState EXCEPT ![m] = [ kind |-> "none" ] ]
    /\ LET cur == clientPending[m]
       IN
       \* markPendingOutgoingItemFailed ignores missing items and CONFIRMED_AWAITING_SYNC items.
       /\ clientPending' =
              IF cur.status = "sending"
              THEN [ clientPending EXCEPT ![m] = [ cur EXCEPT !.status = "failed" ] ]
              ELSE clientPending
    /\ UNCHANGED << serverWorking, serverDone, serverMsgs, serverQueue, serverTabRev, wsFifo,
                    clientWorking, clientDone, clientUnansweredMsg, clientMsgs, clientQueue,
                    clientTabRev, usedMutations, retryCount, everConfirmed >>

(* 7. Client consumes Head(wsFifo) in strict WS FIFO order and reconciles pending outgoing. *)
ClientDeliverWs ==
    /\ Len(wsFifo) > 0
    /\ LET f == Head(wsFifo)
       IN
       /\ wsFifo' = Tail(wsFifo)
       /\ IF f.kind = "msg_created" THEN
              LET nextMsgs == AppendMsgIfAbsent(clientMsgs, f.msg)
                  nextP    == ReconcilePending(clientPending, nextMsgs, clientQueue)
              IN
              /\ clientMsgs'          = nextMsgs
              /\ clientUnansweredMsg' = TRUE
              /\ clientPending'       = nextP
              /\ everConfirmed'       = everConfirmed \cup ReconciledSet(nextMsgs, clientQueue)
              /\ UNCHANGED << clientWorking, clientDone, clientQueue, clientTabRev >>
          ELSE
              \* tab_updated (always authoritative on ordered WS; never regresses clientTabRev)
              LET nextP == ReconcilePending(clientPending, clientMsgs, f.queue)
              IN
              /\ clientWorking'       = f.working
              /\ clientDone'          = f.done
              /\ clientUnansweredMsg' = IF f.done THEN FALSE ELSE clientUnansweredMsg
              /\ clientQueue'         = f.queue
              /\ clientTabRev'        = IF f.tabRev > clientTabRev THEN f.tabRev ELSE clientTabRev
              /\ clientPending'       = nextP
              /\ everConfirmed'       = everConfirmed \cup ReconciledSet(clientMsgs, f.queue)
              /\ UNCHANGED << clientMsgs >>
    /\ UNCHANGED << serverWorking, serverDone, serverMsgs, serverQueue, serverTabRev, httpState,
                    usedMutations, retryCount >>

(* 8. Client receives an authoritative tab_sync snapshot (e.g. after reconnect/foreground). *)
ClientTabSync ==
    /\ wsFifo = <<>>
    /\ LET nextP == ReconcilePending(clientPending, serverMsgs, serverQueue)
       IN
       /\ clientWorking'       = serverWorking
       /\ clientDone'          = serverDone
       /\ clientUnansweredMsg' = FALSE
       /\ clientMsgs'          = serverMsgs
       /\ clientQueue'         = serverQueue
       /\ clientTabRev'        = serverTabRev
       /\ clientPending'       = nextP
       /\ everConfirmed'       = everConfirmed \cup ReconciledSet(serverMsgs, serverQueue)
    /\ UNCHANGED << serverWorking, serverDone, serverMsgs, serverQueue, serverTabRev, httpState,
                    wsFifo, usedMutations, retryCount >>

-----------------------------------------------------------------------------
(* Daemon Actions *)

(* 9. Daemon handles POST /messages (submit_message + TabMutationDedup). *)
ServerHandleSend(m) ==
    /\ httpState[m].kind = "req"
    /\ httpState[m].op = "send"
    /\ LET existingMsgIdx == FindMsgWithMut(serverMsgs, m)
       IN
       IF existingMsgIdx # 0 THEN
           \* Idempotent dedup hit: mutation already committed in serverMsgs.
           /\ httpState' = [ httpState EXCEPT ![m] =
                               [ kind |-> "resp_msg", msgId |-> serverMsgs[existingMsgIdx].id ] ]
           /\ UNCHANGED << serverWorking, serverDone, serverMsgs, serverQueue, serverTabRev, wsFifo >>
       ELSE IF InQueue(serverQueue, m) THEN
           \* Idempotent dedup hit: mutation already present in serverQueue.
           /\ httpState' = [ httpState EXCEPT ![m] =
                               [ kind |-> "resp_queued", queue |-> serverQueue,
                                 working |-> serverWorking, done |-> serverDone,
                                 tabRev |-> serverTabRev ] ]
           /\ UNCHANGED << serverWorking, serverDone, serverMsgs, serverQueue, serverTabRev, wsFifo >>
       ELSE IF serverWorking THEN
           \* Tab is working -> enqueue onto serverQueue.
           /\ Len(serverQueue) < MaxQueue
           /\ Len(wsFifo) + 1 <= MaxInFlightWs
           /\ LET nextQueue == Append(serverQueue, m)
                  nextRev   == serverTabRev + 1
                  tabEv     == [ kind |-> "tab_updated", working |-> TRUE, done |-> FALSE,
                                 queue |-> nextQueue, tabRev |-> nextRev ]
              IN
              /\ serverDone'   = FALSE
              /\ serverQueue'  = nextQueue
              /\ serverTabRev' = nextRev
              /\ wsFifo'       = Append(wsFifo, tabEv)
              /\ httpState'    = [ httpState EXCEPT ![m] =
                                     [ kind |-> "resp_queued", queue |-> nextQueue,
                                       working |-> TRUE, done |-> FALSE, tabRev |-> nextRev ] ]
              /\ UNCHANGED << serverWorking, serverMsgs >>
       ELSE
           \* Tab is idle/done -> drain any existing queue + m into a single turn immediately.
           /\ Len(serverMsgs) < MaxMsgs
           /\ Len(wsFifo) + 2 <= MaxInFlightWs
           /\ LET newId   == Len(serverMsgs) + 1
                  nextRev == serverTabRev + 1
                  mutSet  == SeqToSet(serverQueue) \cup {m}
                  newMsg  == [ id |-> newId, muts |-> mutSet ]
                  msgEv   == [ kind |-> "msg_created", msg |-> newMsg ]
                  tabEv   == [ kind |-> "tab_updated", working |-> TRUE, done |-> FALSE,
                               queue |-> <<>>, tabRev |-> nextRev ]
              IN
              /\ serverWorking' = TRUE
              /\ serverDone'    = FALSE
              /\ serverMsgs'    = Append(serverMsgs, newMsg)
              /\ serverQueue'   = <<>>
              /\ serverTabRev'  = nextRev
              /\ wsFifo'        = Append(Append(wsFifo, msgEv), tabEv)
              /\ httpState'     = [ httpState EXCEPT ![m] = [ kind |-> "resp_msg", msgId |-> newId ] ]
    /\ UNCHANGED << clientWorking, clientDone, clientUnansweredMsg, clientMsgs, clientQueue,
                    clientTabRev, clientPending, usedMutations, retryCount, everConfirmed >>

(* 10. Daemon handles POST /interrupt with prompt (processQueue = TRUE or FALSE). *)
ServerHandleInterrupt(m) ==
    /\ httpState[m].kind = "req"
    /\ httpState[m].op \in {"interrupt_drain", "interrupt_queue"}
    /\ LET op             == httpState[m].op
           existingMsgIdx == FindMsgWithMut(serverMsgs, m)
       IN
       IF existingMsgIdx # 0 \/ InQueue(serverQueue, m) THEN
           \* Idempotent dedup hit: return current tab without duplicating.
           /\ httpState' = [ httpState EXCEPT ![m] =
                               [ kind |-> "resp_cleared", queue |-> serverQueue,
                                 working |-> serverWorking, done |-> serverDone,
                                 tabRev |-> serverTabRev ] ]
           /\ UNCHANGED << serverWorking, serverDone, serverMsgs, serverQueue, serverTabRev, wsFifo >>
       ELSE IF op = "interrupt_drain" THEN
           \* Interrupt active turn and immediately combine existing queue + m into next turn.
           /\ Len(serverMsgs) < MaxMsgs
           /\ Len(wsFifo) + 2 <= MaxInFlightWs
           /\ LET newId   == Len(serverMsgs) + 1
                  nextRev == serverTabRev + 1
                  mutSet  == SeqToSet(serverQueue) \cup {m}
                  newMsg  == [ id |-> newId, muts |-> mutSet ]
                  msgEv   == [ kind |-> "msg_created", msg |-> newMsg ]
                  tabEv   == [ kind |-> "tab_updated", working |-> TRUE, done |-> FALSE,
                               queue |-> <<>>, tabRev |-> nextRev ]
              IN
              /\ serverWorking' = TRUE
              /\ serverDone'    = FALSE
              /\ serverMsgs'    = Append(serverMsgs, newMsg)
              /\ serverQueue'   = <<>>
              /\ serverTabRev'  = nextRev
              /\ wsFifo'        = Append(Append(wsFifo, msgEv), tabEv)
              /\ httpState'     = [ httpState EXCEPT ![m] =
                                      [ kind |-> "resp_cleared", queue |-> <<>>,
                                        working |-> TRUE, done |-> FALSE, tabRev |-> nextRev ] ]
       ELSE
           \* interrupt_queue (processQueue=FALSE): stop active turn and keep m queued (idle, NOT done).
           /\ Len(serverQueue) < MaxQueue
           /\ Len(wsFifo) + 1 <= MaxInFlightWs
           /\ LET nextQueue == Append(serverQueue, m)
                  nextRev   == serverTabRev + 1
                  tabEv     == [ kind |-> "tab_updated", working |-> FALSE, done |-> FALSE,
                                 queue |-> nextQueue, tabRev |-> nextRev ]
              IN
              /\ serverWorking' = FALSE
              /\ serverDone'    = FALSE
              /\ serverQueue'   = nextQueue
              /\ serverTabRev'  = nextRev
              /\ wsFifo'        = Append(wsFifo, tabEv)
              /\ httpState'     = [ httpState EXCEPT ![m] =
                                      [ kind |-> "resp_queued", queue |-> nextQueue,
                                        working |-> FALSE, done |-> FALSE, tabRev |-> nextRev ] ]
              /\ UNCHANGED << serverMsgs >>
    /\ UNCHANGED << clientWorking, clientDone, clientUnansweredMsg, clientMsgs, clientQueue,
                    clientTabRev, clientPending, usedMutations, retryCount, everConfirmed >>

(* 11. Active turn finishes: if queue is non-empty, drain all queued prompts without ever marking DONE. *)
ServerCompleteTurn ==
    /\ serverWorking
    /\ IF Len(serverQueue) = 0 THEN
           /\ Len(wsFifo) + 1 <= MaxInFlightWs
           /\ LET nextRev == serverTabRev + 1
              IN
              /\ serverWorking' = FALSE
              /\ serverDone'    = TRUE
              /\ serverTabRev'  = nextRev
              /\ wsFifo'        = Append(wsFifo, [ kind |-> "tab_updated", working |-> FALSE,
                                                   done |-> TRUE, queue |-> <<>>, tabRev |-> nextRev ])
              /\ UNCHANGED << serverMsgs, serverQueue >>
       ELSE
           /\ Len(serverMsgs) < MaxMsgs
           /\ Len(wsFifo) + 2 <= MaxInFlightWs
           /\ LET newId   == Len(serverMsgs) + 1
                  nextRev == serverTabRev + 1
                  mutSet  == SeqToSet(serverQueue)
                  newMsg  == [ id |-> newId, muts |-> mutSet ]
                  msgEv   == [ kind |-> "msg_created", msg |-> newMsg ]
                  tabEv   == [ kind |-> "tab_updated", working |-> TRUE, done |-> FALSE,
                               queue |-> <<>>, tabRev |-> nextRev ]
              IN
              /\ serverWorking' = TRUE
              /\ serverDone'    = FALSE
              /\ serverMsgs'    = Append(serverMsgs, newMsg)
              /\ serverQueue'   = <<>>
              /\ serverTabRev'  = nextRev
              /\ wsFifo'        = Append(Append(wsFifo, msgEv), tabEv)
    /\ UNCHANGED << httpState, clientWorking, clientDone, clientUnansweredMsg, clientMsgs,
                    clientQueue, clientTabRev, clientPending, usedMutations, retryCount, everConfirmed >>

Next ==
    \/ \E m \in Mutations : ClientStartSend(m)
    \/ \E m \in Mutations, pq \in BOOLEAN : ClientStartInterruptPrompt(m, pq)
    \/ \E m \in Mutations : ClientRetryFailed(m)
    \/ \E m \in Mutations : ClientDismissFailed(m)
    \/ \E m \in Mutations : ClientReceiveHttpOk(m)
    \/ \E m \in Mutations : ClientReceiveHttpFail(m)
    \/ ClientDeliverWs
    \/ ClientTabSync
    \/ \E m \in Mutations : ServerHandleSend(m)
    \/ \E m \in Mutations : ServerHandleInterrupt(m)
    \/ ServerCompleteTurn

Spec == Init /\ [][Next]_vars

-----------------------------------------------------------------------------
(* Safety Invariants *)

TypeOK ==
    /\ serverWorking \in BOOLEAN
    /\ serverDone \in BOOLEAN
    /\ clientWorking \in BOOLEAN
    /\ clientDone \in BOOLEAN
    /\ clientUnansweredMsg \in BOOLEAN
    /\ Len(serverMsgs) <= MaxMsgs
    /\ Len(clientMsgs) <= MaxMsgs
    /\ Len(serverQueue) <= MaxQueue
    /\ Len(clientQueue) <= MaxQueue
    /\ Len(wsFifo) <= MaxInFlightWs
    /\ usedMutations \subseteq Mutations
    /\ everConfirmed \subseteq Mutations
    /\ \A m \in Mutations : retryCount[m] \in 0..MaxRetries
    /\ \A m \in Mutations : clientPending[m].status \in {"none", "sending", "confirmed", "failed"}

(*
 * Daemon invariant: server never marks a tab DONE while a turn is working or
 * queued follow-up work is pending.
 *)
ServerNeverDoneWhileWorkingOrQueued ==
    serverDone => (~serverWorking /\ Len(serverQueue) = 0)

(*
 * Client invariant: the app never marks a tab finished while working, queued,
 * holding any pending/failed optimistic prompt, or awaiting the assistant turn
 * after a user message arrived; and whenever no unread WS work-start frame is
 * still in flight, finished implies the daemon is neither working nor queued.
 *)
NeverFinishedWhileWorkingOrPending ==
    /\ ClientMarksFinished =>
           /\ ~clientWorking
           /\ Len(clientQueue) = 0
           /\ ~clientUnansweredMsg
           /\ \A m \in Mutations : clientPending[m].status = "none"
    /\ (ClientMarksFinished /\ ~HasUnreadWorkingWs) =>
           /\ serverDone
           /\ ~serverWorking
           /\ Len(serverQueue) = 0

(*
 * Daemon TabMutationDedup invariant:
 * Every clientMutationId appears at most once across all authoritative server
 * messages (including mergedClientMutationIds) and queued prompts.
 *)
ServerMutationDedup ==
    /\ \A i, j \in 1..Len(serverMsgs) :
           i # j => (serverMsgs[i].muts \cap serverMsgs[j].muts = {})
    /\ \A i, j \in 1..Len(serverQueue) :
           i # j => serverQueue[i] # serverQueue[j]
    /\ (MsgMutUnion(serverMsgs) \cap SeqToSet(serverQueue)) = {}

(*
 * Zero-duplicate visible bubble / queue row invariant on the client:
 * - No clientMutationId appears twice across clientMsgs or twice inside clientQueue.
 * - No pending optimistic entry coexists with an authoritative message or queued row
 *   for the same clientMutationId. (Brief overlap between clientMsgs and clientQueue
 *   between MessageCreated and the immediately following TabUpdated frame is expected
 *   and cleared before convergence, verified by SettledConvergence + ServerMutationDedup.)
 *)
NoDuplicateVisibleMutation ==
    /\ \A i, j \in 1..Len(clientMsgs) :
           i # j => (clientMsgs[i].muts \cap clientMsgs[j].muts = {})
    /\ \A i, j \in 1..Len(clientQueue) :
           i # j => clientQueue[i] # clientQueue[j]
    /\ \A m \in Mutations :
           clientPending[m].status # "none" =>
               /\ m \notin MsgMutUnion(clientMsgs)
               /\ ~InQueue(clientQueue, m)

(*
 * Once a mutation is confirmed by HTTP or reconciled via WS/tab_sync, a late or
 * racing failure can never flip it back into FAILED.
 *)
ConfirmedNeverRegressesToFailed ==
    \A m \in everConfirmed : clientPending[m].status # "failed"

(*
 * Every committed message in clientMsgs exists identically on the daemon.
 *)
ClientMsgsSubsetOfServer ==
    \A i \in 1..Len(clientMsgs) :
        \E j \in 1..Len(serverMsgs) : serverMsgs[j] = clientMsgs[i]

(*
 * Whenever all HTTP calls have completed, WS FIFO is drained, and no failed
 * pending item remains, clientPending is completely empty (no stuck optimistic
 * ghosts) and client authoritative state equals the daemon's exact state.
 *)
SettledConvergence ==
    (/\ \A m \in Mutations : httpState[m].kind = "none"
     /\ wsFifo = <<>>
     /\ \A m \in Mutations : clientPending[m].status # "failed") =>
        /\ \A m \in Mutations : clientPending[m].status = "none"
        /\ clientMsgs = serverMsgs
        /\ clientQueue = serverQueue
        /\ clientWorking = serverWorking
        /\ clientDone = serverDone
        /\ ClientMarksFinished = serverDone

(*
 * Once a mutation (including interruptTab) is FAILED, no reconnect, snapshot,
 * tab_sync, WS frame, or HTTP event may transition it back to SENDING without an
 * explicit user retry (ClientRetryFailed, which increments retryCount).
 *)
FailedNeverAutoRetries ==
    [][\A m \in Mutations :
          (clientPending[m].status = "failed" /\ clientPending'[m].status = "sending") =>
              /\ retryCount'[m] = retryCount[m] + 1
              /\ httpState'[m].kind = "req"]_vars

=============================================================================
