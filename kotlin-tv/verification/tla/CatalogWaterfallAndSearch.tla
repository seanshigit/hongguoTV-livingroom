-------------------- MODULE CatalogWaterfallAndSearch --------------------
(*
 * TLA+ Formal Specification of Pagination-Free Catalog Waterfall, Home Disk-Cache
 * Refresh / Channel Hydration, and Search Infinite Waterfall State Machine.
 *
 * Replaces the obsolete pre-0.14.46 paged SearchPaginationSession spec.
 * Zero synthetic bug-flag booleans: all invariants directly assert operational
 * tab preservation, search summary/hasMore consistency, search cursor atomicity,
 * home stale/fresh feed separation, and channel hydration ownership.
 *)
EXTENDS Naturals

CONSTANT Patched

Tabs == {"HOME", "CAT", "SEARCH"}
HomeChannels == {"HOT", "CH_A", "CH_B"}
HydrateChannels == {"NONE", "CH_A", "CH_B"}

VARIABLES
    activeTab,               \* "HOME" | "CAT" | "SEARCH"
    searchQueryNonEmpty,     \* TRUE iff user has submitted a non-blank query
    searchLoadedPages,       \* Number of search waterfall pages currently loaded (0..3)
    searchSavedPages,        \* Number of search pages saved in tabState[SEARCH] (0..3)
    searchHasMore,           \* Live Search hasMore flag
    searchCommittedHasMore,  \* committedSearchState.hasMore persisted across tab switches
    searchSummaryClaimsMore, \* TRUE iff searchSummaryView displays "向下滑动自动加载更多"
    searchSessionExpired,    \* TRUE iff upstream SearchSessionExpiredException occurred
    searchInFlight,          \* TRUE iff loadSearchMore is in flight
    searchSourceCursor,      \* SearchCatalog underlying page cursor (0..3)
    homeFromCache,           \* TRUE iff Home is displaying disk-cached page 1
    homeDisplayedGen,        \* Generation displayed in Home hot shelf (1=disk cache, 2=fresh FeedCache)
    homeFeedCacheGen,        \* Generation stored in Core FeedCache (0=empty, 2=fresh)
    homeAppendedGen,         \* Generation of last chunk appended onto Home hot shelf (0=none, 1, 2)
    homeActiveChannel,       \* Active Home topic channel ("HOT" | "CH_A" | "CH_B")
    hydrateInFlight,         \* TRUE iff onHomeChannelActivated cold hydration is in flight
    hydrateChannel           \* Channel owned by in-flight hydration ("NONE" | "CH_A" | "CH_B")

vars == <<
    activeTab, searchQueryNonEmpty, searchLoadedPages, searchSavedPages,
    searchHasMore, searchCommittedHasMore, searchSummaryClaimsMore,
    searchSessionExpired, searchInFlight, searchSourceCursor,
    homeFromCache, homeDisplayedGen, homeFeedCacheGen, homeAppendedGen,
    homeActiveChannel, hydrateInFlight, hydrateChannel
>>

TypeOK ==
    /\ activeTab \in Tabs
    /\ searchQueryNonEmpty \in BOOLEAN
    /\ searchLoadedPages \in 0..3
    /\ searchSavedPages \in 0..3
    /\ searchHasMore \in BOOLEAN
    /\ searchCommittedHasMore \in BOOLEAN
    /\ searchSummaryClaimsMore \in BOOLEAN
    /\ searchSessionExpired \in BOOLEAN
    /\ searchInFlight \in BOOLEAN
    /\ searchSourceCursor \in 0..3
    /\ homeFromCache \in BOOLEAN
    /\ homeDisplayedGen \in {1, 2}
    /\ homeFeedCacheGen \in {0, 2}
    /\ homeAppendedGen \in {0, 1, 2}
    /\ homeActiveChannel \in HomeChannels
    /\ hydrateInFlight \in BOOLEAN
    /\ hydrateChannel \in HydrateChannels

Init ==
    /\ activeTab = "HOME"
    /\ searchQueryNonEmpty = FALSE
    /\ searchLoadedPages = 0
    /\ searchSavedPages = 0
    /\ searchHasMore = FALSE
    /\ searchCommittedHasMore = FALSE
    /\ searchSummaryClaimsMore = FALSE
    /\ searchSessionExpired = FALSE
    /\ searchInFlight = FALSE
    /\ searchSourceCursor = 0
    /\ homeFromCache = TRUE
    /\ homeDisplayedGen = 1
    /\ homeFeedCacheGen = 0
    /\ homeAppendedGen = 0
    /\ homeActiveChannel = "HOT"
    /\ hydrateInFlight = FALSE
    /\ hydrateChannel = "NONE"

