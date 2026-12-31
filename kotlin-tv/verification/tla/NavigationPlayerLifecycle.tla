-------------------- MODULE NavigationPlayerLifecycle --------------------
(*
 * TLA+ Formal Specification of MainActivity + EpisodePanel + Modal + ExoPlayer
 * Implicit State Machine (SM-1 & SM-2), extended with Media3 1.11.2 live
 * playlist promotion, FIFO playbackLooper parking barrier, onPlayerError
 * mismatch promotion, background onConfigurationChanged guard, EpisodePanel
 * media-key isolation, speedDialog mutual dismissal, and owned RemoteVideo
 * retirement invariants (INV-1..INV-14).
 *)
EXTENDS Naturals

CONSTANT Patched

SeriesSet == {"None", "S1", "S2"}
Screens == {"catalog", "detail", "player"}
Lifecycles == {"RESUMED", "PAUSED", "STOPPED", "DESTROYED"}
PlayerStates == {"NONE", "LOADING", "PLAYING", "PAUSED", "ERROR", "IDLE_ERROR"}
Items == {"N", "N1"}
ParkedStates == {"NONE", "REMOVING", "PARKED", "REATTACHED"}
EnhanceModes == {"OFF", "ON"}

VARIABLES
    screen,                 \* "catalog" | "detail" | "player"
    lifecycle,              \* "RESUMED" | "PAUSED" | "STOPPED" | "DESTROYED"
    playerAllocated,        \* TRUE iff ExoPlayer/PreloadManager/MediaSession/Danmaku active
    playbackState,          \* "NONE" | "LOADING" | "PLAYING" | "PAUSED" | "ERROR" | "IDLE_ERROR"
    activeSeries,           \* Currently loaded Detail series ("None" | "S1" | "S2")
    pendingDetail,          \* Series currently fetching Detail ("None" | "S1" | "S2")
    switchingSeason,        \* TRUE while switchSeasonInPlayer async detail work is in flight
    hudVisible,             \* TRUE iff playback HUD/panel is visible to user
    keepScreenOn,           \* TRUE iff FLAG_KEEP_SCREEN_ON is held
    episodePanelOpen,       \* TRUE iff EpisodePanel side dialog is showing
    seasonPickerFromPanel,  \* TRUE iff SeasonPicker was opened from EpisodePanel
    untrackedModalOpen,     \* TRUE iff untracked AlertDialog (SeasonPicker/QualityPicker) open
    trackedModalOpen,       \* TRUE iff tracked activeModal dialog open
    speedDialogOpen,        \* TRUE iff speedDialog AlertDialog open
    pendingSeekTimer,       \* TRUE iff 160ms seekRunnable is queued on main Handler
    deferredVideoOpen,      \* TRUE iff deferredWork holds an unclosed RemoteVideo
    leakedDeferredVideo,    \* TRUE iff deferredWork was overwritten without calling discard()
    userDismissedHud,       \* TRUE iff user explicitly pressed Back to hide HUD while paused
    lastIntendedSeries,     \* Most recent series user requested to watch
    queuedNext,             \* TRUE iff N+1 (or next-season Ep 1) is queued in ExoPlayer's live playlist
    sleepStopAfterCurrent,  \* TRUE iff sleepTimer.stopsAfterCurrentEpisode() is TRUE
    autoNextEnabled,        \* TRUE iff library.autoNext is TRUE
    ownedVideoCount,        \* Count of live RemoteVideo handles owned by ExoPlayer playlist (0..3)
    leakedOwnedVideo,       \* TRUE iff player release/trim dropped an owned RemoteVideo without closing it
    activeItem,             \* MainActivity activeEntry item ("N" | "N1")
    playerCurrentItem,      \* ExoPlayer currentMediaItem ("N" | "N1")
    parkedRemoteState,      \* Parked RemoteVideo barrier state ("NONE"|"REMOVING"|"PARKED"|"REATTACHED")
    playbackLooperRemoving, \* TRUE while ExoPlayer playbackLooper is still executing removeMediaItems
    enhanceMode,            \* Active GPU secondary clarity mode ("OFF" | "ON")
    videoSinkActive,        \* TRUE iff Media3 VideoSink EGL copy pipeline was activated on current ExoPlayer
    enhanceFailed           \* TRUE iff VideoFrameProcessingException (7000/7001) occurred in current session

vars == <<
    screen, lifecycle, playerAllocated, playbackState, activeSeries,
    pendingDetail, switchingSeason, hudVisible, keepScreenOn,
    episodePanelOpen, seasonPickerFromPanel, untrackedModalOpen,
    trackedModalOpen, speedDialogOpen, pendingSeekTimer, deferredVideoOpen,
    leakedDeferredVideo, userDismissedHud, lastIntendedSeries,
    queuedNext, sleepStopAfterCurrent, autoNextEnabled,
    ownedVideoCount, leakedOwnedVideo,
    activeItem, playerCurrentItem, parkedRemoteState, playbackLooperRemoving,
    enhanceMode, videoSinkActive, enhanceFailed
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
    /\ speedDialogOpen \in BOOLEAN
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
    /\ activeItem \in Items
    /\ playerCurrentItem \in Items
    /\ parkedRemoteState \in ParkedStates
    /\ playbackLooperRemoving \in BOOLEAN
    /\ enhanceMode \in EnhanceModes
    /\ videoSinkActive \in BOOLEAN
    /\ enhanceFailed \in BOOLEAN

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
    /\ speedDialogOpen = FALSE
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
    /\ activeItem = "N"
    /\ playerCurrentItem = "N"
    /\ parkedRemoteState = "NONE"
    /\ playbackLooperRemoving = FALSE
    /\ enhanceMode = "OFF"
    /\ videoSinkActive = FALSE
    /\ enhanceFailed = FALSE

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
    /\ activeItem' = "N"
    /\ playerCurrentItem' = "N"
    /\ parkedRemoteState' = "NONE"
    /\ playbackLooperRemoving' = FALSE
    /\ videoSinkActive' = FALSE
    /\ enhanceFailed' = FALSE
    /\ IF Patched THEN
           /\ untrackedModalOpen' = FALSE
           /\ trackedModalOpen' = FALSE
           /\ speedDialogOpen' = FALSE
           /\ UNCHANGED leakedOwnedVideo
       ELSE
           /\ UNCHANGED <<untrackedModalOpen, trackedModalOpen, speedDialogOpen>>
           /\ leakedOwnedVideo' = IF ownedVideoCount > 1 THEN TRUE ELSE leakedOwnedVideo
    /\ UNCHANGED <<autoNextEnabled, enhanceMode>>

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
           /\ speedDialogOpen' = FALSE
           /\ pendingSeekTimer' = FALSE
           /\ queuedNext' = FALSE
           /\ sleepStopAfterCurrent' = FALSE
           /\ ownedVideoCount' = 0
           /\ activeItem' = "N"
           /\ playerCurrentItem' = "N"
           /\ parkedRemoteState' = "NONE"
           /\ playbackLooperRemoving' = FALSE
           /\ videoSinkActive' = FALSE
           /\ enhanceFailed' = FALSE
       ELSE
           UNCHANGED <<playerAllocated, playbackState, switchingSeason, hudVisible,
                       keepScreenOn, episodePanelOpen, seasonPickerFromPanel,
                       untrackedModalOpen, trackedModalOpen, speedDialogOpen, pendingSeekTimer,
                       queuedNext, sleepStopAfterCurrent, ownedVideoCount,
                       activeItem, playerCurrentItem, parkedRemoteState, playbackLooperRemoving,
                       videoSinkActive, enhanceFailed>>
    /\ deferredVideoOpen' = FALSE
    /\ userDismissedHud' = FALSE
    /\ UNCHANGED <<lifecycle, leakedDeferredVideo, autoNextEnabled, leakedOwnedVideo, enhanceMode>>

