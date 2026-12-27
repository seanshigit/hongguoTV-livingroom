-------------------- MODULE NavigationPlayerLifecycle --------------------
(*
 * TLA+ Formal Specification of MainActivity + EpisodePanel + Modal + ExoPlayer
 * Implicit State Machine (SM-1 & SM-2), extended with Media3 1.11.2 live
 * playlist promotion, sleep/autoNext policy trimming, and owned RemoteVideo
 * retirement invariants (INV-9 & INV-10).
 *
 * Models all user remote commands (D-pad, Back, EpisodePanel, SeasonPicker,
 * QualityPicker, Seek, Next/Previous, SleepTimer/AutoNext policy toggles)
 * interleaved with Android Activity lifecycle transitions (onPause, onStop,
 * onResume, onDestroy) and async Detail/Stream/Player/Preload callbacks.
 *)
EXTENDS Naturals

CONSTANT Patched

SeriesSet == {"None", "S1", "S2"}
Screens == {"catalog", "detail", "player"}
Lifecycles == {"RESUMED", "PAUSED", "STOPPED", "DESTROYED"}
PlayerStates == {"NONE", "LOADING", "PLAYING", "PAUSED", "ERROR"}

VARIABLES
    screen,                 \* "catalog" | "detail" | "player"
    lifecycle,              \* "RESUMED" | "PAUSED" | "STOPPED" | "DESTROYED"
    playerAllocated,        \* TRUE iff ExoPlayer/PreloadManager/MediaSession/Danmaku active
    playbackState,          \* "NONE" | "LOADING" | "PLAYING" | "PAUSED" | "ERROR"
    activeSeries,           \* Currently loaded Detail series ("None" | "S1" | "S2")
    pendingDetail,          \* Series currently fetching Detail ("None" | "S1" | "S2")
    switchingSeason,        \* TRUE while switchSeasonInPlayer async detail work is in flight
    hudVisible,             \* TRUE iff playback HUD/panel is visible to user
    keepScreenOn,           \* TRUE iff FLAG_KEEP_SCREEN_ON is held
    episodePanelOpen,       \* TRUE iff EpisodePanel side dialog is showing
    seasonPickerFromPanel,  \* TRUE iff SeasonPicker was opened from EpisodePanel
    untrackedModalOpen,     \* TRUE iff untracked AlertDialog (SeasonPicker/QualityPicker) open
    trackedModalOpen,       \* TRUE iff tracked dialog open
    pendingSeekTimer,       \* TRUE iff 160ms seekRunnable is queued on main Handler
    deferredVideoOpen,      \* TRUE iff deferredWork holds an unclosed RemoteVideo
    leakedDeferredVideo,    \* TRUE iff deferredWork was overwritten without calling discard()
    userDismissedHud,       \* TRUE iff user explicitly pressed Back to hide HUD while paused
    lastIntendedSeries,     \* Most recent series user requested to watch
    queuedNext,             \* TRUE iff N+1 (or next-season Ep 1) is queued in ExoPlayer's live playlist
    sleepStopAfterCurrent,  \* TRUE iff sleepTimer.stopsAfterCurrentEpisode() is TRUE
    autoNextEnabled,        \* TRUE iff library.autoNext is TRUE
    ownedVideoCount,        \* Count of live RemoteVideo handles owned by ExoPlayer playlist (0..3)
    leakedOwnedVideo        \* TRUE iff player release/trim dropped an owned RemoteVideo without closing it

vars == <<
    screen, lifecycle, playerAllocated, playbackState, activeSeries,
    pendingDetail, switchingSeason, hudVisible, keepScreenOn,
    episodePanelOpen, seasonPickerFromPanel, untrackedModalOpen,
    trackedModalOpen, pendingSeekTimer, deferredVideoOpen,
    leakedDeferredVideo, userDismissedHud, lastIntendedSeries,
    queuedNext, sleepStopAfterCurrent, autoNextEnabled,
    ownedVideoCount, leakedOwnedVideo
>>

TypeOK ==
    /\ screen \in Screens
    /\ lifecycle \in Lifecycles
    /\ playerAllocated \in BOOLEAN
    /\ playbackState \in PlayerStates
    /\ activeSeries \in SeriesSet
    /\ pendingDetail \in SeriesSet
    /\ switchingSeason \in BOOLEAN
    /\ hudVisible \in BOOLEAN
    /\ keepScreenOn \in BOOLEAN
    /\ episodePanelOpen \in BOOLEAN
    /\ seasonPickerFromPanel \in BOOLEAN
    /\ untrackedModalOpen \in BOOLEAN
    /\ trackedModalOpen \in BOOLEAN
    /\ pendingSeekTimer \in BOOLEAN
    /\ deferredVideoOpen \in BOOLEAN
    /\ leakedDeferredVideo \in BOOLEAN
    /\ userDismissedHud \in BOOLEAN
    /\ lastIntendedSeries \in SeriesSet
    /\ queuedNext \in BOOLEAN
    /\ sleepStopAfterCurrent \in BOOLEAN
    /\ autoNextEnabled \in BOOLEAN
    /\ ownedVideoCount \in 0..3
    /\ leakedOwnedVideo \in BOOLEAN

