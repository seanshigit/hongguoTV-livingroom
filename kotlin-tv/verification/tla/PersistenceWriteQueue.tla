-------------------- MODULE PersistenceWriteQueue --------------------
(*
 * TLA+ Formal Specification of LatestWriteQueue + Library Close Lifecycle
 * Concurrency State Machine (SM-8).
 *
 * Models concurrent UI thread submit() / flush() / close() calls racing with
 * background worker thread drain() and transient SharedPreferences commit failures.
 *)
EXTENDS Integers

CONSTANT Patched

Values == {0, 1, 2}

VARIABLES
    latestSubmitted,        \* Latest value submitted by caller (0..2)
    pendingVal,             \* Pending value in queue (-1 if empty, else 0..2)
    diskVal,                \* Value currently committed on disk (0..2)
    scheduledPtr,           \* Whether `scheduled != null` holds a ScheduledFuture reference
    queuedTasks,            \* Actual count of drain() tasks queued in executor (0..3)
    workerActive,           \* TRUE iff worker thread is currently executing write(batch)
    workerBatch,            \* Value captured by the active worker (-1 if none)
    retries,                \* Consecutive failure retry counter (0..4)
    closed,                 \* TRUE iff Library / LatestWriteQueue is closed
    postCloseCrash          \* TRUE iff post-close Library mutation threw IllegalStateException

vars == <<
    latestSubmitted, pendingVal, diskVal, scheduledPtr, queuedTasks,
    workerActive, workerBatch, retries, closed, postCloseCrash
>>

TypeOK ==
    /\ latestSubmitted \in Values
    /\ pendingVal \in {-1, 0, 1, 2}
    /\ diskVal \in Values
    /\ scheduledPtr \in BOOLEAN
    /\ queuedTasks \in 0..3
    /\ workerActive \in BOOLEAN
    /\ workerBatch \in {-1, 0, 1, 2}
    /\ retries \in 0..4
    /\ closed \in BOOLEAN
    /\ postCloseCrash \in BOOLEAN

Init ==
    /\ latestSubmitted = 0
    /\ pendingVal = -1
    /\ diskVal = 0
    /\ scheduledPtr = FALSE
    /\ queuedTasks = 0
    /\ workerActive = FALSE
    /\ workerBatch = -1
    /\ retries = 0
    /\ closed = FALSE
    /\ postCloseCrash = FALSE

\* Action 1: Caller submits a new state mutation through Library -> LatestWriteQueue
LibraryMutate(v) ==
    /\ v \in {1, 2}
    /\ IF closed THEN
           \* Unpatched Library called writes.submit() after close(), throwing IllegalStateException!
           /\ postCloseCrash' = IF Patched THEN FALSE ELSE TRUE
           /\ UNCHANGED <<latestSubmitted, pendingVal, diskVal, scheduledPtr,
                          queuedTasks, workerActive, workerBatch, retries, closed>>
       ELSE
           /\ latestSubmitted' = v
           /\ pendingVal' = v
           /\ retries' = IF Patched THEN 0 ELSE retries
           /\ IF ~scheduledPtr /\ queuedTasks < 3 THEN
                  /\ scheduledPtr' = TRUE
                  /\ queuedTasks' = queuedTasks + 1
              ELSE
                  UNCHANGED <<scheduledPtr, queuedTasks>>
           /\ UNCHANGED <<diskVal, workerActive, workerBatch, closed, postCloseCrash>>

\* Action 2: Caller invokes flush() while a delayed task may already be starting or queued
Flush ==
    /\ ~closed
    /\ pendingVal # -1
    /\ IF Patched THEN
           \* Patched cancels pending timer cleanly if not yet popped, or schedules at most 1 immediate drain
           /\ IF ~scheduledPtr /\ queuedTasks < 3 THEN
                  /\ scheduledPtr' = TRUE
                  /\ queuedTasks' = queuedTasks + 1
              ELSE
                  \* Cancels old delayed timer and replaces with 0ms timer (net queuedTasks unchanged if >=1, else +1)
                  /\ scheduledPtr' = TRUE
                  /\ queuedTasks' = IF queuedTasks = 0 THEN 1 ELSE queuedTasks
       ELSE
           \* Unpatched: if worker already popped Task_A (about to enter synchronized), scheduledPtr is STILL TRUE,
           \* cancel(false) fails to remove Task_A, and schedule(0) queues Task_B!
           /\ scheduledPtr' = TRUE
           /\ queuedTasks' = IF queuedTasks < 3 THEN queuedTasks + 1 ELSE queuedTasks
    /\ UNCHANGED <<latestSubmitted, pendingVal, diskVal, workerActive,
                   workerBatch, retries, closed, postCloseCrash>>