\* Action 2: Async Detail load succeeds -> enters Detail or Auto-Plays
DetailLoaded ==
    /\ lifecycle = "RESUMED"
    /\ screen = "detail"
    /\ pendingDetail # "None"
    /\ activeSeries' = pendingDetail
    /\ pendingDetail' = "None"
    /\ UNCHANGED <<screen, lifecycle, playerAllocated, playbackState, switchingSeason,
                   hudVisible, keepScreenOn, episodePanelOpen, seasonPickerFromPanel,
                   untrackedModalOpen, trackedModalOpen, speedDialogOpen, pendingSeekTimer,
                   deferredVideoOpen, leakedDeferredVideo, userDismissedHud, lastIntendedSeries,
                   queuedNext, sleepStopAfterCurrent, autoNextEnabled, ownedVideoCount, leakedOwnedVideo,
                   activeItem, playerCurrentItem, parkedRemoteState, playbackLooperRemoving, enhanceMode, videoSinkActive, enhanceFailed>>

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
    /\ speedDialogOpen' = FALSE
    /\ pendingSeekTimer' = FALSE
    /\ deferredVideoOpen' = FALSE
    /\ lastIntendedSeries' = activeSeries
    /\ queuedNext' = FALSE
    /\ ownedVideoCount' = 1
    /\ activeItem' = "N"
    /\ playerCurrentItem' = "N"
    /\ parkedRemoteState' = "NONE"
    /\ playbackLooperRemoving' = FALSE
    /\ videoSinkActive' = IF Patched THEN (enhanceMode = "ON") ELSE TRUE
    /\ enhanceFailed' = FALSE
    /\ UNCHANGED <<lifecycle, activeSeries, pendingDetail, leakedDeferredVideo,
                   sleepStopAfterCurrent, autoNextEnabled, leakedOwnedVideo, enhanceMode>>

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
                   untrackedModalOpen, trackedModalOpen, speedDialogOpen, pendingSeekTimer,
                   deferredVideoOpen, leakedDeferredVideo, lastIntendedSeries,
                   queuedNext, sleepStopAfterCurrent, autoNextEnabled, ownedVideoCount, leakedOwnedVideo,
                   activeItem, playerCurrentItem, parkedRemoteState, playbackLooperRemoving, enhanceMode, videoSinkActive, enhanceFailed>>

\* Action 5: Stream prepare finishes while Activity is PAUSED (not yet STOPPED) -> deferredWork
StreamFinishesWhilePaused ==
    /\ lifecycle = "PAUSED"
    /\ screen = "player"
    /\ playbackState = "LOADING"
    /\ deferredVideoOpen' = TRUE
    /\ UNCHANGED <<screen, lifecycle, playerAllocated, playbackState, activeSeries,
                   pendingDetail, switchingSeason, hudVisible, keepScreenOn,
                   episodePanelOpen, seasonPickerFromPanel, untrackedModalOpen,
                   trackedModalOpen, speedDialogOpen, pendingSeekTimer, leakedDeferredVideo,
                   userDismissedHud, lastIntendedSeries,
                   queuedNext, sleepStopAfterCurrent, autoNextEnabled, ownedVideoCount, leakedOwnedVideo,
                   activeItem, playerCurrentItem, parkedRemoteState, playbackLooperRemoving, enhanceMode, videoSinkActive, enhanceFailed>>

\* Action 6: Another work failure overwrites deferredWork while PAUSED
SecondWorkFailsWhilePaused ==
    /\ lifecycle = "PAUSED"
    /\ deferredVideoOpen = TRUE
    /\ deferredVideoOpen' = FALSE
    /\ leakedDeferredVideo' = IF Patched THEN leakedDeferredVideo ELSE TRUE
    /\ UNCHANGED <<screen, lifecycle, playerAllocated, playbackState, activeSeries,
                   pendingDetail, switchingSeason, hudVisible, keepScreenOn,
                   episodePanelOpen, seasonPickerFromPanel, untrackedModalOpen,
                   trackedModalOpen, speedDialogOpen, pendingSeekTimer, userDismissedHud, lastIntendedSeries,
                   queuedNext, sleepStopAfterCurrent, autoNextEnabled, ownedVideoCount, leakedOwnedVideo,
                   activeItem, playerCurrentItem, parkedRemoteState, playbackLooperRemoving, enhanceMode, videoSinkActive, enhanceFailed>>

\* Action 7: Player runtime error on active item (playerFailure)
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
    /\ parkedRemoteState' = IF Patched THEN "NONE" ELSE parkedRemoteState
    /\ UNCHANGED <<screen, lifecycle, playerAllocated, activeSeries, pendingDetail,
                   switchingSeason, episodePanelOpen, seasonPickerFromPanel,
                   untrackedModalOpen, trackedModalOpen, speedDialogOpen, deferredVideoOpen,
                   leakedDeferredVideo, lastIntendedSeries,
                   sleepStopAfterCurrent, autoNextEnabled, leakedOwnedVideo,
                   activeItem, playerCurrentItem, playbackLooperRemoving, enhanceMode, videoSinkActive, enhanceFailed>>

