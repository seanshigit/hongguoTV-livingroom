-------------------- MODULE SearchPaginationSession --------------------
(*
 * TLA+ Formal Specification of SearchCatalog + MainActivity Tab-Switch
 * Search Pagination State Machine (SM-9).
 *
 * Models multi-page search requests, mid-flight cancellation (tab switch /
 * RequestScope abort / network error), session expiry, and tab state restoration.
 *)
EXTENDS Naturals

CONSTANT Patched

MaxPages == 3
Tabs == {0, 1}

VARIABLES
    activeTab,              \* 0 = Home, 1 = Search
    uiPage,                 \* MainActivity.page when on Search tab
    lastLoadedSearchPage,   \* Last successfully rendered search page (0 if none yet)
    savedSearchTabPage,     \* Page stored in tabState[1] when user switches away from Tab 1
    savedSearchHasItems,    \* Whether tabState[1] stored non-empty items
    sessionExists,          \* Whether SearchCatalog.sessions[key] exists
    sessionPagesCount,      \* SearchCatalog.session.pages.size (0..MaxPages)
    sessionSourceCursor,    \* SearchCatalog.session.sourcePage - 1 (upstream pages consumed)
    reqInFlight,            \* TRUE iff a search work() request is currently running
    reqPage,                \* Page number requested by the in-flight work()
    reqMutatedCursor,       \* Upstream cursor advanced during the in-flight call
    unhandledIllegalArg     \* TRUE iff require(page == session.pages.size + 1) threw unhandled exception

vars == <<
    activeTab, uiPage, lastLoadedSearchPage, savedSearchTabPage,
    savedSearchHasItems, sessionExists, sessionPagesCount, sessionSourceCursor,
    reqInFlight, reqPage, reqMutatedCursor, unhandledIllegalArg
>>

TypeOK ==
    /\ activeTab \in Tabs
    /\ uiPage \in 1..MaxPages
    /\ lastLoadedSearchPage \in 0..MaxPages
    /\ savedSearchTabPage \in 1..MaxPages
    /\ savedSearchHasItems \in BOOLEAN
    /\ sessionExists \in BOOLEAN
    /\ sessionPagesCount \in 0..MaxPages
    /\ sessionSourceCursor \in 0..MaxPages
    /\ reqInFlight \in BOOLEAN
    /\ reqPage \in 1..MaxPages
    /\ reqMutatedCursor \in 0..MaxPages
    /\ unhandledIllegalArg \in BOOLEAN

Init ==
    /\ activeTab = 1
    /\ uiPage = 1
    /\ lastLoadedSearchPage = 0
    /\ savedSearchTabPage = 1
    /\ savedSearchHasItems = FALSE
    /\ sessionExists = FALSE
    /\ sessionPagesCount = 0
    /\ sessionSourceCursor = 0
    /\ reqInFlight = FALSE
    /\ reqPage = 1
    /\ reqMutatedCursor = 0
    /\ unhandledIllegalArg = FALSE

\* Helper: start SearchCatalog.page(reqP)
StartSearchRequest(p) ==
    /\ IF ~sessionExists /\ p > 1 THEN
           \* SearchSessionExpiredException -> caught by MainActivity, resets to page 1
           /\ reqInFlight' = TRUE
           /\ reqPage' = 1
           /\ uiPage' = 1
           /\ IF Patched THEN
                  /\ UNCHANGED <<sessionExists, sessionPagesCount, sessionSourceCursor, unhandledIllegalArg>>
                  /\ reqMutatedCursor' = 0
              ELSE
                  /\ sessionExists' = TRUE
                  /\ sessionPagesCount' = 0
                  /\ sessionSourceCursor' = 0
                  /\ reqMutatedCursor' = 0
                  /\ UNCHANGED unhandledIllegalArg
       ELSE IF sessionExists /\ p > sessionPagesCount + 1 THEN
           IF Patched THEN
               \* Patched throws SearchSessionExpiredException instead of IllegalArgumentException!
               /\ sessionExists' = FALSE
               /\ sessionPagesCount' = 0
               /\ sessionSourceCursor' = 0
               /\ reqInFlight' = TRUE
               /\ reqPage' = 1
               /\ uiPage' = 1
               /\ reqMutatedCursor' = 0
               /\ UNCHANGED unhandledIllegalArg
           ELSE
               \* Unpatched line 31: require(page == session.pages.size + 1) -> IllegalArgumentException!
               /\ unhandledIllegalArg' = TRUE
               /\ reqInFlight' = FALSE
               /\ reqPage' = p
               /\ uiPage' = p
               /\ reqMutatedCursor' = sessionSourceCursor
               /\ UNCHANGED <<sessionExists, sessionPagesCount, sessionSourceCursor>>
       ELSE
           /\ reqInFlight' = TRUE
           /\ reqPage' = p
           /\ uiPage' = p
           /\ IF ~Patched /\ ~sessionExists /\ p = 1 THEN
                  \* Unpatched eagerly inserted empty Session into sessions[key] before network finished!
                  /\ sessionExists' = TRUE
                  /\ sessionPagesCount' = 0
                  /\ sessionSourceCursor' = 0
                  /\ reqMutatedCursor' = 0
              ELSE
                  /\ reqMutatedCursor' = IF sessionExists THEN sessionSourceCursor ELSE 0
                  /\ UNCHANGED <<sessionExists, sessionPagesCount, sessionSourceCursor>>
           /\ UNCHANGED unhandledIllegalArg

