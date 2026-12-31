-------------------- MODULE DanmakuRenderSurfaceEngine --------------------
(*
 * TLA+ Formal Specification of TvDanmaku 3-Thread SurfaceView Render Engine
 * (MainThread + renderThread/Choreographer + prepWorker) & Settings Dialog.
 *
 * Replaces the drifted pre-0.14.36 Danmaku half of UpdaterAndDanmakuEngine.tla.
 * Zero synthetic bug-flag booleans: all invariants directly assert operational
 * surface validity, lifecycle-safe settings dialog, and inflightRasterKeys reclamation.
 *)
EXTENDS Naturals

CONSTANT Patched

ActivityStates == {"RESUMED", "STOPPED", "DESTROYED"}
PrepStates == {"IDLE", "RUNNING"}

VARIABLES
    activityState,  \* "RESUMED" | "STOPPED" | "DESTROYED"
    surfaceValid,   \* TRUE iff SurfaceHolder is valid under surfaceLock
    renderDrawing,  \* TRUE iff renderThread currently holds surfaceLock drawing a frame
    settingsOpen,   \* TRUE iff TvDanmaku settings AlertDialog is showing
    reopenPosted,   \* TRUE iff main.post { showSettings(...) } is queued
    generation,     \* Monotonic reset() generation (1..2)
    prepState,      \* "IDLE" | "RUNNING" (scheduleLookaheadPrewarm worker state)
    prepTicket,     \* Ticket captured when prepWorker task was submitted (0..2)
    inflightKeys    \* Cardinality of inflightRasterKeys (0..2)

vars == <<
    activityState, surfaceValid, renderDrawing, settingsOpen,
    reopenPosted, generation, prepState, prepTicket, inflightKeys
>>

TypeOK ==
    /\ activityState \in ActivityStates
    /\ surfaceValid \in BOOLEAN
    /\ renderDrawing \in BOOLEAN
    /\ settingsOpen \in BOOLEAN
    /\ reopenPosted \in BOOLEAN
    /\ generation \in 1..2
    /\ prepState \in PrepStates
    /\ prepTicket \in 0..2
    /\ inflightKeys \in 0..2

Init ==
    /\ activityState = "RESUMED"
    /\ surfaceValid = TRUE
    /\ renderDrawing = FALSE
    /\ settingsOpen = FALSE
    /\ reopenPosted = FALSE
    /\ generation = 1
    /\ prepState = "IDLE"
    /\ prepTicket = 0
    /\ inflightKeys = 0

\* Action 1: SurfaceHolder.Callback surfaceChanged / surfaceDestroyed (synchronized with surfaceLock)
SurfaceDestroyed ==
    /\ ~renderDrawing
    /\ surfaceValid = TRUE
    /\ surfaceValid' = FALSE
    /\ UNCHANGED <<activityState, renderDrawing, settingsOpen, reopenPosted,
                   generation, prepState, prepTicket, inflightKeys>>

SurfaceCreated ==
    /\ activityState = "RESUMED"
    /\ ~surfaceValid
    /\ surfaceValid' = TRUE
    /\ UNCHANGED <<activityState, renderDrawing, settingsOpen, reopenPosted,
                   generation, prepState, prepTicket, inflightKeys>>

\* Action 2: Choreographer VSYNC draws a frame under surfaceLock (requires surfaceValid)
RenderStartDraw ==
    /\ activityState = "RESUMED"
    /\ surfaceValid = TRUE
    /\ ~renderDrawing
    /\ renderDrawing' = TRUE
    /\ UNCHANGED <<activityState, surfaceValid, settingsOpen, reopenPosted,
                   generation, prepState, prepTicket, inflightKeys>>

RenderFinishDraw ==
    /\ renderDrawing = TRUE
    /\ renderDrawing' = FALSE
    /\ UNCHANGED <<activityState, surfaceValid, settingsOpen, reopenPosted,
                   generation, prepState, prepTicket, inflightKeys>>

\* Action 3: Open Danmaku settings dialog while active
OpenSettings ==
    /\ activityState = "RESUMED"
    /\ ~settingsOpen
    /\ settingsOpen' = TRUE
    /\ UNCHANGED <<activityState, surfaceValid, renderDrawing, reopenPosted,
                   generation, prepState, prepTicket, inflightKeys>>

\* Action 4: User clicks an option in Danmaku settings -> dismisses and posts reopen on main Handler
ClickSettingsOption ==
    /\ activityState = "RESUMED"
    /\ settingsOpen = TRUE
    /\ settingsOpen' = FALSE
    /\ reopenPosted' = TRUE
    /\ UNCHANGED <<activityState, surfaceValid, renderDrawing,
                   generation, prepState, prepTicket, inflightKeys>>

\* Action 5: Queued main.post { showSettings(...) } executes (BUG-E1)
RunPostedSettingsReopen ==
    /\ reopenPosted = TRUE
    /\ reopenPosted' = FALSE
    /\ IF Patched THEN
           \* Patched: checks active && !destroyed && anchor.isAttachedToWindow
           settingsOpen' = (activityState = "RESUMED")
       ELSE
           \* Unpatched BUG-E1: only checked anchor.isAttachedToWindow (still TRUE when STOPPED!)
           settingsOpen' = (activityState # "DESTROYED")
    /\ UNCHANGED <<activityState, surfaceValid, renderDrawing,
                   generation, prepState, prepTicket, inflightKeys>>

