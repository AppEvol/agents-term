---------------------------- MODULE TabHistorySync ----------------------------
(*
 * Formal TLA+ specification of AgentsTerm's 3-plane Codex-inspired sequenced
 * chat sync protocol (#387):
 *   - daemon/src/store/messages.rs, tab_messages.rs (per-tab monotonic seq + per-message updated_seq)
 *   - daemon/src/server/ws.rs (atomic tab_subscribe -> tab_sync on WS FIFO)
 *   - android/core/sync/src/main/java/com/appevol/agentsterm/sync/TabMessageSyncTracker.kt
 *   - android/core/data/src/main/java/com/appevol/agentsterm/data/PendingDeltaBuffer.kt
 *   - android/core/sync/src/main/java/com/appevol/agentsterm/sync/AgentsTermRepository.kt
 *
 * Models:
 *   1. Workspace Plane: tab_created, tab_deleted, reconnect snapshot.
 *   2. Active-Tab Live Tail on a single ordered WebSocket FIFO (`wsFifo`):
 *      - Client sends `tab_subscribe(tabId, syncId, afterSeq)` or `tab_unsubscribe`.
 *      - Daemon atomically switches `serverSub` and enqueues `tab_sync` onto `wsFifo`
 *        strictly before any subsequent live frames for that tab.
 *      - Unsubscribed background tabs emit zero live-tail frames.
 *      - Rapid A -> B -> A tab switches can leave older `tab_sync` and live frames
 *        in-flight on `wsFifo`; `syncId` + `clientSub` drop stale frames cleanly.
 *   3. Client-side PendingDeltaBuffer throttling for the active subscribed tab.
 *)
EXTENDS Integers, Sequences, FiniteSets, TLC

CONSTANTS
    Tabs,           \* Finite set of tab IDs, e.g. {"t1", "t2"}
    MaxMsgs,        \* Maximum messages per tab (IDs 1..MaxMsgs)
    MaxLen,         \* Maximum streaming text/thinking length per message
    MaxGen,         \* Maximum connection generation count
    MaxInFlight     \* Maximum queued frames on the ordered WebSocket FIFO

TabSymmetry == Permutations(Tabs)

NONE == "NONE"

\* Upper bound on per-tab sequence numbers: per message at most 1 create + 2*MaxLen deltas + 1 finish.
MaxSeq == MaxMsgs * (2 * MaxLen + 2)

\* Finite ring of syncIds large enough to guarantee uniqueness across all in-flight frames.
SyncIdRingSize == MaxInFlight + 2
SyncIds == 1..SyncIdRingSize

MsgRecord ==
    [ id         : 1..MaxMsgs,
      status     : {"streaming", "done"},
      textLen    : 0..MaxLen,
      thinkLen   : 0..MaxLen,
      updatedSeq : 1..MaxSeq ]

MsgContent(m) ==
    [ id       |-> m.id,
      status   |-> m.status,
      textLen  |-> m.textLen,
      thinkLen |-> m.thinkLen ]

SeqContent(s) ==
    [ i \in 1..Len(s) |-> MsgContent(s[i]) ]

ClientMsgRecord ==
    [ id       : 1..MaxMsgs,
      status   : {"streaming", "done"},
      textLen  : 0..MaxLen,
      thinkLen : 0..MaxLen ]

VARIABLES
    \* Daemon (authoritative) state
    serverTabs,     \* SUBSET Tabs
    usedTabs,       \* SUBSET Tabs (UUIDs are never reused after deletion)
    serverMsgs,     \* [Tabs -> Seq(MsgRecord)]
    serverSeq,      \* [Tabs -> 0..MaxSeq]
    serverSub,      \* Tabs \cup {NONE} (tab currently subscribed on daemon socket)

    \* Ordered WebSocket FIFO from daemon -> client
    wsFifo,         \* Seq(WsFrame) with Len(wsFifo) <= MaxInFlight

    \* Client connection & active-tab subscription state
    connected,      \* BOOLEAN (WebSocket transport open)
    hasLiveSnapshot,\* BOOLEAN (authoritative Snapshot received for current connection)
    gen,            \* 1..MaxGen
    clientTabs,     \* SUBSET Tabs
    clientTabStatus,\* [Tabs -> {"idle", "working", "done"}]
    clientTabSeq,   \* [Tabs -> 0..MaxSeq]
    selectedTab,    \* Tabs \cup {NONE}
    syncedTabs,     \* SUBSET Tabs
    loadingTabs,    \* SUBSET Tabs
    appliedSeq,     \* [Tabs -> -1..MaxSeq] (-1 = unsynced / unknown)
    clientMsgs,     \* [Tabs -> Seq(ClientMsgRecord)]
    clientSub,      \* Tabs \cup {NONE} (tab client is subscribed to on active WS)
    pendingSyncId,  \* 0..SyncIdRingSize (0 = no tab_sync pending)
    nextSyncId,     \* 0..SyncIdRingSize

    \* Client PendingDeltaBuffer state (throttling for active subscribed tab)
    bufMsgId,       \* [Tabs -> 0..MaxMsgs] (0 = no buffered delta)
    bufText,        \* [Tabs -> 0..MaxLen]
    bufThink,       \* [Tabs -> 0..MaxLen]
    bufSeq,         \* [Tabs -> 0..MaxSeq] (0 = no buffered delta)

    \* Ghost variables: highest effective streaming lengths observed per tab
    \* within the current connection generation (used for NoDeltaRegression).
    obsMsgId,       \* [Tabs -> 0..MaxMsgs]
    obsText,        \* [Tabs -> 0..MaxLen]
    obsThink        \* [Tabs -> 0..MaxLen]

vars == <<
    serverTabs, usedTabs, serverMsgs, serverSeq, serverSub,
    wsFifo,
    connected, hasLiveSnapshot, gen, clientTabs, clientTabStatus, clientTabSeq,
    selectedTab, syncedTabs, loadingTabs,
    appliedSeq, clientMsgs, clientSub, pendingSyncId, nextSyncId,
    bufMsgId, bufText, bufThink, bufSeq,
    obsMsgId, obsText, obsThink
>>

-----------------------------------------------------------------------------
(* Pure helpers *)

Max(a, b) == IF a >= b THEN a ELSE b

LastMsg(s) == s[Len(s)]

HasMsgId(s, id) == \E i \in 1..Len(s) : s[i].id = id

IndexOfMsgId(s, id) == CHOOSE i \in 1..Len(s) : s[i].id = id

EffectiveSeq(t) ==
    IF appliedSeq[t] = -1 THEN -1
    ELSE Max(appliedSeq[t], bufSeq[t])

ApplyBufToSeq(s, bId, bTxt, bThk) ==
    IF bId = 0 \/ ~HasMsgId(s, bId) THEN s
    ELSE
        LET idx == IndexOfMsgId(s, bId)
            m   == s[idx]
        IN [ s EXCEPT ![idx] =
               [ m EXCEPT !.textLen  = m.textLen + bTxt,
                          !.thinkLen = m.thinkLen + bThk ] ]

EffectiveClientMsgs(t) ==
    ApplyBufToSeq(clientMsgs[t], bufMsgId[t], bufText[t], bufThink[t])

FirstChangedIndex(s, afterSeq) ==
    IF \E i \in 1..Len(s) : s[i].updatedSeq > afterSeq THEN
        CHOOSE i \in 1..Len(s) :
            s[i].updatedSeq > afterSeq /\ \A j \in 1..(i - 1) : s[j].updatedSeq <= afterSeq
    ELSE 0

ServerTabStatus(t) ==
    IF t \notin serverTabs \/ Len(serverMsgs[t]) = 0 THEN "idle"
    ELSE IF LastMsg(serverMsgs[t]).status = "streaming" THEN "working"
    ELSE "done"

ClientHasStreamingTail(t) ==
    LET eff == EffectiveClientMsgs(t)
    IN Len(eff) > 0 /\ LastMsg(eff).status = "streaming"

ClientTabFinishedUnclear(t) ==
    \/ ~connected
    \/ ~hasLiveSnapshot
    \/ (selectedTab = t /\ (
            t \notin syncedTabs
         \/ t \in loadingTabs
         \/ clientSub # t
         \/ pendingSyncId # 0
         \/ EffectiveSeq(t) < clientTabSeq[t]
         \/ ClientHasStreamingTail(t)))
    \/ (selectedTab # t /\ (
            t \in loadingTabs
         \/ (ClientHasStreamingTail(t)
             /\ (EffectiveSeq(t) = -1 \/ EffectiveSeq(t) >= clientTabSeq[t]))))

