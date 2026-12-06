---------------------------- MODULE TabHistorySync ----------------------------
(*
 * Formal TLA+ specification of AgentsTerm's per-tab chat history sync and
 * streaming delta buffering protocol:
 *   - android/app/src/main/java/com/appevol/agentsterm/sync/TabMessageSyncTracker.kt
 *   - android/core/data/src/main/java/com/appevol/agentsterm/data/PendingDeltaBuffer.kt
 *   - android/app/src/main/java/com/appevol/agentsterm/sync/AgentsTermRepository.kt
 *
 * Models the authoritative daemon store, WebSocket event stream, client-side
 * PendingDeltaBuffer throttling, and asynchronous HTTP GET /messages responses
 * that can race with live WebSocket deltas, tab switches, tab deletions, and
 * reconnect snapshots.
 *)
EXTENDS Integers, Sequences, FiniteSets, TLC

CONSTANTS
    Tabs,           \* Finite set of tab IDs, e.g. {"t1", "t2"}
    MaxMsgs,        \* Maximum messages per tab (IDs 1..MaxMsgs)
    MaxLen,         \* Maximum streaming text/thinking length per message
    MaxGen,         \* Maximum connection generation count
    MaxInFlight     \* Maximum simultaneous in-flight HTTP GET requests

TabSymmetry == Permutations(Tabs)

NONE == "NONE"

MsgRecord ==
    [ id       : 1..MaxMsgs,
      status   : {"streaming", "done"},
      textLen  : 0..MaxLen,
      thinkLen : 0..MaxLen ]

RequestRecord ==
    [ tab         : Tabs,
      afterId     : 0..MaxMsgs, \* 0 represents null (full page fetch)
      incremental : BOOLEAN,
      gen         : 1..MaxGen,
      snapMsgs    : Seq(MsgRecord) ]

VARIABLES
    \* Daemon (authoritative) state
    serverTabs,     \* SUBSET Tabs
    usedTabs,       \* SUBSET Tabs (UUIDs are never reused after deletion)
    serverMsgs,     \* [Tabs -> Seq(MsgRecord)]

    \* Client connection & sync tracker state
    connected,      \* BOOLEAN
    gen,            \* 1..MaxGen
    clientTabs,     \* SUBSET Tabs
    selectedTab,    \* Tabs \cup {NONE}
    syncedTabs,     \* SUBSET Tabs
    staleTabs,      \* SUBSET Tabs
    staleAnchor,    \* [Tabs -> 0..MaxMsgs] (contiguous anchor preserved when tab becomes stale)
    loadingTabs,    \* SUBSET Tabs
    knownCount,     \* [Tabs -> 0..MaxMsgs]
    clientMsgs,     \* [Tabs -> Seq(MsgRecord)]

    \* Client PendingDeltaBuffer state (for streaming tail of each tab)
    bufMsgId,       \* [Tabs -> 0..MaxMsgs] (0 = no buffered delta)
    bufText,        \* [Tabs -> 0..MaxLen]
    bufThink,       \* [Tabs -> 0..MaxLen]

    \* Async HTTP GET /messages requests currently in flight
    inFlight,       \* SUBSET RequestRecord

    \* Ghost variables: highest effective streaming lengths observed per tab
    \* within the current connection generation (used for NoDeltaRegression).
    obsMsgId,       \* [Tabs -> 0..MaxMsgs]
    obsText,        \* [Tabs -> 0..MaxLen]
    obsThink        \* [Tabs -> 0..MaxLen]

vars == <<
    serverTabs, usedTabs, serverMsgs,
    connected, gen, clientTabs, selectedTab, syncedTabs, staleTabs, staleAnchor, loadingTabs,
    knownCount, clientMsgs,
    bufMsgId, bufText, bufThink,
    inFlight,
    obsMsgId, obsText, obsThink
>>

-----------------------------------------------------------------------------
(* Pure helpers *)

Max(a, b) == IF a >= b THEN a ELSE b

LastMsg(s) == s[Len(s)]

HasMsgId(s, id) == \E i \in 1..Len(s) : s[i].id = id

