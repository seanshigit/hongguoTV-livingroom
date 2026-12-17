-------------------- MODULE UpdaterAndDanmakuEngine --------------------
(*
 * TLA+ Formal Specification of AppUpdater Permission-Resume Ordering (SM-4)
 * and TvDanmaku Zero-Teleport Dual-Mode Flight Engine (SM-5).
 *)
EXTENDS Naturals

CONSTANT Patched

Lifecycles == {"RESUMED", "PAUSED", "STOPPED"}

VARIABLES
    appLifecycle,           \* "RESUMED" | "PAUSED" | "STOPPED"
    viewTreeGen,            \* Monotonic view hierarchy generation rebuilt on restoreStoppedPage
    updaterReady,           \* TRUE iff update APK is downloaded & verified
    permissionRequested,    \* TRUE iff AppUpdater launched ACTION_MANAGE_UNKNOWN_APP_SOURCES
    updaterDialogOpen,      \* TRUE iff AppUpdater dialog is showing
    updaterAnchorGen,       \* View hierarchy generation of AppUpdater's focus anchor
    danmakuDialogOpen,      \* TRUE iff TvDanmaku settings AlertDialog is showing
    animatorsEnabled,       \* System ValueAnimator.areAnimatorsEnabled() (TRUE or FALSE on 0x TV ROMs)
    renderClock,            \* Global danmaku spawn clock (0..10)
    bulletActive,           \* TRUE iff an in-flight danmaku bullet is halfway across screen
    bulletXStep,            \* Monotonic bullet flight progress (0..5)
    bulletTeleported        \* TRUE iff an in-flight bullet jumped discontinuously (>1 step) in 1 event

vars == <<
    appLifecycle, viewTreeGen, updaterReady, permissionRequested,
    updaterDialogOpen, updaterAnchorGen, danmakuDialogOpen,
    animatorsEnabled, renderClock, bulletActive, bulletXStep, bulletTeleported
>>

TypeOK ==
    /\ appLifecycle \in Lifecycles
    /\ viewTreeGen \in 1..4
    /\ updaterReady \in BOOLEAN
    /\ permissionRequested \in BOOLEAN
    /\ updaterDialogOpen \in BOOLEAN
    /\ updaterAnchorGen \in 0..4
    /\ danmakuDialogOpen \in BOOLEAN
    /\ animatorsEnabled \in BOOLEAN
    /\ renderClock \in 0..10
    /\ bulletActive \in BOOLEAN
    /\ bulletXStep \in 0..10
    /\ bulletTeleported \in BOOLEAN

Init ==
    /\ appLifecycle = "RESUMED"
    /\ viewTreeGen = 1
    /\ updaterReady = TRUE
    /\ permissionRequested = FALSE
    /\ updaterDialogOpen = FALSE
    /\ updaterAnchorGen = 1
    /\ danmakuDialogOpen = FALSE
    /\ animatorsEnabled \in BOOLEAN
    /\ renderClock = 2
    /\ bulletActive = TRUE
    /\ bulletXStep = 2
    /\ bulletTeleported = FALSE

\* Action 1: User opens Updater dialog in Settings and requests install without Unknown-Sources permission
RequestInstallPermission ==
    /\ appLifecycle = "RESUMED"
    /\ updaterReady = TRUE
    /\ ~permissionRequested
    /\ permissionRequested' = TRUE
    /\ updaterAnchorGen' = viewTreeGen
    /\ updaterDialogOpen' = FALSE
    \* Launching system Settings activity pauses & stops MainActivity
    /\ appLifecycle' = "STOPPED"
    /\ danmakuDialogOpen' = IF Patched THEN FALSE ELSE danmakuDialogOpen
    /\ UNCHANGED <<viewTreeGen, updaterReady, animatorsEnabled, renderClock,
                   bulletActive, bulletXStep, bulletTeleported>>

\* Action 2: User opens Danmaku settings dialog (in Settings tab or Player)
OpenDanmakuSettings ==
    /\ appLifecycle = "RESUMED"
    /\ danmakuDialogOpen' = TRUE
    /\ UNCHANGED <<appLifecycle, viewTreeGen, updaterReady, permissionRequested,
                   updaterDialogOpen, updaterAnchorGen, animatorsEnabled,
                   renderClock, bulletActive, bulletXStep, bulletTeleported>>

\* Action 3: Activity stops (Home pressed)
StopActivity ==
    /\ appLifecycle = "RESUMED"
    /\ appLifecycle' = "STOPPED"
    /\ updaterDialogOpen' = FALSE
    /\ danmakuDialogOpen' = IF Patched THEN FALSE ELSE danmakuDialogOpen
    /\ bulletActive' = FALSE
    /\ UNCHANGED <<viewTreeGen, updaterReady, permissionRequested, updaterAnchorGen,
                   animatorsEnabled, renderClock, bulletXStep, bulletTeleported>>

