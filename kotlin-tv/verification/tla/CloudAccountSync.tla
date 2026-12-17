-------------------- MODULE CloudAccountSync --------------------
(*
 * TLA+ Formal Specification of OfficialAccountManager + CloudHistoryState
 * Implicit State Machine (SM-3).
 *
 * Models concurrent user history/favorite mutations (checkpoint, remove,
 * setWatched, setFavorite), background CloudHistoryClient sync worker,
 * transient network failures, logout serialization, and disk encode/decode
 * boot persistence invariants.
 *)
EXTENDS Naturals

CONSTANT Patched

Items == {"d1"}
SessionStates == {"SIGNED_OUT", "SIGNED_IN"}

VARIABLES
    sessionState,           \* "SIGNED_OUT" | "SIGNED_IN"
    closing,                \* TRUE while logout disk commit is running
    generation,             \* Monotonic account session epoch (bounded for finite model)
    records,                \* Subset of Items present in CloudHistoryState.records
    queued,                 \* Subset of Items present in CloudHistoryState.queued
    hidden,                 \* Subset of Items present in CloudHistoryState.hidden
    watched,                \* Subset of Items present in CloudHistoryState.watchedIds
    favPending,             \* TRUE iff a prompt favorite op is waiting to upload
    syncing,                \* OfficialAccountManager.syncing flag
    syncAgain,              \* OfficialAccountManager.syncAgain flag
    delayedPending,         \* TRUE iff 30s delayedSync retry is scheduled on main Handler
    workerRunning,          \* TRUE iff sync worker thread is mid-flight
    workerGen,              \* Generation captured by active sync worker
    queuedWorkerGen,        \* Next generation task queued on SingleThreadExecutor (0 if none)
    logoutTasksInFlight,    \* Count of concurrent logout disk tasks in flight
    droppedLogoutCallback,  \* TRUE iff a logout(done) caller never received done(...)
    decodeBootCrash         \* TRUE iff persisted JSON crashes CloudHistoryState.decode() on boot

vars == <<
    sessionState, closing, generation, records, queued, hidden, watched,
    favPending, syncing, syncAgain, delayedPending, workerRunning, workerGen,
    queuedWorkerGen, logoutTasksInFlight, droppedLogoutCallback, decodeBootCrash
>>

MaxGen == 4

TypeOK ==
    /\ sessionState \in SessionStates
    /\ closing \in BOOLEAN
    /\ generation \in 0..MaxGen
    /\ records \subseteq Items
    /\ queued \subseteq Items
    /\ hidden \subseteq Items
    /\ watched \subseteq Items
    /\ favPending \in BOOLEAN
    /\ syncing \in BOOLEAN
    /\ syncAgain \in BOOLEAN
    /\ delayedPending \in BOOLEAN
    /\ workerRunning \in BOOLEAN
    /\ workerGen \in 0..MaxGen
    /\ queuedWorkerGen \in 0..MaxGen
    /\ logoutTasksInFlight \in 0..2
    /\ droppedLogoutCallback \in BOOLEAN
    /\ decodeBootCrash \in BOOLEAN

Init ==
    /\ sessionState = "SIGNED_IN"
    /\ closing = FALSE
    /\ generation = 1
    /\ records = {"d1"}
    /\ queued = {}
    /\ hidden = {}
    /\ watched = {}
    /\ favPending = FALSE
    /\ syncing = FALSE
    /\ syncAgain = FALSE
    /\ delayedPending = FALSE
    /\ workerRunning = FALSE
    /\ workerGen = 0
    /\ queuedWorkerGen = 0
    /\ logoutTasksInFlight = 0
    /\ droppedLogoutCallback = FALSE
    /\ decodeBootCrash = FALSE

\* Action 1: User saves watch progress checkpoint(d1)
Checkpoint(id) ==
    /\ sessionState = "SIGNED_IN"
    /\ ~closing
    /\ records' = records \cup {id}
    /\ queued' = queued \cup {id}
    /\ hidden' = hidden \ {id}
    /\ delayedPending' = TRUE
    /\ UNCHANGED <<sessionState, closing, generation, watched, favPending,
                   syncing, syncAgain, workerRunning, workerGen, queuedWorkerGen,
                   logoutTasksInFlight, droppedLogoutCallback, decodeBootCrash>>