\* Action 7b (BUG-D1): ExoPlayer advances currentMediaItem to N1 then throws fatal error -> STATE_IDLE
OnPlayerErrorAfterTransitionMismatch ==
    /\ lifecycle = "RESUMED"
    /\ screen = "player"
    /\ playerAllocated = TRUE
    /\ playbackState = "PLAYING"
    /\ ~switchingSeason
    /\ queuedNext = TRUE
    /\ activeItem = "N"
    /\ playerCurrentItem' = "N1"
    /\ IF Patched THEN
           \* Patched BUG-D1: promotes failedEntry (N1) and enters playerFailure(error) cleanly
           /\ activeItem' = "N1"
           /\ playbackState' = "ERROR"
           /\ hudVisible' = TRUE
           /\ userDismissedHud' = FALSE
           /\ keepScreenOn' = FALSE
           /\ pendingSeekTimer' = FALSE
           /\ queuedNext' = FALSE
           /\ ownedVideoCount' = 1
           /\ parkedRemoteState' = "NONE"
       ELSE
           \* Unpatched BUG-D1: currentMediaItem (N1) != activeEntry (N) -> error silently swallowed into IDLE_ERROR!
           /\ playbackState' = "IDLE_ERROR"
           /\ UNCHANGED <<activeItem, hudVisible, userDismissedHud, keepScreenOn,
                          pendingSeekTimer, queuedNext, ownedVideoCount, parkedRemoteState>>
    /\ UNCHANGED <<screen, lifecycle, playerAllocated, activeSeries, pendingDetail,
                   switchingSeason, episodePanelOpen, seasonPickerFromPanel,
                   untrackedModalOpen, trackedModalOpen, speedDialogOpen, deferredVideoOpen,
                   leakedDeferredVideo, lastIntendedSeries,
                   sleepStopAfterCurrent, autoNextEnabled, leakedOwnedVideo,
                   playbackLooperRemoving, enhanceMode, videoSinkActive, enhanceFailed>>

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
                   seasonPickerFromPanel, untrackedModalOpen, trackedModalOpen, speedDialogOpen,
                   deferredVideoOpen, leakedDeferredVideo, lastIntendedSeries,
                   queuedNext, sleepStopAfterCurrent, autoNextEnabled, ownedVideoCount, leakedOwnedVideo,
                   activeItem, playerCurrentItem, parkedRemoteState, playbackLooperRemoving, enhanceMode, videoSinkActive, enhanceFailed>>

\* Action 9: 160ms seekRunnable fires
SeekTimerFires ==
    /\ pendingSeekTimer = TRUE
    /\ pendingSeekTimer' = FALSE
    /\ UNCHANGED <<screen, lifecycle, playerAllocated, playbackState, activeSeries,
                   pendingDetail, switchingSeason, hudVisible, keepScreenOn,
                   episodePanelOpen, seasonPickerFromPanel, untrackedModalOpen,
                   trackedModalOpen, speedDialogOpen, deferredVideoOpen, leakedDeferredVideo,
                   userDismissedHud, lastIntendedSeries,
                   queuedNext, sleepStopAfterCurrent, autoNextEnabled, ownedVideoCount, leakedOwnedVideo,
                   activeItem, playerCurrentItem, parkedRemoteState, playbackLooperRemoving, enhanceMode, videoSinkActive, enhanceFailed>>

\* Action 10: User opens QualityPicker / SeasonPicker modal in Player (mutually dismisses speedDialog when Patched)
OpenModalInPlayer ==
    /\ lifecycle = "RESUMED"
    /\ screen = "player"
    /\ playbackState \in {"PLAYING", "PAUSED"}
    /\ ~switchingSeason
    /\ ~episodePanelOpen
    /\ IF Patched THEN
           /\ trackedModalOpen' = TRUE
           /\ untrackedModalOpen' = FALSE
           /\ speedDialogOpen' = FALSE
       ELSE
           /\ untrackedModalOpen' = TRUE
           /\ UNCHANGED <<trackedModalOpen, speedDialogOpen>>
    /\ UNCHANGED <<screen, lifecycle, playerAllocated, playbackState, activeSeries,
                   pendingDetail, switchingSeason, hudVisible, keepScreenOn,
                   episodePanelOpen, seasonPickerFromPanel, pendingSeekTimer,
                   deferredVideoOpen, leakedDeferredVideo, userDismissedHud, lastIntendedSeries,
                   queuedNext, sleepStopAfterCurrent, autoNextEnabled, ownedVideoCount, leakedOwnedVideo,
                   activeItem, playerCurrentItem, parkedRemoteState, playbackLooperRemoving, enhanceMode, videoSinkActive, enhanceFailed>>

\* Action 10b (BUG-D5): User opens SpeedPicker modal in Player (mutually dismisses activeModal when Patched)
OpenSpeedDialog ==
    /\ lifecycle = "RESUMED"
    /\ screen = "player"
    /\ playbackState \in {"PLAYING", "PAUSED"}
    /\ ~switchingSeason
    /\ ~episodePanelOpen
    /\ ~speedDialogOpen
    /\ speedDialogOpen' = TRUE
    /\ trackedModalOpen' = IF Patched THEN FALSE ELSE trackedModalOpen
    /\ UNCHANGED <<screen, lifecycle, playerAllocated, playbackState, activeSeries,
                   pendingDetail, switchingSeason, hudVisible, keepScreenOn,
                   episodePanelOpen, seasonPickerFromPanel, untrackedModalOpen,
                   pendingSeekTimer, deferredVideoOpen, leakedDeferredVideo,
                   userDismissedHud, lastIntendedSeries,
                   queuedNext, sleepStopAfterCurrent, autoNextEnabled, ownedVideoCount, leakedOwnedVideo,
                   activeItem, playerCurrentItem, parkedRemoteState, playbackLooperRemoving, enhanceMode, videoSinkActive, enhanceFailed>>

\* Action 10c (BUG-D5): SpeedDialog dismisses (or async OnDismissListener fires after onStop)
SpeedDialogDismiss ==
    /\ speedDialogOpen = TRUE
    /\ speedDialogOpen' = FALSE
    /\ hudVisible' = IF ~Patched /\ lifecycle # "RESUMED" THEN TRUE ELSE hudVisible
    /\ UNCHANGED <<screen, lifecycle, playerAllocated, playbackState, activeSeries,
                   pendingDetail, switchingSeason, keepScreenOn,
                   episodePanelOpen, seasonPickerFromPanel, untrackedModalOpen, trackedModalOpen,
                   pendingSeekTimer, deferredVideoOpen, leakedDeferredVideo,
                   userDismissedHud, lastIntendedSeries,
                   queuedNext, sleepStopAfterCurrent, autoNextEnabled, ownedVideoCount, leakedOwnedVideo,
                   activeItem, playerCurrentItem, parkedRemoteState, playbackLooperRemoving, enhanceMode, videoSinkActive, enhanceFailed>>