ClientMarksFinished(t) ==
    /\ t \in clientTabs
    /\ clientTabStatus[t] = "done"
    /\ ~ClientTabFinishedUnclear(t)

(* Daemon tab_sync response builder: up_to_date | delta | reset *)
BuildTabSync(t, sid, s, tabSeq, tabStatus, afterSeq) ==
    IF afterSeq = -1 \/ afterSeq > tabSeq THEN
        [ kind      |-> "tab_sync",
          tab       |-> t,
          syncId    |-> sid,
          mode      |-> "reset",
          snapSeq   |-> tabSeq,
          tabStatus |-> tabStatus,
          prevMsgId |-> 0,
          snapMsgs  |-> SeqContent(s) ]
    ELSE IF afterSeq = tabSeq THEN
        [ kind      |-> "tab_sync",
          tab       |-> t,
          syncId    |-> sid,
          mode      |-> "up_to_date",
          snapSeq   |-> tabSeq,
          tabStatus |-> tabStatus,
          prevMsgId |-> IF Len(s) > 0 THEN LastMsg(s).id ELSE 0,
          snapMsgs  |-> <<>> ]
    ELSE
        LET pos == FirstChangedIndex(s, afterSeq)
        IN IF pos = 0 THEN
               [ kind      |-> "tab_sync",
                 tab       |-> t,
                 syncId    |-> sid,
                 mode      |-> "up_to_date",
                 snapSeq   |-> tabSeq,
                 tabStatus |-> tabStatus,
                 prevMsgId |-> IF Len(s) > 0 THEN LastMsg(s).id ELSE 0,
                 snapMsgs  |-> <<>> ]
           ELSE
               [ kind      |-> "tab_sync",
                 tab       |-> t,
                 syncId    |-> sid,
                 mode      |-> "delta",
                 snapSeq   |-> tabSeq,
                 tabStatus |-> tabStatus,
                 prevMsgId |-> IF pos > 1 THEN s[pos - 1].id ELSE 0,
                 snapMsgs  |-> SeqContent(SubSeq(s, pos, Len(s))) ]

(* applySequencedMessages in TabMessageSyncTracker.kt *)
ApplyTabSyncMsgs(existing, incoming, prevMsgId, mode) ==
    IF mode = "up_to_date" THEN existing
    ELSE IF mode = "reset" THEN incoming
    ELSE IF Len(incoming) = 0 THEN existing
    ELSE IF prevMsgId = 0 THEN incoming
    ELSE IF HasMsgId(existing, prevMsgId) THEN
        SubSeq(existing, 1, IndexOfMsgId(existing, prevMsgId)) \o incoming
    ELSE
        incoming

ApplyLiveEvent(s, evKind, msgId) ==
    CASE evKind = "create" ->
            LET newMsg == [ id |-> msgId, status |-> "streaming", textLen |-> 0, thinkLen |-> 0 ]
            IN IF HasMsgId(s, msgId) THEN s ELSE Append(s, newMsg)
      [] evKind = "delta_text" ->
            IF ~HasMsgId(s, msgId) THEN s
            ELSE LET idx == IndexOfMsgId(s, msgId)
                 IN [ s EXCEPT ![idx].textLen = @ + 1 ]
      [] evKind = "delta_think" ->
            IF ~HasMsgId(s, msgId) THEN s
            ELSE LET idx == IndexOfMsgId(s, msgId)
                 IN [ s EXCEPT ![idx].thinkLen = @ + 1 ]
      [] evKind = "finish" ->
            IF ~HasMsgId(s, msgId) THEN s
            ELSE LET idx == IndexOfMsgId(s, msgId)
                 IN [ s EXCEPT ![idx].status = "done" ]

NextObsForTab(t, newEffSeq, isStillPresent, keepConn) ==
    IF ~isStillPresent \/ ~keepConn \/ Len(newEffSeq) = 0 THEN
        [ id |-> 0, txt |-> 0, thk |-> 0 ]
    ELSE
        LET tail == LastMsg(newEffSeq)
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

HasSyncIdInFifo(sid) ==
    \E i \in 1..Len(wsFifo) :
        wsFifo[i].kind = "tab_sync" /\ wsFifo[i].syncId = sid

