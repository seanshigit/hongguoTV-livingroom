-------------------- MODULE WaterfallFeedCoalescing --------------------
(*
 * TLA+ Formal Specification of FeedCache + SingleFlight + ContentRepository
 * Waterfall Feed Coalescing, Generation-Keyed Slice Isolation, Bounded Prewarm
 * Rejection Policy, and Close Teardown Lifecycle.
 *
 * Models purely operational state (NO synthetic bug-flag booleans):
 * - SingleFlight.cancelAll() vs blocked post-force AND pre-force QUEUED waiters on close()
 * - Generation-keyed slice keys ("$feedKey#g$gen#p$page") preventing pre-force Flight orphaning
 * - prewarmExecutor DiscardPolicy vs AbortPolicy token reclamation
 * - Generation-fenced loadWaterfallInitial(force=true) vs stale pre-force commit
 * - Contiguous page-append fencing in loadWaterfallMore() after force refresh
 *)
EXTENDS Integers, FiniteSets

CONSTANT Patched

Gens == 1..3
Pages == {1, 2, 3}

VARIABLES
    feedGen,             \* Per-key monotonic feed generation (1..3)
    feedPages,           \* Exact set of pages currently stored in FeedCache[key] (\subseteq 1..3)
    feedCommittedGen,    \* Generation of the snapshot currently in FeedCache[key] (0 if empty)
    flightState,         \* Active latest-gen SingleFlight state: "NONE" | "QUEUED" | "RUNNING" | "DONE"
    flightFutureDone,    \* TRUE iff latest-gen flight's CompletableFuture has completed
    flightGen,           \* Generation captured when latest-gen flight started (0 if none)
    waiterState,         \* Foreground waiter on latest-gen flight: "IDLE" | "WAITING" | "DONE" | "CANCELLED"
    oldFlightPending,    \* TRUE iff a pre-force QUEUED flight is still pending after ForceRefresh
    oldFlightFutureDone, \* TRUE iff that pre-force flight's CompletableFuture has completed
    oldWaiterWaiting,    \* TRUE iff a pre-force caller is still awaiting oldFlightFutureDone
    repoClosed,          \* TRUE iff ContentRepository.close() has been invoked
    prewarmQueueFull,    \* Environment state: bounded 32-slot prewarmExecutor queue is full
    prefetchTokenHeld,   \* TRUE iff token is currently held in pendingPrefetches
    prefetchTaskQueued,  \* TRUE iff runnable owning the token is actually queued/running
    moreInFlight,        \* TRUE iff loadWaterfallMore() is currently fetching moreNextPage
    moreStartGen,        \* Generation captured by loadWaterfallMore() before HTTP fetch (0..3)
    moreNextPage         \* Next page number captured by loadWaterfallMore() (0..3)

vars == <<
    feedGen, feedPages, feedCommittedGen,
    flightState, flightFutureDone, flightGen, waiterState,
    oldFlightPending, oldFlightFutureDone, oldWaiterWaiting,
    repoClosed, prewarmQueueFull, prefetchTokenHeld, prefetchTaskQueued,
    moreInFlight, moreStartGen, moreNextPage
>>

TypeOK ==
    /\ feedGen \in Gens
    /\ feedPages \in SUBSET Pages
    /\ feedCommittedGen \in 0..3
    /\ flightState \in {"NONE", "QUEUED", "RUNNING", "DONE"}
    /\ flightFutureDone \in BOOLEAN
    /\ flightGen \in 0..3
    /\ waiterState \in {"IDLE", "WAITING", "DONE", "CANCELLED"}
    /\ oldFlightPending \in BOOLEAN
    /\ oldFlightFutureDone \in BOOLEAN
    /\ oldWaiterWaiting \in BOOLEAN
    /\ repoClosed \in BOOLEAN
    /\ prewarmQueueFull \in BOOLEAN
    /\ prefetchTokenHeld \in BOOLEAN
    /\ prefetchTaskQueued \in BOOLEAN
    /\ moreInFlight \in BOOLEAN
    /\ moreStartGen \in 0..3
    /\ moreNextPage \in 0..3