Init ==
    /\ screen = "catalog"
    /\ lifecycle = "RESUMED"
    /\ playerAllocated = FALSE
    /\ playbackState = "NONE"
    /\ activeSeries = "None"
    /\ pendingDetail = "None"
    /\ switchingSeason = FALSE
    /\ hudVisible = FALSE
    /\ keepScreenOn = FALSE
    /\ episodePanelOpen = FALSE
    /\ seasonPickerFromPanel = FALSE
    /\ untrackedModalOpen = FALSE
    /\ trackedModalOpen = FALSE
    /\ pendingSeekTimer = FALSE
    /\ deferredVideoOpen = FALSE
    /\ leakedDeferredVideo = FALSE
    /\ userDismissedHud = FALSE
    /\ lastIntendedSeries = "None"
    /\ queuedNext = FALSE
    /\ sleepStopAfterCurrent = FALSE
    /\ autoNextEnabled = TRUE
    /\ ownedVideoCount = 0
    /\ leakedOwnedVideo = FALSE

\* Helper: releasePlayer() semantics
ReleasePlayerClean ==
    /\ playerAllocated' = FALSE
    /\ playbackState' = "NONE"
    /\ switchingSeason' = FALSE
    /\ hudVisible' = FALSE
    /\ userDismissedHud' = FALSE
    /\ keepScreenOn' = FALSE
    /\ episodePanelOpen' = FALSE
    /\ seasonPickerFromPanel' = FALSE
    /\ pendingSeekTimer' = FALSE
    /\ queuedNext' = FALSE
    /\ sleepStopAfterCurrent' = FALSE
    /\ ownedVideoCount' = 0
    /\ IF Patched THEN
           /\ untrackedModalOpen' = FALSE
           /\ trackedModalOpen' = FALSE
           /\ UNCHANGED leakedOwnedVideo
       ELSE
           /\ UNCHANGED <<untrackedModalOpen, trackedModalOpen>>
           /\ leakedOwnedVideo' = IF ownedVideoCount > 1 THEN TRUE ELSE leakedOwnedVideo
    /\ UNCHANGED autoNextEnabled

\* Action 1: Open Detail from Catalog (or fallback from switchSeasonInPlayer)
OpenDetail(s) ==
    /\ lifecycle = "RESUMED"
    /\ screen = "catalog"
    /\ s \in {"S1", "S2"}
    /\ screen' = "detail"
    /\ activeSeries' = "None"
    /\ pendingDetail' = s
    /\ lastIntendedSeries' = s
    /\ IF Patched THEN
           /\ playerAllocated' = FALSE
           /\ playbackState' = "NONE"
           /\ switchingSeason' = FALSE
           /\ hudVisible' = FALSE
           /\ keepScreenOn' = FALSE
           /\ episodePanelOpen' = FALSE
           /\ seasonPickerFromPanel' = FALSE
           /\ untrackedModalOpen' = FALSE
           /\ trackedModalOpen' = FALSE
           /\ pendingSeekTimer' = FALSE
           /\ queuedNext' = FALSE
           /\ sleepStopAfterCurrent' = FALSE
           /\ ownedVideoCount' = 0
       ELSE
           UNCHANGED <<playerAllocated, playbackState, switchingSeason, hudVisible,
                       keepScreenOn, episodePanelOpen, seasonPickerFromPanel,
                       untrackedModalOpen, trackedModalOpen, pendingSeekTimer,
                       queuedNext, sleepStopAfterCurrent, ownedVideoCount>>
    /\ deferredVideoOpen' = FALSE
    /\ userDismissedHud' = FALSE
    /\ UNCHANGED <<lifecycle, leakedDeferredVideo, autoNextEnabled, leakedOwnedVideo>>

\* Action 2: Async Detail load succeeds -> enters Detail or Auto-Plays
DetailLoaded ==
    /\ lifecycle = "RESUMED"
    /\ screen = "detail"
    /\ pendingDetail # "None"
    /\ activeSeries' = pendingDetail
    /\ pendingDetail' = "None"
    /\ UNCHANGED <<screen, lifecycle, playerAllocated, playbackState, switchingSeason,
                   hudVisible, keepScreenOn, episodePanelOpen, seasonPickerFromPanel,
                   untrackedModalOpen, trackedModalOpen, pendingSeekTimer,
                   deferredVideoOpen, leakedDeferredVideo, userDismissedHud, lastIntendedSeries,
                   queuedNext, sleepStopAfterCurrent, autoNextEnabled, ownedVideoCount, leakedOwnedVideo>>

\* Action 3: Start playback from Detail (playEpisode(autoplay = TRUE))
StartPlayback ==
    /\ lifecycle = "RESUMED"
    /\ screen = "detail"
    /\ activeSeries # "None"
    /\ screen' = "player"
    /\ playerAllocated' = TRUE
    /\ playbackState' = "LOADING"
    /\ switchingSeason' = FALSE
    /\ hudVisible' = FALSE
    /\ userDismissedHud' = FALSE
    /\ keepScreenOn' = TRUE
    /\ episodePanelOpen' = FALSE
    /\ seasonPickerFromPanel' = FALSE
    /\ untrackedModalOpen' = FALSE
    /\ trackedModalOpen' = FALSE
    /\ pendingSeekTimer' = FALSE
    /\ deferredVideoOpen' = FALSE
    /\ lastIntendedSeries' = activeSeries
    /\ queuedNext' = FALSE
    /\ ownedVideoCount' = 1
    /\ UNCHANGED <<lifecycle, activeSeries, pendingDetail, leakedDeferredVideo,
                   sleepStopAfterCurrent, autoNextEnabled, leakedOwnedVideo>>