FreshSyncId ==
    LET candidate == (nextSyncId % SyncIdRingSize) + 1
    IN IF candidate # pendingSyncId /\ ~HasSyncIdInFifo(candidate)
       THEN candidate
       ELSE CHOOSE s \in SyncIds : s # pendingSyncId /\ ~HasSyncIdInFifo(s)

-----------------------------------------------------------------------------
(* Initial state *)

Init ==
    /\ serverTabs      = {}
    /\ usedTabs        = {}
    /\ serverMsgs      = [ t \in Tabs |-> <<>> ]
    /\ serverSeq       = [ t \in Tabs |-> 0 ]
    /\ serverSub       = NONE
    /\ wsFifo          = <<>>
    /\ connected       = TRUE
    /\ hasLiveSnapshot = TRUE
    /\ gen             = 1
    /\ clientTabs      = {}
    /\ clientTabStatus = [ t \in Tabs |-> "idle" ]
    /\ clientTabSeq    = [ t \in Tabs |-> 0 ]
    /\ selectedTab     = NONE
    /\ syncedTabs      = {}
    /\ loadingTabs     = {}
    /\ appliedSeq      = [ t \in Tabs |-> -1 ]
    /\ clientMsgs      = [ t \in Tabs |-> <<>> ]
    /\ clientSub       = NONE
    /\ pendingSyncId   = 0
    /\ nextSyncId      = 0
    /\ bufMsgId        = [ t \in Tabs |-> 0 ]
    /\ bufText         = [ t \in Tabs |-> 0 ]
    /\ bufThink        = [ t \in Tabs |-> 0 ]
    /\ bufSeq          = [ t \in Tabs |-> 0 ]
    /\ obsMsgId        = [ t \in Tabs |-> 0 ]
    /\ obsText         = [ t \in Tabs |-> 0 ]
    /\ obsThink        = [ t \in Tabs |-> 0 ]

-----------------------------------------------------------------------------
(* Actions *)

(* 1. Daemon creates a new empty tab (seq = 0). Workspace plane delivers tab_created. *)
ServerCreateTab(t) ==
    /\ t \notin usedTabs
    /\ serverTabs' = serverTabs \cup {t}
    /\ usedTabs'   = usedTabs \cup {t}
    /\ serverMsgs' = [ serverMsgs EXCEPT ![t] = <<>> ]
    /\ serverSeq'  = [ serverSeq EXCEPT ![t] = 0 ]
    /\ IF connected /\ hasLiveSnapshot THEN
           /\ clientTabs'      = clientTabs \cup {t}
           /\ clientTabStatus' = [ clientTabStatus EXCEPT ![t] = "idle" ]
           /\ clientTabSeq'    = [ clientTabSeq EXCEPT ![t] = 0 ]
           /\ selectedTab'     = IF selectedTab = NONE THEN t ELSE selectedTab
           /\ syncedTabs'      = syncedTabs \cup {t}
           /\ loadingTabs'     = loadingTabs \ {t}
           /\ appliedSeq'      = [ appliedSeq EXCEPT ![t] = 0 ]
           /\ clientMsgs'      = [ clientMsgs EXCEPT ![t] = <<>> ]
       ELSE
           UNCHANGED << clientTabs, clientTabStatus, clientTabSeq, selectedTab,
                        syncedTabs, loadingTabs, appliedSeq, clientMsgs >>
    /\ UNCHANGED << serverSub, wsFifo, connected, hasLiveSnapshot, gen, clientSub,
                    pendingSyncId, nextSyncId, bufMsgId, bufText, bufThink, bufSeq,
                    obsMsgId, obsText, obsThink >>

(* 2. Daemon starts a streaming message on tab t; emits live frame ONLY if serverSub = t. *)
ServerCreateMessage(t) ==
    /\ t \in serverTabs
    /\ Len(serverMsgs[t]) < MaxMsgs
    /\ IF Len(serverMsgs[t]) = 0 THEN TRUE ELSE LastMsg(serverMsgs[t]).status = "done"
    /\ serverSeq[t] < MaxSeq
    /\ (connected /\ hasLiveSnapshot /\ serverSub = t) => Len(wsFifo) < MaxInFlight
    /\ LET newId  == Len(serverMsgs[t]) + 1
           newSeq == serverSeq[t] + 1
           newMsg == [ id |-> newId, status |-> "streaming", textLen |-> 0, thinkLen |-> 0, updatedSeq |-> newSeq ]
           frame  == [ kind |-> "live", tab |-> t, evKind |-> "create", seq |-> newSeq, msgId |-> newId ]
       IN
       /\ serverMsgs' = [ serverMsgs EXCEPT ![t] = Append(@, newMsg) ]
       /\ serverSeq'  = [ serverSeq EXCEPT ![t] = newSeq ]
       /\ wsFifo'     = IF connected /\ hasLiveSnapshot /\ serverSub = t THEN Append(wsFifo, frame) ELSE wsFifo
    /\ UNCHANGED << serverTabs, usedTabs, serverSub, connected, hasLiveSnapshot, gen,
                    clientTabs, clientTabStatus, clientTabSeq, selectedTab,
                    syncedTabs, loadingTabs, appliedSeq, clientMsgs, clientSub, pendingSyncId,
                    nextSyncId, bufMsgId, bufText, bufThink, bufSeq, obsMsgId, obsText, obsThink >>

(* 3. Daemon streams a text/thinking delta (+1); emits live frame ONLY if serverSub = t. *)
ServerStreamDelta(t, kind) ==
    /\ t \in serverTabs
    /\ Len(serverMsgs[t]) > 0
    /\ serverSeq[t] < MaxSeq
    /\ (connected /\ hasLiveSnapshot /\ serverSub = t) => Len(wsFifo) < MaxInFlight
    /\ LET idx    == Len(serverMsgs[t])
           m      == serverMsgs[t][idx]
           newSeq == serverSeq[t] + 1
           evKind == IF kind = "text" THEN "delta_text" ELSE "delta_think"
           frame  == [ kind |-> "live", tab |-> t, evKind |-> evKind, seq |-> newSeq, msgId |-> m.id ]
       IN
       /\ m.status = "streaming"
       /\ IF kind = "text" THEN m.textLen < MaxLen ELSE m.thinkLen < MaxLen
       /\ LET updated ==
                  IF kind = "text"
                  THEN [ m EXCEPT !.textLen = @ + 1, !.updatedSeq = newSeq ]
                  ELSE [ m EXCEPT !.thinkLen = @ + 1, !.updatedSeq = newSeq ]
          IN
          /\ serverMsgs' = [ serverMsgs EXCEPT ![t][idx] = updated ]
          /\ serverSeq'  = [ serverSeq EXCEPT ![t] = newSeq ]
          /\ wsFifo'     = IF connected /\ hasLiveSnapshot /\ serverSub = t THEN Append(wsFifo, frame) ELSE wsFifo
    /\ UNCHANGED << serverTabs, usedTabs, serverSub, connected, hasLiveSnapshot, gen,
                    clientTabs, clientTabStatus, clientTabSeq, selectedTab,
                    syncedTabs, loadingTabs, appliedSeq, clientMsgs, clientSub, pendingSyncId,
                    nextSyncId, bufMsgId, bufText, bufThink, bufSeq, obsMsgId, obsText, obsThink >>