\* Action 11: User opens EpisodePanel (D-pad Down during playback)
OpenEpisodePanel ==
    /\ lifecycle = "RESUMED"
    /\ screen = "player"
    /\ playbackState = "PLAYING"
    /\ ~switchingSeason
    /\ ~episodePanelOpen
    /\ ~speedDialogOpen
    /\ episodePanelOpen' = TRUE
    /\ playbackState' = "PAUSED"
    /\ keepScreenOn' = IF Patched THEN FALSE ELSE keepScreenOn
    /\ pendingSeekTimer' = IF Patched THEN FALSE ELSE pendingSeekTimer
    /\ UNCHANGED <<screen, lifecycle, playerAllocated, activeSeries, pendingDetail,
                   switchingSeason, hudVisible, seasonPickerFromPanel,
                   untrackedModalOpen, trackedModalOpen, speedDialogOpen, deferredVideoOpen,
                   leakedDeferredVideo, userDismissedHud, lastIntendedSeries,
                   queuedNext, sleepStopAfterCurrent, autoNextEnabled, ownedVideoCount, leakedOwnedVideo,
                   activeItem, playerCurrentItem, parkedRemoteState, playbackLooperRemoving, enhanceMode, videoSinkActive, enhanceFailed>>

\* Action 11b (BUG-D3): Hardware media key / TvMediaSession skip arrives while EpisodePanel is open
MediaSessionSkipWhileEpisodePanelOpen ==
    /\ lifecycle = "RESUMED"
    /\ screen = "player"
    /\ episodePanelOpen = TRUE
    /\ queuedNext = TRUE
    /\ IF Patched THEN
           \* Patched BUG-D3: skipEpisode/seek/TvMediaSession guarded by episodePanel == null
           UNCHANGED vars
       ELSE
           \* Unpatched BUG-D3: seekToNextMediaItem + p.play() bypassed EpisodePanel pause!
           /\ activeItem' = "N1"
           /\ playerCurrentItem' = "N1"
           /\ playbackState' = "PLAYING"
           /\ keepScreenOn' = TRUE
           /\ queuedNext' = FALSE
           /\ UNCHANGED <<screen, lifecycle, playerAllocated, activeSeries, pendingDetail,
                          switchingSeason, hudVisible, episodePanelOpen, seasonPickerFromPanel,
                          untrackedModalOpen, trackedModalOpen, speedDialogOpen, pendingSeekTimer,
                          deferredVideoOpen, leakedDeferredVideo, userDismissedHud, lastIntendedSeries,
                          sleepStopAfterCurrent, autoNextEnabled, ownedVideoCount, leakedOwnedVideo,
                          parkedRemoteState, playbackLooperRemoving, enhanceMode, videoSinkActive, enhanceFailed>>

\* Action 12: User clicks "换季" inside EpisodePanel
ClickSwitchSeasonFromEpisodePanel ==
    /\ lifecycle = "RESUMED"
    /\ screen = "player"
    /\ episodePanelOpen = TRUE
    /\ episodePanelOpen' = FALSE
    /\ seasonPickerFromPanel' = TRUE
    /\ IF Patched THEN
           /\ playbackState' = "PAUSED"
           /\ hudVisible' = TRUE
           /\ userDismissedHud' = FALSE
           /\ trackedModalOpen' = TRUE
           /\ untrackedModalOpen' = FALSE
           /\ speedDialogOpen' = FALSE
       ELSE
           /\ playbackState' = "PLAYING"
           /\ UNCHANGED <<hudVisible, userDismissedHud, trackedModalOpen, speedDialogOpen>>
           /\ untrackedModalOpen' = TRUE
    /\ UNCHANGED <<screen, lifecycle, playerAllocated, activeSeries, pendingDetail,
                   switchingSeason, keepScreenOn, pendingSeekTimer,
                   deferredVideoOpen, leakedDeferredVideo, lastIntendedSeries,
                   queuedNext, sleepStopAfterCurrent, autoNextEnabled, ownedVideoCount, leakedOwnedVideo,
                   activeItem, playerCurrentItem, parkedRemoteState, playbackLooperRemoving, enhanceMode, videoSinkActive, enhanceFailed>>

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
           /\ screen' = "detail"
           /\ activeSeries' = "None"
           /\ pendingDetail' = "S2"
           /\ IF Patched THEN
                  ReleasePlayerClean
              ELSE
                  UNCHANGED <<playerAllocated, playbackState, switchingSeason, hudVisible,
                              userDismissedHud, keepScreenOn, episodePanelOpen, seasonPickerFromPanel,
                              untrackedModalOpen, trackedModalOpen, speedDialogOpen, pendingSeekTimer,
                              queuedNext, sleepStopAfterCurrent, autoNextEnabled, ownedVideoCount, leakedOwnedVideo,
                              activeItem, playerCurrentItem, parkedRemoteState, playbackLooperRemoving, enhanceMode, videoSinkActive, enhanceFailed>>
       ELSE
           /\ pendingDetail' = "S2"
           /\ switchingSeason' = TRUE
           /\ playbackState' = "PAUSED"
           /\ hudVisible' = TRUE
           /\ userDismissedHud' = FALSE
           /\ keepScreenOn' = IF Patched THEN FALSE ELSE keepScreenOn
           /\ pendingSeekTimer' = IF Patched THEN FALSE ELSE pendingSeekTimer
           /\ trackedModalOpen' = FALSE
           /\ speedDialogOpen' = IF Patched THEN FALSE ELSE speedDialogOpen
           /\ untrackedModalOpen' = IF Patched THEN FALSE ELSE untrackedModalOpen
           /\ queuedNext' = IF Patched THEN FALSE ELSE queuedNext
           /\ ownedVideoCount' = IF Patched /\ queuedNext /\ ownedVideoCount > 1 THEN ownedVideoCount - 1 ELSE ownedVideoCount
           /\ parkedRemoteState' = IF Patched THEN "NONE" ELSE parkedRemoteState
           /\ UNCHANGED <<screen, playerAllocated, activeSeries, sleepStopAfterCurrent, autoNextEnabled, leakedOwnedVideo,
                          activeItem, playerCurrentItem, playbackLooperRemoving, enhanceMode, videoSinkActive, enhanceFailed>>
    /\ UNCHANGED <<lifecycle, deferredVideoOpen, leakedDeferredVideo>>

