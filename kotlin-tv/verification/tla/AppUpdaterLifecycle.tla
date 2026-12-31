-------------------- MODULE AppUpdaterLifecycle --------------------
(*
 * TLA+ Formal Specification of AppUpdater Dialog, Unknown-Sources Permission Return,
 * Cache APK Eviction, and Focus-Restore State Machine.
 *
 * Replaces the Updater half of UpdaterAndDanmakuEngine.tla.
 * Zero synthetic bug-flag booleans: all invariants directly assert live anchor
 * generation, surfaced post-permission install failures, and non-stolen focus.
 *)
EXTENDS Naturals

CONSTANT Patched

ActivityStates == {"RESUMED", "STOPPED"}

VARIABLES
    activityState,          \* "RESUMED" | "STOPPED"
    viewTreeGen,            \* Monotonic catalog view-tree generation (1..3)
    apkValid,               \* TRUE iff cached update.apk passes validateApk()
    permissionRequested,    \* TRUE iff waiting for return from Unknown-Sources Settings
    dialogOpen,             \* TRUE iff AppUpdater AlertDialog is currently showing
    dialogGen,              \* Monotonic dialog instance ID (0..3)
    anchorGen,              \* View-tree generation of the anchor bound to the open dialog (0..3)
    focusedDialogGen,       \* Dialog ID currently holding TV focus (0 = focus fell back to anchor)
    pendingOldDismiss,      \* TRUE iff a replaced dialog's async OnDismissListener is queued
    postPermInstallFailed   \* TRUE iff post-permission validateApk() failed on resume

vars == <<
    activityState, viewTreeGen, apkValid, permissionRequested,
    dialogOpen, dialogGen, anchorGen, focusedDialogGen,
    pendingOldDismiss, postPermInstallFailed
>>

TypeOK ==
    /\ activityState \in ActivityStates
    /\ viewTreeGen \in 1..3
    /\ apkValid \in BOOLEAN
    /\ permissionRequested \in BOOLEAN
    /\ dialogOpen \in BOOLEAN
    /\ dialogGen \in 0..3
    /\ anchorGen \in 0..3
    /\ focusedDialogGen \in 0..3
    /\ pendingOldDismiss \in BOOLEAN
    /\ postPermInstallFailed \in BOOLEAN

Init ==
    /\ activityState = "RESUMED"
    /\ viewTreeGen = 1
    /\ apkValid = TRUE
    /\ permissionRequested = FALSE
    /\ dialogOpen = FALSE
    /\ dialogGen = 0
    /\ anchorGen = 0
    /\ focusedDialogGen = 0
    /\ pendingOldDismiss = FALSE
    /\ postPermInstallFailed = FALSE

\* Action 1: AppUpdater.show(from) opens (or replaces) the update AlertDialog
ShowUpdaterDialog ==
    /\ activityState = "RESUMED"
    /\ dialogGen < 3
    /\ pendingOldDismiss' = dialogOpen
    /\ dialogOpen' = TRUE
    /\ dialogGen' = dialogGen + 1
    /\ anchorGen' = viewTreeGen
    /\ focusedDialogGen' = dialogGen + 1
    /\ postPermInstallFailed' = FALSE
    /\ UNCHANGED <<activityState, viewTreeGen, apkValid, permissionRequested>>

\* Action 2: Replaced dialog's async OnDismissListener executes (BUG-E2 focus steal)
OldDialogAsyncDismissFires ==
    /\ pendingOldDismiss = TRUE
    /\ pendingOldDismiss' = FALSE
    /\ IF Patched THEN
           \* Patched: focus restore runs strictly inside if (dialog === next) -> no-op for old dialog
           UNCHANGED focusedDialogGen
       ELSE
           \* Unpatched BUG-E2: focus restore ran outside if (dialog === next) -> stole focus from new dialog!
           focusedDialogGen' = 0
    /\ UNCHANGED <<activityState, viewTreeGen, apkValid, permissionRequested,
                   dialogOpen, dialogGen, anchorGen, postPermInstallFailed>>

\* Action 3: User clicks "安装新版" -> launches Unknown-Sources permission Settings
RequestUnknownSourcesPermission ==
    /\ activityState = "RESUMED"
    /\ dialogOpen = TRUE
    /\ apkValid = TRUE
    /\ ~permissionRequested
    /\ permissionRequested' = TRUE
    /\ UNCHANGED <<activityState, viewTreeGen, apkValid, dialogOpen, dialogGen,
                   anchorGen, focusedDialogGen, pendingOldDismiss, postPermInstallFailed>>

\* Action 4: Activity pauses/stops into system Settings; view tree will be rebuilt on resume
ActivityPauseToSettings ==
    /\ activityState = "RESUMED"
    /\ viewTreeGen < 3
    /\ activityState' = "STOPPED"
    /\ viewTreeGen' = viewTreeGen + 1
    /\ dialogOpen' = FALSE
    /\ focusedDialogGen' = 0
    /\ pendingOldDismiss' = FALSE
    /\ postPermInstallFailed' = FALSE
    /\ UNCHANGED <<apkValid, permissionRequested, dialogGen, anchorGen>>