\* Action 4: Stream ready -> PLAYING (if autoplay) or PAUSED (if restored from stop)
PlayerStreamReady ==
    /\ lifecycle = "RESUMED"
    /\ screen = "player"
    /\ playerAllocated = TRUE
    /\ playbackState = "LOADING"
    /\ ~switchingSeason
    /\ IF keepScreenOn THEN
           /\ playbackState' = "PLAYING"
           /\ UNCHANGED <<hudVisible, userDismissedHud>>
       ELSE
           /\ playbackState' = "PAUSED"
           /\ hudVisible' = IF Patched THEN TRUE ELSE hudVisible
           /\ userDismissedHud' = FALSE
    /\ UNCHANGED <<screen, lifecycle, playerAllocated, activeSeries, pendingDetail,
                   switchingSeason, keepScreenOn, episodePanelOpen, seasonPickerFromPanel,
                   untrackedModalOpen, trackedModalOpen, pendingSeekTimer,
                   deferredVideoOpen, leakedDeferredVideo, lastIntendedSeries,
                   queuedNext, sleepStopAfterCurrent, autoNextEnabled, ownedVideoCount, leakedOwnedVideo>>

\* Action 5: Stream prepare finishes while Activity is PAUSED (not yet STOPPED) -> deferredWork
StreamFinishesWhilePaused ==
    /\ lifecycle = "PAUSED"
    /\ screen = "player"
    /\ playbackState = "LOADING"
    /\ deferredVideoOpen' = TRUE
    /\ UNCHANGED <<screen, lifecycle, playerAllocated, playbackState, activeSeries,
                   pendingDetail, switchingSeason, hudVisible, keepScreenOn,
                   episodePanelOpen, seasonPickerFromPanel, untrackedModalOpen,
                   trackedModalOpen, pendingSeekTimer, leakedDeferredVideo,
                   userDismissedHud, lastIntendedSeries,
                   queuedNext, sleepStopAfterCurrent, autoNextEnabled, ownedVideoCount, leakedOwnedVideo>>

\* Action 6: Another work failure overwrites deferredWork while PAUSED
SecondWorkFailsWhilePaused ==
    /\ lifecycle = "PAUSED"
    /\ deferredVideoOpen = TRUE
    /\ deferredVideoOpen' = FALSE
    /\ leakedDeferredVideo' = IF Patched THEN leakedDeferredVideo ELSE TRUE
    /\ UNCHANGED <<screen, lifecycle, playerAllocated, playbackState, activeSeries,
                   pendingDetail, switchingSeason, hudVisible, keepScreenOn,
                   episodePanelOpen, seasonPickerFromPanel, untrackedModalOpen,
                   trackedModalOpen, pendingSeekTimer, userDismissedHud, lastIntendedSeries,
                   queuedNext, sleepStopAfterCurrent, autoNextEnabled, ownedVideoCount, leakedOwnedVideo>>

\* Action 7: Player runtime error (playerFailure)
PlayerFails ==
    /\ lifecycle = "RESUMED"
    /\ screen = "player"
    /\ playerAllocated = TRUE
    /\ playbackState \in {"LOADING", "PLAYING"}
    /\ ~switchingSeason
    /\ playbackState' = "ERROR"
    /\ hudVisible' = TRUE
    /\ userDismissedHud' = FALSE
    /\ keepScreenOn' = IF Patched THEN FALSE ELSE keepScreenOn
    /\ pendingSeekTimer' = IF Patched THEN FALSE ELSE pendingSeekTimer
    /\ queuedNext' = IF Patched THEN FALSE ELSE queuedNext
    /\ ownedVideoCount' = IF Patched /\ queuedNext /\ ownedVideoCount > 1 THEN ownedVideoCount - 1 ELSE ownedVideoCount
    /\ UNCHANGED <<screen, lifecycle, playerAllocated, activeSeries, pendingDetail,
                   switchingSeason, episodePanelOpen, seasonPickerFromPanel,
                   untrackedModalOpen, trackedModalOpen, deferredVideoOpen,
                   leakedDeferredVideo, lastIntendedSeries,
                   sleepStopAfterCurrent, autoNextEnabled, leakedOwnedVideo>>

\* Action 8: User presses D-pad Left/Right to debounced seek (160ms seekRunnable)
UserDebouncedSeek ==
    /\ lifecycle = "RESUMED"
    /\ screen = "player"
    /\ playbackState \in {"PLAYING", "PAUSED"}
    /\ ~switchingSeason
    /\ ~episodePanelOpen
    /\ pendingSeekTimer' = TRUE
    /\ hudVisible' = TRUE
    /\ userDismissedHud' = FALSE
    /\ UNCHANGED <<screen, lifecycle, playerAllocated, playbackState, activeSeries,
                   pendingDetail, switchingSeason, keepScreenOn, episodePanelOpen,
                   seasonPickerFromPanel, untrackedModalOpen, trackedModalOpen,
                   deferredVideoOpen, leakedDeferredVideo, lastIntendedSeries,
                   queuedNext, sleepStopAfterCurrent, autoNextEnabled, ownedVideoCount, leakedOwnedVideo>>

\* Action 9: 160ms seekRunnable fires
SeekTimerFires ==
    /\ pendingSeekTimer = TRUE
    /\ pendingSeekTimer' = FALSE
    /\ UNCHANGED <<screen, lifecycle, playerAllocated, playbackState, activeSeries,
                   pendingDetail, switchingSeason, hudVisible, keepScreenOn,
                   episodePanelOpen, seasonPickerFromPanel, untrackedModalOpen,
                   trackedModalOpen, deferredVideoOpen, leakedDeferredVideo,
                   userDismissedHud, lastIntendedSeries,
                   queuedNext, sleepStopAfterCurrent, autoNextEnabled, ownedVideoCount, leakedOwnedVideo>>