Init ==
    /\ feedGen = 1
    /\ feedPages = {}
    /\ feedCommittedGen = 0
    /\ flightState = "NONE"
    /\ flightFutureDone = FALSE
    /\ flightGen = 0
    /\ waiterState = "IDLE"
    /\ oldFlightPending = FALSE
    /\ oldFlightFutureDone = FALSE
    /\ oldWaiterWaiting = FALSE
    /\ repoClosed = FALSE
    /\ prewarmQueueFull = FALSE
    /\ prefetchTokenHeld = FALSE
    /\ prefetchTaskQueued = FALSE
    /\ moreInFlight = FALSE
    /\ moreStartGen = 0
    /\ moreNextPage = 0

\* Action 1: Foreground caller starts loadWaterfallInitial(key, force=FALSE) -> acquires SingleFlight for p1..p2
StartInitialLoad ==
    /\ ~repoClosed
    /\ flightState = "NONE"
    /\ waiterState \in {"IDLE", "DONE", "CANCELLED"}
    /\ feedPages = {}
    /\ flightState' = "QUEUED"
    /\ flightFutureDone' = FALSE
    /\ flightGen' = feedGen
    /\ waiterState' = "WAITING"
    /\ UNCHANGED <<feedGen, feedPages, feedCommittedGen,
                   oldFlightPending, oldFlightFutureDone, oldWaiterWaiting,
                   repoClosed, prewarmQueueFull, prefetchTokenHeld, prefetchTaskQueued,
                   moreInFlight, moreStartGen, moreNextPage>>

\* Action 2: feedExecutor picks up queued latest-gen flight task and begins HTTP fetch
FlightWorkerStart ==
    /\ ~repoClosed
    /\ flightState = "QUEUED"
    /\ flightState' = "RUNNING"
    /\ UNCHANGED <<feedGen, feedPages, feedCommittedGen, flightFutureDone, flightGen,
                   waiterState, oldFlightPending, oldFlightFutureDone, oldWaiterWaiting,
                   repoClosed, prewarmQueueFull, prefetchTokenHeld,
                   prefetchTaskQueued, moreInFlight, moreStartGen, moreNextPage>>

\* Action 3: Active initial flight finishes HTTP fetch and commits {1, 2} (or {1} on p2 degrade) to FeedCache
FlightWorkerFinish(initPages) ==
    /\ initPages \in {{1}, {1, 2}}
    /\ flightState = "RUNNING"
    /\ flightState' = "DONE"
    /\ flightFutureDone' = TRUE
    /\ IF Patched THEN
           \* Patched: feedCache.putIfGeneration(startGen, ...) rejects stale pre-force commits
           IF flightGen = feedGen THEN
               /\ feedPages' = initPages
               /\ feedCommittedGen' = flightGen
           ELSE
               UNCHANGED <<feedPages, feedCommittedGen>>
       ELSE
           \* Unpatched: unconditional feedCache.put() overwrites newer force-refresh generation
           /\ feedPages' = initPages
           /\ feedCommittedGen' = flightGen
    /\ UNCHANGED <<feedGen, flightGen, waiterState,
                   oldFlightPending, oldFlightFutureDone, oldWaiterWaiting,
                   repoClosed, prewarmQueueFull,
                   prefetchTokenHeld, prefetchTaskQueued, moreInFlight, moreStartGen, moreNextPage>>

\* Action 4: Foreground waiter observes completed CompletableFuture and releases handle
WaiterComplete ==
    /\ waiterState = "WAITING"
    /\ flightFutureDone = TRUE
    /\ waiterState' = IF repoClosed THEN "CANCELLED" ELSE "DONE"
    /\ flightState' = "NONE"
    /\ flightFutureDone' = FALSE
    /\ flightGen' = 0
    /\ UNCHANGED <<feedGen, feedPages, feedCommittedGen,
                   oldFlightPending, oldFlightFutureDone, oldWaiterWaiting,
                   repoClosed, prewarmQueueFull, prefetchTokenHeld, prefetchTaskQueued,
                   moreInFlight, moreStartGen, moreNextPage>>

