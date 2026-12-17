-------------------- MODULE FavoriteCollectionMonitor --------------------
(*
 * TLA+ Formal Specification of Multi-Season Collection + FavoriteMonitor
 * Episode High-Water Baseline State Machine (SM-6).
 *
 * Models favoriting a multi-season drama (e.g. S1 = 20 eps, Collection = 75 eps,
 * plus upstream release of S4 bringing Collection to 105 eps), opening Detail,
 * loadSeasonCollection completion, and FavoriteMonitor background checks
 * (including transient related() API failures).
 *)
EXTENDS Naturals

CONSTANT Patched

S1Eps == 20
InitialCollectionEps == 75
UpdatedCollectionEps == 105

VARIABLES
    upstreamTotal,          \* Actual live total episodes across all playable seasons (75 or 105)
    isFavorite,             \* TRUE iff S1 is currently favorited
    cachedCollectionEps,    \* Persisted SeasonCollection total in Library (0 if not yet cached)
    detailOpen,             \* TRUE iff user is currently on S1 Detail page
    detailCollectionEps,    \* Loaded collection total on Detail page (0 before related() finishes)
    favTotal,               \* FavoriteUpdate.total (0 if no FavoriteUpdate yet)
    favSeen,                \* FavoriteUpdate.seen  (0 if no FavoriteUpdate yet)
    userKnownUpstream       \* Latest upstream total actually presented/acknowledged to user

vars == <<
    upstreamTotal, isFavorite, cachedCollectionEps, detailOpen,
    detailCollectionEps, favTotal, favSeen, userKnownUpstream
>>

MaxInt == 120

TypeOK ==
    /\ upstreamTotal \in {InitialCollectionEps, UpdatedCollectionEps}
    /\ isFavorite \in BOOLEAN
    /\ cachedCollectionEps \in {0, InitialCollectionEps, UpdatedCollectionEps}
    /\ detailOpen \in BOOLEAN
    /\ detailCollectionEps \in {0, InitialCollectionEps, UpdatedCollectionEps}
    /\ favTotal \in 0..MaxInt
    /\ favSeen \in 0..MaxInt
    /\ userKnownUpstream \in {0, InitialCollectionEps, UpdatedCollectionEps}

Init ==
    /\ upstreamTotal = InitialCollectionEps
    /\ isFavorite = FALSE
    /\ cachedCollectionEps = 0
    /\ detailOpen = FALSE
    /\ detailCollectionEps = 0
    /\ favTotal = 0
    /\ favSeen = 0
    /\ userKnownUpstream = InitialCollectionEps

Max(a, b) == IF a >= b THEN a ELSE b

\* FavoriteUpdate.observe(count, acknowledge)
ObserveTotal(oldTotal, oldSeen, count, ack) ==
    IF oldTotal = 0 THEN
        <<count, count>>
    ELSE
        <<count, IF ack THEN Max(oldSeen, count) ELSE oldSeen>>

\* Effective tracked count computed by Patched helper
PatchedTrackedCount(singleCount, colEps, existingTotal) ==
    IF colEps > 0 THEN Max(singleCount, colEps)
    ELSE IF existingTotal > singleCount THEN existingTotal
    ELSE singleCount