\* Action 1: User submits a search query on Search tab (loadSearchInitial)
RunSearchInitial ==
    /\ activeTab = "SEARCH"
    /\ ~searchInFlight
    /\ searchQueryNonEmpty' = TRUE
    /\ searchLoadedPages' = 1
    /\ searchSavedPages' = 1
    /\ searchHasMore' = TRUE
    /\ searchCommittedHasMore' = TRUE
    /\ searchSummaryClaimsMore' = TRUE
    /\ searchSessionExpired' = FALSE
    /\ searchSourceCursor' = 1
    /\ UNCHANGED <<activeTab, searchInFlight, homeFromCache, homeDisplayedGen,
                   homeFeedCacheGen, homeAppendedGen, homeActiveChannel,
                   hydrateInFlight, hydrateChannel>>

\* Action 2: User scrolls near bottom of Search waterfall -> loadSearchMore starts
SearchLoadMoreStart ==
    /\ activeTab = "SEARCH"
    /\ searchLoadedPages \in 1..2
    /\ searchHasMore = TRUE
    /\ ~searchInFlight
    /\ searchInFlight' = TRUE
    /\ UNCHANGED <<activeTab, searchQueryNonEmpty, searchLoadedPages, searchSavedPages,
                   searchHasMore, searchCommittedHasMore, searchSummaryClaimsMore,
                   searchSessionExpired, searchSourceCursor, homeFromCache, homeDisplayedGen,
                   homeFeedCacheGen, homeAppendedGen, homeActiveChannel,
                   hydrateInFlight, hydrateChannel>>

\* Action 3: loadSearchMore succeeds -> appends next unique page atomically
SearchLoadMoreSucceed ==
    /\ activeTab = "SEARCH"
    /\ searchInFlight = TRUE
    /\ ~searchSessionExpired
    /\ searchLoadedPages < 3
    /\ LET nextPages == searchLoadedPages + 1
           moreLeft  == nextPages < 3
       IN /\ searchInFlight' = FALSE
          /\ searchLoadedPages' = nextPages
          /\ searchSavedPages' = nextPages
          /\ searchSourceCursor' = nextPages
          /\ searchHasMore' = moreLeft
          /\ searchCommittedHasMore' = moreLeft
          /\ searchSummaryClaimsMore' = moreLeft
    /\ UNCHANGED <<activeTab, searchQueryNonEmpty, searchSessionExpired,
                   homeFromCache, homeDisplayedGen, homeFeedCacheGen,
                   homeAppendedGen, homeActiveChannel, hydrateInFlight, hydrateChannel>>

\* Action 4: loadSearchMore hits SearchSessionExpiredException (BUG-B2)
SearchLoadMoreExpired ==
    /\ activeTab = "SEARCH"
    /\ searchInFlight = TRUE
    /\ searchInFlight' = FALSE
    /\ searchSessionExpired' = TRUE
    /\ searchHasMore' = FALSE
    /\ IF Patched THEN
           \* Patched: updates committedSearchState & refreshes searchSummaryView with expiry note
           /\ searchCommittedHasMore' = FALSE
           /\ searchSummaryClaimsMore' = FALSE
       ELSE
           \* Unpatched BUG-B2: leaves stale "向下滑动自动加载更多" summary and committed hasMore=TRUE
           UNCHANGED <<searchCommittedHasMore, searchSummaryClaimsMore>>
    /\ UNCHANGED <<activeTab, searchQueryNonEmpty, searchLoadedPages, searchSavedPages,
                   searchSourceCursor, homeFromCache, homeDisplayedGen, homeFeedCacheGen,
                   homeAppendedGen, homeActiveChannel, hydrateInFlight, hydrateChannel>>

\* Action 5: Switch away from Search tab to Home or Category (saves tabState[SEARCH])
SwitchAwayFromSearch(dest) ==
    /\ activeTab = "SEARCH"
    /\ dest \in {"HOME", "CAT"}
    /\ activeTab' = dest
    /\ searchSavedPages' = searchLoadedPages
    /\ searchInFlight' = FALSE
    /\ UNCHANGED <<searchQueryNonEmpty, searchLoadedPages, searchHasMore,
                   searchCommittedHasMore, searchSummaryClaimsMore, searchSessionExpired,
                   searchSourceCursor, homeFromCache, homeDisplayedGen, homeFeedCacheGen,
                   homeAppendedGen, homeActiveChannel, hydrateInFlight, hydrateChannel>>