\* Action 5: User triggers loadWaterfallInitial(key, force=TRUE)
ForceRefresh ==
    /\ ~repoClosed
    /\ feedGen < 3
    /\ ~oldFlightPending
    /\ ~oldWaiterWaiting
    /\ feedGen' = feedGen + 1
    /\ feedPages' = {}
    /\ feedCommittedGen' = 0
    /\ IF Patched THEN
           \* Patched: generation-keyed slice key ("#g$gen#p$page") starts fresh flight without
           \* overwriting any pre-force QUEUED flight in SingleFlight.inFlight!
           /\ flightState' = "QUEUED"
           /\ flightFutureDone' = FALSE
           /\ flightGen' = feedGen + 1
           /\ waiterState' = "WAITING"
           /\ IF flightState = "QUEUED" /\ waiterState = "WAITING" THEN
                  /\ oldFlightPending' = TRUE
                  /\ oldFlightFutureDone' = FALSE
                  /\ oldWaiterWaiting' = TRUE
              ELSE
                  UNCHANGED <<oldFlightPending, oldFlightFutureDone, oldWaiterWaiting>>
       ELSE
           \* Unpatched:
           \* - When flightState = "QUEUED": bypassExisting=true overwrites inFlight[sKey], orphaning oldFlight!
           \* - When flightState = "RUNNING": joins stale flight (keeping old flightGen), causing stale commit!
           IF flightState = "QUEUED" /\ waiterState = "WAITING" THEN
               /\ oldFlightPending' = TRUE
               /\ oldFlightFutureDone' = FALSE
               /\ oldWaiterWaiting' = TRUE
               /\ flightState' = "QUEUED"
               /\ flightFutureDone' = FALSE
               /\ flightGen' = feedGen + 1
               /\ waiterState' = "WAITING"
           ELSE IF flightState = "RUNNING" THEN
               /\ waiterState' = "WAITING"
               /\ UNCHANGED <<flightState, flightFutureDone, flightGen,
                              oldFlightPending, oldFlightFutureDone, oldWaiterWaiting>>
           ELSE
               /\ flightState' = "QUEUED"
               /\ flightFutureDone' = FALSE
               /\ flightGen' = feedGen + 1
               /\ waiterState' = "WAITING"
               /\ UNCHANGED <<oldFlightPending, oldFlightFutureDone, oldWaiterWaiting>>
    /\ UNCHANGED <<repoClosed, prewarmQueueFull, prefetchTokenHeld, prefetchTaskQueued,
                   moreInFlight, moreStartGen, moreNextPage>>

\* Action 6: Pre-force queued flight runs normally while repo is open (never overwrites newer generation when Patched)
OldFlightFinish ==
    /\ ~repoClosed
    /\ oldFlightPending = TRUE
    /\ oldFlightPending' = FALSE
    /\ oldFlightFutureDone' = TRUE
    /\ UNCHANGED <<feedGen, feedPages, feedCommittedGen,
                   flightState, flightFutureDone, flightGen, waiterState,
                   oldWaiterWaiting, repoClosed, prewarmQueueFull,
                   prefetchTokenHeld, prefetchTaskQueued,
                   moreInFlight, moreStartGen, moreNextPage>>

\* Action 7: Pre-force waiter observes completed oldFlightFutureDone and exits
OldWaiterComplete ==
    /\ oldWaiterWaiting = TRUE
    /\ oldFlightFutureDone = TRUE
    /\ oldWaiterWaiting' = FALSE
    /\ oldFlightFutureDone' = FALSE
    /\ UNCHANGED <<feedGen, feedPages, feedCommittedGen,
                   flightState, flightFutureDone, flightGen, waiterState,
                   oldFlightPending, repoClosed, prewarmQueueFull,
                   prefetchTokenHeld, prefetchTaskQueued,
                   moreInFlight, moreStartGen, moreNextPage>>

\* Action 8: User scrolls near bottom -> loadWaterfallMore() captures startGen and nextPage = loadedPages + 1
StartLoadMore ==
    /\ ~repoClosed
    /\ ~moreInFlight
    /\ feedPages # {}
    /\ Cardinality(feedPages) < 3
    /\ moreInFlight' = TRUE
    /\ moreStartGen' = feedGen
    /\ moreNextPage' = Cardinality(feedPages) + 1
    /\ UNCHANGED <<feedGen, feedPages, feedCommittedGen, flightState, flightFutureDone,
                   flightGen, waiterState, oldFlightPending, oldFlightFutureDone, oldWaiterWaiting,
                   repoClosed, prewarmQueueFull, prefetchTokenHeld, prefetchTaskQueued>>