\* Action 2: User deletes history item remove(d1)
RemoveHistory(id) ==
    /\ sessionState = "SIGNED_IN"
    /\ ~closing
    /\ records' = records \ {id}
    /\ queued' = queued \ {id}
    /\ watched' = watched \ {id}
    /\ hidden' = hidden \cup {id}
    /\ UNCHANGED <<sessionState, closing, generation, favPending,
                   syncing, syncAgain, delayedPending, workerRunning, workerGen, queuedWorkerGen,
                   logoutTasksInFlight, droppedLogoutCallback, decodeBootCrash>>

\* Action 3: User or backup marks item watched setWatched(d1, val)
SetWatched(id, val) ==
    /\ sessionState = "SIGNED_IN"
    /\ ~closing
    /\ IF val THEN
           /\ watched' = watched \cup {id}
           \* Patched removes id from hidden so watched \cap hidden = {} holds on decode!
           /\ hidden' = IF Patched THEN hidden \ {id} ELSE hidden
       ELSE
           /\ watched' = watched \ {id}
           /\ UNCHANGED hidden
    /\ UNCHANGED <<sessionState, closing, generation, records, queued, favPending,
                   syncing, syncAgain, delayedPending, workerRunning, workerGen, queuedWorkerGen,
                   logoutTasksInFlight, droppedLogoutCallback, decodeBootCrash>>