\* Action 6: Switch back to Search tab from Home or Category (BUG-B1)
SwitchToSearch ==
    /\ activeTab # "SEARCH"
    /\ activeTab' = "SEARCH"
    /\ hydrateInFlight' = FALSE
    /\ hydrateChannel' = "NONE"
    /\ IF searchQueryNonEmpty /\ searchSavedPages > 0 THEN
           IF Patched THEN
               \* Patched: tabNeedsInitialLoad(SEARCH) is query.isNotBlank() && catalog.isEmpty() -> preserves loaded waterfall
               /\ searchLoadedPages' = searchSavedPages
               /\ searchHasMore' = searchCommittedHasMore
               /\ searchSummaryClaimsMore' = searchCommittedHasMore
           ELSE
               \* Unpatched BUG-B1: tabNeedsInitialLoad(SEARCH) returned query.isNotBlank() -> wiped waterfall to 0!
               /\ searchLoadedPages' = 0
               /\ UNCHANGED <<searchHasMore, searchSummaryClaimsMore>>
       ELSE
           UNCHANGED <<searchLoadedPages, searchHasMore, searchSummaryClaimsMore>>
    /\ UNCHANGED <<searchQueryNonEmpty, searchSavedPages, searchCommittedHasMore,
                   searchSessionExpired, searchInFlight, searchSourceCursor,
                   homeFromCache, homeDisplayedGen, homeFeedCacheGen, homeAppendedGen,
                   homeActiveChannel>>

\* Action 7: Switch between Home and Category
SwitchHomeAndCat(dest) ==
    /\ activeTab \in {"HOME", "CAT"}
    /\ dest \in {"HOME", "CAT"}
    /\ dest # activeTab
    /\ activeTab' = dest
    /\ hydrateInFlight' = FALSE
    /\ hydrateChannel' = "NONE"
    /\ UNCHANGED <<searchQueryNonEmpty, searchLoadedPages, searchSavedPages, searchHasMore,
                   searchCommittedHasMore, searchSummaryClaimsMore, searchSessionExpired,
                   searchInFlight, searchSourceCursor, homeFromCache, homeDisplayedGen,
                   homeFeedCacheGen, homeAppendedGen, homeActiveChannel>>

\* Action 8: Background initial Home network fetch completes while showing disk cache (shows "热门已更新" banner)
HomeNetworkRefreshArrives ==
    /\ homeFromCache = TRUE
    /\ homeFeedCacheGen = 0
    /\ homeFeedCacheGen' = 2
    /\ UNCHANGED <<activeTab, searchQueryNonEmpty, searchLoadedPages, searchSavedPages,
                   searchHasMore, searchCommittedHasMore, searchSummaryClaimsMore,
                   searchSessionExpired, searchInFlight, searchSourceCursor,
                   homeFromCache, homeDisplayedGen, homeAppendedGen,
                   homeActiveChannel, hydrateInFlight, hydrateChannel>>

\* Action 9: User confirms "热门已更新 · 按确认查看" banner -> commits fresh FeedCache generation 2
HomeConfirmRefreshBanner ==
    /\ activeTab = "HOME"
    /\ homeFromCache = TRUE
    /\ homeFeedCacheGen = 2
    /\ homeFromCache' = FALSE
    /\ homeDisplayedGen' = 2
    /\ homeAppendedGen' = 0
    /\ UNCHANGED <<activeTab, searchQueryNonEmpty, searchLoadedPages, searchSavedPages,
                   searchHasMore, searchCommittedHasMore, searchSummaryClaimsMore,
                   searchSessionExpired, searchInFlight, searchSourceCursor,
                   homeFeedCacheGen, homeActiveChannel, hydrateInFlight, hydrateChannel>>

\* Action 10: User scrolls near bottom of Home "hot" channel -> onHomeChannelNearBottom("hot") (BUG-B3)
HomeHotNearBottomAppend ==
    /\ activeTab = "HOME"
    /\ homeActiveChannel = "HOT"
    /\ homeFeedCacheGen = 2
    /\ (Patched => ~homeFromCache)
    /\ homeAppendedGen' = homeFeedCacheGen
    /\ UNCHANGED <<activeTab, searchQueryNonEmpty, searchLoadedPages, searchSavedPages,
                   searchHasMore, searchCommittedHasMore, searchSummaryClaimsMore,
                   searchSessionExpired, searchInFlight, searchSourceCursor,
                   homeFromCache, homeDisplayedGen, homeFeedCacheGen,
                   homeActiveChannel, hydrateInFlight, hydrateChannel>>