\* Action 1: User starts a fresh search (page 1) on Tab 1
RunNewSearch ==
    /\ activeTab = 1
    /\ ~reqInFlight
    /\ lastLoadedSearchPage' = 0
    /\ savedSearchTabPage' = 1
    /\ savedSearchHasItems' = FALSE
    /\ sessionExists' = IF Patched THEN FALSE ELSE TRUE
    /\ sessionPagesCount' = 0
    /\ sessionSourceCursor' = 0
    /\ reqInFlight' = TRUE
    /\ reqPage' = 1
    /\ uiPage' = 1
    /\ reqMutatedCursor' = 0
    /\ UNCHANGED <<activeTab, unhandledIllegalArg>>

\* Action 2: Upstream fetch step advances cursor while request is still in flight (before supplement/expand)
InFlightUpstreamStep ==
    /\ reqInFlight = TRUE
    /\ reqPage > (IF sessionExists THEN sessionPagesCount ELSE 0)
    /\ reqMutatedCursor < reqPage
    /\ reqMutatedCursor' = reqMutatedCursor + 1
    /\ IF Patched THEN
           \* Patched mutates transactionally on local copy, NOT committing to sessionSourceCursor yet!
           UNCHANGED sessionSourceCursor
       ELSE
           \* Unpatched mutated session.sourcePage in place before completion!
           sessionSourceCursor' = reqMutatedCursor + 1
    /\ UNCHANGED <<activeTab, uiPage, lastLoadedSearchPage, savedSearchTabPage,
                   savedSearchHasItems, sessionExists, sessionPagesCount,
                   reqInFlight, reqPage, unhandledIllegalArg>>

\* Action 3: In-flight search request succeeds
SearchRequestSucceeds ==
    /\ reqInFlight = TRUE
    /\ reqInFlight' = FALSE
    /\ sessionExists' = TRUE
    /\ IF reqPage > sessionPagesCount THEN
           /\ sessionPagesCount' = reqPage
           /\ sessionSourceCursor' = reqPage
       ELSE
           UNCHANGED <<sessionPagesCount, sessionSourceCursor>>
    /\ lastLoadedSearchPage' = reqPage
    /\ reqMutatedCursor' = reqPage
    /\ UNCHANGED <<activeTab, uiPage, savedSearchTabPage, savedSearchHasItems,
                   reqPage, unhandledIllegalArg>>

\* Action 4: In-flight search request fails or is cancelled mid-flight (e.g. network error during supplement)
SearchRequestFailsMidFlight ==
    /\ reqInFlight = TRUE
    /\ reqInFlight' = FALSE
    /\ reqMutatedCursor' = sessionSourceCursor
    /\ IF lastLoadedSearchPage > 0 THEN
           uiPage' = lastLoadedSearchPage
       ELSE
           uiPage' = 1
    /\ UNCHANGED <<activeTab, lastLoadedSearchPage, savedSearchTabPage,
                   savedSearchHasItems, sessionExists, sessionPagesCount,
                   sessionSourceCursor, reqPage, unhandledIllegalArg>>