\* Action 4: App cold-boot decode check (CloudHistoryState.decode(encode()))
SimulateRebootDecode ==
    /\ sessionState = "SIGNED_IN"
    /\ ~closing
    \* CloudHistoryState.decode() line 119 & 125 require:
    \*   hidden \cap records = {}, hidden \cap queued = {}, watched \cap hidden = {}
    /\ IF (hidden \cap records # {}) \/ (hidden \cap queued # {}) \/ (watched \cap hidden # {}) THEN
           decodeBootCrash' = TRUE
       ELSE
           decodeBootCrash' = decodeBootCrash
    /\ UNCHANGED <<sessionState, closing, generation, records, queued, hidden, watched,
                   favPending, syncing, syncAgain, delayedPending, workerRunning, workerGen, queuedWorkerGen,
                   logoutTasksInFlight, droppedLogoutCallback>>

\* Helper: OfficialAccountManager.requestSync() on SingleThreadExecutor
StartOrQueueSync ==
    IF syncing THEN
        /\ syncAgain' = TRUE
        /\ UNCHANGED <<syncing, workerRunning, workerGen, queuedWorkerGen>>
    ELSE IF ~workerRunning THEN
        /\ syncing' = TRUE
        /\ syncAgain' = FALSE
        /\ workerRunning' = TRUE
        /\ workerGen' = generation
        /\ UNCHANGED queuedWorkerGen
    ELSE
        \* Stale generation worker is unwinding; SingleThreadExecutor queues new generation task behind it!
        /\ syncing' = TRUE
        /\ syncAgain' = FALSE
        /\ queuedWorkerGen' = generation
        /\ UNCHANGED <<workerRunning, workerGen>>

\* Action 5: Prompt favorite mutation (persistAsync(sync = true, prompt = true))
PromptFavoriteMutation ==
    /\ sessionState = "SIGNED_IN"
    /\ ~closing
    /\ favPending' = TRUE
    /\ delayedPending' = FALSE \* prompt=true cancels delayedSync and calls requestSync()
    /\ StartOrQueueSync
    /\ UNCHANGED <<sessionState, closing, generation, records, queued, hidden, watched,
                   logoutTasksInFlight, droppedLogoutCallback, decodeBootCrash>>

\* Action 6: requestSync() triggered by delayed timer or manual click
RequestSync ==
    /\ sessionState = "SIGNED_IN"
    /\ ~closing
    /\ delayedPending' = FALSE
    /\ StartOrQueueSync
    /\ UNCHANGED <<sessionState, closing, generation, records, queued, hidden, watched,
                   favPending, logoutTasksInFlight, droppedLogoutCallback, decodeBootCrash>>

\* Action 7: Sync worker succeeds
SyncWorkerSucceeds ==
    /\ workerRunning = TRUE
    /\ IF workerGen = generation /\ sessionState = "SIGNED_IN" THEN
           /\ queued' = IF syncAgain THEN queued ELSE {}
           /\ favPending' = IF syncAgain THEN favPending ELSE FALSE
           /\ IF syncAgain THEN
                  /\ syncing' = TRUE
                  /\ syncAgain' = FALSE
                  /\ workerRunning' = TRUE
                  /\ workerGen' = generation
                  /\ queuedWorkerGen' = 0
                  /\ UNCHANGED delayedPending
              ELSE
                  /\ syncing' = FALSE
                  /\ syncAgain' = FALSE
                  /\ workerRunning' = FALSE
                  /\ workerGen' = 0
                  /\ queuedWorkerGen' = 0
                  /\ UNCHANGED delayedPending
       ELSE
           \* Stale worker finishes; pop next queued SingleThreadExecutor task if any
           /\ IF queuedWorkerGen > 0 THEN
                  /\ workerRunning' = TRUE
                  /\ workerGen' = queuedWorkerGen
                  /\ queuedWorkerGen' = 0
              ELSE
                  /\ workerRunning' = FALSE
                  /\ workerGen' = 0
                  /\ queuedWorkerGen' = 0
           /\ UNCHANGED <<queued, favPending, syncing, syncAgain, delayedPending>>
    /\ UNCHANGED <<sessionState, closing, generation, records, hidden, watched,
                   logoutTasksInFlight, droppedLogoutCallback, decodeBootCrash>>

\* Action 8: Sync worker fails early (e.g. verify() transient network timeout, ok = FALSE)
SyncWorkerFails ==
    /\ workerRunning = TRUE
    /\ IF workerGen = generation /\ sessionState = "SIGNED_IN" THEN
           /\ workerRunning' = FALSE
           /\ workerGen' = 0
           /\ queuedWorkerGen' = 0
           /\ syncing' = FALSE
           /\ syncAgain' = FALSE
           \* Patched schedules 30s delayedSync backoff whenever pending mutations remain (not just syncAgain)!
           /\ delayedPending' = IF Patched /\ ~closing /\ (syncAgain \/ favPending \/ queued # {})
                                THEN TRUE
                                ELSE delayedPending
       ELSE
           /\ IF queuedWorkerGen > 0 THEN
                  /\ workerRunning' = TRUE
                  /\ workerGen' = queuedWorkerGen
                  /\ queuedWorkerGen' = 0
              ELSE
                  /\ workerRunning' = FALSE
                  /\ workerGen' = 0
                  /\ queuedWorkerGen' = 0
           /\ UNCHANGED <<syncing, syncAgain, delayedPending>>
    /\ UNCHANGED <<sessionState, closing, generation, records, queued, hidden, watched,
                   favPending, logoutTasksInFlight, droppedLogoutCallback, decodeBootCrash>>

\* Action 9: User triggers logout(done) (possibly double-tapped or called when signed out)
TriggerLogout ==
    /\ generation < MaxGen
    /\ IF sessionState = "SIGNED_OUT" THEN
           \* Unpatched returned early without invoking done(...)!
           /\ droppedLogoutCallback' = IF Patched THEN droppedLogoutCallback ELSE TRUE
           /\ UNCHANGED <<sessionState, closing, generation, syncing, syncAgain, delayedPending, logoutTasksInFlight>>
       ELSE IF closing THEN
           IF Patched THEN
               \* Patched serializes/rejects duplicate logout cleanly WITH callback
               UNCHANGED <<sessionState, closing, generation, syncing, syncAgain, delayedPending, logoutTasksInFlight, droppedLogoutCallback>>
           ELSE
               \* Unpatched bug: did NOT check `if (closing) return`, launching 2nd concurrent logout!
               /\ generation' = generation + 1
               /\ syncing' = FALSE
               /\ logoutTasksInFlight' = logoutTasksInFlight + 1
               /\ UNCHANGED <<sessionState, closing, syncAgain, delayedPending, droppedLogoutCallback>>
       ELSE
           /\ closing' = TRUE
           /\ generation' = generation + 1
           /\ syncing' = FALSE
           /\ syncAgain' = FALSE
           /\ delayedPending' = FALSE
           /\ logoutTasksInFlight' = logoutTasksInFlight + 1
           /\ UNCHANGED <<sessionState, droppedLogoutCallback>>
    /\ UNCHANGED <<records, queued, hidden, watched, favPending, workerRunning, workerGen, decodeBootCrash>>
    /\ queuedWorkerGen' = 0

\* Action 10: Logout disk task finishes (ok = TRUE or ok = FALSE)
LogoutDiskFinishes(ok) ==
    /\ logoutTasksInFlight > 0
    /\ logoutTasksInFlight' = logoutTasksInFlight - 1
    /\ closing' = FALSE
    /\ IF ok THEN
           /\ sessionState' = "SIGNED_OUT"
           /\ records' = {}
           /\ queued' = {}
           /\ hidden' = {}
           /\ watched' = {}
           /\ favPending' = FALSE
           /\ UNCHANGED delayedPending
       ELSE
           \* If logout disk commit failed, user remains signed-in; Patched re-arms delayedSync whenever ~syncing
           \* (even if an invalidated older-generation worker thread is still unwinding)!
           /\ delayedPending' = IF Patched /\ sessionState = "SIGNED_IN" /\ ~syncing /\ (favPending \/ queued # {})
                                THEN TRUE
                                ELSE delayedPending
           /\ UNCHANGED <<sessionState, records, queued, hidden, watched, favPending>>
    /\ UNCHANGED <<generation, syncing, syncAgain, workerRunning,
                   workerGen, queuedWorkerGen, droppedLogoutCallback, decodeBootCrash>>

\* Action 11: Re-login or session cycle when signed out (keeps state graph non-terminating)
SignInAgain ==
    /\ sessionState = "SIGNED_OUT"
    /\ ~closing
    /\ logoutTasksInFlight = 0
    /\ ~workerRunning
    /\ sessionState' = "SIGNED_IN"
    /\ generation' = 1
    /\ records' = {"d1"}
    /\ queued' = {}
    /\ hidden' = {}
    /\ watched' = {}
    /\ favPending' = FALSE
    /\ syncing' = FALSE
    /\ syncAgain' = FALSE
    /\ delayedPending' = FALSE
    /\ UNCHANGED <<closing, workerRunning, workerGen, queuedWorkerGen, logoutTasksInFlight, droppedLogoutCallback, decodeBootCrash>>

Next ==
    \/ \E id \in Items : Checkpoint(id)
    \/ \E id \in Items : RemoveHistory(id)
    \/ \E id \in Items, v \in BOOLEAN : SetWatched(id, v)
    \/ SimulateRebootDecode
    \/ PromptFavoriteMutation
    \/ RequestSync
    \/ SyncWorkerSucceeds
    \/ SyncWorkerFails
    \/ TriggerLogout
    \/ \E ok \in BOOLEAN : LogoutDiskFinishes(ok)
    \/ SignInAgain

Spec == Init /\ [][Next]_vars

\* =========================================================================
\* SAFETY INVARIANTS
\* =========================================================================

\* INV-1: Persisted CloudHistoryState JSON is ALWAYS decodable on next boot
NoDecodeBootCrash ==
    /\ ~decodeBootCrash
    /\ (watched \cap hidden = {})
    /\ (records \cap hidden = {})
    /\ (queued \cap hidden = {})

\* INV-2: A prompt favorite mutation during an in-flight sync is never silently stranded without a retry timer
NoDroppedPromptSync ==
    (sessionState = "SIGNED_IN" /\ ~closing /\ favPending /\ ~syncing /\ ~workerRunning) => delayedPending

\* INV-3: Logout is strictly single-flight and always invokes its completion callback
LogoutSafety ==
    /\ logoutTasksInFlight <= 1
    /\ ~droppedLogoutCallback

AllSafetyInvariants ==
    /\ TypeOK
    /\ NoDecodeBootCrash
    /\ NoDroppedPromptSync
    /\ LogoutSafety

=============================================================================