\* Action 10: User opens QualityPicker / SeasonPicker modal in Player or Settings
OpenModalInPlayer ==
    /\ lifecycle = "RESUMED"
    /\ screen = "player"
    /\ playbackState \in {"PLAYING", "PAUSED"}
    /\ ~switchingSeason
    /\ ~episodePanelOpen
    /\ IF Patched THEN
           /\ trackedModalOpen' = TRUE
           /\ untrackedModalOpen' = FALSE
       ELSE
           /\ untrackedModalOpen' = TRUE
           /\ UNCHANGED trackedModalOpen
    /\ UNCHANGED <<screen, lifecycle, playerAllocated, playbackState, activeSeries,
                   pendingDetail, switchingSeason, hudVisible, keepScreenOn,
                   episodePanelOpen, seasonPickerFromPanel, pendingSeekTimer,
                   deferredVideoOpen, leakedDeferredVideo, userDismissedHud, lastIntendedSeries,
                   queuedNext, sleepStopAfterCurrent, autoNextEnabled, ownedVideoCount, leakedOwnedVideo>>

\* Action 11: User opens EpisodePanel (D-pad Down during playback)
OpenEpisodePanel ==
    /\ lifecycle = "RESUMED"
    /\ screen = "player"
    /\ playbackState = "PLAYING"
    /\ ~switchingSeason
    /\ ~episodePanelOpen
    /\ episodePanelOpen' = TRUE
    /\ playbackState' = "PAUSED"
    /\ keepScreenOn' = IF Patched THEN FALSE ELSE keepScreenOn
    /\ pendingSeekTimer' = IF Patched THEN FALSE ELSE pendingSeekTimer
    /\ UNCHANGED <<screen, lifecycle, playerAllocated, activeSeries, pendingDetail,
                   switchingSeason, hudVisible, seasonPickerFromPanel,
                   untrackedModalOpen, trackedModalOpen, deferredVideoOpen,
                   leakedDeferredVideo, userDismissedHud, lastIntendedSeries,
                   queuedNext, sleepStopAfterCurrent, autoNextEnabled, ownedVideoCount, leakedOwnedVideo>>

\* Action 12: User clicks "换季" inside EpisodePanel
ClickSwitchSeasonFromEpisodePanel ==
    /\ lifecycle = "RESUMED"
    /\ screen = "player"
    /\ episodePanelOpen = TRUE
    /\ episodePanelOpen' = FALSE
    /\ seasonPickerFromPanel' = TRUE
    /\ IF Patched THEN
           \* Patched: suppresses resumeOnClose while SeasonPicker is open and tracks modal!
           /\ playbackState' = "PAUSED"
           /\ hudVisible' = TRUE
           /\ userDismissedHud' = FALSE
           /\ trackedModalOpen' = TRUE
           /\ untrackedModalOpen' = FALSE
       ELSE
           \* Unpatched bug: dismiss() fired before switchSeason(), resuming Season 1 behind untracked dialog!
           /\ playbackState' = "PLAYING"
           /\ UNCHANGED <<hudVisible, userDismissedHud>>
           /\ untrackedModalOpen' = TRUE
           /\ UNCHANGED trackedModalOpen
    /\ UNCHANGED <<screen, lifecycle, playerAllocated, activeSeries, pendingDetail,
                   switchingSeason, keepScreenOn, pendingSeekTimer,
                   deferredVideoOpen, leakedDeferredVideo, lastIntendedSeries,
                   queuedNext, sleepStopAfterCurrent, autoNextEnabled, ownedVideoCount, leakedOwnedVideo>>

\* Action 13: Switch season in player (cold detail load path, e.g. S1 -> S2)
BeginSwitchSeasonInPlayer ==
    /\ lifecycle = "RESUMED"
    /\ screen = "player"
    /\ activeSeries = "S1"
    /\ playbackState \in {"PLAYING", "PAUSED", "ERROR"}
    /\ ~switchingSeason
    /\ lastIntendedSeries' = "S2"
    /\ seasonPickerFromPanel' = FALSE
    /\ episodePanelOpen' = FALSE
    /\ IF playbackState = "ERROR" THEN
           \* Line 951: playError == true delegates directly to openDetail(S2)
           /\ screen' = "detail"
           /\ activeSeries' = "None"
           /\ pendingDetail' = "S2"
           /\ IF Patched THEN
                  ReleasePlayerClean
              ELSE
                  \* Unpatched bug: openDetail did NOT call releasePlayer()!
                  UNCHANGED <<playerAllocated, playbackState, switchingSeason, hudVisible,
                              userDismissedHud, keepScreenOn, episodePanelOpen, seasonPickerFromPanel,
                              untrackedModalOpen, trackedModalOpen, pendingSeekTimer,
                              queuedNext, sleepStopAfterCurrent, autoNextEnabled, ownedVideoCount, leakedOwnedVideo>>
       ELSE
           /\ pendingDetail' = "S2"
           /\ switchingSeason' = TRUE
           /\ playbackState' = "PAUSED"
           /\ hudVisible' = TRUE
           /\ userDismissedHud' = FALSE
           /\ keepScreenOn' = IF Patched THEN FALSE ELSE keepScreenOn
           /\ pendingSeekTimer' = IF Patched THEN FALSE ELSE pendingSeekTimer
           /\ trackedModalOpen' = FALSE
           /\ untrackedModalOpen' = IF Patched THEN FALSE ELSE untrackedModalOpen
           /\ queuedNext' = IF Patched THEN FALSE ELSE queuedNext
           /\ ownedVideoCount' = IF Patched /\ queuedNext /\ ownedVideoCount > 1 THEN ownedVideoCount - 1 ELSE ownedVideoCount
           /\ UNCHANGED <<screen, playerAllocated, activeSeries, sleepStopAfterCurrent, autoNextEnabled, leakedOwnedVideo>>
    /\ UNCHANGED <<lifecycle, deferredVideoOpen, leakedDeferredVideo>>