\* Action 14: User presses D-pad Center (togglePlayback) while switchSeasonInPlayer is loading
TogglePlayDuringSeasonSwitch ==
    /\ lifecycle = "RESUMED"
    /\ screen = "player"
    /\ switchingSeason = TRUE
    /\ IF Patched THEN
           UNCHANGED vars
       ELSE
           /\ playbackState' = "PLAYING"
           /\ keepScreenOn' = TRUE
           /\ UNCHANGED <<screen, lifecycle, playerAllocated, activeSeries, pendingDetail,
                          switchingSeason, hudVisible, episodePanelOpen, seasonPickerFromPanel,
                          untrackedModalOpen, trackedModalOpen, speedDialogOpen, pendingSeekTimer,
                          deferredVideoOpen, leakedDeferredVideo, userDismissedHud, lastIntendedSeries,
                          queuedNext, sleepStopAfterCurrent, autoNextEnabled, ownedVideoCount, leakedOwnedVideo,
                          activeItem, playerCurrentItem, parkedRemoteState, playbackLooperRemoving, enhanceMode, videoSinkActive, enhanceFailed>>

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
           /\ switchingSeason' = FALSE
           /\ UNCHANGED <<playerAllocated, playbackState, hudVisible, userDismissedHud,
                          keepScreenOn, episodePanelOpen, seasonPickerFromPanel,
                          untrackedModalOpen, trackedModalOpen, speedDialogOpen, pendingSeekTimer,
                          queuedNext, sleepStopAfterCurrent, autoNextEnabled, ownedVideoCount, leakedOwnedVideo,
                          activeItem, playerCurrentItem, parkedRemoteState, playbackLooperRemoving, enhanceMode, videoSinkActive, enhanceFailed>>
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
    /\ activeItem' = "N"
    /\ playerCurrentItem' = "N"
    /\ parkedRemoteState' = "NONE"
    /\ playbackLooperRemoving' = FALSE
    /\ UNCHANGED <<screen, lifecycle, playerAllocated, episodePanelOpen,
                   seasonPickerFromPanel, untrackedModalOpen, trackedModalOpen, speedDialogOpen,
                   pendingSeekTimer, deferredVideoOpen, leakedDeferredVideo, lastIntendedSeries,
                   sleepStopAfterCurrent, autoNextEnabled, leakedOwnedVideo,
                   enhanceMode, videoSinkActive, enhanceFailed>>

\* Action 17: Lifecycle onPause()
OnPause ==
    /\ lifecycle = "RESUMED"
    /\ lifecycle' = "PAUSED"
    /\ seasonPickerFromPanel' = FALSE
    /\ userDismissedHud' = FALSE
    /\ sleepStopAfterCurrent' = FALSE
    /\ IF screen = "player" /\ playerAllocated THEN
           /\ playbackState' = IF playbackState \in {"ERROR", "IDLE_ERROR"} THEN playbackState
                               ELSE IF playbackState = "LOADING" THEN "LOADING"
                               ELSE "PAUSED"
           /\ keepScreenOn' = IF Patched THEN FALSE ELSE keepScreenOn
           /\ pendingSeekTimer' = IF Patched THEN FALSE ELSE pendingSeekTimer
           /\ queuedNext' = IF Patched THEN FALSE ELSE queuedNext
           /\ ownedVideoCount' = IF Patched /\ queuedNext /\ ownedVideoCount > 1 THEN ownedVideoCount - 1 ELSE ownedVideoCount
           /\ parkedRemoteState' = IF Patched THEN "NONE" ELSE parkedRemoteState
       ELSE
           UNCHANGED <<playbackState, keepScreenOn, pendingSeekTimer, queuedNext, ownedVideoCount, parkedRemoteState>>
    /\ UNCHANGED <<screen, playerAllocated, activeSeries, pendingDetail, switchingSeason,
                   hudVisible, episodePanelOpen, untrackedModalOpen, trackedModalOpen, speedDialogOpen,
                   deferredVideoOpen, leakedDeferredVideo, lastIntendedSeries,
                   autoNextEnabled, leakedOwnedVideo, activeItem, playerCurrentItem, playbackLooperRemoving, enhanceMode, videoSinkActive, enhanceFailed>>

\* Action 18: Lifecycle onResume() directly from PAUSED (no onStop occurred)
OnResumeFromPaused ==
    /\ lifecycle = "PAUSED"
    /\ lifecycle' = "RESUMED"
    /\ deferredVideoOpen' = FALSE
    /\ userDismissedHud' = FALSE
    /\ IF screen = "player" /\ playerAllocated THEN
           /\ playbackState' = IF playbackState \in {"ERROR", "IDLE_ERROR"} THEN playbackState ELSE "PAUSED"
           /\ hudVisible' = IF Patched THEN TRUE ELSE hudVisible
           /\ keepScreenOn' = IF Patched THEN FALSE ELSE keepScreenOn
       ELSE
           UNCHANGED <<playbackState, hudVisible, keepScreenOn>>
    /\ UNCHANGED <<screen, playerAllocated, activeSeries, pendingDetail, switchingSeason,
                   episodePanelOpen, seasonPickerFromPanel, untrackedModalOpen,
                   trackedModalOpen, speedDialogOpen, pendingSeekTimer, leakedDeferredVideo, lastIntendedSeries,
                   queuedNext, sleepStopAfterCurrent, autoNextEnabled, ownedVideoCount, leakedOwnedVideo,
                   activeItem, playerCurrentItem, parkedRemoteState, playbackLooperRemoving, enhanceMode, videoSinkActive, enhanceFailed>>

\* Action 19: Lifecycle onStop() from PAUSED
OnStop ==
    /\ lifecycle = "PAUSED"
    /\ lifecycle' = "STOPPED"
    /\ deferredVideoOpen' = FALSE
    /\ IF Patched /\ switchingSeason /\ pendingDetail # "None" THEN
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
                  /\ speedDialogOpen' = FALSE
              ELSE
                  UNCHANGED <<untrackedModalOpen, trackedModalOpen, speedDialogOpen>>
           /\ UNCHANGED <<playerAllocated, playbackState, switchingSeason, hudVisible,
                          keepScreenOn, episodePanelOpen, seasonPickerFromPanel, pendingSeekTimer,
                          queuedNext, sleepStopAfterCurrent, autoNextEnabled, ownedVideoCount, leakedOwnedVideo,
                          activeItem, playerCurrentItem, parkedRemoteState, playbackLooperRemoving, enhanceMode, videoSinkActive, enhanceFailed>>
    /\ UNCHANGED <<leakedDeferredVideo, lastIntendedSeries>>