IndexOfMsgId(s, id) == CHOOSE i \in 1..Len(s) : s[i].id = id

(* Apply PendingDeltaBuffer entry for tab t onto message sequence s. *)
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

(* computeIncrementalAfterId in TabMessageSyncTracker.kt *)
IncrementalAfterId(s) ==
    IF Len(s) = 0 THEN 0
    ELSE IF LastMsg(s).status = "streaming" THEN
        IF Len(s) >= 2 THEN s[Len(s) - 1].id ELSE 0
    ELSE
        LastMsg(s).id

(* Slice server messages strictly after afterId (or full sequence if afterId = 0). *)
MessagesAfter(s, afterId) ==
    IF afterId = 0 THEN s
    ELSE SelectSeq(s, LAMBDA m : m.id > afterId)

(*
 * reconcileFetchedMessage:
 *   - Never let a stale in-flight GET downgrade an already-finalized ("done") message back to "streaming".
 *   - When both existing and incoming are streaming, keep the newer textLen AND newer thinkLen.
 *)
ReconcileMsg(existingSeq, incoming) ==
    IF ~HasMsgId(existingSeq, incoming.id) THEN incoming
    ELSE
        LET ex == existingSeq[IndexOfMsgId(existingSeq, incoming.id)]
        IN IF ex.status = "done" /\ incoming.status = "streaming" THEN
               ex
           ELSE IF ex.status = "streaming" /\ incoming.status = "streaming" THEN
               [ incoming EXCEPT
                   !.textLen  = Max(ex.textLen, incoming.textLen),
                   !.thinkLen = Max(ex.thinkLen, incoming.thinkLen) ]
           ELSE incoming

(* Merge incoming GET response with existing local messages (preserving newer WS messages). *)
MergeMessages(existing, incoming, afterId, isIncremental) ==
    LET anchorIdx ==
            IF afterId # 0 /\ isIncremental /\ HasMsgId(existing, afterId)
            THEN IndexOfMsgId(existing, afterId)
            ELSE 0
        prefix == IF anchorIdx > 0 THEN SubSeq(existing, 1, anchorIdx) ELSE <<>>
        existingTail ==
            IF anchorIdx > 0
            THEN SubSeq(existing, anchorIdx + 1, Len(existing))
            ELSE existing
        reconciledIncoming ==
            [ i \in 1..Len(incoming) |-> ReconcileMsg(existingTail, incoming[i]) ]
        maxIncomingId ==
            IF Len(incoming) > 0 THEN incoming[Len(incoming)].id ELSE afterId
        newerLocal ==
            SelectSeq(existingTail, LAMBDA m : ~HasMsgId(incoming, m.id) /\ m.id > maxIncomingId)
    IN prefix \o reconciledIncoming \o newerLocal

(* isTabUpToDateOnSnapshot in TabMessageSyncTracker.kt *)
IsTabUpToDateOnSnapshot(t) ==
    LET local  == clientMsgs[t]
        server == serverMsgs[t]
    IN IF Len(local) = 0 THEN Len(server) = 0
       ELSE IF LastMsg(local).status = "streaming" THEN FALSE
       ELSE IF Len(server) = 0 THEN FALSE
       ELSE LastMsg(server).id = LastMsg(local).id /\ knownCount[t] = Len(server)

(* Ghost high-water update helper for a single tab after client state update. *)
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

-----------------------------------------------------------------------------
(* Initial state *)

Init ==
    /\ serverTabs  = {}
    /\ usedTabs    = {}
    /\ serverMsgs  = [ t \in Tabs |-> <<>> ]
    /\ connected   = TRUE
    /\ gen         = 1
    /\ clientTabs  = {}
    /\ selectedTab = NONE
    /\ syncedTabs  = {}
    /\ staleTabs   = {}
    /\ staleAnchor = [ t \in Tabs |-> 0 ]
    /\ loadingTabs = {}
    /\ knownCount  = [ t \in Tabs |-> 0 ]
    /\ clientMsgs  = [ t \in Tabs |-> <<>> ]
    /\ bufMsgId    = [ t \in Tabs |-> 0 ]
    /\ bufText     = [ t \in Tabs |-> 0 ]
    /\ bufThink    = [ t \in Tabs |-> 0 ]
    /\ inFlight    = {}
    /\ obsMsgId    = [ t \in Tabs |-> 0 ]
    /\ obsText     = [ t \in Tabs |-> 0 ]
    /\ obsThink    = [ t \in Tabs |-> 0 ]