(* 4. Daemon finalizes streaming tail message; emits live frame ONLY if serverSub = t. *)
ServerFinishMessage(t) ==
    /\ t \in serverTabs
    /\ Len(serverMsgs[t]) > 0
    /\ serverSeq[t] < MaxSeq
    /\ (connected /\ hasLiveSnapshot /\ serverSub = t) => Len(wsFifo) < MaxInFlight
    /\ LET idx    == Len(serverMsgs[t])
           m      == serverMsgs[t][idx]
           newSeq == serverSeq[t] + 1
           frame  == [ kind |-> "live", tab |-> t, evKind |-> "finish", seq |-> newSeq, msgId |-> m.id ]
       IN
       /\ m.status = "streaming"
       /\ LET doneMsg == [ m EXCEPT !.status = "done", !.updatedSeq = newSeq ]
          IN
          /\ serverMsgs' = [ serverMsgs EXCEPT ![t][idx] = doneMsg ]
          /\ serverSeq'  = [ serverSeq EXCEPT ![t] = newSeq ]
          /\ wsFifo'     = IF connected /\ hasLiveSnapshot /\ serverSub = t THEN Append(wsFifo, frame) ELSE wsFifo
    /\ UNCHANGED << serverTabs, usedTabs, serverSub, connected, hasLiveSnapshot, gen,
                    clientTabs, clientTabStatus, clientTabSeq, selectedTab,
                    syncedTabs, loadingTabs, appliedSeq, clientMsgs, clientSub, pendingSyncId,
                    nextSyncId, bufMsgId, bufText, bufThink, bufSeq, obsMsgId, obsText, obsThink >>