\* Action 19b (BUG-D2): Configuration change arrives while Activity is STOPPED (e.g. HDMI/UI-mode change)
OnConfigurationChangedWhileStopped ==
    /\ lifecycle = "STOPPED"
    /\ screen = "player"
    /\ ~playerAllocated
    /\ IF Patched THEN
           \* Patched BUG-D2: if (!foreground) { restoreStoppedPage = true; return }
           UNCHANGED vars
       ELSE
           \* Unpatched BUG-D2: rebuilt player via playEpisode() while Activity was STOPPED!
           /\ playerAllocated' = TRUE
           /\ playbackState' = "LOADING"
           /\ ownedVideoCount' = 1
           /\ UNCHANGED <<screen, lifecycle, activeSeries, pendingDetail, switchingSeason,
                          hudVisible, keepScreenOn, episodePanelOpen, seasonPickerFromPanel,
                          untrackedModalOpen, trackedModalOpen, speedDialogOpen, pendingSeekTimer,
                          deferredVideoOpen, leakedDeferredVideo, userDismissedHud, lastIntendedSeries,
                          queuedNext, sleepStopAfterCurrent, autoNextEnabled, leakedOwnedVideo,
                          activeItem, playerCurrentItem, parkedRemoteState, playbackLooperRemoving, enhanceMode, videoSinkActive, enhanceFailed>>

\* Action 20: Lifecycle onResume() from STOPPED (restoreStoppedPage == true)
OnResumeFromStopped ==
    /\ lifecycle = "STOPPED"
    /\ lifecycle' = "RESUMED"
    /\ userDismissedHud' = FALSE
    /\ IF screen = "player" THEN
           /\ playerAllocated' = TRUE
           /\ playbackState' = "LOADING"
           /\ hudVisible' = IF Patched THEN TRUE ELSE FALSE
           /\ keepScreenOn' = IF Patched THEN FALSE ELSE TRUE
           /\ queuedNext' = FALSE
           /\ ownedVideoCount' = 1
           /\ activeItem' = "N"
           /\ playerCurrentItem' = "N"
           /\ parkedRemoteState' = "NONE"
           /\ playbackLooperRemoving' = FALSE
           /\ videoSinkActive' = IF Patched THEN (enhanceMode = "ON") ELSE TRUE
           /\ enhanceFailed' = FALSE
           /\ UNCHANGED <<screen, activeSeries, pendingDetail>>
       ELSE IF screen = "detail" THEN
           /\ IF activeSeries = "None" /\ pendingDetail = "None" THEN
                  screen' = "catalog"
              ELSE
                  screen' = "detail"
           /\ UNCHANGED <<playerAllocated, playbackState, activeSeries, pendingDetail, hudVisible,
                          keepScreenOn, queuedNext, ownedVideoCount,
                          activeItem, playerCurrentItem, parkedRemoteState, playbackLooperRemoving,
                          videoSinkActive, enhanceFailed>>
       ELSE
           UNCHANGED <<screen, playerAllocated, playbackState, activeSeries, pendingDetail, hudVisible,
                       keepScreenOn, queuedNext, ownedVideoCount,
                       activeItem, playerCurrentItem, parkedRemoteState, playbackLooperRemoving,
                       videoSinkActive, enhanceFailed>>
    /\ UNCHANGED <<switchingSeason, episodePanelOpen, seasonPickerFromPanel,
                   untrackedModalOpen, trackedModalOpen, speedDialogOpen, pendingSeekTimer,
                   deferredVideoOpen, leakedDeferredVideo, lastIntendedSeries,
                   sleepStopAfterCurrent, autoNextEnabled, leakedOwnedVideo, enhanceMode>>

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
                              seasonPickerFromPanel, untrackedModalOpen, trackedModalOpen, speedDialogOpen,
                              pendingSeekTimer, deferredVideoOpen, leakedDeferredVideo, lastIntendedSeries,
                              queuedNext, sleepStopAfterCurrent, autoNextEnabled, ownedVideoCount, leakedOwnedVideo,
                              activeItem, playerCurrentItem, parkedRemoteState, playbackLooperRemoving, enhanceMode, videoSinkActive, enhanceFailed>>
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
                          seasonPickerFromPanel, untrackedModalOpen, trackedModalOpen, speedDialogOpen,
                          pendingSeekTimer, deferredVideoOpen, leakedDeferredVideo,
                          queuedNext, sleepStopAfterCurrent, autoNextEnabled, ownedVideoCount, leakedOwnedVideo,
                          activeItem, playerCurrentItem, parkedRemoteState, playbackLooperRemoving, enhanceMode, videoSinkActive, enhanceFailed>>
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
    /\ parkedRemoteState = "NONE"
    /\ (Patched => (autoNextEnabled /\ ~sleepStopAfterCurrent))
    /\ queuedNext' = TRUE
    /\ ownedVideoCount' = IF ownedVideoCount < 3 THEN ownedVideoCount + 1 ELSE 3
    /\ UNCHANGED <<screen, lifecycle, playerAllocated, playbackState, activeSeries,
                   pendingDetail, switchingSeason, hudVisible, keepScreenOn,
                   episodePanelOpen, seasonPickerFromPanel, untrackedModalOpen,
                   trackedModalOpen, speedDialogOpen, pendingSeekTimer, deferredVideoOpen,
                   leakedDeferredVideo, userDismissedHud, lastIntendedSeries,
                   sleepStopAfterCurrent, autoNextEnabled, leakedOwnedVideo,
                   activeItem, playerCurrentItem, parkedRemoteState, playbackLooperRemoving, enhanceMode, videoSinkActive, enhanceFailed>>

\* Action 23: User toggles sleepTimer ("本集播完") or autoNext -> syncQueuedNextWithPolicy() + trimPlaylistRange(parkNext=true) (BUG-D4)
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
        /\ IF (~nextAuto \/ nextSleep) /\ queuedNext THEN
               IF Patched THEN
                   \* Patched BUG-D4: queues removeMediaItems and defers parking behind playbackLooper FIFO barrier!
                   /\ queuedNext' = FALSE
                   /\ ownedVideoCount' = IF ownedVideoCount > 1 THEN ownedVideoCount - 1 ELSE 1
                   /\ playbackLooperRemoving' = TRUE
                   /\ parkedRemoteState' = "REMOVING"
               ELSE
                   \* Unpatched BUG-D4: immediately called preparedNext.complete() while playbackLooper still removing!
                   /\ queuedNext' = FALSE
                   /\ ownedVideoCount' = IF ownedVideoCount > 1 THEN ownedVideoCount - 1 ELSE 1
                   /\ playbackLooperRemoving' = TRUE
                   /\ parkedRemoteState' = "PARKED"
           ELSE
               UNCHANGED <<queuedNext, ownedVideoCount, playbackLooperRemoving, parkedRemoteState>>
    /\ UNCHANGED <<screen, lifecycle, playerAllocated, playbackState, activeSeries,
                   pendingDetail, switchingSeason, hudVisible, keepScreenOn,
                   episodePanelOpen, seasonPickerFromPanel, untrackedModalOpen,
                   trackedModalOpen, speedDialogOpen, pendingSeekTimer, deferredVideoOpen,
                   leakedDeferredVideo, userDismissedHud, lastIntendedSeries, leakedOwnedVideo,
                   activeItem, playerCurrentItem, enhanceMode, videoSinkActive, enhanceFailed>>