\* Action 11: User switches Home channel to cold topic CH_A -> starts background hydration
HomeActivateColdChannel ==
    /\ activeTab = "HOME"
    /\ homeActiveChannel # "CH_A"
    /\ homeActiveChannel' = "CH_A"
    /\ hydrateInFlight' = TRUE
    /\ hydrateChannel' = "CH_A"
    /\ UNCHANGED <<activeTab, searchQueryNonEmpty, searchLoadedPages, searchSavedPages,
                   searchHasMore, searchCommittedHasMore, searchSummaryClaimsMore,
                   searchSessionExpired, searchInFlight, searchSourceCursor,
                   homeFromCache, homeDisplayedGen, homeFeedCacheGen, homeAppendedGen>>

\* Action 12: User switches Home channel from CH_A to warm cached CH_B or HOT
HomeActivateWarmOrHotChannel(dest) ==
    /\ activeTab = "HOME"
    /\ dest \in {"HOT", "CH_B"}
    /\ homeActiveChannel # dest
    /\ homeActiveChannel' = dest
    /\ IF Patched THEN
           \* Patched: cancels in-flight hydration BEFORE early return on cached hit / non-topic channel
           /\ hydrateInFlight' = FALSE
           /\ hydrateChannel' = "NONE"
       ELSE
           \* Unpatched: early return left CH_A hydration running while CH_B / HOT is active
           UNCHANGED <<hydrateInFlight, hydrateChannel>>
    /\ UNCHANGED <<activeTab, searchQueryNonEmpty, searchLoadedPages, searchSavedPages,
                   searchHasMore, searchCommittedHasMore, searchSummaryClaimsMore,
                   searchSessionExpired, searchInFlight, searchSourceCursor,
                   homeFromCache, homeDisplayedGen, homeFeedCacheGen, homeAppendedGen>>

\* Action 13: In-flight hydration completes cleanly
HomeHydrateComplete ==
    /\ hydrateInFlight = TRUE
    /\ hydrateInFlight' = FALSE
    /\ hydrateChannel' = "NONE"
    /\ UNCHANGED <<activeTab, searchQueryNonEmpty, searchLoadedPages, searchSavedPages,
                   searchHasMore, searchCommittedHasMore, searchSummaryClaimsMore,
                   searchSessionExpired, searchInFlight, searchSourceCursor,
                   homeFromCache, homeDisplayedGen, homeFeedCacheGen, homeAppendedGen,
                   homeActiveChannel>>

Next ==
    \/ RunSearchInitial
    \/ SearchLoadMoreStart
    \/ SearchLoadMoreSucceed
    \/ SearchLoadMoreExpired
    \/ \E d \in {"HOME", "CAT"} : SwitchAwayFromSearch(d)
    \/ SwitchToSearch
    \/ \E d \in {"HOME", "CAT"} : SwitchHomeAndCat(d)
    \/ HomeNetworkRefreshArrives
    \/ HomeConfirmRefreshBanner
    \/ HomeHotNearBottomAppend
    \/ HomeActivateColdChannel
    \/ \E d \in {"HOT", "CH_B"} : HomeActivateWarmOrHotChannel(d)
    \/ HomeHydrateComplete

Spec == Init /\ [][Next]_vars

\* =========================================================================
\* SAFETY INVARIANTS (Pure Operational Predicates — Zero Synthetic Flags)
\* =========================================================================

\* INV-1 (BUG-B1): Returning to Search tab never wipes previously loaded Search waterfall pages
SearchTabPreservesLoadedPages ==
    (activeTab = "SEARCH" /\ searchSavedPages > 0) => (searchLoadedPages >= searchSavedPages)

\* INV-2 (BUG-B2): When Search has no more pages (incl. session expiry), summary and committed state agree
SummaryMatchesHasMore ==
    ~searchHasMore => (~searchSummaryClaimsMore /\ ~searchCommittedHasMore)

\* INV-3: When no search page request is in flight and pages are loaded, source cursor matches loaded pages
TransactionalSearchCursor ==
    (~searchInFlight /\ searchLoadedPages > 0) => (searchSourceCursor = searchLoadedPages)

\* INV-4 (BUG-B3): Home hot shelf never mixes a fresh FeedCache append onto a stale disk-cached display
NoMixedHomeStaleFreshAppend ==
    homeAppendedGen \in {0, homeDisplayedGen}

\* INV-5: In-flight Home channel hydration always targets the currently active Home channel
HydrateMatchesActiveChannel ==
    hydrateInFlight => (hydrateChannel = homeActiveChannel)

AllSafetyInvariants ==
    /\ TypeOK
    /\ SearchTabPreservesLoadedPages
    /\ SummaryMatchesHasMore
    /\ TransactionalSearchCursor
    /\ NoMixedHomeStaleFreshAppend
    /\ HydrateMatchesActiveChannel

=============================================================================