\* Action 4: Activity resumes after Stop (user returns from permission Settings without granting permission)
ResumeAfterStopPermissionDenied ==
    /\ appLifecycle = "STOPPED"
    /\ appLifecycle' = "RESUMED"
    /\ LET nextGen == IF viewTreeGen < 4 THEN viewTreeGen + 1 ELSE 1
       IN /\ viewTreeGen' = nextGen \* restoreStoppedPage -> showCatalog() rebuilds view tree!
          /\ IF permissionRequested THEN
                 /\ permissionRequested' = FALSE
                 /\ updaterDialogOpen' = TRUE
                 /\ IF Patched THEN
                        \* Patched runs updater.resume() AFTER view restoration and binds to current live focus!
                        updaterAnchorGen' = nextGen
                    ELSE
                        \* Unpatched ran updater.resume() BEFORE restoreStoppedPage, keeping stale pre-stop anchor!
                        updaterAnchorGen' = updaterAnchorGen
             ELSE
                 UNCHANGED <<permissionRequested, updaterDialogOpen, updaterAnchorGen>>
    /\ UNCHANGED <<updaterReady, danmakuDialogOpen, animatorsEnabled,
                   renderClock, bulletActive, bulletXStep, bulletTeleported>>

\* Action 5: Normal VSync frame advances flying bullet smoothly by +1 step
DanmakuVsyncStep ==
    /\ appLifecycle = "RESUMED"
    /\ bulletActive = TRUE
    /\ renderClock < 8
    /\ bulletXStep < 8
    /\ renderClock' = renderClock + 1
    /\ bulletXStep' = bulletXStep + 1
    /\ UNCHANGED <<appLifecycle, viewTreeGen, updaterReady, permissionRequested,
                   updaterDialogOpen, updaterAnchorGen, danmakuDialogOpen,
                   animatorsEnabled, bulletActive, bulletTeleported>>

\* Action 6: Moderate A/V clock settle drift (+2 steps = ~500ms, within 250ms..1500ms window)
DanmakuModerateClockDrift ==
    /\ appLifecycle = "RESUMED"
    /\ bulletActive = TRUE
    /\ renderClock <= 6
    /\ bulletXStep <= 6
    /\ renderClock' = renderClock + 2 \* Future spawn clock snaps to player position
    /\ IF animatorsEnabled THEN
           \* RenderThread flights are independent of renderClock
           /\ UNCHANGED <<bulletXStep, bulletTeleported>>
       ELSE IF Patched THEN
           \* Patched maintains per-slot monotonic flightClockMs independent of renderClock snaps!
           /\ UNCHANGED <<bulletXStep, bulletTeleported>>
       ELSE
           \* Unpatched 0x-animator fallback computed slot.translationX = b.xAt(renderClockMs)!
           /\ bulletXStep' = bulletXStep + 2
           /\ bulletTeleported' = TRUE
    /\ UNCHANGED <<appLifecycle, viewTreeGen, updaterReady, permissionRequested,
                   updaterDialogOpen, updaterAnchorGen, danmakuDialogOpen,
                   animatorsEnabled, bulletActive>>

Next ==
    \/ RequestInstallPermission
    \/ OpenDanmakuSettings
    \/ StopActivity
    \/ ResumeAfterStopPermissionDenied
    \/ DanmakuVsyncStep
    \/ DanmakuModerateClockDrift

Spec == Init /\ [][Next]_vars

\* =========================================================================
\* SAFETY INVARIANTS
\* =========================================================================

\* INV-1: AppUpdater dialog's focus-restore anchor always belongs to the live view tree
NoStaleUpdaterFocusAnchor ==
    updaterDialogOpen => (updaterAnchorGen = viewTreeGen)

\* INV-2: Danmaku settings dialog never leaks across Activity onStop
NoLeakedDanmakuDialogOnStop ==
    (appLifecycle = "STOPPED") => (~danmakuDialogOpen)

\* INV-3: In-flight danmaku bullets NEVER teleport mid-screen on A/V clock settle,
\*        even on Android TV boxes with system animation scale set to 0x!
NoDanmakuMidFlightTeleport ==
    ~bulletTeleported

AllSafetyInvariants ==
    /\ TypeOK
    /\ NoStaleUpdaterFocusAnchor
    /\ NoLeakedDanmakuDialogOnStop
    /\ NoDanmakuMidFlightTeleport

=============================================================================