\* Action 5: Android OS evicts cached update.apk while Activity is stopped in Settings
CacheEvictsApkWhileStopped ==
    /\ activityState = "STOPPED"
    /\ apkValid = TRUE
    /\ apkValid' = FALSE
    /\ UNCHANGED <<activityState, viewTreeGen, permissionRequested, dialogOpen,
                   dialogGen, anchorGen, focusedDialogGen, pendingOldDismiss,
                   postPermInstallFailed>>

\* Action 6: Activity resumes from Settings -> AppUpdater.resume() handles permission return (BUG-E2)
ActivityResumeFromSettings(permGranted) ==
    /\ activityState = "STOPPED"
    /\ activityState' = "RESUMED"
    /\ IF permissionRequested THEN
           /\ permissionRequested' = FALSE
           /\ IF ~permGranted THEN
                  \* Permission denied -> show dialog bound to live viewTreeGen (if Patched)
                  /\ dialogOpen' = TRUE
                  /\ dialogGen' = IF dialogGen < 3 THEN dialogGen + 1 ELSE 3
                  /\ anchorGen' = IF Patched THEN viewTreeGen ELSE viewTreeGen - 1
                  /\ focusedDialogGen' = IF dialogGen < 3 THEN dialogGen + 1 ELSE 3
                  /\ postPermInstallFailed' = FALSE
              ELSE IF apkValid THEN
                  \* Permission granted and APK still intact -> system installer launches cleanly
                  /\ postPermInstallFailed' = FALSE
                  /\ UNCHANGED <<dialogOpen, dialogGen, anchorGen, focusedDialogGen>>
              ELSE
                  \* Permission granted but cached APK was evicted -> validateApk() throws IOException
                  /\ postPermInstallFailed' = TRUE
                  /\ IF Patched THEN
                         \* Patched BUG-E2: install() passes showOnError=true -> opens dialog to surface error & retry
                         /\ dialogOpen' = TRUE
                         /\ dialogGen' = IF dialogGen < 3 THEN dialogGen + 1 ELSE 3
                         /\ anchorGen' = viewTreeGen
                         /\ focusedDialogGen' = IF dialogGen < 3 THEN dialogGen + 1 ELSE 3
                     ELSE
                         \* Unpatched BUG-E2: dialog stays NULL -> user sees silent nothing!
                         UNCHANGED <<dialogOpen, dialogGen, anchorGen, focusedDialogGen>>
       ELSE
           UNCHANGED <<permissionRequested, dialogOpen, dialogGen, anchorGen,
                       focusedDialogGen, postPermInstallFailed>>
    /\ UNCHANGED <<viewTreeGen, apkValid, pendingOldDismiss>>

\* Action 7: User dismisses the active update dialog
DismissUpdaterDialog ==
    /\ dialogOpen = TRUE
    /\ dialogOpen' = FALSE
    /\ focusedDialogGen' = 0
    /\ postPermInstallFailed' = FALSE
    /\ UNCHANGED <<activityState, viewTreeGen, apkValid, permissionRequested,
                   dialogGen, anchorGen, pendingOldDismiss>>

HorizonStutter ==
    /\ activityState = "RESUMED"
    /\ viewTreeGen = 3
    /\ dialogGen = 3
    /\ ~dialogOpen
    /\ ~pendingOldDismiss
    /\ UNCHANGED vars

Next ==
    \/ ShowUpdaterDialog
    \/ OldDialogAsyncDismissFires
    \/ RequestUnknownSourcesPermission
    \/ ActivityPauseToSettings
    \/ CacheEvictsApkWhileStopped
    \/ \E granted \in BOOLEAN : ActivityResumeFromSettings(granted)
    \/ DismissUpdaterDialog
    \/ HorizonStutter

Spec == Init /\ [][Next]_vars

\* =========================================================================
\* SAFETY INVARIANTS (Pure Operational Predicates — Zero Synthetic Flags)
\* =========================================================================

\* INV-1: Any open AppUpdater dialog is anchored to the current live view-tree generation
NoStaleUpdaterAnchor ==
    dialogOpen => (anchorGen = viewTreeGen)

\* INV-2 (BUG-E2): A post-permission install/validation failure is NEVER swallowed silently
NoSilentPostPermFailure ==
    (activityState = "RESUMED" /\ postPermInstallFailed) => dialogOpen

\* INV-3 (BUG-E2): Replacing an open updater dialog NEVER loses focus to the old dialog's async dismiss
NoReplacedDialogFocusSteal ==
    dialogOpen => (focusedDialogGen = dialogGen)

AllSafetyInvariants ==
    /\ TypeOK
    /\ NoStaleUpdaterAnchor
    /\ NoSilentPostPermFailure
    /\ NoReplacedDialogFocusSteal

=============================================================================