\* Action 5: User clicks "下一页" after current page is loaded
ClickNextPage ==
    /\ activeTab = 1
    /\ ~reqInFlight
    /\ lastLoadedSearchPage > 0
    /\ lastLoadedSearchPage < MaxPages
    /\ StartSearchRequest(lastLoadedSearchPage + 1)
    /\ UNCHANGED <<activeTab, lastLoadedSearchPage, savedSearchTabPage, savedSearchHasItems>>

\* Action 6: User retries current page
RetrySearch ==
    /\ activeTab = 1
    /\ ~reqInFlight
    /\ StartSearchRequest(uiPage)
    /\ UNCHANGED <<activeTab, lastLoadedSearchPage, savedSearchTabPage, savedSearchHasItems>>

\* Action 7: User switches from Tab 1 (Search) to Tab 0 (Home), cancelling any in-flight search!
SwitchToHomeTab ==
    /\ activeTab = 1
    /\ activeTab' = 0
    /\ reqInFlight' = FALSE
    /\ IF Patched THEN
           \* Patched never saves an unloaded page number with empty items in tabState[1]!
           /\ savedSearchTabPage' = IF lastLoadedSearchPage > 0 THEN lastLoadedSearchPage ELSE 1
           /\ savedSearchHasItems' = (lastLoadedSearchPage > 0)
       ELSE
           \* Unpatched saved (page = uiPage, items = emptyList()) when load was in flight!
           /\ savedSearchTabPage' = uiPage
           /\ savedSearchHasItems' = (~reqInFlight /\ lastLoadedSearchPage > 0)
    /\ UNCHANGED <<uiPage, lastLoadedSearchPage, sessionExists, sessionPagesCount,
                   sessionSourceCursor, reqPage, reqMutatedCursor, unhandledIllegalArg>>

\* Action 8: Session TTL expires while user is on Home tab (or session evicted)
ExpireSearchSession ==
    /\ ~reqInFlight
    /\ sessionExists = TRUE
    /\ sessionExists' = FALSE
    /\ sessionPagesCount' = 0
    /\ sessionSourceCursor' = 0
    /\ reqMutatedCursor' = 0
    /\ UNCHANGED <<activeTab, uiPage, lastLoadedSearchPage, savedSearchTabPage,
                   savedSearchHasItems, reqInFlight, reqPage, unhandledIllegalArg>>

\* Action 9: User switches back from Tab 0 (Home) to Tab 1 (Search)
SwitchBackToSearchTab ==
    /\ activeTab = 0
    /\ activeTab' = 1
    /\ IF savedSearchHasItems THEN
           /\ uiPage' = savedSearchTabPage
           /\ UNCHANGED <<reqInFlight, reqPage, reqMutatedCursor, sessionExists,
                          sessionPagesCount, sessionSourceCursor, unhandledIllegalArg>>
       ELSE
           StartSearchRequest(savedSearchTabPage)
    /\ UNCHANGED <<lastLoadedSearchPage, savedSearchTabPage, savedSearchHasItems>>

Next ==
    \/ RunNewSearch
    \/ InFlightUpstreamStep
    \/ SearchRequestSucceeds
    \/ SearchRequestFailsMidFlight
    \/ ClickNextPage
    \/ RetrySearch
    \/ SwitchToHomeTab
    \/ ExpireSearchSession
    \/ SwitchBackToSearchTab

Spec == Init /\ [][Next]_vars

\* =========================================================================
\* SAFETY INVARIANTS
\* =========================================================================

\* INV-1: Never crash with unhandled IllegalArgumentException on require(page == session.pages.size + 1)
NoUnhandledPaginationCrash ==
    ~unhandledIllegalArg

\* INV-2: Transactional cursor integrity — when no request is in flight, committed upstream cursor
\*        never exceeds committed pages (so cancelled/retried pages never permanently skip results!)
TransactionalCursorIntegrity ==
    (~reqInFlight) => (sessionSourceCursor = sessionPagesCount)

\* INV-3: No phantom 0-page empty session left registered in sessions[key] when idle
NoPhantomEmptySession ==
    (~reqInFlight /\ sessionExists) => (sessionPagesCount >= 1)

AllSafetyInvariants ==
    /\ TypeOK
    /\ NoUnhandledPaginationCrash
    /\ TransactionalCursorIntegrity
    /\ NoPhantomEmptySession

=============================================================================