-----------------------------------------------------------------------------
(* Actions *)

(* 1. Daemon creates a new empty tab. If connected, WS delivers tab_created. *)
ServerCreateTab(t) ==
    /\ t \notin usedTabs
    /\ serverTabs' = serverTabs \cup {t}
    /\ usedTabs'   = usedTabs \cup {t}
    /\ serverMsgs' = [ serverMsgs EXCEPT ![t] = <<>> ]
    /\ IF connected THEN
           /\ clientTabs'  = clientTabs \cup {t}
           /\ selectedTab' = IF selectedTab = NONE THEN t ELSE selectedTab
           /\ syncedTabs'  = syncedTabs \cup {t}
           /\ staleTabs'   = staleTabs \ {t}
           /\ staleAnchor' = [ staleAnchor EXCEPT ![t] = 0 ]
           /\ loadingTabs' = loadingTabs \ {t}
           /\ knownCount'  = [ knownCount EXCEPT ![t] = 0 ]
           /\ clientMsgs'  = [ clientMsgs EXCEPT ![t] = <<>> ]
       ELSE
           UNCHANGED << clientTabs, selectedTab, syncedTabs, staleTabs, staleAnchor,
                        loadingTabs, knownCount, clientMsgs >>
    /\ UNCHANGED << connected, gen, bufMsgId, bufText, bufThink,
                    inFlight, obsMsgId, obsText, obsThink >>

(* 2. Daemon starts a new streaming message on tab t (previous tail must not be streaming). *)
ServerCreateMessage(t) ==
    /\ t \in serverTabs
    /\ Len(serverMsgs[t]) < MaxMsgs
    /\ IF Len(serverMsgs[t]) = 0 THEN TRUE ELSE LastMsg(serverMsgs[t]).status = "done"
    /\ LET newId  == Len(serverMsgs[t]) + 1
           newMsg == [ id |-> newId, status |-> "streaming", textLen |-> 0, thinkLen |-> 0 ]
       IN
       /\ serverMsgs' = [ serverMsgs EXCEPT ![t] = Append(@, newMsg) ]
       /\ IF connected /\ t \in clientTabs THEN
              \* prepareStateForEvent flushes pending deltas for t before message_created
              LET flushed == EffectiveClientMsgs(t)
                  nextSeq ==
                      IF HasMsgId(flushed, newId) THEN flushed
                      ELSE Append(flushed, newMsg)
                  nextObs == NextObsForTab(t, nextSeq, TRUE, TRUE)
              IN
              /\ clientMsgs' = [ clientMsgs EXCEPT ![t] = nextSeq ]
              /\ bufMsgId'   = [ bufMsgId EXCEPT ![t] = 0 ]
              /\ bufText'    = [ bufText EXCEPT ![t] = 0 ]
              /\ bufThink'   = [ bufThink EXCEPT ![t] = 0 ]
              /\ knownCount' =
                     IF t \in syncedTabs /\ t \notin staleTabs /\ ~HasMsgId(flushed, newId)
                     THEN [ knownCount EXCEPT ![t] = @ + 1 ]
                     ELSE knownCount
              /\ obsMsgId'   = [ obsMsgId EXCEPT ![t] = nextObs.id ]
              /\ obsText'    = [ obsText EXCEPT ![t] = nextObs.txt ]
              /\ obsThink'   = [ obsThink EXCEPT ![t] = nextObs.thk ]
          ELSE
              UNCHANGED << clientMsgs, bufMsgId, bufText, bufThink,
                           knownCount, obsMsgId, obsText, obsThink >>
    /\ UNCHANGED << serverTabs, usedTabs, connected, gen, clientTabs, selectedTab,
                    syncedTabs, staleTabs, staleAnchor, loadingTabs, inFlight >>