\* Action 23b (BUG-D4): ExoPlayer playbackLooper FIFO barrier finishes removeMediaItemsInternal()
PlaybackLooperFinishesRemove ==
    /\ playbackLooperRemoving = TRUE
    /\ playbackLooperRemoving' = FALSE
    /\ parkedRemoteState' = IF parkedRemoteState = "REMOVING" THEN "PARKED" ELSE parkedRemoteState
    /\ UNCHANGED <<screen, lifecycle, playerAllocated, playbackState, activeSeries,
                   pendingDetail, switchingSeason, hudVisible, keepScreenOn,
                   episodePanelOpen, seasonPickerFromPanel, untrackedModalOpen,
                   trackedModalOpen, speedDialogOpen, pendingSeekTimer, deferredVideoOpen,
                   leakedDeferredVideo, userDismissedHud, lastIntendedSeries,
                   queuedNext, sleepStopAfterCurrent, autoNextEnabled, ownedVideoCount, leakedOwnedVideo,
                   activeItem, playerCurrentItem, enhanceMode, videoSinkActive, enhanceFailed>>

\* Action 23c (BUG-D4): Re-enabling autoNext claims parked RemoteVideo from preparedNext & re-attaches to ExoPlayer
ReenableAutoNextClaimsParked ==
    /\ lifecycle = "RESUMED"
    /\ screen = "player"
    /\ playerAllocated = TRUE
    /\ playbackState \in {"PLAYING", "PAUSED"}
    /\ ~switchingSeason
    /\ ~queuedNext
    /\ autoNextEnabled /\ ~sleepStopAfterCurrent
    /\ parkedRemoteState = "PARKED"
    /\ parkedRemoteState' = "REATTACHED"
    /\ queuedNext' = TRUE
    /\ ownedVideoCount' = IF ownedVideoCount < 3 THEN ownedVideoCount + 1 ELSE 3
    /\ UNCHANGED <<screen, lifecycle, playerAllocated, playbackState, activeSeries,
                   pendingDetail, switchingSeason, hudVisible, keepScreenOn,
                   episodePanelOpen, seasonPickerFromPanel, untrackedModalOpen,
                   trackedModalOpen, speedDialogOpen, pendingSeekTimer, deferredVideoOpen,
                   leakedDeferredVideo, userDismissedHud, lastIntendedSeries,
                   sleepStopAfterCurrent, autoNextEnabled, leakedOwnedVideo,
                   activeItem, playerCurrentItem, playbackLooperRemoving, enhanceMode, videoSinkActive, enhanceFailed>>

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
    /\ activeItem' = "N"
    /\ playerCurrentItem' = "N"
    /\ parkedRemoteState' = "NONE"
    /\ \/ /\ ownedVideoCount' = 2
          /\ UNCHANGED <<activeSeries, lastIntendedSeries>>
       \/ /\ activeSeries = "S1"
          /\ activeSeries' = "S2"
          /\ lastIntendedSeries' = "S2"
          /\ ownedVideoCount' = 1
    /\ UNCHANGED <<screen, lifecycle, playerAllocated, playbackState, pendingDetail,
                   switchingSeason, hudVisible, keepScreenOn, episodePanelOpen,
                   seasonPickerFromPanel, untrackedModalOpen, trackedModalOpen, speedDialogOpen,
                   deferredVideoOpen, leakedDeferredVideo, userDismissedHud,
                   sleepStopAfterCurrent, autoNextEnabled, leakedOwnedVideo,
                   playbackLooperRemoving, enhanceMode, videoSinkActive, enhanceFailed>>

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
    /\ activeItem' = "N"
    /\ playerCurrentItem' = "N"
    /\ parkedRemoteState' = "NONE"
    /\ UNCHANGED <<screen, lifecycle, playerAllocated, playbackState, activeSeries,
                   pendingDetail, switchingSeason, hudVisible, keepScreenOn,
                   episodePanelOpen, seasonPickerFromPanel, untrackedModalOpen,
                   trackedModalOpen, speedDialogOpen, deferredVideoOpen, leakedDeferredVideo,
                   userDismissedHud, lastIntendedSeries,
                   sleepStopAfterCurrent, autoNextEnabled, leakedOwnedVideo,
                   playbackLooperRemoving, enhanceMode, videoSinkActive, enhanceFailed>>

\* Action 26: User toggles GPU secondary clarity mode OFF <-> ON in Player
ToggleEnhanceMode ==
    /\ lifecycle = "RESUMED"
    /\ screen = "player"
    /\ playerAllocated = TRUE
    /\ playbackState \in {"PLAYING", "PAUSED"}
    /\ ~switchingSeason
    /\ ~episodePanelOpen
    /\ enhanceFailed' = FALSE
    /\ queuedNext' = FALSE
    /\ ownedVideoCount' = 1
    /\ parkedRemoteState' = "NONE"
    /\ playbackLooperRemoving' = FALSE
    /\ pendingSeekTimer' = FALSE
    /\ IF enhanceMode = "OFF" THEN
           /\ enhanceMode' = "ON"
           /\ videoSinkActive' = TRUE
       ELSE
           \* Patched rebuilds ExoPlayer cleanly without setVideoEffects -> zero-copy OFF (videoSinkActive = FALSE)
           /\ enhanceMode' = "OFF"
           /\ videoSinkActive' = IF Patched THEN FALSE ELSE TRUE
    /\ UNCHANGED <<screen, lifecycle, playerAllocated, playbackState, activeSeries,
                   pendingDetail, switchingSeason, hudVisible, keepScreenOn,
                   episodePanelOpen, seasonPickerFromPanel, untrackedModalOpen,
                   trackedModalOpen, speedDialogOpen, deferredVideoOpen,
                   leakedDeferredVideo, userDismissedHud, lastIntendedSeries,
                   sleepStopAfterCurrent, autoNextEnabled, leakedOwnedVideo,
                   activeItem, playerCurrentItem>>

