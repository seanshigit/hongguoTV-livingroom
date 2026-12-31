-------------------- MODULE FavoriteCollectionMonitor --------------------
(*
 * TLA+ Formal Specification of Multi-Season Collection + FavoriteMonitor
 * Episode High-Water Baseline, Authoritative Standalone Downgrade (0.14.37),
 * and Guest <-> Account Favorites Mode Isolation State Machine.
 *
 * Models favoriting a multi-season drama (S1 = 20 eps, Collection = 75 eps,
 * upstream S4 bringing Collection to 105 eps, OR authoritative standalone
 * downgrade back to 20 eps), opening Detail, loadSeasonCollection completion,
 * FavoriteMonitor async background checks (start/complete split), and live
 * guest <-> account login/logout mode switches.
 *)
EXTENDS Naturals

CONSTANT Patched

S1Eps == 20
InitialCollectionEps == 75
UpdatedCollectionEps == 105
AccountModes == {"GUEST", "ACCOUNT"}
SnapshotModes == {"NONE", "GUEST", "ACCOUNT"}

VARIABLES
    upstreamTotal,          \* Actual live total episodes across all playable seasons (20, 75, or 105)
    upstreamStandalone,     \* TRUE iff upstream authoritatively reports S1 is standalone (no collection)
    isFavorite,             \* TRUE iff S1 is currently favorited in active mode
    cachedCollectionEps,    \* Persisted SeasonCollection total in Library (0 if not cached)
    detailOpen,             \* TRUE iff user is currently on S1 Detail page
    detailCollectionEps,    \* Loaded collection total on Detail page (0 before related() finishes)
    favTotal,               \* FavoriteUpdate.total in active mode (0 if none)
    favSeen,                \* FavoriteUpdate.seen  in active mode (0 if none)
    userKnownUpstream,      \* Latest upstream total actually presented/acknowledged to user
    accountMode,            \* Current Library favorites mode ("GUEST" | "ACCOUNT")
    monitorInFlight,        \* TRUE iff FavoriteMonitor has an active check in flight
    monitorSnapshotMode     \* Favorites mode captured when FavoriteMonitor.check() started

vars == <<
    upstreamTotal, upstreamStandalone, isFavorite, cachedCollectionEps, detailOpen,
    detailCollectionEps, favTotal, favSeen, userKnownUpstream,
    accountMode, monitorInFlight, monitorSnapshotMode
>>

MaxInt == 120

TypeOK ==
    /\ upstreamTotal \in {S1Eps, InitialCollectionEps, UpdatedCollectionEps}
    /\ upstreamStandalone \in BOOLEAN
    /\ isFavorite \in BOOLEAN
    /\ cachedCollectionEps \in {0, InitialCollectionEps, UpdatedCollectionEps}
    /\ detailOpen \in BOOLEAN
    /\ detailCollectionEps \in {0, InitialCollectionEps, UpdatedCollectionEps}
    /\ favTotal \in 0..MaxInt
    /\ favSeen \in 0..MaxInt
    /\ userKnownUpstream \in {0, S1Eps, InitialCollectionEps, UpdatedCollectionEps}
    /\ accountMode \in AccountModes
    /\ monitorInFlight \in BOOLEAN
    /\ monitorSnapshotMode \in SnapshotModes

Init ==
    /\ upstreamTotal = InitialCollectionEps
    /\ upstreamStandalone = FALSE
    /\ isFavorite = FALSE
    /\ cachedCollectionEps = 0
    /\ detailOpen = FALSE
    /\ detailCollectionEps = 0
    /\ favTotal = 0
    /\ favSeen = 0
    /\ userKnownUpstream = InitialCollectionEps
    /\ accountMode = "GUEST"
    /\ monitorInFlight = FALSE
    /\ monitorSnapshotMode = "NONE"

Max(a, b) == IF a >= b THEN a ELSE b

\* FavoriteUpdate.observe(count, acknowledge)
ObserveTotal(oldTotal, oldSeen, count, ack) ==
    IF oldTotal = 0 THEN
        <<count, count>>
    ELSE
        <<count, IF ack THEN Max(oldSeen, count) ELSE oldSeen>>

\* Effective tracked count computed by Patched helper
PatchedTrackedCount(singleCount, colEps, existingTotal, authStandalone) ==
    IF authStandalone THEN singleCount
    ELSE IF colEps > 0 THEN Max(singleCount, colEps)
    ELSE IF existingTotal > singleCount THEN existingTotal
    ELSE singleCount