(*
 * 3. Daemon streams a text or thinking delta (+1).
 *    If connected and the client already has the streaming message locally,
 *    PendingDeltaBuffer either buffers it (throttled / background tab) or flushes immediately.
 *)
ServerStreamDelta(t, kind, flushNow) ==
    /\ t \in serverTabs
    /\ Len(serverMsgs[t]) > 0
    /\ LET idx == Len(serverMsgs[t])
           m   == serverMsgs[t][idx]
       IN
       /\ m.status = "streaming"
       /\ IF kind = "text" THEN m.textLen < MaxLen ELSE m.thinkLen < MaxLen
       /\ LET updatedServerMsg ==
                  IF kind = "text"
                  THEN [ m EXCEPT !.textLen = @ + 1 ]
                  ELSE [ m EXCEPT !.thinkLen = @ + 1 ]
          IN
          /\ serverMsgs' = [ serverMsgs EXCEPT ![t][idx] = updatedServerMsg ]
          /\ IF connected /\ t \in clientTabs /\ HasMsgId(clientMsgs[t], m.id) THEN
                 \* Guard: only apply WS delta if client still sees this message as streaming
                 LET cIdx == IndexOfMsgId(clientMsgs[t], m.id)
                     cMsg == clientMsgs[t][cIdx]
                 IN IF cMsg.status = "streaming" THEN
                        LET newBufId  == m.id
                            newBufTxt == (IF bufMsgId[t] = m.id THEN bufText[t] ELSE 0) + (IF kind = "text" THEN 1 ELSE 0)
                            newBufThk == (IF bufMsgId[t] = m.id THEN bufThink[t] ELSE 0) + (IF kind = "think" THEN 1 ELSE 0)
                            effSeq    == ApplyBufToSeq(clientMsgs[t], newBufId, newBufTxt, newBufThk)
                            nextObs   == NextObsForTab(t, effSeq, TRUE, TRUE)
                        IN
                        /\ IF flushNow /\ selectedTab = t THEN
                               /\ clientMsgs' = [ clientMsgs EXCEPT ![t] = effSeq ]
                               /\ bufMsgId'   = [ bufMsgId EXCEPT ![t] = 0 ]
                               /\ bufText'    = [ bufText EXCEPT ![t] = 0 ]
                               /\ bufThink'   = [ bufThink EXCEPT ![t] = 0 ]
                           ELSE
                               /\ clientMsgs' = clientMsgs
                               /\ bufMsgId'   = [ bufMsgId EXCEPT ![t] = newBufId ]
                               /\ bufText'    = [ bufText EXCEPT ![t] = newBufTxt ]
                               /\ bufThink'   = [ bufThink EXCEPT ![t] = newBufThk ]
                        /\ obsMsgId' = [ obsMsgId EXCEPT ![t] = nextObs.id ]
                        /\ obsText'  = [ obsText EXCEPT ![t] = nextObs.txt ]
                        /\ obsThink' = [ obsThink EXCEPT ![t] = nextObs.thk ]
                    ELSE
                        UNCHANGED << clientMsgs, bufMsgId, bufText, bufThink,
                                     obsMsgId, obsText, obsThink >>
             ELSE
                 UNCHANGED << clientMsgs, bufMsgId, bufText, bufThink,
                              obsMsgId, obsText, obsThink >>
    /\ UNCHANGED << serverTabs, usedTabs, connected, gen, clientTabs, selectedTab,
                    syncedTabs, staleTabs, staleAnchor, loadingTabs, knownCount, inFlight >>