\* Action 14: User presses D-pad Center (togglePlayback) while switchSeasonInPlayer is loading
TogglePlayDuringSeasonSwitch ==
    /\ lifecycle = "RESUMED"
    /\ screen = "player"
    /\ switchingSeason = TRUE
    /\ IF Patched THEN
           \* Patched: ignores transport play/pause/seek while season switch detail is loading
           UNCHANGED vars
       ELSE
           \* Unpatched bug: requestPlayback(true) resumed old Season 1 media source!
           /\ playbackState' = "PLAYING"
           /\ keepScreenOn' = TRUE
           /\ UNCHANGED <<screen, lifecycle, playerAllocated, activeSeries, pendingDetail,
                          switchingSeason, hudVisible, episodePanelOpen, seasonPickerFromPanel,
                          untrackedModalOpen, trackedModalOpen, pendingSeekTimer,
                          deferredVideoOpen, leakedDeferredVideo, userDismissedHud, lastIntendedSeries,
                          queuedNext, sleepStopAfterCurrent, autoNextEnabled, ownedVideoCount, leakedOwnedVideo>>

\* Action 15: switchSeasonInPlayer async detail load FAILS -> falls back to openDetail(S2)
SeasonSwitchDetailFails ==
    /\ lifecycle = "RESUMED"
    /\ screen = "player"
    /\ switchingSeason = TRUE
    /\ pendingDetail = "S2"
    /\ screen' = "detail"
    /\ activeSeries' = "None"
    /\ IF Patched THEN
           ReleasePlayerClean
       ELSE
           \* Unpatched bug: line 983 called openDetail(nextSeries) which leaked live ExoPlayer!
           /\ switchingSeason' = FALSE
           /\ UNCHANGED <<playerAllocated, playbackState, hudVisible, userDismissedHud,
                          keepScreenOn, episodePanelOpen, seasonPickerFromPanel,
                          untrackedModalOpen, trackedModalOpen, pendingSeekTimer,
                          queuedNext, sleepStopAfterCurrent, autoNextEnabled, ownedVideoCount, leakedOwnedVideo>>
    /\ UNCHANGED <<lifecycle, pendingDetail, deferredVideoOpen, leakedDeferredVideo, lastIntendedSeries>>

\* Action 16: switchSeasonInPlayer async detail load SUCCEEDS -> plays S2
SeasonSwitchDetailSucceeds ==
    /\ lifecycle = "RESUMED"
    /\ screen = "player"
    /\ switchingSeason = TRUE
    /\ pendingDetail = "S2"
    /\ activeSeries' = "S2"
    /\ pendingDetail' = "None"
    /\ switchingSeason' = FALSE
    /\ playbackState' = "LOADING"
    /\ hudVisible' = FALSE
    /\ userDismissedHud' = FALSE
    /\ keepScreenOn' = TRUE
    /\ queuedNext' = FALSE
    /\ ownedVideoCount' = 1
    /\ UNCHANGED <<screen, lifecycle, playerAllocated, episodePanelOpen,
                   seasonPickerFromPanel, untrackedModalOpen, trackedModalOpen,
                   pendingSeekTimer, deferredVideoOpen, leakedDeferredVideo, lastIntendedSeries,
                   sleepStopAfterCurrent, autoNextEnabled, leakedOwnedVideo>>

\* Action 17: Lifecycle onPause() (e.g. translucent system overlay or start of backgrounding)
OnPause ==
    /\ lifecycle = "RESUMED"
    /\ lifecycle' = "PAUSED"
    /\ seasonPickerFromPanel' = FALSE
    /\ userDismissedHud' = FALSE
    /\ sleepStopAfterCurrent' = FALSE
    /\ IF screen = "player" /\ playerAllocated THEN
           /\ playbackState' = IF playbackState = "ERROR" THEN "ERROR"
                               ELSE IF playbackState = "LOADING" THEN "LOADING"
                               ELSE "PAUSED"
           /\ keepScreenOn' = IF Patched THEN FALSE ELSE keepScreenOn
           /\ pendingSeekTimer' = IF Patched THEN FALSE ELSE pendingSeekTimer
           /\ queuedNext' = IF Patched THEN FALSE ELSE queuedNext
           /\ ownedVideoCount' = IF Patched /\ queuedNext /\ ownedVideoCount > 1 THEN ownedVideoCount - 1 ELSE ownedVideoCount
       ELSE
           UNCHANGED <<playbackState, keepScreenOn, pendingSeekTimer, queuedNext, ownedVideoCount>>
    /\ UNCHANGED <<screen, playerAllocated, activeSeries, pendingDetail, switchingSeason,
                   hudVisible, episodePanelOpen, untrackedModalOpen, trackedModalOpen,
                   deferredVideoOpen, leakedDeferredVideo, lastIntendedSeries,
                   autoNextEnabled, leakedOwnedVideo>>