\* Action 9: loadWaterfallMore() finishes fetching moreNextPage and attempts to append into FeedCache
FinishLoadMore ==
    /\ moreInFlight = TRUE
    /\ moreInFlight' = FALSE
    /\ moreStartGen' = 0
    /\ moreNextPage' = 0
    /\ IF Patched THEN
           \* Patched: updateIfGeneration refuses append if generation changed OR loadedPages # nextPage - 1
           IF ~repoClosed /\ moreStartGen = feedGen /\ feedPages # {} /\ Cardinality(feedPages) = moreNextPage - 1 THEN
               /\ feedPages' = feedPages \cup {moreNextPage}
               /\ feedCommittedGen' = feedGen
           ELSE
               UNCHANGED <<feedPages, feedCommittedGen>>
       ELSE
           \* Unpatched: checked only base.loadedPages < nextPage with no generation/contiguity guard -> allows {1, 3} gap!
           IF ~repoClosed /\ feedPages # {} /\ Cardinality(feedPages) < moreNextPage THEN
               /\ feedPages' = feedPages \cup {moreNextPage}
               /\ feedCommittedGen' = moreStartGen
           ELSE
               UNCHANGED <<feedPages, feedCommittedGen>>
    /\ UNCHANGED <<feedGen, flightState, flightFutureDone, flightGen, waiterState,
                   oldFlightPending, oldFlightFutureDone, oldWaiterWaiting,
                   repoClosed, prewarmQueueFull, prefetchTokenHeld, prefetchTaskQueued>>

\* Action 10: Bounded prewarmExecutor queue toggles between available and full
TogglePrewarmQueueFull ==
    /\ ~repoClosed
    /\ prewarmQueueFull' = ~prewarmQueueFull
    /\ UNCHANGED <<feedGen, feedPages, feedCommittedGen, flightState, flightFutureDone,
                   flightGen, waiterState, oldFlightPending, oldFlightFutureDone, oldWaiterWaiting,
                   repoClosed, prefetchTokenHeld, prefetchTaskQueued,
                   moreInFlight, moreStartGen, moreNextPage>>

\* Action 11: prefetchNextSlice / prefetchFeed inserts token and submits runnable to prewarmExecutor
SchedulePrefetch ==
    /\ ~repoClosed
    /\ ~prefetchTokenHeld
    /\ IF ~prewarmQueueFull THEN
           /\ prefetchTokenHeld' = TRUE
           /\ prefetchTaskQueued' = TRUE
       ELSE IF Patched THEN
           \* Patched (AbortPolicy): RejectedExecutionException caught -> token reclaimed immediately
           /\ prefetchTokenHeld' = FALSE
           /\ prefetchTaskQueued' = FALSE
       ELSE
           \* Unpatched (DiscardPolicy): runnable silently dropped -> token leaked forever!
           /\ prefetchTokenHeld' = TRUE
           /\ prefetchTaskQueued' = FALSE
    /\ UNCHANGED <<feedGen, feedPages, feedCommittedGen, flightState, flightFutureDone,
                   flightGen, waiterState, oldFlightPending, oldFlightFutureDone, oldWaiterWaiting,
                   repoClosed, prewarmQueueFull, moreInFlight, moreStartGen, moreNextPage>>

\* Action 12: Queued prefetch runnable finishes and removes its token in finally
CompletePrefetchTask ==
    /\ prefetchTaskQueued = TRUE
    /\ prefetchTaskQueued' = FALSE
    /\ prefetchTokenHeld' = FALSE
    /\ UNCHANGED <<feedGen, feedPages, feedCommittedGen, flightState, flightFutureDone,
                   flightGen, waiterState, oldFlightPending, oldFlightFutureDone, oldWaiterWaiting,
                   repoClosed, prewarmQueueFull, moreInFlight, moreStartGen, moreNextPage>>