(* 4. Daemon finalizes the streaming tail message (status -> "done"). *)
ServerFinishMessage(t) ==
    /\ t \in serverTabs
    /\ Len(serverMsgs[t]) > 0
    /\ LET idx == Len(serverMsgs[t])
           m   == serverMsgs[t][idx]
       IN
       /\ m.status = "streaming"
       /\ LET doneMsg == [ m EXCEPT !.status = "done" ]
          IN
          /\ serverMsgs' = [ serverMsgs EXCEPT ![t][idx] = doneMsg ]
          /\ IF connected /\ t \in clientTabs THEN
                 LET flushed == EffectiveClientMsgs(t)
                     nextSeq ==
                         IF HasMsgId(flushed, doneMsg.id)
                         THEN [ flushed EXCEPT ![IndexOfMsgId(flushed, doneMsg.id)] = doneMsg ]
                         ELSE Append(flushed, doneMsg)
                     nextObs == NextObsForTab(t, nextSeq, TRUE, TRUE)
                 IN
                 /\ clientMsgs' = [ clientMsgs EXCEPT ![t] = nextSeq ]
                 /\ bufMsgId'   = [ bufMsgId EXCEPT ![t] = 0 ]
                 /\ bufText'    = [ bufText EXCEPT ![t] = 0 ]
                 /\ bufThink'   = [ bufThink EXCEPT ![t] = 0 ]
                 /\ obsMsgId'   = [ obsMsgId EXCEPT ![t] = nextObs.id ]
                 /\ obsText'    = [ obsText EXCEPT ![t] = nextObs.txt ]
                 /\ obsThink'   = [ obsThink EXCEPT ![t] = nextObs.thk ]
             ELSE
                 UNCHANGED << clientMsgs, bufMsgId, bufText, bufThink,
                              obsMsgId, obsText, obsThink >>
    /\ UNCHANGED << serverTabs, usedTabs, connected, gen, clientTabs, selectedTab,
                    syncedTabs, staleTabs, staleAnchor, loadingTabs, knownCount, inFlight >>

(*
 * 5. Daemon deletes tab t. Note: an HTTP GET response already in flight for t
 *    remains in inFlight to model the race where api.getTabMessages already
 *    returned before tab_deleted acquired socketLock.
 *)
ServerDeleteTab(t) ==
    /\ t \in serverTabs
    /\ serverTabs' = serverTabs \ {t}
    /\ serverMsgs' = [ serverMsgs EXCEPT ![t] = <<>> ]
    /\ IF connected THEN
           LET remTabs == clientTabs \ {t}
               nextSel ==
                   IF selectedTab # t THEN selectedTab
                   ELSE IF remTabs = {} THEN NONE
                   ELSE CHOOSE x \in remTabs : TRUE
           IN
           /\ clientTabs'  = remTabs
           /\ selectedTab' = nextSel
           /\ syncedTabs'  = syncedTabs \ {t}
           /\ staleTabs'   = staleTabs \ {t}
           /\ staleAnchor' = [ staleAnchor EXCEPT ![t] = 0 ]
           /\ loadingTabs' = loadingTabs \ {t}
           /\ knownCount'  = [ knownCount EXCEPT ![t] = 0 ]
           /\ clientMsgs'  = [ clientMsgs EXCEPT ![t] = <<>> ]
           /\ bufMsgId'    = [ bufMsgId EXCEPT ![t] = 0 ]
           /\ bufText'     = [ bufText EXCEPT ![t] = 0 ]
           /\ bufThink'    = [ bufThink EXCEPT ![t] = 0 ]
           /\ obsMsgId'    = [ obsMsgId EXCEPT ![t] = 0 ]
           /\ obsText'     = [ obsText EXCEPT ![t] = 0 ]
           /\ obsThink'    = [ obsThink EXCEPT ![t] = 0 ]
       ELSE
           UNCHANGED << clientTabs, selectedTab, syncedTabs, staleTabs, staleAnchor, loadingTabs,
                        knownCount, clientMsgs, bufMsgId, bufText, bufThink,
                        obsMsgId, obsText, obsThink >>
    /\ UNCHANGED << usedTabs, connected, gen, inFlight >>

(* 6. Client scheduled flush timer fires for the active tab. *)
ClientFlushPending ==
    /\ selectedTab # NONE
    /\ selectedTab \in clientTabs
    /\ bufMsgId[selectedTab] # 0
    /\ LET t       == selectedTab
           flushed == EffectiveClientMsgs(t)
       IN
       /\ clientMsgs' = [ clientMsgs EXCEPT ![t] = flushed ]
       /\ bufMsgId'   = [ bufMsgId EXCEPT ![t] = 0 ]
       /\ bufText'    = [ bufText EXCEPT ![t] = 0 ]
       /\ bufThink'   = [ bufThink EXCEPT ![t] = 0 ]
    /\ UNCHANGED << serverTabs, usedTabs, serverMsgs, connected, gen, clientTabs, selectedTab,
                    syncedTabs, staleTabs, staleAnchor, loadingTabs, knownCount, inFlight,
                    obsMsgId, obsText, obsThink >>