\* Action 1: Open Detail of S1 (before related() finishes, only S1's 20 eps are immediately returned)
OpenDetail ==
    /\ detailOpen' = TRUE
    /\ detailCollectionEps' = cachedCollectionEps
    /\ IF isFavorite THEN
           LET count == IF Patched
                        THEN PatchedTrackedCount(S1Eps, cachedCollectionEps, favTotal)
                        ELSE S1Eps \* Unpatched bug: passed raw result.episodes.size (20)!
               next  == ObserveTotal(favTotal, favSeen, count, TRUE)
           IN /\ favTotal' = next[1]
              /\ favSeen' = next[2]
              /\ userKnownUpstream' = IF count >= upstreamTotal THEN upstreamTotal ELSE userKnownUpstream
       ELSE
           UNCHANGED <<favTotal, favSeen, userKnownUpstream>>
    /\ UNCHANGED <<upstreamTotal, isFavorite, cachedCollectionEps>>

\* Action 2: Detail loadSeasonCollection finishes (discovers full multi-season collection)
DetailSeasonCollectionLoaded ==
    /\ detailOpen = TRUE
    /\ cachedCollectionEps' = upstreamTotal
    /\ detailCollectionEps' = upstreamTotal
    /\ userKnownUpstream' = upstreamTotal
    /\ IF isFavorite THEN
           LET next == ObserveTotal(favTotal, favSeen, upstreamTotal, TRUE)
           IN /\ favTotal' = next[1]
              /\ favSeen' = next[2]
       ELSE
           UNCHANGED <<favTotal, favSeen>>
    /\ UNCHANGED <<upstreamTotal, isFavorite, detailOpen>>

\* Action 3: User clicks "收藏" on Detail page
ToggleFavoriteOnDetail ==
    /\ detailOpen = TRUE
    /\ IF ~isFavorite THEN
           /\ isFavorite' = TRUE
           /\ LET colEps == Max(detailCollectionEps, cachedCollectionEps)
                  count  == IF Patched
                            THEN PatchedTrackedCount(S1Eps, colEps, 0)
                            ELSE S1Eps \* Unpatched bug: line 1105 passed data.episodes.size (20) even when currentCollection was 75!
              IN /\ favTotal' = count
                 /\ favSeen' = count
                 /\ userKnownUpstream' = IF colEps > 0 THEN colEps ELSE InitialCollectionEps
       ELSE
           /\ isFavorite' = FALSE
           /\ favTotal' = 0
           /\ favSeen' = 0
           /\ userKnownUpstream' = upstreamTotal
    /\ UNCHANGED <<upstreamTotal, cachedCollectionEps, detailOpen, detailCollectionEps>>

\* Action 4: Leave Detail back to Catalog
LeaveDetail ==
    /\ detailOpen = TRUE
    /\ detailOpen' = FALSE
    /\ detailCollectionEps' = 0
    /\ UNCHANGED <<upstreamTotal, isFavorite, cachedCollectionEps, favTotal, favSeen, userKnownUpstream>>

\* Action 5: Upstream releases a new season / new episodes (75 -> 105)
UpstreamReleasesNewEpisodes ==
    /\ upstreamTotal = InitialCollectionEps
    /\ upstreamTotal' = UpdatedCollectionEps
    /\ UNCHANGED <<isFavorite, cachedCollectionEps, detailOpen, detailCollectionEps, favTotal, favSeen, userKnownUpstream>>

\* Action 6: FavoriteMonitor background check runs (relatedOk = TRUE or transient timeout FALSE)
FavoriteMonitorCheck(relatedOk) ==
    /\ ~detailOpen
    /\ isFavorite = TRUE
    /\ IF relatedOk THEN
           /\ cachedCollectionEps' = upstreamTotal
           /\ LET firstBaseline == Patched /\ favTotal > 0 /\ favTotal < InitialCollectionEps /\ cachedCollectionEps = 0
                  \* Upgrading single-season initial baseline (20 -> 75) acknowledges existing pre-existing seasons (75),
                  \* while still preserving any genuinely newer episodes above userKnownUpstream (e.g. 105 - 75 = 30)!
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
                           THEN PatchedTrackedCount(S1Eps, cachedCollectionEps, favTotal)
                           ELSE S1Eps \* Unpatched bug: collapsed total from 75/105 down to 20!
                  next  == ObserveTotal(favTotal, favSeen, count, FALSE)
              IN /\ favTotal' = next[1]
                 /\ favSeen' = next[2]
    /\ UNCHANGED <<upstreamTotal, isFavorite, detailOpen, detailCollectionEps, userKnownUpstream>>

Next ==
    \/ OpenDetail
    \/ DetailSeasonCollectionLoaded
    \/ ToggleFavoriteOnDetail
    \/ LeaveDetail
    \/ UpstreamReleasesNewEpisodes
    \/ \E ok \in BOOLEAN : FavoriteMonitorCheck(ok)

Spec == Init /\ [][Next]_vars

AddedBadge == IF favTotal > favSeen THEN favTotal - favSeen ELSE 0

\* =========================================================================
\* SAFETY INVARIANTS
\* =========================================================================

\* INV-1: Once collection total (>= 75) is known in Library, favTotal NEVER collapses back to single-season 20
NoCollectionBaselineCollapse ==
    (isFavorite /\ cachedCollectionEps >= InitialCollectionEps /\ favTotal > 0) => (favTotal >= InitialCollectionEps)

\* INV-2: AddedBadge NEVER exceeds genuine upstream additions beyond what the user knew when favoriting!
NoFalsePositiveUpdateBadge ==
    LET genuineUpstreamDelta == IF upstreamTotal > userKnownUpstream THEN upstreamTotal - userKnownUpstream ELSE 0
    IN isFavorite => (AddedBadge <= genuineUpstreamDelta)

AllSafetyInvariants ==
    /\ TypeOK
    /\ NoCollectionBaselineCollapse
    /\ NoFalsePositiveUpdateBadge

=============================================================================