(* 4b. Workspace plane delivers an asynchronous tab_updated frame on status transitions (models network delay). *)
ClientDeliverTabUpdated(t) ==
    /\ connected /\ hasLiveSnapshot
    /\ t \in (clientTabs \cap serverTabs)
    /\ LET srvStatus == ServerTabStatus(t)
           nextSeq   == IF srvStatus = "done" THEN serverSeq[t] ELSE 0
       IN
       /\ (clientTabStatus[t] # srvStatus \/ clientTabSeq[t] # nextSeq)
       /\ clientTabStatus' = [ clientTabStatus EXCEPT ![t] = srvStatus ]
       /\ clientTabSeq'    = [ clientTabSeq EXCEPT ![t] = nextSeq ]
    /\ UNCHANGED << serverTabs, usedTabs, serverMsgs, serverSeq, serverSub, wsFifo,
                    connected, hasLiveSnapshot, gen, clientTabs, selectedTab,
                    syncedTabs, loadingTabs, appliedSeq, clientMsgs, clientSub, pendingSyncId,
                    nextSyncId, bufMsgId, bufText, bufThink, bufSeq, obsMsgId, obsText, obsThink >>

(* 5. Daemon deletes tab t (clears serverSub if matching). In-flight wsFifo frames remain to test races. *)
ServerDeleteTab(t) ==
    /\ t \in serverTabs
    /\ serverTabs' = serverTabs \ {t}
    /\ serverMsgs' = [ serverMsgs EXCEPT ![t] = <<>> ]
    /\ serverSeq'  = [ serverSeq EXCEPT ![t] = 0 ]
    /\ serverSub'  = IF serverSub = t THEN NONE ELSE serverSub
    /\ IF connected /\ hasLiveSnapshot THEN
           LET remTabs == clientTabs \ {t}
               nextSel ==
                   IF selectedTab # t THEN selectedTab
                   ELSE IF remTabs = {} THEN NONE
                   ELSE CHOOSE x \in remTabs : TRUE
           IN
           /\ clientTabs'      = remTabs
           /\ clientTabStatus' = [ clientTabStatus EXCEPT ![t] = "idle" ]
           /\ clientTabSeq'    = [ clientTabSeq EXCEPT ![t] = 0 ]
           /\ selectedTab'     = nextSel
           /\ syncedTabs'      = syncedTabs \ {t}
           /\ loadingTabs'     = loadingTabs \ {t}
           /\ appliedSeq'      = [ appliedSeq EXCEPT ![t] = -1 ]
           /\ clientMsgs'      = [ clientMsgs EXCEPT ![t] = <<>> ]
           /\ clientSub'       = IF clientSub = t THEN NONE ELSE clientSub
           /\ pendingSyncId'   = IF clientSub = t THEN 0 ELSE pendingSyncId
           /\ bufMsgId'        = [ bufMsgId EXCEPT ![t] = 0 ]
           /\ bufText'         = [ bufText EXCEPT ![t] = 0 ]
           /\ bufThink'        = [ bufThink EXCEPT ![t] = 0 ]
           /\ bufSeq'          = [ bufSeq EXCEPT ![t] = 0 ]
           /\ obsMsgId'        = [ obsMsgId EXCEPT ![t] = 0 ]
           /\ obsText'         = [ obsText EXCEPT ![t] = 0 ]
           /\ obsThink'        = [ obsThink EXCEPT ![t] = 0 ]
       ELSE
           UNCHANGED << clientTabs, clientTabStatus, clientTabSeq, selectedTab,
                        syncedTabs, loadingTabs, appliedSeq, clientMsgs,
                        clientSub, pendingSyncId, bufMsgId, bufText, bufThink, bufSeq,
                        obsMsgId, obsText, obsThink >>
    /\ UNCHANGED << usedTabs, wsFifo, connected, hasLiveSnapshot, gen, nextSyncId >>

(* 6. Client selects tab t (flushes buffered deltas on previous active tab). *)
ClientSelectTab(t) ==
    /\ t \in clientTabs
    /\ selectedTab # t
    /\ LET prev == selectedTab
       IN
       /\ selectedTab' = t
       /\ IF prev # NONE /\ prev \in clientTabs THEN
              /\ clientMsgs' = [ clientMsgs EXCEPT ![prev] = EffectiveClientMsgs(prev) ]
              /\ appliedSeq' = [ appliedSeq EXCEPT ![prev] =
                                   IF bufSeq[prev] > 0 /\ @ # -1 THEN Max(@, bufSeq[prev]) ELSE @ ]
              /\ bufMsgId'   = [ bufMsgId EXCEPT ![prev] = 0 ]
              /\ bufText'    = [ bufText EXCEPT ![prev] = 0 ]
              /\ bufThink'   = [ bufThink EXCEPT ![prev] = 0 ]
              /\ bufSeq'     = [ bufSeq EXCEPT ![prev] = 0 ]
          ELSE
              UNCHANGED << clientMsgs, appliedSeq, bufMsgId, bufText, bufThink, bufSeq >>
    /\ UNCHANGED << serverTabs, usedTabs, serverMsgs, serverSeq, serverSub, wsFifo,
                    connected, hasLiveSnapshot, gen, clientTabs, clientTabStatus, clientTabSeq,
                    syncedTabs, loadingTabs, clientSub,
                    pendingSyncId, nextSyncId, obsMsgId, obsText, obsThink >>

(*
 * 7. Client sends `tab_subscribe` for `selectedTab`; daemon atomically switches `serverSub`
 *    and enqueues `tab_sync` onto `wsFifo` strictly before future live frames.
 *)
ClientSubscribe ==
    /\ connected /\ hasLiveSnapshot
    /\ selectedTab # NONE
    /\ selectedTab \in clientTabs
    /\ selectedTab \in serverTabs
    /\ Len(wsFifo) < MaxInFlight
    /\ LET t    == selectedTab
           prev == clientSub
           flushedPrevMsgs ==
               IF prev # NONE /\ prev # t /\ prev \in clientTabs
               THEN [ clientMsgs EXCEPT ![prev] = EffectiveClientMsgs(prev) ]
               ELSE clientMsgs
           flushedPrevSeq ==
               IF prev # NONE /\ prev # t /\ prev \in clientTabs /\ bufSeq[prev] > 0 /\ appliedSeq[prev] # -1
               THEN [ appliedSeq EXCEPT ![prev] = Max(@, bufSeq[prev]) ]
               ELSE appliedSeq
           afterSeq == IF t \notin syncedTabs THEN -1 ELSE flushedPrevSeq[t]
           sid      == FreshSyncId
           frame    == BuildTabSync(t, sid, serverMsgs[t], serverSeq[t], ServerTabStatus(t), afterSeq)
           showLoad == Len(flushedPrevMsgs[t]) = 0 /\ Len(serverMsgs[t]) > 0
           baseLoad == IF prev # NONE /\ prev # t THEN loadingTabs \ {prev} ELSE loadingTabs
       IN
       /\ serverSub'     = t
       /\ wsFifo'        = Append(wsFifo, frame)
       /\ clientSub'     = t
       /\ pendingSyncId' = sid
       /\ nextSyncId'    = sid
       /\ loadingTabs'   = IF showLoad THEN baseLoad \cup {t} ELSE baseLoad
       /\ clientMsgs'    = flushedPrevMsgs
       /\ appliedSeq'    = flushedPrevSeq
       /\ IF prev # NONE /\ prev # t /\ prev \in clientTabs THEN
              /\ bufMsgId' = [ bufMsgId EXCEPT ![prev] = 0 ]
              /\ bufText'  = [ bufText EXCEPT ![prev] = 0 ]
              /\ bufThink' = [ bufThink EXCEPT ![prev] = 0 ]
              /\ bufSeq'   = [ bufSeq EXCEPT ![prev] = 0 ]
          ELSE
              UNCHANGED << bufMsgId, bufText, bufThink, bufSeq >>
    /\ UNCHANGED << serverTabs, usedTabs, serverMsgs, serverSeq, connected, hasLiveSnapshot, gen,
                    clientTabs, clientTabStatus, clientTabSeq, selectedTab, syncedTabs,
                    obsMsgId, obsText, obsThink >>

(* 8. Client sends `tab_unsubscribe` (e.g. onBackground): flushes deltas and stops live tail. *)
ClientUnsubscribe ==
    /\ connected /\ hasLiveSnapshot
    /\ clientSub # NONE
    /\ LET t == clientSub
       IN
       /\ serverSub'     = IF serverSub = t THEN NONE ELSE serverSub
       /\ clientSub'     = NONE
       /\ pendingSyncId' = 0
       /\ loadingTabs'   = loadingTabs \ {t}
       /\ IF t \in clientTabs THEN
              /\ clientMsgs' = [ clientMsgs EXCEPT ![t] = EffectiveClientMsgs(t) ]
              /\ appliedSeq' = [ appliedSeq EXCEPT ![t] =
                                   IF bufSeq[t] > 0 /\ @ # -1 THEN Max(@, bufSeq[t]) ELSE @ ]
              /\ bufMsgId'   = [ bufMsgId EXCEPT ![t] = 0 ]
              /\ bufText'    = [ bufText EXCEPT ![t] = 0 ]
              /\ bufThink'   = [ bufThink EXCEPT ![t] = 0 ]
              /\ bufSeq'     = [ bufSeq EXCEPT ![t] = 0 ]
          ELSE
              UNCHANGED << clientMsgs, appliedSeq, bufMsgId, bufText, bufThink, bufSeq >>
    /\ UNCHANGED << serverTabs, usedTabs, serverMsgs, serverSeq, wsFifo, connected,
                    hasLiveSnapshot, gen, clientTabs, clientTabStatus, clientTabSeq, selectedTab,
                    syncedTabs, nextSyncId, obsMsgId, obsText, obsThink >>

(* 9. Client consumes Head(wsFifo) in strict TCP/WS FIFO order. *)
ClientDeliverFifo(flushNow) ==
    /\ connected /\ hasLiveSnapshot
    /\ Len(wsFifo) > 0
    /\ LET f == Head(wsFifo)
           t == f.tab
       IN
       /\ wsFifo' = Tail(wsFifo)
       /\ IF f.kind = "tab_sync" THEN
              IF t \notin clientTabs \/ clientSub # t \/ (pendingSyncId # 0 /\ f.syncId # pendingSyncId) THEN
                  UNCHANGED << clientTabStatus, clientTabSeq, syncedTabs, loadingTabs, appliedSeq,
                               clientMsgs, pendingSyncId, bufMsgId, bufText, bufThink, bufSeq,
                               obsMsgId, obsText, obsThink >>
              ELSE
                  LET nextMsgs == ApplyTabSyncMsgs(clientMsgs[t], f.snapMsgs, f.prevMsgId, f.mode)
                      nextObs  == NextObsForTab(t, nextMsgs, TRUE, TRUE)
                  IN
                  /\ pendingSyncId'   = IF f.syncId = pendingSyncId THEN 0 ELSE pendingSyncId
                  /\ syncedTabs'      = syncedTabs \cup {t}
                  /\ loadingTabs'     = loadingTabs \ {t}
                  /\ clientMsgs'      = [ clientMsgs EXCEPT ![t] = nextMsgs ]
                  /\ appliedSeq'      = [ appliedSeq EXCEPT ![t] = f.snapSeq ]
                  /\ clientTabStatus' = [ clientTabStatus EXCEPT ![t] = f.tabStatus ]
                  /\ clientTabSeq'    = [ clientTabSeq EXCEPT ![t] =
                                            IF f.tabStatus = "done" THEN f.snapSeq ELSE 0 ]
                  /\ bufMsgId'        = [ bufMsgId EXCEPT ![t] = 0 ]
                  /\ bufText'         = [ bufText EXCEPT ![t] = 0 ]
                  /\ bufThink'        = [ bufThink EXCEPT ![t] = 0 ]
                  /\ bufSeq'          = [ bufSeq EXCEPT ![t] = 0 ]
                  /\ obsMsgId'        = [ obsMsgId EXCEPT ![t] = nextObs.id ]
                  /\ obsText'         = [ obsText EXCEPT ![t] = nextObs.txt ]
                  /\ obsThink'        = [ obsThink EXCEPT ![t] = nextObs.thk ]
          ELSE
              \* f.kind = "live"
              IF t \notin clientTabs \/ clientSub # t \/ pendingSyncId # 0
                 \/ EffectiveSeq(t) = -1 \/ f.seq <= EffectiveSeq(t) \/ f.seq # EffectiveSeq(t) + 1 THEN
                  UNCHANGED << clientTabStatus, clientTabSeq, syncedTabs, loadingTabs, appliedSeq,
                               clientMsgs, pendingSyncId, bufMsgId, bufText, bufThink, bufSeq,
                               obsMsgId, obsText, obsThink >>
              ELSE IF f.evKind \in {"delta_text", "delta_think"} THEN
                  IF ~HasMsgId(clientMsgs[t], f.msgId) THEN
                      UNCHANGED << clientTabStatus, clientTabSeq, syncedTabs, loadingTabs, appliedSeq,
                                   clientMsgs, pendingSyncId, bufMsgId, bufText, bufThink, bufSeq,
                                   obsMsgId, obsText, obsThink >>
                  ELSE
                      LET newBufTxt == (IF bufMsgId[t] = f.msgId THEN bufText[t] ELSE 0)
                                       + (IF f.evKind = "delta_text" THEN 1 ELSE 0)
                          newBufThk == (IF bufMsgId[t] = f.msgId THEN bufThink[t] ELSE 0)
                                       + (IF f.evKind = "delta_think" THEN 1 ELSE 0)
                          effSeq    == ApplyBufToSeq(clientMsgs[t], f.msgId, newBufTxt, newBufThk)
                          nextObs   == NextObsForTab(t, effSeq, TRUE, TRUE)
                      IN
                      /\ IF flushNow /\ selectedTab = t THEN
                             /\ clientMsgs' = [ clientMsgs EXCEPT ![t] = effSeq ]
                             /\ appliedSeq' = [ appliedSeq EXCEPT ![t] = f.seq ]
                             /\ bufMsgId'   = [ bufMsgId EXCEPT ![t] = 0 ]
                             /\ bufText'    = [ bufText EXCEPT ![t] = 0 ]
                             /\ bufThink'   = [ bufThink EXCEPT ![t] = 0 ]
                             /\ bufSeq'     = [ bufSeq EXCEPT ![t] = 0 ]
                         ELSE
                             /\ clientMsgs' = clientMsgs
                             /\ appliedSeq' = appliedSeq
                             /\ bufMsgId'   = [ bufMsgId EXCEPT ![t] = f.msgId ]
                             /\ bufText'    = [ bufText EXCEPT ![t] = newBufTxt ]
                             /\ bufThink'   = [ bufThink EXCEPT ![t] = newBufThk ]
                             /\ bufSeq'     = [ bufSeq EXCEPT ![t] = f.seq ]
                      /\ obsMsgId' = [ obsMsgId EXCEPT ![t] = nextObs.id ]
                      /\ obsText'  = [ obsText EXCEPT ![t] = nextObs.txt ]
                      /\ obsThink' = [ obsThink EXCEPT ![t] = nextObs.thk ]
                      /\ UNCHANGED << clientTabStatus, clientTabSeq, syncedTabs, loadingTabs, pendingSyncId >>
              ELSE
                  \* Structural live frame (create / finish): flush buffered deltas first.
                  LET flushed == EffectiveClientMsgs(t)
                      nextSeq == ApplyLiveEvent(flushed, f.evKind, f.msgId)
                      nextObs == NextObsForTab(t, nextSeq, TRUE, TRUE)
                  IN
                  /\ clientMsgs' = [ clientMsgs EXCEPT ![t] = nextSeq ]
                  /\ appliedSeq' = [ appliedSeq EXCEPT ![t] = f.seq ]
                  /\ bufMsgId'   = [ bufMsgId EXCEPT ![t] = 0 ]
                  /\ bufText'    = [ bufText EXCEPT ![t] = 0 ]
                  /\ bufThink'   = [ bufThink EXCEPT ![t] = 0 ]
                  /\ bufSeq'     = [ bufSeq EXCEPT ![t] = 0 ]
                  /\ obsMsgId'   = [ obsMsgId EXCEPT ![t] = nextObs.id ]
                  /\ obsText'    = [ obsText EXCEPT ![t] = nextObs.txt ]
                  /\ obsThink'   = [ obsThink EXCEPT ![t] = nextObs.thk ]
                  /\ UNCHANGED << clientTabStatus, clientTabSeq, syncedTabs, loadingTabs, pendingSyncId >>
    /\ UNCHANGED << serverTabs, usedTabs, serverMsgs, serverSeq, serverSub, connected,
                    hasLiveSnapshot, gen, clientTabs, selectedTab, clientSub, nextSyncId >>