\* Action 1: Open Detail of S1 (before related() finishes, only S1's 20 eps are immediately returned)
OpenDetail ==
    /\ detailOpen' = TRUE
    /\ detailCollectionEps' = cachedCollectionEps
    /\ IF isFavorite THEN
           LET count == IF Patched
                        THEN PatchedTrackedCount(S1Eps, cachedCollectionEps, favTotal, FALSE)
                        ELSE S1Eps \* Unpatched bug: passed raw result.episodes.size (20)!
               next  == ObserveTotal(favTotal, favSeen, count, TRUE)
           IN /\ favTotal' = next[1]
              /\ favSeen' = next[2]
              /\ userKnownUpstream' = IF count >= upstreamTotal THEN upstreamTotal ELSE userKnownUpstream
       ELSE
           UNCHANGED <<favTotal, favSeen, userKnownUpstream>>
    /\ UNCHANGED <<upstreamTotal, upstreamStandalone, isFavorite, cachedCollectionEps,
                   accountMode, monitorInFlight, monitorSnapshotMode>>

\* Action 2: Detail loadSeasonCollection finishes (discovers full multi-season collection)
DetailSeasonCollectionLoaded ==
    /\ detailOpen = TRUE
    /\ ~upstreamStandalone
    /\ cachedCollectionEps' = upstreamTotal
    /\ detailCollectionEps' = upstreamTotal
    /\ userKnownUpstream' = upstreamTotal
    /\ IF isFavorite THEN
           LET next == ObserveTotal(favTotal, favSeen, upstreamTotal, TRUE)
           IN /\ favTotal' = next[1]
              /\ favSeen' = next[2]
       ELSE
           UNCHANGED <<favTotal, favSeen>>
    /\ UNCHANGED <<upstreamTotal, upstreamStandalone, isFavorite, detailOpen,
                   accountMode, monitorInFlight, monitorSnapshotMode>>

\* Action 3: User clicks "收藏" on Detail page
ToggleFavoriteOnDetail ==
    /\ detailOpen = TRUE
    /\ IF ~isFavorite THEN
           /\ isFavorite' = TRUE
           /\ LET colEps == Max(detailCollectionEps, cachedCollectionEps)
                  count  == IF Patched
                            THEN PatchedTrackedCount(S1Eps, colEps, 0, FALSE)
                            ELSE S1Eps \* Unpatched bug: passed data.episodes.size (20) even when currentCollection was 75!
              IN /\ favTotal' = count
                 /\ favSeen' = count
                 /\ userKnownUpstream' = IF colEps > 0 THEN colEps ELSE InitialCollectionEps
       ELSE
           /\ isFavorite' = FALSE
           /\ favTotal' = 0
           /\ favSeen' = 0
           /\ userKnownUpstream' = upstreamTotal
    /\ UNCHANGED <<upstreamTotal, upstreamStandalone, cachedCollectionEps, detailOpen, detailCollectionEps,
                   accountMode, monitorInFlight, monitorSnapshotMode>>

\* Action 4: Leave Detail back to Catalog
LeaveDetail ==
    /\ detailOpen = TRUE
    /\ detailOpen' = FALSE
    /\ detailCollectionEps' = 0
    /\ UNCHANGED <<upstreamTotal, upstreamStandalone, isFavorite, cachedCollectionEps,
                   favTotal, favSeen, userKnownUpstream, accountMode, monitorInFlight, monitorSnapshotMode>>

\* Action 5: Upstream releases a new season / new episodes (75 -> 105)
UpstreamReleasesNewEpisodes ==
    /\ ~upstreamStandalone
    /\ upstreamTotal = InitialCollectionEps
    /\ upstreamTotal' = UpdatedCollectionEps
    /\ UNCHANGED <<upstreamStandalone, isFavorite, cachedCollectionEps, detailOpen, detailCollectionEps,
                   favTotal, favSeen, userKnownUpstream, accountMode, monitorInFlight, monitorSnapshotMode>>

\* Action 6: Upstream authoritatively downgrades cached multi-season drama to standalone (0.14.37)
UpstreamBecomesStandalone ==
    /\ ~upstreamStandalone
    /\ cachedCollectionEps = InitialCollectionEps
    /\ upstreamStandalone' = TRUE
    /\ upstreamTotal' = S1Eps
    /\ UNCHANGED <<isFavorite, cachedCollectionEps, detailOpen, detailCollectionEps,
                   favTotal, favSeen, userKnownUpstream, accountMode, monitorInFlight, monitorSnapshotMode>>

\* Action 7: FavoriteMonitor.check() starts asynchronously on background pool
FavoriteMonitorStart ==
    /\ ~detailOpen
    /\ isFavorite = TRUE
    /\ ~monitorInFlight
    /\ monitorInFlight' = TRUE
    /\ monitorSnapshotMode' = accountMode
    /\ UNCHANGED <<upstreamTotal, upstreamStandalone, isFavorite, cachedCollectionEps, detailOpen,
                   detailCollectionEps, favTotal, favSeen, userKnownUpstream, accountMode>>

\* Action 8: Live account login / logout switches Library between GUEST and ACCOUNT favorites (BUG-E3)
SwitchAccountMode ==
    /\ accountMode' = IF accountMode = "GUEST" THEN "ACCOUNT" ELSE "GUEST"
    /\ IF Patched THEN
           \* Patched BUG-E3: MainActivity account callback calls favoriteMonitor.stop() on sign-in/logout
           /\ monitorInFlight' = FALSE
           /\ monitorSnapshotMode' = "NONE"
       ELSE
           \* Unpatched BUG-E3: in-flight guest check continues running across account switch!
           UNCHANGED <<monitorInFlight, monitorSnapshotMode>>
    /\ UNCHANGED <<upstreamTotal, upstreamStandalone, isFavorite, cachedCollectionEps, detailOpen,
                   detailCollectionEps, favTotal, favSeen, userKnownUpstream>>

\* Action 9: FavoriteMonitor background check completes (relatedOk = TRUE or transient timeout FALSE)
FavoriteMonitorComplete(relatedOk) ==
    /\ monitorInFlight = TRUE
    /\ monitorInFlight' = FALSE
    /\ monitorSnapshotMode' = "NONE"
    /\ IF Patched /\ monitorSnapshotMode # accountMode THEN
           \* Patched defense-in-depth: FavoriteMonitor discards callback if library.isUsingAccountFavorites() changed
           UNCHANGED <<cachedCollectionEps, favTotal, favSeen>>
       ELSE IF ~isFavorite THEN
           UNCHANGED <<cachedCollectionEps, favTotal, favSeen>>
       ELSE IF relatedOk THEN
           IF upstreamStandalone THEN
               \* Authoritative standalone self-heal: clears stale collection and acknowledges S1Eps
               /\ cachedCollectionEps' = IF Patched THEN 0 ELSE cachedCollectionEps
               /\ LET count == IF Patched THEN S1Eps ELSE cachedCollectionEps
                      next  == ObserveTotal(favTotal, favSeen, count, TRUE)
                  IN /\ favTotal' = next[1]
                     /\ favSeen' = next[2]
           ELSE
               /\ cachedCollectionEps' = upstreamTotal
               /\ LET firstBaseline == Patched /\ favTotal > 0 /\ favTotal < InitialCollectionEps /\ cachedCollectionEps = 0
                      upgradedSeen == Max(favSeen, userKnownUpstream)
                      next == IF firstBaseline
                              THEN <<upstreamTotal, upgradedSeen>>
                              ELSE ObserveTotal(favTotal, favSeen, upstreamTotal, FALSE)
                  IN /\ favTotal' = next[1]
                     /\ favSeen' = next[2]
       ELSE
           \* Transient related() timeout during FavoriteMonitor
           /\ UNCHANGED cachedCollectionEps
           /\ LET count == IF Patched
                           THEN PatchedTrackedCount(S1Eps, cachedCollectionEps, favTotal, FALSE)
                           ELSE S1Eps \* Unpatched bug: collapsed total from 75/105 down to 20!
                  next  == ObserveTotal(favTotal, favSeen, count, FALSE)
              IN /\ favTotal' = next[1]
                 /\ favSeen' = next[2]
    /\ UNCHANGED <<upstreamTotal, upstreamStandalone, isFavorite, detailOpen,
                   detailCollectionEps, userKnownUpstream, accountMode>>

Next ==
    \/ OpenDetail
    \/ DetailSeasonCollectionLoaded
    \/ ToggleFavoriteOnDetail
    \/ LeaveDetail
    \/ UpstreamReleasesNewEpisodes
    \/ UpstreamBecomesStandalone
    \/ FavoriteMonitorStart
    \/ SwitchAccountMode
    \/ \E ok \in BOOLEAN : FavoriteMonitorComplete(ok)

Spec == Init /\ [][Next]_vars

AddedBadge == IF favTotal > favSeen THEN favTotal - favSeen ELSE 0

\* =========================================================================
\* SAFETY INVARIANTS (Pure Operational Predicates — Zero Synthetic Flags)
\* =========================================================================

\* INV-1: Once multi-season collection total (>= 75) is known and not downgraded, favTotal NEVER collapses to 20
NoCollectionBaselineCollapse ==
    (~upstreamStandalone /\ isFavorite /\ cachedCollectionEps >= InitialCollectionEps /\ favTotal > 0) =>
        (favTotal >= InitialCollectionEps)

\* INV-2: AddedBadge NEVER exceeds genuine upstream additions beyond what the user knew when favoriting
NoFalsePositiveUpdateBadge ==
    LET genuineUpstreamDelta == IF upstreamTotal > userKnownUpstream THEN upstreamTotal - userKnownUpstream ELSE 0
    IN (~upstreamStandalone /\ isFavorite) => (AddedBadge <= genuineUpstreamDelta)

\* INV-3: Authoritative standalone downgrade clears stale cached multi-season collection
StandaloneClearsStaleCollection ==
    (upstreamStandalone /\ isFavorite /\ favTotal = S1Eps /\ favSeen >= S1Eps) =>
        (cachedCollectionEps = 0)

\* INV-4 (BUG-E3): An in-flight FavoriteMonitor check NEVER belongs to a different guest/account mode
NoCrossAccountMonitorWrite ==
    monitorInFlight => (monitorSnapshotMode = accountMode)

AllSafetyInvariants ==
    /\ TypeOK
    /\ NoCollectionBaselineCollapse
    /\ NoFalsePositiveUpdateBadge
    /\ StandaloneClearsStaleCollection
    /\ NoCrossAccountMonitorWrite

=============================================================================