(* 7. Client selects tab t (flushes buffered deltas for t). *)
ClientSelectTab(t) ==
    /\ t \in clientTabs
    /\ selectedTab # t
    /\ LET flushed == EffectiveClientMsgs(t)
       IN
       /\ selectedTab' = t
       /\ clientMsgs'  = [ clientMsgs EXCEPT ![t] = flushed ]
       /\ bufMsgId'    = [ bufMsgId EXCEPT ![t] = 0 ]
       /\ bufText'     = [ bufText EXCEPT ![t] = 0 ]
       /\ bufThink'    = [ bufThink EXCEPT ![t] = 0 ]
    /\ UNCHANGED << serverTabs, usedTabs, serverMsgs, connected, gen, clientTabs,
                    syncedTabs, staleTabs, staleAnchor, loadingTabs, knownCount, inFlight,
                    obsMsgId, obsText, obsThink >>

(* 8. Client starts an HTTP GET /messages for tab t, capturing a server snapshot. *)
ClientStartRefresh(t) ==
    /\ connected
    /\ t \in clientTabs
    /\ t \in serverTabs
    /\ Cardinality(inFlight) < MaxInFlight
    /\ LET afterId ==
               IF t \notin syncedTabs THEN 0
               ELSE IF t \in staleTabs THEN staleAnchor[t]
               ELSE IncrementalAfterId(clientMsgs[t])
           isInc   == afterId # 0
           snap    == MessagesAfter(serverMsgs[t], afterId)
           req     == [ tab         |-> t,
                        afterId     |-> afterId,
                        incremental |-> isInc,
                        gen         |-> gen,
                        snapMsgs    |-> snap ]
       IN
       /\ req \notin inFlight
       /\ inFlight'    = inFlight \cup {req}
       /\ loadingTabs' =
              IF Len(clientMsgs[t]) = 0 /\ Len(serverMsgs[t]) > 0
              THEN loadingTabs \cup {t}
              ELSE loadingTabs
    /\ UNCHANGED << serverTabs, usedTabs, serverMsgs, connected, gen, clientTabs, selectedTab,
                    syncedTabs, staleTabs, staleAnchor, knownCount, clientMsgs,
                    bufMsgId, bufText, bufThink, obsMsgId, obsText, obsThink >>

(*
 * 9. An in-flight HTTP GET /messages response arrives on the client.
 *    Safe protocol requirements verified by this spec:
 *      (a) Ignore if req.gen # gen OR req.tab \notin clientTabs (prevents deleted-tab resurrection).
 *      (b) Flush PendingDeltaBuffer for req.tab BEFORE merging (prevents dropping in-flight WS deltas).
 *      (c) Reconcile both textLen and thinkLen when both existing and incoming are streaming.
 *)
ClientCompleteRefresh(req) ==
    /\ req \in inFlight
    /\ inFlight' = inFlight \ {req}
    /\ LET t == req.tab
       IN IF req.gen # gen \/ t \notin clientTabs THEN
              /\ loadingTabs' = loadingTabs \ {t}
              /\ UNCHANGED << syncedTabs, staleTabs, staleAnchor, knownCount, clientMsgs,
                              bufMsgId, bufText, bufThink, obsMsgId, obsText, obsThink >>
          ELSE
              LET flushed == EffectiveClientMsgs(t)
                  merged  == MergeMessages(flushed, req.snapMsgs, req.afterId, req.incremental)
                  nextObs == NextObsForTab(t, merged, TRUE, connected)
              IN
              /\ syncedTabs'  = syncedTabs \cup {t}
              /\ staleTabs'   = staleTabs \ {t}
              /\ staleAnchor' = [ staleAnchor EXCEPT ![t] = 0 ]
              /\ loadingTabs' = loadingTabs \ {t}
              /\ clientMsgs'  = [ clientMsgs EXCEPT ![t] = merged ]
              /\ bufMsgId'    = [ bufMsgId EXCEPT ![t] = 0 ]
              /\ bufText'     = [ bufText EXCEPT ![t] = 0 ]
              /\ bufThink'    = [ bufThink EXCEPT ![t] = 0 ]
              /\ knownCount'  = [ knownCount EXCEPT ![t] = Max(Len(merged), @) ]
              /\ obsMsgId'    = [ obsMsgId EXCEPT ![t] = nextObs.id ]
              /\ obsText'     = [ obsText EXCEPT ![t] = nextObs.txt ]
              /\ obsThink'    = [ obsThink EXCEPT ![t] = nextObs.thk ]
    /\ UNCHANGED << serverTabs, usedTabs, serverMsgs, connected, gen, clientTabs, selectedTab >>