\* Action 27: VideoFrameProcessingException (7000/7001) circuit breaker on active GPU effect
EnhanceEffectFails ==
    /\ lifecycle = "RESUMED"
    /\ screen = "player"
    /\ playerAllocated = TRUE
    /\ playbackState = "PLAYING"
    /\ ~switchingSeason
    /\ enhanceMode = "ON"
    /\ videoSinkActive = TRUE
    /\ enhanceFailed' = TRUE
    /\ queuedNext' = FALSE
    /\ ownedVideoCount' = 1
    /\ parkedRemoteState' = "NONE"
    /\ playbackLooperRemoving' = FALSE
    /\ pendingSeekTimer' = FALSE
    /\ IF Patched THEN
           \* Patched: trips session fallback to OFF and rebuilds player in zero-copy mode
           /\ enhanceMode' = "OFF"
           /\ videoSinkActive' = FALSE
           /\ playbackState' = "LOADING"
           /\ UNCHANGED <<hudVisible, userDismissedHud, keepScreenOn>>
       ELSE
           \* Unpatched: stays stuck with enhanceMode="ON" and videoSinkActive=TRUE
           /\ playbackState' = "ERROR"
           /\ hudVisible' = TRUE
           /\ userDismissedHud' = FALSE
           /\ keepScreenOn' = FALSE
           /\ UNCHANGED <<enhanceMode, videoSinkActive>>
    /\ UNCHANGED <<screen, lifecycle, playerAllocated, activeSeries, pendingDetail,
                   switchingSeason, episodePanelOpen, seasonPickerFromPanel,
                   untrackedModalOpen, trackedModalOpen, speedDialogOpen,
                   deferredVideoOpen, leakedDeferredVideo, lastIntendedSeries,
                   sleepStopAfterCurrent, autoNextEnabled, leakedOwnedVideo,
                   activeItem, playerCurrentItem>>

Next ==
    \/ \E s \in {"S1", "S2"} : OpenDetail(s)
    \/ DetailLoaded
    \/ StartPlayback
    \/ PlayerStreamReady
    \/ StreamFinishesWhilePaused
    \/ SecondWorkFailsWhilePaused
    \/ PlayerFails
    \/ OnPlayerErrorAfterTransitionMismatch
    \/ UserDebouncedSeek
    \/ SeekTimerFires
    \/ OpenModalInPlayer
    \/ OpenSpeedDialog
    \/ SpeedDialogDismiss
    \/ OpenEpisodePanel
    \/ MediaSessionSkipWhileEpisodePanelOpen
    \/ ClickSwitchSeasonFromEpisodePanel
    \/ BeginSwitchSeasonInPlayer
    \/ TogglePlayDuringSeasonSwitch
    \/ SeasonSwitchDetailFails
    \/ SeasonSwitchDetailSucceeds
    \/ OnPause
    \/ OnResumeFromPaused
    \/ OnStop
    \/ OnConfigurationChangedWhileStopped
    \/ OnResumeFromStopped
    \/ GoBack
    \/ QueueNextInPlaylist
    \/ PolicyChangedTrimPlaylist
    \/ PlaybackLooperFinishesRemove
    \/ ReenableAutoNextClaimsParked
    \/ GaplessAutoTransition
    \/ ManualSeekToQueuedNext
    \/ ToggleEnhanceMode
    \/ EnhanceEffectFails

Spec == Init /\ [][Next]_vars

\* =========================================================================
\* SAFETY INVARIANTS (Exhaustively checked by TLC across all reachable states)
\* =========================================================================

\* INV-1: ExoPlayer, PreloadManager, Danmaku & MediaSession never leak onto Detail/Catalog screens
NoPlayerLeakOutsidePlayerScreen ==
    (screen # "player") => (~playerAllocated /\ ~switchingSeason)

\* INV-2 (incl. BUG-D2): Stopping/destroying Activity leaves zero leaked Dialog windows or live player resources
NoWindowOrPlayerLeakWhenStopped ==
    (lifecycle \in {"STOPPED", "DESTROYED"}) =>
        (~playerAllocated /\ ~episodePanelOpen /\ ~untrackedModalOpen /\ ~trackedModalOpen /\ ~speedDialogOpen /\ ~hudVisible)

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
    (lifecycle # "RESUMED" \/ playbackState \in {"NONE", "PAUSED", "ERROR", "IDLE_ERROR"}) => ~keepScreenOn

\* INV-6: 160ms debounced seekRunnable cannot fire after pause, error, panel open, or season switch
NoStaleDebouncedSeek ==
    (lifecycle # "RESUMED" \/ playbackState \in {"NONE", "ERROR", "IDLE_ERROR"} \/ switchingSeason \/ episodePanelOpen) => ~pendingSeekTimer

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

\* INV-11 (BUG-D1): Live onPlayerError is never silently swallowed into a frozen IDLE_ERROR state
NoSilentErrorFreeze ==
    playbackState # "IDLE_ERROR"

\* INV-12 (BUG-D3): Hardware media keys / TvMediaSession never resume/skip playback while EpisodePanel is open
NoMediaBypassDuringEpisodePanel ==
    episodePanelOpen => (playbackState # "PLAYING" /\ ~keepScreenOn)

\* INV-13 (BUG-D4): Parked RemoteVideo is NEVER re-attached to ExoPlayer while playbackLooper is still removing it
NoUseOfRemovingParkedRemote ==
    ~(parkedRemoteState = "REATTACHED" /\ playbackLooperRemoving)

\* INV-14 (BUG-D5): SpeedDialog and activeModal are strictly mutually exclusive
NoSpeedAndActiveModalOverlap ==
    ~(speedDialogOpen /\ trackedModalOpen)

\* INV-15: Hard ZERO-COPY OFF rule — whenever GPU clarity enhancement is OFF, Media3 VideoSink is never active
ZeroCopyWhenEnhanceOff ==
    (playerAllocated /\ enhanceMode = "OFF") => ~videoSinkActive

\* INV-16: VideoFrameProcessingException (7000/7001) circuit breaker always falls back to zero-copy OFF
EnhanceFailureFallsBackToZeroCopy ==
    (playerAllocated /\ enhanceFailed) => (enhanceMode = "OFF" /\ ~videoSinkActive)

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
    /\ NoSilentErrorFreeze
    /\ NoMediaBypassDuringEpisodePanel
    /\ NoUseOfRemovingParkedRemote
    /\ NoSpeedAndActiveModalOverlap
    /\ ZeroCopyWhenEnhanceOff
    /\ EnhanceFailureFallsBackToZeroCopy

=============================================================================