(* 10. Client scheduled flush timer fires for active tab (advancing appliedSeq). *)
ClientFlushPending ==
    /\ selectedTab # NONE
    /\ selectedTab \in clientTabs
    /\ bufMsgId[selectedTab] # 0
    /\ LET t       == selectedTab
           flushed == EffectiveClientMsgs(t)
       IN
       /\ clientMsgs' = [ clientMsgs EXCEPT ![t] = flushed ]
       /\ appliedSeq' = [ appliedSeq EXCEPT ![t] = Max(@, bufSeq[t]) ]
       /\ bufMsgId'   = [ bufMsgId EXCEPT ![t] = 0 ]
       /\ bufText'    = [ bufText EXCEPT ![t] = 0 ]
       /\ bufThink'   = [ bufThink EXCEPT ![t] = 0 ]
       /\ bufSeq'     = [ bufSeq EXCEPT ![t] = 0 ]
    /\ UNCHANGED << serverTabs, usedTabs, serverMsgs, serverSeq, serverSub, wsFifo,
                    connected, hasLiveSnapshot, gen, clientTabs, clientTabStatus, clientTabSeq,
                    selectedTab, syncedTabs, loadingTabs,
                    clientSub, pendingSyncId, nextSyncId, obsMsgId, obsText, obsThink >>