\* Action 6: scheduleLookaheadPrewarm submits a raster batch to prepWorker (succeeds or RejectedExecution)
SchedulePrewarmSubmit ==
    /\ activityState = "RESUMED"
    /\ prepState = "IDLE"
    /\ inflightKeys < 2
    /\ prepState' = "RUNNING"
    /\ prepTicket' = generation
    /\ inflightKeys' = inflightKeys + 1
    /\ UNCHANGED <<activityState, surfaceValid, renderDrawing, settingsOpen,
                   reopenPosted, generation>>

SchedulePrewarmRejected ==
    /\ activityState = "RESUMED"
    /\ prepState = "IDLE"
    /\ inflightKeys < 2
    /\ IF Patched THEN
           \* Patched: catches RejectedExecutionException and removes keys from inflightRasterKeys
           UNCHANGED inflightKeys
       ELSE
           \* Unpatched BUG-E1: keys stay leaked in inflightRasterKeys when submit throws
           inflightKeys' = inflightKeys + 1
    /\ UNCHANGED <<activityState, surfaceValid, renderDrawing, settingsOpen,
                   reopenPosted, generation, prepState, prepTicket>>

\* Action 7: reset() bumps generation while prepWorker task may be running
ResetBumpsGeneration ==
    /\ generation < 2
    /\ generation' = generation + 1
    /\ UNCHANGED <<activityState, surfaceValid, renderDrawing, settingsOpen,
                   reopenPosted, prepState, prepTicket, inflightKeys>>

\* Action 8: prepWorker finishes normally, exits early on stale ticket, or throws exception (BUG-E1)
PrepWorkerFinish(outcome) ==
    /\ prepState = "RUNNING"
    /\ outcome \in {"OK", "STALE_OR_THROW"}
    /\ prepState' = "IDLE"
    /\ IF outcome = "OK" /\ prepTicket = generation THEN
           inflightKeys' = IF inflightKeys > 0 THEN inflightKeys - 1 ELSE 0
       ELSE IF Patched THEN
           \* Patched: try/finally always posts inflightRasterKeys cleanup to renderHandler
           inflightKeys' = IF inflightKeys > 0 THEN inflightKeys - 1 ELSE 0
       ELSE
           \* Unpatched BUG-E1: early return@submit on ticket != generation or throw skips cleanup!
           UNCHANGED inflightKeys
    /\ UNCHANGED <<activityState, surfaceValid, renderDrawing, settingsOpen,
                   reopenPosted, generation, prepTicket>>

\* Action 9: Activity pauses/stops -> foreground(false) dismisses settings & clears surface
ActivityPauseStop ==
    /\ activityState = "RESUMED"
    /\ ~renderDrawing
    /\ activityState' = "STOPPED"
    /\ settingsOpen' = FALSE
    /\ surfaceValid' = FALSE
    /\ UNCHANGED <<renderDrawing, reopenPosted, generation, prepState, prepTicket, inflightKeys>>

ActivityResume ==
    /\ activityState = "STOPPED"
    /\ activityState' = "RESUMED"
    /\ UNCHANGED <<surfaceValid, renderDrawing, settingsOpen, reopenPosted,
                   generation, prepState, prepTicket, inflightKeys>>

ActivityDestroy ==
    /\ activityState \in {"RESUMED", "STOPPED"}
    /\ ~renderDrawing
    /\ activityState' = "DESTROYED"
    /\ settingsOpen' = FALSE
    /\ surfaceValid' = FALSE
    /\ prepState' = "IDLE"
    /\ inflightKeys' = IF Patched THEN 0 ELSE inflightKeys
    /\ UNCHANGED <<renderDrawing, reopenPosted, generation, prepTicket>>

TerminalStutter ==
    /\ activityState = "DESTROYED"
    /\ UNCHANGED vars

Next ==
    \/ SurfaceDestroyed
    \/ SurfaceCreated
    \/ RenderStartDraw
    \/ RenderFinishDraw
    \/ OpenSettings
    \/ ClickSettingsOption
    \/ RunPostedSettingsReopen
    \/ SchedulePrewarmSubmit
    \/ SchedulePrewarmRejected
    \/ ResetBumpsGeneration
    \/ \E o \in {"OK", "STALE_OR_THROW"} : PrepWorkerFinish(o)
    \/ ActivityPauseStop
    \/ ActivityResume
    \/ ActivityDestroy
    \/ TerminalStutter

Spec == Init /\ [][Next]_vars

\* =========================================================================
\* SAFETY INVARIANTS (Pure Operational Predicates — Zero Synthetic Flags)
\* =========================================================================

\* INV-1: renderThread NEVER locks/draws on an invalid SurfaceHolder
NeverDrawInvalidSurface ==
    renderDrawing => surfaceValid

\* INV-2 (BUG-E1): Danmaku settings dialog NEVER opens or remains open when Activity is stopped/destroyed
NoSettingsDialogWhenStopped ==
    (activityState # "RESUMED") => ~settingsOpen

\* INV-3 (BUG-E1): Whenever no lookahead prewarm task is running, zero inflightRasterKeys are leaked
InflightKeysReclaimed ==
    (prepState = "IDLE") => (inflightKeys = 0)

AllSafetyInvariants ==
    /\ TypeOK
    /\ NeverDrawInvalidSurface
    /\ NoSettingsDialogWhenStopped
    /\ InflightKeysReclaimed

=============================================================================
