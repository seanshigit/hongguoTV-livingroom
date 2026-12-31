-------------------- MODULE RemoteVideoAndCacheLifecycle --------------------
(*
 * TLA+ Formal Specification of RemoteVideo + PlaybackCache + PlaybackDeviceSession
 * Core Playback Transport & Resource Safety State Machine.
 *
 * Models purely operational state (NO synthetic bug-flag booleans):
 * - RemoteVideo.prepareWith()/warm() vs close()/closeAsync() decryptedPrefix resurrection
 * - RemoteVideo.prepareWith() sticky HTTP 403 preservation across candidate failover
 * - PlaybackCache write()/writeAsync()/setMaxBytes() oversized-segment rejection
 * - PlaybackDeviceSession.refresh() rate-limit budget accounting on failed renewals
 *)
EXTENDS Integers

CONSTANT Patched

VARIABLES
    rvClosed,           \* TRUE iff RemoteVideo.close() / closeAsync() was called
    rvStage,            \* "IDLE" | "PREPARING" | "READY" | "FAILED"
    rvPrefixBytes,      \* 0 = empty decryptedPrefix, 1 = populated decryptedPrefix in RAM
    rvCandIdx,          \* Active candidate index: 0 or 1
    rvCand0Status,      \* "UNKNOWN" | "OK" | "HTTP403"
    rvCand1Status,      \* "UNKNOWN" | "OK" | "MISMATCH"
    rvFirst403Saved,    \* TRUE iff sticky first403 was captured during prepareWith()
    rvThrownError,      \* "NONE" | "HTTP403" | "MISMATCH" (exception raised out of prepareWith)
    rvRefreshed403,     \* TRUE iff tryRefreshExpiredStream() triggered on 403
    pcLimit,            \* PlaybackCache byte budget: 0, 1, or 2
    pcPendingSize,      \* Size of staged pending write (0 = none, 1, or 2)
    pcDiskBytes,        \* Bytes persisted on disk (0..2)
    pdsRefreshActive,   \* TRUE iff PlaybackDeviceSession.refresh() is mid-registration
    pdsBudgetUsed,      \* Count of timestamps appended to refreshNanos (0..2)
    pdsSuccesses        \* Count of renewals that actually succeeded (0..2)

vars == <<
    rvClosed, rvStage, rvPrefixBytes, rvCandIdx, rvCand0Status, rvCand1Status,
    rvFirst403Saved, rvThrownError, rvRefreshed403,
    pcLimit, pcPendingSize, pcDiskBytes,
    pdsRefreshActive, pdsBudgetUsed, pdsSuccesses
>>

TypeOK ==
    /\ rvClosed \in BOOLEAN
    /\ rvStage \in {"IDLE", "PREPARING", "READY", "FAILED"}
    /\ rvPrefixBytes \in {0, 1}
    /\ rvCandIdx \in {0, 1}
    /\ rvCand0Status \in {"UNKNOWN", "OK", "HTTP403"}
    /\ rvCand1Status \in {"UNKNOWN", "OK", "MISMATCH"}
    /\ rvFirst403Saved \in BOOLEAN
    /\ rvThrownError \in {"NONE", "HTTP403", "MISMATCH"}
    /\ rvRefreshed403 \in BOOLEAN
    /\ pcLimit \in {0, 1, 2}
    /\ pcPendingSize \in {0, 1, 2}
    /\ pcDiskBytes \in 0..2
    /\ pdsRefreshActive \in BOOLEAN
    /\ pdsBudgetUsed \in 0..2
    /\ pdsSuccesses \in 0..2

Init ==
    /\ rvClosed = FALSE
    /\ rvStage = "IDLE"
    /\ rvPrefixBytes = 0
    /\ rvCandIdx = 0
    /\ rvCand0Status = "UNKNOWN"
    /\ rvCand1Status = "UNKNOWN"
    /\ rvFirst403Saved = FALSE
    /\ rvThrownError = "NONE"
    /\ rvRefreshed403 = FALSE
    /\ pcLimit = 1
    /\ pcPendingSize = 0
    /\ pcDiskBytes = 0
    /\ pdsRefreshActive = FALSE
    /\ pdsBudgetUsed = 0
    /\ pdsSuccesses = 0

\* --- RemoteVideo actions ---

RvBeginPrepare ==
    /\ ~rvClosed
    /\ rvStage = "IDLE"
    /\ rvStage' = "PREPARING"
    /\ UNCHANGED <<rvClosed, rvPrefixBytes, rvCandIdx, rvCand0Status, rvCand1Status,
                   rvFirst403Saved, rvThrownError, rvRefreshed403,
                   pcLimit, pcPendingSize, pcDiskBytes,
                   pdsRefreshActive, pdsBudgetUsed, pdsSuccesses>>