\* Action 13: ContentRepository.close() tears down executors and cancels all tracked flights
CloseRepo ==
    /\ ~repoClosed
    /\ repoClosed' = TRUE
    /\ prefetchTaskQueued' = FALSE
    /\ prefetchTokenHeld' = FALSE
    /\ IF flightState \in {"QUEUED", "RUNNING"} THEN
           IF Patched THEN
               \* Patched: SingleFlight.cancelAll() completes latest-gen future exceptionally
               /\ flightState' = "DONE"
               /\ flightFutureDone' = TRUE
           ELSE
               \* Unpatched: feedExecutor.shutdownNow() drops QUEUED flight without completing future
               IF flightState = "QUEUED" THEN
                   /\ flightState' = "NONE"
                   /\ flightFutureDone' = FALSE
               ELSE
                   /\ flightState' = "DONE"
                   /\ flightFutureDone' = TRUE
       ELSE
           UNCHANGED <<flightState, flightFutureDone>>
    /\ IF oldFlightPending THEN
           IF Patched THEN
               \* Patched: generation-keyed slice key kept pre-force flight tracked in inFlight,
               \* so SingleFlight.cancelAll() completes oldFlightFutureDone too!
               /\ oldFlightPending' = FALSE
               /\ oldFlightFutureDone' = TRUE
           ELSE
               \* Unpatched (V2 bypassExisting): overwritten pre-force flight was orphaned from inFlight
               \* and dropped by shutdownNow() -> oldWaiterWaiting hangs forever!
               /\ oldFlightPending' = FALSE
               /\ oldFlightFutureDone' = FALSE
       ELSE
           UNCHANGED <<oldFlightPending, oldFlightFutureDone>>
    /\ UNCHANGED <<feedGen, feedPages, feedCommittedGen, flightGen, waiterState,
                   oldWaiterWaiting, prewarmQueueFull, moreInFlight, moreStartGen, moreNextPage>>

\* Action 14: Terminal closed stuttering step
ClosedIdle ==
    /\ repoClosed = TRUE
    /\ (waiterState # "WAITING" \/ ~flightFutureDone)
    /\ (~oldWaiterWaiting \/ ~oldFlightFutureDone)
    /\ ~moreInFlight
    /\ ~prefetchTaskQueued
    /\ UNCHANGED vars

Next ==
    \/ StartInitialLoad
    \/ FlightWorkerStart
    \/ \E ps \in {{1}, {1, 2}} : FlightWorkerFinish(ps)
    \/ WaiterComplete
    \/ ForceRefresh
    \/ OldFlightFinish
    \/ OldWaiterComplete
    \/ StartLoadMore
    \/ FinishLoadMore
    \/ TogglePrewarmQueueFull
    \/ SchedulePrefetch
    \/ CompletePrefetchTask
    \/ CloseRepo
    \/ ClosedIdle

Spec == Init /\ [][Next]_vars

\* =========================================================================
\* GENUINE OPERATIONAL SAFETY INVARIANTS (ZERO SYNTHETIC BUG FLAGS)
\* =========================================================================

\* INV-1: Closing repository must unblock BOTH latest-gen and pre-force queued waiters
NoHungWaiterOnClose ==
    /\ (repoClosed /\ waiterState = "WAITING") => flightFutureDone
    /\ (repoClosed /\ oldWaiterWaiting) => oldFlightFutureDone

\* INV-2: Every token held in pendingPrefetches must correspond to an actually queued/running task
NoLeakedPrefetchToken ==
    prefetchTokenHeld => prefetchTaskQueued

\* INV-3: Cached waterfall pages are always a contiguous prefix 1..N (never a gap like {1, 3})
ContiguousFeedPages ==
    feedPages = {} \/ feedPages = 1..Cardinality(feedPages)

\* INV-4: Any snapshot committed in FeedCache belongs to the latest feed generation (no stale pre-force overwrite)
NoStaleCommitAfterForce ==
    feedPages # {} => feedCommittedGen = feedGen

AllSafetyInvariants ==
    /\ TypeOK
    /\ NoHungWaiterOnClose
    /\ NoLeakedPrefetchToken
    /\ ContiguousFeedPages
    /\ NoStaleCommitAfterForce

=============================================================================