\* Action 18: Lifecycle onResume() directly from PAUSED (no onStop occurred)
OnResumeFromPaused ==
    /\ lifecycle = "PAUSED"
    /\ lifecycle' = "RESUMED"
    /\ deferredVideoOpen' = FALSE
    /\ userDismissedHud' = FALSE
    /\ IF screen = "player" /\ playerAllocated THEN
           /\ playbackState' = IF playbackState = "ERROR" THEN "ERROR" ELSE "PAUSED"
           /\ hudVisible' = IF Patched THEN TRUE ELSE hudVisible
           /\ keepScreenOn' = IF Patched THEN FALSE ELSE keepScreenOn
       ELSE
           UNCHANGED <<playbackState, hudVisible, keepScreenOn>>
    /\ UNCHANGED <<screen, playerAllocated, activeSeries, pendingDetail, switchingSeason,
                   episodePanelOpen, seasonPickerFromPanel, untrackedModalOpen,
                   trackedModalOpen, pendingSeekTimer, leakedDeferredVideo, lastIntendedSeries,
                   queuedNext, sleepStopAfterCurrent, autoNextEnabled, ownedVideoCount, leakedOwnedVideo>>

\* Action 19: Lifecycle onStop() from PAUSED
OnStop ==
    /\ lifecycle = "PAUSED"
    /\ lifecycle' = "STOPPED"
    /\ deferredVideoOpen' = FALSE
    /\ IF Patched /\ switchingSeason /\ pendingDetail # "None" THEN
           \* Patched: preserve pending target season by transitioning cleanly to detail-restore state
           /\ screen' = "detail"
           /\ activeSeries' = "None"
           /\ UNCHANGED pendingDetail
       ELSE
           UNCHANGED <<screen, activeSeries, pendingDetail>>
    /\ IF screen = "player" \/ playerAllocated THEN
           ReleasePlayerClean
       ELSE
           /\ userDismissedHud' = FALSE
           /\ IF Patched THEN
                  /\ untrackedModalOpen' = FALSE
                  /\ trackedModalOpen' = FALSE
              ELSE
                  UNCHANGED <<untrackedModalOpen, trackedModalOpen>>
           /\ UNCHANGED <<playerAllocated, playbackState, switchingSeason, hudVisible,
                          keepScreenOn, episodePanelOpen, seasonPickerFromPanel, pendingSeekTimer,
                          queuedNext, sleepStopAfterCurrent, autoNextEnabled, ownedVideoCount, leakedOwnedVideo>>
    /\ UNCHANGED <<leakedDeferredVideo, lastIntendedSeries>>

\* Action 20: Lifecycle onResume() from STOPPED (restoreStoppedPage == true)
OnResumeFromStopped ==
    /\ lifecycle = "STOPPED"
    /\ lifecycle' = "RESUMED"
    /\ userDismissedHud' = FALSE
    /\ IF screen = "player" THEN
           \* playEpisode(episodeIndex, startPosition, autoplay = false)
           /\ playerAllocated' = TRUE
           /\ playbackState' = "LOADING"
           /\ hudVisible' = IF Patched THEN TRUE ELSE FALSE
           /\ keepScreenOn' = IF Patched THEN FALSE ELSE TRUE \* Unpatched unconditionally added FLAG_KEEP_SCREEN_ON!
           /\ queuedNext' = FALSE
           /\ ownedVideoCount' = 1
           /\ UNCHANGED <<screen, activeSeries, pendingDetail>>
       ELSE IF screen = "detail" THEN
           /\ IF activeSeries = "None" /\ pendingDetail = "None" THEN
                  screen' = "catalog"
              ELSE
                  screen' = "detail"
           /\ UNCHANGED <<playerAllocated, playbackState, activeSeries, pendingDetail, hudVisible, keepScreenOn, queuedNext, ownedVideoCount>>
       ELSE
           UNCHANGED <<screen, playerAllocated, playbackState, activeSeries, pendingDetail, hudVisible, keepScreenOn, queuedNext, ownedVideoCount>>
    /\ UNCHANGED <<switchingSeason, episodePanelOpen, seasonPickerFromPanel,
                   untrackedModalOpen, trackedModalOpen, pendingSeekTimer,
                   deferredVideoOpen, leakedDeferredVideo, lastIntendedSeries,
                   sleepStopAfterCurrent, autoNextEnabled, leakedOwnedVideo>>

\* Action 21: GoBack on remote
GoBack ==
    /\ lifecycle = "RESUMED"
    /\ IF screen = "player" THEN
           IF Patched /\ switchingSeason THEN
               /\ screen' = "detail"
               /\ pendingDetail' = "None"
               /\ lastIntendedSeries' = activeSeries
               /\ ReleasePlayerClean
               /\ UNCHANGED <<lifecycle, activeSeries, deferredVideoOpen, leakedDeferredVideo>>
           ELSE IF hudVisible /\ playbackState # "ERROR" THEN
               /\ hudVisible' = FALSE
               /\ userDismissedHud' = (playbackState = "PAUSED")
               /\ UNCHANGED <<screen, lifecycle, playerAllocated, playbackState, activeSeries,
                              pendingDetail, switchingSeason, keepScreenOn, episodePanelOpen,
                              seasonPickerFromPanel, untrackedModalOpen, trackedModalOpen,
                              pendingSeekTimer, deferredVideoOpen, leakedDeferredVideo, lastIntendedSeries,
                              queuedNext, sleepStopAfterCurrent, autoNextEnabled, ownedVideoCount, leakedOwnedVideo>>
           ELSE
               /\ screen' = "detail"
               /\ pendingDetail' = "None"
               /\ ReleasePlayerClean
               /\ UNCHANGED <<lifecycle, activeSeries, deferredVideoOpen, leakedDeferredVideo, lastIntendedSeries>>
       ELSE IF screen = "detail" THEN
           /\ screen' = "catalog"
           /\ activeSeries' = "None"
           /\ pendingDetail' = "None"
           /\ lastIntendedSeries' = "None"
           /\ UNCHANGED <<lifecycle, playerAllocated, playbackState, switchingSeason,
                          hudVisible, userDismissedHud, keepScreenOn, episodePanelOpen,
                          seasonPickerFromPanel, untrackedModalOpen, trackedModalOpen,
                          pendingSeekTimer, deferredVideoOpen, leakedDeferredVideo,
                          queuedNext, sleepStopAfterCurrent, autoNextEnabled, ownedVideoCount, leakedOwnedVideo>>
       ELSE
           UNCHANGED vars