(* 10. WebSocket disconnects: bump generation, clear pending deltas and loading flags. *)
Disconnect ==
    /\ connected
    /\ gen < MaxGen
    /\ connected'   = FALSE
    /\ gen'         = gen + 1
    /\ loadingTabs' = {}
    /\ bufMsgId'    = [ t \in Tabs |-> 0 ]
    /\ bufText'     = [ t \in Tabs |-> 0 ]
    /\ bufThink'    = [ t \in Tabs |-> 0 ]
    /\ obsMsgId'    = [ t \in Tabs |-> 0 ]
    /\ obsText'     = [ t \in Tabs |-> 0 ]
    /\ obsThink'    = [ t \in Tabs |-> 0 ]
    /\ UNCHANGED << serverTabs, usedTabs, serverMsgs, clientTabs, selectedTab,
                    syncedTabs, staleTabs, staleAnchor, knownCount, clientMsgs, inFlight >>

(* 11. WebSocket reconnects and delivers a snapshot of serverTabs. *)
ReconnectSnapshot ==
    /\ ~connected
    /\ LET nextSel ==
               IF selectedTab \in serverTabs THEN selectedTab
               ELSE IF serverTabs = {} THEN NONE
               ELSE CHOOSE t \in serverTabs : TRUE
           nextSynced ==
               { t \in serverTabs :
                   (t \in syncedTabs /\ (IsTabUpToDateOnSnapshot(t) \/ Len(clientMsgs[t]) > 0))
                   \/ (t \notin syncedTabs /\ Len(serverMsgs[t]) = 0 /\ Len(clientMsgs[t]) = 0) }
           nextStale ==
               { t \in serverTabs :
                   (t \in syncedTabs /\ (t \in staleTabs \/ ~IsTabUpToDateOnSnapshot(t)) /\ Len(clientMsgs[t]) > 0) }
       IN
       /\ connected'   = TRUE
       /\ clientTabs'  = serverTabs
       /\ selectedTab' = nextSel
       /\ syncedTabs'  = nextSynced
       /\ staleTabs'   = nextStale
       /\ staleAnchor' = [ t \in Tabs |->
                             IF t \notin nextStale THEN 0
                             ELSE IF t \in staleTabs THEN staleAnchor[t]
                             ELSE IncrementalAfterId(clientMsgs[t]) ]
       /\ loadingTabs' = {}
       /\ clientMsgs'  = [ t \in Tabs |-> IF t \in serverTabs THEN clientMsgs[t] ELSE <<>> ]
       /\ knownCount'  = [ t \in Tabs |->
                             IF t \notin serverTabs THEN 0
                             ELSE IF t \notin syncedTabs /\ Len(serverMsgs[t]) = 0 /\ Len(clientMsgs[t]) = 0 THEN 0
                             ELSE knownCount[t] ]
       /\ bufMsgId'    = [ t \in Tabs |-> 0 ]
       /\ bufText'     = [ t \in Tabs |-> 0 ]
       /\ bufThink'    = [ t \in Tabs |-> 0 ]
       /\ obsMsgId'    = [ t \in Tabs |-> 0 ]
       /\ obsText'     = [ t \in Tabs |-> 0 ]
       /\ obsThink'    = [ t \in Tabs |-> 0 ]
    /\ UNCHANGED << serverTabs, usedTabs, serverMsgs, gen, inFlight >>