(* 11. WebSocket disconnects: drops FIFO, resets active subscription, keeps cached appliedSeq. *)
Disconnect ==
    /\ connected
    /\ gen < MaxGen
    /\ connected'       = FALSE
    /\ hasLiveSnapshot' = FALSE
    /\ gen'             = gen + 1
    /\ serverSub'       = NONE
    /\ wsFifo'          = <<>>
    /\ clientSub'       = NONE
    /\ pendingSyncId'   = 0
    /\ loadingTabs'     = {}
    /\ bufMsgId'        = [ t \in Tabs |-> 0 ]
    /\ bufText'         = [ t \in Tabs |-> 0 ]
    /\ bufThink'        = [ t \in Tabs |-> 0 ]
    /\ bufSeq'          = [ t \in Tabs |-> 0 ]
    /\ obsMsgId'        = [ t \in Tabs |-> 0 ]
    /\ obsText'         = [ t \in Tabs |-> 0 ]
    /\ obsThink'        = [ t \in Tabs |-> 0 ]
    /\ UNCHANGED << serverTabs, usedTabs, serverMsgs, serverSeq, clientTabs,
                    clientTabStatus, clientTabSeq, selectedTab,
                    syncedTabs, appliedSeq, clientMsgs, nextSyncId >>

(* 11b. WebSocket opens before Snapshot arrives (models handleSocketOpened gap). *)
ReconnectOpen ==
    /\ ~connected
    /\ connected'       = TRUE
    /\ hasLiveSnapshot' = FALSE
    /\ UNCHANGED << serverTabs, usedTabs, serverMsgs, serverSeq, serverSub, wsFifo, gen,
                    clientTabs, clientTabStatus, clientTabSeq, selectedTab, syncedTabs,
                    loadingTabs, appliedSeq, clientMsgs, clientSub, pendingSyncId, nextSyncId,
                    bufMsgId, bufText, bufThink, bufSeq, obsMsgId, obsText, obsThink >>

(* 12. WebSocket delivers workspace snapshot (after open or directly from disconnected). *)
ReconnectSnapshot ==
    /\ (~connected \/ ~hasLiveSnapshot)
    /\ LET nextSel ==
               IF selectedTab \in serverTabs THEN selectedTab
               ELSE IF serverTabs = {} THEN NONE
               ELSE CHOOSE t \in serverTabs : TRUE
           nextSynced ==
               { t \in serverTabs :
                   (t \in syncedTabs /\ (Len(clientMsgs[t]) > 0 \/ serverSeq[t] = 0))
                   \/ (t \notin syncedTabs /\ serverSeq[t] = 0 /\ Len(clientMsgs[t]) = 0) }
       IN
       /\ connected'       = TRUE
       /\ hasLiveSnapshot' = TRUE
       /\ clientTabs'      = serverTabs
       /\ clientTabStatus' = [ t \in Tabs |-> IF t \in serverTabs THEN ServerTabStatus(t) ELSE "idle" ]
       /\ clientTabSeq'    = [ t \in Tabs |->
                                 IF t \in serverTabs /\ ServerTabStatus(t) = "done"
                                 THEN serverSeq[t] ELSE 0 ]
       /\ selectedTab'     = nextSel
       /\ syncedTabs'      = nextSynced
       /\ loadingTabs'     = {}
       /\ clientSub'       = NONE
       /\ pendingSyncId'   = 0
       /\ clientMsgs'      = [ t \in Tabs |-> IF t \in serverTabs THEN clientMsgs[t] ELSE <<>> ]
       /\ appliedSeq'      = [ t \in Tabs |->
                               IF t \notin serverTabs THEN -1
                               ELSE IF t \in syncedTabs /\ Len(clientMsgs[t]) = 0 /\ serverSeq[t] > 0 THEN -1
                               ELSE IF t \notin syncedTabs /\ serverSeq[t] = 0 /\ Len(clientMsgs[t]) = 0 THEN 0
                               ELSE appliedSeq[t] ]
       /\ bufMsgId'        = [ t \in Tabs |-> 0 ]
       /\ bufText'         = [ t \in Tabs |-> 0 ]
       /\ bufThink'        = [ t \in Tabs |-> 0 ]
       /\ bufSeq'          = [ t \in Tabs |-> 0 ]
       /\ obsMsgId'        = [ t \in Tabs |-> 0 ]
       /\ obsText'         = [ t \in Tabs |-> 0 ]
       /\ obsThink'        = [ t \in Tabs |-> 0 ]
    /\ UNCHANGED << serverTabs, usedTabs, serverMsgs, serverSeq, serverSub, wsFifo, gen, nextSyncId >>