\* Action 22: Stage-2 promotion queues preloaded N+1 (or next-season Ep 1) into live ExoPlayer playlist
QueueNextInPlaylist ==
    /\ lifecycle = "RESUMED"
    /\ screen = "player"
    /\ playerAllocated = TRUE
    /\ playbackState = "PLAYING"
    /\ ~switchingSeason
    /\ ~queuedNext
    /\ (Patched => (autoNextEnabled /\ ~sleepStopAfterCurrent))
    /\ queuedNext' = TRUE
    /\ ownedVideoCount' = IF ownedVideoCount < 3 THEN ownedVideoCount + 1 ELSE 3
    /\ UNCHANGED <<screen, lifecycle, playerAllocated, playbackState, activeSeries,
                   pendingDetail, switchingSeason, hudVisible, keepScreenOn,
                   episodePanelOpen, seasonPickerFromPanel, untrackedModalOpen,
                   trackedModalOpen, pendingSeekTimer, deferredVideoOpen,
                   leakedDeferredVideo, userDismissedHud, lastIntendedSeries,
                   sleepStopAfterCurrent, autoNextEnabled, leakedOwnedVideo>>

\* Action 23: User toggles sleepTimer ("本集播完") or autoNext -> syncQueuedNextWithPolicy()
PolicyChangedTrimPlaylist ==
    /\ lifecycle = "RESUMED"
    /\ screen = "player"
    /\ playerAllocated = TRUE
    /\ playbackState \in {"PLAYING", "PAUSED"}
    /\ ~switchingSeason
    /\ \E nextAuto \in BOOLEAN, nextSleep \in BOOLEAN :
        /\ ((nextAuto # autoNextEnabled /\ nextSleep = sleepStopAfterCurrent)
            \/ (nextAuto = autoNextEnabled /\ nextSleep # sleepStopAfterCurrent))
        /\ autoNextEnabled' = nextAuto
        /\ sleepStopAfterCurrent' = nextSleep
        /\ IF Patched /\ (~nextAuto \/ nextSleep) /\ queuedNext THEN
               /\ queuedNext' = FALSE
               /\ ownedVideoCount' = IF ownedVideoCount > 1 THEN ownedVideoCount - 1 ELSE 1
           ELSE
               UNCHANGED <<queuedNext, ownedVideoCount>>
    /\ UNCHANGED <<screen, lifecycle, playerAllocated, playbackState, activeSeries,
                   pendingDetail, switchingSeason, hudVisible, keepScreenOn,
                   episodePanelOpen, seasonPickerFromPanel, untrackedModalOpen,
                   trackedModalOpen, pendingSeekTimer, deferredVideoOpen,
                   leakedDeferredVideo, userDismissedHud, lastIntendedSeries, leakedOwnedVideo>>

\* Action 24: Gapless Media3 onMediaItemTransition(REASON_AUTO) — same-season or cross-season S1 -> S2
GaplessAutoTransition ==
    /\ lifecycle = "RESUMED"
    /\ screen = "player"
    /\ playerAllocated = TRUE
    /\ playbackState = "PLAYING"
    /\ ~switchingSeason
    /\ queuedNext = TRUE
    /\ queuedNext' = FALSE
    /\ pendingSeekTimer' = FALSE
    /\ \/ \* Same-season N -> N+1: retains N-1 in [cur-1, cur], pruning N-2
          /\ ownedVideoCount' = 2
          /\ UNCHANGED <<activeSeries, lastIntendedSeries>>
       \/ \* Cross-season S1 -> S2: atomically promotes detail & immediately prunes 0 until cur (#90 #4)
          /\ activeSeries = "S1"
          /\ activeSeries' = "S2"
          /\ lastIntendedSeries' = "S2"
          /\ ownedVideoCount' = 1
    /\ UNCHANGED <<screen, lifecycle, playerAllocated, playbackState, pendingDetail,
                   switchingSeason, hudVisible, keepScreenOn, episodePanelOpen,
                   seasonPickerFromPanel, untrackedModalOpen, trackedModalOpen,
                   deferredVideoOpen, leakedDeferredVideo, userDismissedHud,
                   sleepStopAfterCurrent, autoNextEnabled, leakedOwnedVideo>>

\* Action 25: Instant manual skipEpisode(1) -> seekToNextMediaItem() on queued N+1
ManualSeekToQueuedNext ==
    /\ lifecycle = "RESUMED"
    /\ screen = "player"
    /\ playerAllocated = TRUE
    /\ playbackState \in {"PLAYING", "PAUSED"}
    /\ ~switchingSeason
    /\ ~episodePanelOpen
    /\ queuedNext = TRUE
    /\ queuedNext' = FALSE
    /\ ownedVideoCount' = 2
    /\ pendingSeekTimer' = FALSE
    /\ UNCHANGED <<screen, lifecycle, playerAllocated, playbackState, activeSeries,
                   pendingDetail, switchingSeason, hudVisible, keepScreenOn,
                   episodePanelOpen, seasonPickerFromPanel, untrackedModalOpen,
                   trackedModalOpen, deferredVideoOpen, leakedDeferredVideo,
                   userDismissedHud, lastIntendedSeries,
                   sleepStopAfterCurrent, autoNextEnabled, leakedOwnedVideo>>

Next ==
    \/ \E s \in {"S1", "S2"} : OpenDetail(s)
    \/ DetailLoaded
    \/ StartPlayback
    \/ PlayerStreamReady
    \/ StreamFinishesWhilePaused
    \/ SecondWorkFailsWhilePaused
    \/ PlayerFails
    \/ UserDebouncedSeek
    \/ SeekTimerFires
    \/ OpenModalInPlayer
    \/ OpenEpisodePanel
    \/ ClickSwitchSeasonFromEpisodePanel
    \/ BeginSwitchSeasonInPlayer
    \/ TogglePlayDuringSeasonSwitch
    \/ SeasonSwitchDetailFails
    \/ SeasonSwitchDetailSucceeds
    \/ OnPause
    \/ OnResumeFromPaused
    \/ OnStop
    \/ OnResumeFromStopped
    \/ GoBack
    \/ QueueNextInPlaylist
    \/ PolicyChangedTrimPlaylist
    \/ GaplessAutoTransition
    \/ ManualSeekToQueuedNext

Spec == Init /\ [][Next]_vars

\* =========================================================================
\* SAFETY INVARIANTS (Exhaustively checked by TLC across all reachable states)
\* =========================================================================

\* INV-1: ExoPlayer, PreloadManager, Danmaku & MediaSession never leak onto Detail/Catalog screens
NoPlayerLeakOutsidePlayerScreen ==
    (screen # "player") => (~playerAllocated /\ ~switchingSeason)

\* INV-2: Stopping/destroying Activity leaves zero leaked Dialog windows or live player resources
NoWindowOrPlayerLeakWhenStopped ==
    (lifecycle \in {"STOPPED", "DESTROYED"}) =>
        (~playerAllocated /\ ~episodePanelOpen /\ ~untrackedModalOpen /\ ~trackedModalOpen)

\* INV-3: Opening SeasonPicker from EpisodePanel never resumes old-season video behind the modal,
\*        nor resumes old-season playback while switchSeasonInPlayer is loading a new season
NoSpuriousPlaybackDuringModalOrSwitch ==
    /\ (seasonPickerFromPanel => playbackState # "PLAYING")
    /\ (switchingSeason => playbackState # "PLAYING")

\* INV-4: Resumed paused player never presents a blank black/frozen frame unless user explicitly dismissed HUD
NoInvisiblePausedPlayer ==
    (lifecycle = "RESUMED" /\ screen = "player" /\ playbackState = "PAUSED" /\ ~episodePanelOpen /\ ~userDismissedHud) => hudVisible

\* INV-5: Screen wake-lock (FLAG_KEEP_SCREEN_ON) is never leaked when paused, errored, or backgrounded
NoWakeLockLeak ==
    (lifecycle # "RESUMED" \/ playbackState \in {"NONE", "PAUSED", "ERROR"}) => ~keepScreenOn

\* INV-6: 160ms debounced seekRunnable cannot fire after pause, error, panel open, or season switch
NoStaleDebouncedSeek ==
    (lifecycle # "RESUMED" \/ playbackState \in {"NONE", "ERROR"} \/ switchingSeason \/ episodePanelOpen) => ~pendingSeekTimer

\* INV-7: Cross-season switch intent is never silently reverted to S1 across onStop -> onResume
SeasonSwitchIntentPreserved ==
    (lifecycle = "RESUMED" /\ screen = "player" /\ lastIntendedSeries = "S2" /\ ~switchingSeason) => (activeSeries = "S2")

\* INV-8: Overwriting deferredWork while paused never leaks an unclosed RemoteVideo transport
NoDeferredVideoLeak ==
    ~leakedDeferredVideo

\* INV-9: ExoPlayer never holds a queued next item when autoNext is off or sleepTimer stops after current episode
NoAutoAdvancePastSleepOrAutoNextOff ==
    queuedNext => (playerAllocated /\ autoNextEnabled /\ ~sleepStopAfterCurrent)

\* INV-10: Releasing the player leaves zero owned RemoteVideo handles and never leaks an owned video
NoOwnedVideoLeakOnRelease ==
    /\ (~playerAllocated => (ownedVideoCount = 0 /\ ~queuedNext))
    /\ (ownedVideoCount <= 3)
    /\ ~leakedOwnedVideo

AllSafetyInvariants ==
    /\ TypeOK
    /\ NoPlayerLeakOutsidePlayerScreen
    /\ NoWindowOrPlayerLeakWhenStopped
    /\ NoSpuriousPlaybackDuringModalOrSwitch
    /\ NoInvisiblePausedPlayer
    /\ NoWakeLockLeak
    /\ NoStaleDebouncedSeek
    /\ SeasonSwitchIntentPreserved
    /\ NoDeferredVideoLeak
    /\ NoAutoAdvancePastSleepOrAutoNextOff
    /\ NoOwnedVideoLeakOnRelease

=============================================================================