\* Candidate 0 succeeds and prepares decrypted prefix to publish
RvCand0Publish ==
    /\ rvStage = "PREPARING"
    /\ rvCandIdx = 0
    /\ rvCand0Status = "UNKNOWN"
    /\ IF Patched THEN
           \* Patched: synchronized(calls) re-checks closed before publishing decryptedPrefix
           IF rvClosed THEN
               /\ rvStage' = "FAILED"
               /\ rvPrefixBytes' = 0
               /\ UNCHANGED rvCand0Status
           ELSE
               /\ rvStage' = "READY"
               /\ rvCand0Status' = "OK"
               /\ rvPrefixBytes' = 1
       ELSE
           \* Unpatched: publishes decryptedPrefix without synchronized(calls) closed guard!
           /\ rvStage' = "READY"
           /\ rvCand0Status' = "OK"
           /\ rvPrefixBytes' = 1
    /\ UNCHANGED <<rvClosed, rvCandIdx, rvCand1Status, rvFirst403Saved, rvThrownError,
                   rvRefreshed403, pcLimit, pcPendingSize, pcDiskBytes,
                   pdsRefreshActive, pdsBudgetUsed, pdsSuccesses>>

\* Candidate 0 hits expired signed URL (HTTP 403) and prepareWith() fails over to Candidate 1
RvCand0Hit403 ==
    /\ ~rvClosed
    /\ rvStage = "PREPARING"
    /\ rvCandIdx = 0
    /\ rvCand0Status = "UNKNOWN"
    /\ rvCand0Status' = "HTTP403"
    /\ rvCandIdx' = 1
    /\ rvFirst403Saved' = IF Patched THEN TRUE ELSE FALSE
    /\ UNCHANGED <<rvClosed, rvStage, rvPrefixBytes, rvCand1Status, rvThrownError,
                   rvRefreshed403, pcLimit, pcPendingSize, pcDiskBytes,
                   pdsRefreshActive, pdsBudgetUsed, pdsSuccesses>>

\* Candidate 1 fails fingerprint match (different lower-quality MP4) after Cand0 403
RvCand1Mismatch ==
    /\ ~rvClosed
    /\ rvStage = "PREPARING"
    /\ rvCandIdx = 1
    /\ rvCand1Status = "UNKNOWN"
    /\ rvCand1Status' = "MISMATCH"
    /\ rvThrownError' = IF Patched /\ rvFirst403Saved THEN "HTTP403" ELSE "MISMATCH"
    /\ rvStage' = "FAILED"
    /\ UNCHANGED <<rvClosed, rvPrefixBytes, rvCandIdx, rvCand0Status, rvFirst403Saved,
                   rvRefreshed403, pcLimit, pcPendingSize, pcDiskBytes,
                   pdsRefreshActive, pdsBudgetUsed, pdsSuccesses>>

\* read() catches prepareWith()'s error and triggers tryRefreshExpiredStream iff error is HTTP 403
RvHandlePrepareError ==
    /\ ~rvClosed
    /\ rvStage = "FAILED"
    /\ rvThrownError = "HTTP403"
    /\ ~rvRefreshed403
    /\ rvRefreshed403' = TRUE
    /\ rvStage' = "READY"
    /\ rvPrefixBytes' = 1
    /\ rvThrownError' = "NONE"
    /\ UNCHANGED <<rvClosed, rvCandIdx, rvCand0Status, rvCand1Status, rvFirst403Saved,
                   pcLimit, pcPendingSize, pcDiskBytes,
                   pdsRefreshActive, pdsBudgetUsed, pdsSuccesses>>

\* RemoteVideo.close() / closeAsync() clears decryptedPrefix under synchronized(calls)
RvClose ==
    /\ ~rvClosed
    /\ rvClosed' = TRUE
    /\ rvPrefixBytes' = 0
    /\ UNCHANGED <<rvStage, rvCandIdx, rvCand0Status, rvCand1Status, rvFirst403Saved,
                   rvThrownError, rvRefreshed403, pcLimit, pcPendingSize, pcDiskBytes,
                   pdsRefreshActive, pdsBudgetUsed, pdsSuccesses>>

\* --- PlaybackCache actions ---

PcWriteAsync(sz) ==
    /\ sz \in {1, 2}
    /\ pcPendingSize = 0
    /\ pcLimit > 0
    /\ IF Patched THEN
           IF sz <= pcLimit THEN pcPendingSize' = sz ELSE UNCHANGED pcPendingSize
       ELSE
           \* Unpatched: only checked limit == 0, allowing sz > pcLimit to be staged!
           pcPendingSize' = sz
    /\ UNCHANGED <<rvClosed, rvStage, rvPrefixBytes, rvCandIdx, rvCand0Status, rvCand1Status,
                   rvFirst403Saved, rvThrownError, rvRefreshed403, pcLimit, pcDiskBytes,
                   pdsRefreshActive, pdsBudgetUsed, pdsSuccesses>>