\* Action 3: Executor pops a queued drain() task and enters drain()'s first synchronized block
WorkerBeginDrain ==
    /\ ~workerActive
    /\ queuedTasks > 0
    /\ queuedTasks' = queuedTasks - 1
    /\ IF Patched THEN
           \* Patched: only clears scheduledPtr when no remaining scheduled task is queued
           scheduledPtr' = (queuedTasks - 1 > 0)
       ELSE
           \* Unpatched bug: unconditionally set `scheduled = null` even if another task was queued!
           scheduledPtr' = FALSE
    /\ IF pendingVal = -1 THEN
           \* Nothing to write; exits drain immediately
           /\ workerActive' = FALSE
           /\ workerBatch' = -1
           /\ UNCHANGED pendingVal
       ELSE
           /\ workerActive' = TRUE
           /\ workerBatch' = pendingVal
           /\ pendingVal' = -1
    /\ UNCHANGED <<latestSubmitted, diskVal, retries, closed, postCloseCrash>>

\* Action 4: Active worker finishes disk write with success = TRUE
WorkerFinishSuccess ==
    /\ workerActive = TRUE
    /\ workerActive' = FALSE
    /\ diskVal' = workerBatch
    /\ workerBatch' = -1
    /\ retries' = 0
    /\ IF Patched /\ ~closed /\ pendingVal # -1 /\ ~scheduledPtr /\ queuedTasks = 0 THEN
           /\ scheduledPtr' = TRUE
           /\ queuedTasks' = 1
       ELSE
           UNCHANGED <<scheduledPtr, queuedTasks>>
    /\ UNCHANGED <<latestSubmitted, pendingVal, closed, postCloseCrash>>

\* Action 5: Active worker finishes disk write with transient failure (success = FALSE)
WorkerFinishFailure ==
    /\ workerActive = TRUE
    /\ retries < 4
    /\ workerActive' = FALSE
    \* Newer pendingVal wins over older failed workerBatch
    /\ LET mergedPending == IF pendingVal = -1 THEN workerBatch ELSE pendingVal
           nextRetries   == retries + 1
       IN /\ pendingVal' = mergedPending
          /\ retries' = nextRetries
          /\ workerBatch' = -1
          /\ IF ~closed /\ nextRetries <= 2 /\ ~scheduledPtr /\ queuedTasks < 3 THEN
                 /\ scheduledPtr' = TRUE
                 /\ queuedTasks' = queuedTasks + 1
             ELSE
                 UNCHANGED <<scheduledPtr, queuedTasks>>
    /\ UNCHANGED <<latestSubmitted, diskVal, closed, postCloseCrash>>

\* Action 6: Library.close()
CloseLibrary ==
    /\ ~closed
    /\ closed' = TRUE
    /\ scheduledPtr' = FALSE
    /\ queuedTasks' = IF pendingVal # -1 \/ workerActive THEN (IF queuedTasks = 0 THEN 1 ELSE queuedTasks) ELSE 0
    /\ UNCHANGED <<latestSubmitted, pendingVal, diskVal, workerActive,
                   workerBatch, retries, postCloseCrash>>

\* Action 7: Terminal closed & drained stuttering transition (prevents artificial finite-trace deadlock after close)
ClosedIdle ==
    /\ closed = TRUE
    /\ ~workerActive
    /\ queuedTasks = 0
    /\ UNCHANGED vars

\* Action 8: Persistent disk-full after retries > 2 can later recover when user triggers a new mutation or retry
ExhaustedRetryWait ==
    /\ ~closed
    /\ ~workerActive
    /\ queuedTasks = 0
    /\ retries > 2
    /\ UNCHANGED vars

Next ==
    \/ \E v \in {1, 2} : LibraryMutate(v)
    \/ Flush
    \/ WorkerBeginDrain
    \/ WorkerFinishSuccess
    \/ WorkerFinishFailure
    \/ CloseLibrary
    \/ ClosedIdle
    \/ ExhaustedRetryWait

Spec == Init /\ [][Next]_vars

\* =========================================================================
\* SAFETY INVARIANTS
\* =========================================================================

\* INV-1: Calling Library mutations after close() never crashes with IllegalStateException
NoPostCloseCrash ==
    ~postCloseCrash

\* INV-2: No orphaned pending write within retry budget — whenever pendingVal is non-empty
\*        and retries <= 2 (and not closed), either a worker is active or a drain task is queued!
NoOrphanedPendingWrite ==
    (~closed /\ pendingVal # -1 /\ retries <= 2) => (workerActive \/ queuedTasks > 0)

\* INV-3: Scheduled pointer never lies that nothing is scheduled while tasks remain queued,
\*        preventing unbounded duplicate task accumulation
BoundedScheduledTasks ==
    Patched => (queuedTasks <= 1)

AllSafetyInvariants ==
    /\ TypeOK
    /\ NoPostCloseCrash
    /\ NoOrphanedPendingWrite
    /\ BoundedScheduledTasks

=============================================================================