Next ==
    \/ \E t \in Tabs : ServerCreateTab(t)
    \/ \E t \in Tabs : ServerCreateMessage(t)
    \/ \E t \in Tabs, kind \in {"text", "think"} : ServerStreamDelta(t, kind)
    \/ \E t \in Tabs : ServerFinishMessage(t)
    \/ \E t \in Tabs : ClientDeliverTabUpdated(t)
    \/ \E t \in Tabs : ServerDeleteTab(t)
    \/ \E t \in Tabs : ClientSelectTab(t)
    \/ ClientSubscribe
    \/ ClientUnsubscribe
    \/ \E flushNow \in BOOLEAN : ClientDeliverFifo(flushNow)
    \/ ClientFlushPending
    \/ Disconnect
    \/ ReconnectOpen
    \/ ReconnectSnapshot

Spec == Init /\ [][Next]_vars

-----------------------------------------------------------------------------
(* Safety Invariants *)

TypeOK ==
    /\ serverTabs      \subseteq Tabs
    /\ clientTabs      \subseteq Tabs
    /\ selectedTab     \in Tabs \cup {NONE}
    /\ serverSub       \in Tabs \cup {NONE}
    /\ clientSub       \in Tabs \cup {NONE}
    /\ syncedTabs      \subseteq Tabs
    /\ loadingTabs     \subseteq Tabs
    /\ connected       \in BOOLEAN
    /\ hasLiveSnapshot \in BOOLEAN
    /\ gen             \in 1..MaxGen
    /\ Len(wsFifo)     <= MaxInFlight
    /\ pendingSyncId   \in 0..SyncIdRingSize
    /\ nextSyncId      \in 0..SyncIdRingSize
    /\ \A t \in Tabs : serverSeq[t] \in 0..MaxSeq
    /\ \A t \in Tabs : clientTabSeq[t] \in 0..MaxSeq
    /\ \A t \in Tabs : clientTabStatus[t] \in {"idle", "working", "done"}
    /\ \A t \in Tabs : appliedSeq[t] \in -1..MaxSeq
    /\ \A t \in Tabs : bufSeq[t] \in 0..MaxSeq

DeletedTabClean ==
    \A t \in Tabs :
        t \notin clientTabs =>
            /\ t \notin syncedTabs
            /\ t \notin loadingTabs
            /\ clientSub # t
            /\ appliedSeq[t] = -1
            /\ clientMsgs[t] = <<>>
            /\ bufMsgId[t] = 0
            /\ bufText[t] = 0
            /\ bufThink[t] = 0
            /\ bufSeq[t] = 0

SelectedTabValid ==
    selectedTab = NONE \/ selectedTab \in clientTabs

NoDuplicateAndOrderedIds ==
    \A t \in Tabs :
        \A i, j \in 1..Len(clientMsgs[t]) :
            i < j => clientMsgs[t][i].id < clientMsgs[t][j].id

NoDeltaRegression ==
    \A t \in clientTabs :
        IF connected /\ obsMsgId[t] # 0 /\ Len(clientMsgs[t]) > 0 THEN
            LET eff  == EffectiveClientMsgs(t)
                tail == LastMsg(eff)
            IN (tail.id = obsMsgId[t] /\ tail.status = "streaming") =>
                   /\ tail.textLen >= obsText[t]
                   /\ tail.thinkLen >= obsThink[t]
        ELSE TRUE

EffectiveNeverExceedsServer ==
    \A t \in (clientTabs \cap serverTabs) :
        LET eff == EffectiveClientMsgs(t)
        IN /\ (EffectiveSeq(t) <= serverSeq[t])
           /\ \A i \in 1..Len(eff) :
                  /\ HasMsgId(serverMsgs[t], eff[i].id)
                  /\ LET sMsg == serverMsgs[t][IndexOfMsgId(serverMsgs[t], eff[i].id)]
                     IN /\ eff[i].textLen  <= sMsg.textLen
                        /\ eff[i].thinkLen <= sMsg.thinkLen

(*
 * Whenever connected, the WS FIFO is drained, and the client is cleanly subscribed
 * to tab t (pendingSyncId = 0), client effective sequence and messages match the
 * daemon's exact authoritative state (even mid-streaming!).
 *)
SyncedAndCleanMatchesServer ==
    (connected /\ hasLiveSnapshot /\ wsFifo = <<>> /\ clientSub # NONE /\ pendingSyncId = 0) =>
        LET t == clientSub
        IN (t \in (clientTabs \cap serverTabs)) =>
               /\ t \in syncedTabs
               /\ t \notin loadingTabs
               /\ EffectiveSeq(t) = serverSeq[t]
               /\ EffectiveClientMsgs(t) = SeqContent(serverMsgs[t])

(*
 * Never mark any tab finished when connection/snapshot/sync state is unclear or
 * contradicts the cached chat tail (e.g. disconnected, pre-Snapshot after socket open,
 * active tab still waiting on tab_sync or behind tab.seq, or cached tail still streaming).
 *)
NeverFinishedWhenSyncUnclear ==
    \A t \in Tabs :
        ClientMarksFinished(t) =>
            /\ connected
            /\ hasLiveSnapshot
            /\ t \in clientTabs
            /\ clientTabStatus[t] = "done"
            /\ t \notin loadingTabs
            /\ (selectedTab = t =>
                    /\ t \in syncedTabs
                    /\ clientSub = t
                    /\ pendingSyncId = 0
                    /\ EffectiveSeq(t) >= clientTabSeq[t]
                    /\ ~ClientHasStreamingTail(t))
            /\ ((EffectiveSeq(t) = -1 \/ EffectiveSeq(t) >= clientTabSeq[t]) =>
                    ~ClientHasStreamingTail(t))

HasUnreadCreateInFifo(t) ==
    \E i \in 1..Len(wsFifo) :
        wsFifo[i].kind = "live" /\ wsFifo[i].tab = t /\ wsFifo[i].evKind = "create"

(*
 * Whenever the client marks the active tab finished (and no brand-new live `create`
 * frame from a newly started turn is still unread on the wire), the daemon's
 * authoritative state MUST be finished and not working/streaming.
 *)
ActiveNeverFinishedWhileWorking ==
    \A t \in (clientTabs \cap serverTabs) :
        (selectedTab = t /\ ClientMarksFinished(t) /\ ~HasUnreadCreateInFifo(t)) =>
            /\ ServerTabStatus(t) = "done"
            /\ (Len(serverMsgs[t]) > 0 => LastMsg(serverMsgs[t]).status = "done")

=============================================================================