Next ==
    \/ \E t \in Tabs : ServerCreateTab(t)
    \/ \E t \in Tabs : ServerCreateMessage(t)
    \/ \E t \in Tabs, kind \in {"text", "think"}, flushNow \in BOOLEAN :
           ServerStreamDelta(t, kind, flushNow)
    \/ \E t \in Tabs : ServerFinishMessage(t)
    \/ \E t \in Tabs : ServerDeleteTab(t)
    \/ ClientFlushPending
    \/ \E t \in Tabs : ClientSelectTab(t)
    \/ \E t \in Tabs : ClientStartRefresh(t)
    \/ \E req \in inFlight : ClientCompleteRefresh(req)
    \/ Disconnect
    \/ ReconnectSnapshot

Spec == Init /\ [][Next]_vars

-----------------------------------------------------------------------------
(* Safety Invariants *)

TypeOK ==
    /\ serverTabs  \subseteq Tabs
    /\ clientTabs  \subseteq Tabs
    /\ selectedTab \in Tabs \cup {NONE}
    /\ syncedTabs  \subseteq Tabs
    /\ staleTabs   \subseteq Tabs
    /\ loadingTabs \subseteq Tabs
    /\ connected   \in BOOLEAN
    /\ gen         \in 1..MaxGen

(* No tab absent from clientTabs may linger in sync metadata, messages, or delta buffers. *)
DeletedTabClean ==
    \A t \in Tabs :
        t \notin clientTabs =>
            /\ t \notin syncedTabs
            /\ t \notin staleTabs
            /\ t \notin loadingTabs
            /\ clientMsgs[t] = <<>>
            /\ bufMsgId[t] = 0
            /\ bufText[t] = 0
            /\ bufThink[t] = 0

(* Selected tab, when non-NONE, is always an existing client tab. *)
SelectedTabValid ==
    selectedTab = NONE \/ selectedTab \in clientTabs

(* Client messages for every tab have strictly increasing, unique IDs. *)
NoDuplicateAndOrderedIds ==
    \A t \in Tabs :
        \A i, j \in 1..Len(clientMsgs[t]) :
            i < j => clientMsgs[t][i].id < clientMsgs[t][j].id

(*
 * Within a connection generation, effective streaming text and thinking lengths
 * never regress (catches dropped buffered deltas and thinking-only GET overwrite).
 *)
NoDeltaRegression ==
    \A t \in clientTabs :
        IF connected /\ obsMsgId[t] # 0 /\ Len(clientMsgs[t]) > 0 THEN
            LET eff  == EffectiveClientMsgs(t)
                tail == LastMsg(eff)
            IN (tail.id = obsMsgId[t] /\ tail.status = "streaming") =>
                   /\ tail.textLen >= obsText[t]
                   /\ tail.thinkLen >= obsThink[t]
        ELSE TRUE

(*
 * Effective client content never exceeds the daemon's authoritative content
 * (catches double-applied deltas or stale buffer reuse).
 *)
EffectiveNeverExceedsServer ==
    \A t \in (clientTabs \cap serverTabs) :
        LET eff == EffectiveClientMsgs(t)
        IN \A i \in 1..Len(eff) :
               /\ HasMsgId(serverMsgs[t], eff[i].id)
               /\ LET sMsg == serverMsgs[t][IndexOfMsgId(serverMsgs[t], eff[i].id)]
                  IN /\ eff[i].textLen  <= sMsg.textLen
                     /\ eff[i].thinkLen <= sMsg.thinkLen

(*
 * Whenever connected and a tab is marked synced & not stale with all server
 * messages finalized, the client's effective messages must match the daemon's
 * truth (no stale GET may downgrade a finalized message back to streaming).
 *)
SyncedAndCleanMatchesServer ==
    connected =>
        \A t \in (clientTabs \cap serverTabs) :
            (t \in syncedTabs /\ t \notin staleTabs
             /\ \A i \in 1..Len(serverMsgs[t]) : serverMsgs[t][i].status = "done") =>
                EffectiveClientMsgs(t) = serverMsgs[t]

=============================================================================