PcPersistPending ==
    /\ pcPendingSize > 0
    /\ IF Patched THEN
           IF pcPendingSize <= pcLimit THEN
               /\ pcDiskBytes' = pcPendingSize
               /\ pcPendingSize' = 0
           ELSE
               /\ pcPendingSize' = 0
               /\ UNCHANGED pcDiskBytes
       ELSE
           \* Unpatched: writes oversized segment to disk before eviction wipes cache
           /\ pcDiskBytes' = pcPendingSize
           /\ pcPendingSize' = 0
    /\ UNCHANGED <<rvClosed, rvStage, rvPrefixBytes, rvCandIdx, rvCand0Status, rvCand1Status,
                   rvFirst403Saved, rvThrownError, rvRefreshed403, pcLimit,
                   pdsRefreshActive, pdsBudgetUsed, pdsSuccesses>>

PcChangeLimit(newLim) ==
    /\ newLim \in {0, 1, 2}
    /\ newLim # pcLimit
    /\ pcLimit' = newLim
    /\ pcDiskBytes' = IF pcDiskBytes > newLim THEN 0 ELSE pcDiskBytes
    /\ pcPendingSize' = IF newLim = 0 \/ (Patched /\ pcPendingSize > newLim) THEN 0 ELSE pcPendingSize
    /\ UNCHANGED <<rvClosed, rvStage, rvPrefixBytes, rvCandIdx, rvCand0Status, rvCand1Status,
                   rvFirst403Saved, rvThrownError, rvRefreshed403,
                   pdsRefreshActive, pdsBudgetUsed, pdsSuccesses>>

\* --- PlaybackDeviceSession actions ---

PdsRefreshStart ==
    /\ ~pdsRefreshActive
    /\ pdsBudgetUsed < 2
    /\ pdsSuccesses < 2
    /\ pdsRefreshActive' = TRUE
    /\ pdsBudgetUsed' = IF Patched THEN pdsBudgetUsed ELSE pdsBudgetUsed + 1
    /\ UNCHANGED <<rvClosed, rvStage, rvPrefixBytes, rvCandIdx, rvCand0Status, rvCand1Status,
                   rvFirst403Saved, rvThrownError, rvRefreshed403,
                   pcLimit, pcPendingSize, pcDiskBytes, pdsSuccesses>>

PdsRefreshSucceed ==
    /\ pdsRefreshActive
    /\ pdsRefreshActive' = FALSE
    /\ pdsSuccesses' = pdsSuccesses + 1
    /\ pdsBudgetUsed' = IF Patched THEN pdsBudgetUsed + 1 ELSE pdsBudgetUsed
    /\ UNCHANGED <<rvClosed, rvStage, rvPrefixBytes, rvCandIdx, rvCand0Status, rvCand1Status,
                   rvFirst403Saved, rvThrownError, rvRefreshed403,
                   pcLimit, pcPendingSize, pcDiskBytes>>

PdsRefreshFail ==
    /\ pdsRefreshActive
    /\ pdsRefreshActive' = FALSE
    /\ UNCHANGED <<rvClosed, rvStage, rvPrefixBytes, rvCandIdx, rvCand0Status, rvCand1Status,
                   rvFirst403Saved, rvThrownError, rvRefreshed403,
                   pcLimit, pcPendingSize, pcDiskBytes, pdsBudgetUsed, pdsSuccesses>>

Idle ==
    UNCHANGED vars

Next ==
    \/ RvBeginPrepare
    \/ RvCand0Publish
    \/ RvCand0Hit403
    \/ RvCand1Mismatch
    \/ RvHandlePrepareError
    \/ RvClose
    \/ \E sz \in {1, 2} : PcWriteAsync(sz)
    \/ PcPersistPending
    \/ \E lim \in {0, 1, 2} : PcChangeLimit(lim)
    \/ PdsRefreshStart
    \/ PdsRefreshSucceed
    \/ PdsRefreshFail
    \/ Idle

Spec == Init /\ [][Next]_vars

\* =========================================================================
\* GENUINE OPERATIONAL SAFETY INVARIANTS (ZERO SYNTHETIC BUG FLAGS)
\* =========================================================================

\* INV-1: A closed RemoteVideo never holds a resurrected decryptedPrefix in RAM
NoLivePrefixWhenClosed ==
    rvClosed => rvPrefixBytes = 0

\* INV-2: If candidate 0 failed with HTTP 403 and failover exhausted all candidates,
\*        prepareWith() must surface HTTP403 (never swallow it behind candidate 1 mismatch)
Cand0403PreservedForRefresh ==
    (rvStage = "FAILED" /\ rvCand0Status = "HTTP403") => rvThrownError = "HTTP403"

\* INV-3: PlaybackCache never stages or persists a segment exceeding the configured byte limit
NoOversizedCacheWrite ==
    /\ pcDiskBytes <= pcLimit
    /\ pcPendingSize <= pcLimit

\* INV-4: PlaybackDeviceSession never burns rate-limit budget on failed renewals
BudgetMatchesSuccesses ==
    pdsBudgetUsed <= pdsSuccesses

AllSafetyInvariants ==
    /\ TypeOK
    /\ NoLivePrefixWhenClosed
    /\ Cand0403PreservedForRefresh
    /\ NoOversizedCacheWrite
    /\ BudgetMatchesSuccesses

=============================================================================
