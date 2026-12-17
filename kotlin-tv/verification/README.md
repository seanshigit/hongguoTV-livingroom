# TLA+ Formal Verification Suite (`kotlin-tv/verification`)

Formal mathematical specifications written in **Leslie Lamport's TLA+ (Temporal Logic of Actions)** and model-checked with **TLC2** across the implicit state machines of `hongguoTV-livingroom` (`kotlin-tv`).

## Modules & Verified Safety Invariants

| TLA+ Module | Implicit State Machines Covered | Core Invariants Checked by TLC2 |
| :--- | :--- | :--- |
| `tla/NavigationPlayerLifecycle.tla` | `MainActivity` screen router (`catalog`/`detail`/`player`), Activity lifecycle (`onResume`/`onPause`/`onStop`), `ExoPlayer` resource ownership, `switchSeasonInPlayer`, `EpisodePanel` → `SeasonPicker` handoff, modal dialogs, `seekRunnable` debounce, wake-lock & HUD visibility | `NoPlayerLeakOutsidePlayerScreen`, `NoWindowOrPlayerLeakWhenStopped`, `NoSpuriousPlaybackDuringModalOrSwitch`, `NoInvisiblePausedPlayer`, `NoWakeLockLeak`, `NoStaleDebouncedSeek`, `SeasonSwitchIntentPreserved`, `NoDeferredVideoLeak` |
| `tla/CloudAccountSync.tla` | `OfficialAccountManager` 4-thread concurrency (`main`/`disk`/`worker`/`qrWorker`), `CloudHistoryState` & `CloudFavoritesState` durable queues, `encode`/`decode` reboot closure, `logout` serialization | `NoDecodeBootCrash`, `NoDroppedPromptSync`, `LogoutSafety` |
| `tla/FavoriteCollectionMonitor.tla` | Multi-season `SeasonCollection` + `FavoriteMonitor` + `openDetail` / `toggleFavorite` high-water episode baseline | `NoCollectionBaselineCollapse`, `NoFalsePositiveUpdateBadge` |
| `tla/SearchPaginationSession.tla` | `SearchCatalog` multi-source pagination, `RequestScope` mid-flight cancellation, and `MainActivity` tab-switch state caching | `NoUnhandledPaginationCrash`, `TransactionalCursorIntegrity`, `NoPhantomEmptySession` |
| `tla/PersistenceWriteQueue.tla` | `LatestWriteQueue` concurrent `submit`/`flush`/`drain`/retry scheduling & `Library` post-close totality | `NoPostCloseCrash`, `NoOrphanedPendingWrite`, `BoundedScheduledTasks` |
| `tla/UpdaterAndDanmakuEngine.tla` | `AppUpdater` Unknown-Sources permission resume ordering & `TvDanmaku` dual-mode (`RenderThread` + `0x`-animator VSync fallback) flight clock | `NoStaleUpdaterFocusAnchor`, `NoLeakedDanmakuDialogOnStop`, `NoDanmakuMidFlightTeleport` |

## Running TLC2

Download `tla2tools.jar` (v1.8.0+) to `~/.cache/tla/tla2tools.jar` (or set `TLA2TOOLS_JAR=/path/to/tla2tools.jar`), then run:

```bash
# Verify all patched models pass exhaustive state-space exploration with 0 errors:
./kotlin-tv/verification/run-tlc.sh patched

# Reproduce pre-fix counterexample traces (Patched = FALSE) alongside post-fix proofs (Patched = TRUE):
./kotlin-tv/verification/run-tlc.sh both
```
