-------------------- MODULE ArtworkRecyclerLifecycle --------------------
(*
 * TLA+ Formal Specification of ArtworkLoader + PosterWaterfallView (mCachedViews /
 * shared RecycledViewPool) + SeriesPreview Image Binding State Machine.
 *
 * Models real operational view/pool/loader state across Catalog <-> Detail navigation,
 * RecyclerView mCachedViews scrolling, shared RecycledViewPool recycling across grids,
 * ArtworkLoader.cancelPage(clearMemory = FALSE), and SeriesPreview attach/detach.
 * Zero synthetic bug-flag booleans: all safety invariants assert direct operational
 * image/binding/owner soundness.
 *)
EXTENDS Naturals

CONSTANT Patched

Screens == {"CATALOG", "DETAIL"}
CardStates == {"ATTACHED", "CACHED_VIEW", "POOLED"}
GridOwners == {"NONE", "GRID_A", "GRID_B"}

VARIABLES
    pageOwner,          \* Monotonic ArtworkLoader page generation (1..2)
    screen,             \* "CATALOG" | "DETAIL"
    cardState,          \* "ATTACHED" | "CACHED_VIEW" | "POOLED"
    cardDrawable,       \* TRUE iff card ImageView holds a live poster Drawable
    cardBindingOwner,   \* 0 = unbound/cleared, 1..2 = active ArtworkLoader binding pageOwner
    cardBoundViewOwner, \* CardHolder.boundOwner ("NONE" | "GRID_A" | "GRID_B")
    previewAttached,    \* TRUE iff SeriesPreview is attached to window
    previewUrlSet,      \* TRUE iff SeriesPreview.show(nonNull) has recorded lastThumbUrl
    previewDrawable,    \* TRUE iff SeriesPreview thumb ImageView holds a live Bitmap
    previewPending      \* TRUE iff SeriesPreview 80ms thumbLoadRunnable is queued

vars == <<
    pageOwner, screen, cardState, cardDrawable, cardBindingOwner,
    cardBoundViewOwner, previewAttached, previewUrlSet,
    previewDrawable, previewPending
>>

TypeOK ==
    /\ pageOwner \in 1..2
    /\ screen \in Screens
    /\ cardState \in CardStates
    /\ cardDrawable \in BOOLEAN
    /\ cardBindingOwner \in 0..2
    /\ cardBoundViewOwner \in GridOwners
    /\ previewAttached \in BOOLEAN
    /\ previewUrlSet \in BOOLEAN
    /\ previewDrawable \in BOOLEAN
    /\ previewPending \in BOOLEAN

Init ==
    /\ pageOwner = 1
    /\ screen = "CATALOG"
    /\ cardState = "ATTACHED"
    /\ cardDrawable = TRUE
    /\ cardBindingOwner = 1
    /\ cardBoundViewOwner = "GRID_A"
    /\ previewAttached = TRUE
    /\ previewUrlSet = FALSE
    /\ previewDrawable = FALSE
    /\ previewPending = FALSE

\* Action 1: Async poster decode finishes for an attached card bound to the current page
CardDecodeCompletes ==
    /\ screen = "CATALOG"
    /\ cardState = "ATTACHED"
    /\ cardBindingOwner = pageOwner
    /\ ~cardDrawable
    /\ cardDrawable' = TRUE
    /\ UNCHANGED <<pageOwner, screen, cardState, cardBindingOwner, cardBoundViewOwner,
                   previewAttached, previewUrlSet, previewDrawable, previewPending>>

\* Action 2: User scrolls card offscreen into RecyclerView.mCachedViews (view detached, holder NOT recycled)
ScrollCardToCachedViews ==
    /\ screen = "CATALOG"
    /\ cardState = "ATTACHED"
    /\ cardState' = "CACHED_VIEW"
    /\ UNCHANGED <<pageOwner, screen, cardDrawable, cardBindingOwner, cardBoundViewOwner,
                   previewAttached, previewUrlSet, previewDrawable, previewPending>>

\* Action 3: RecyclerView evicts mCachedViews holder into shared RecycledViewPool (onViewRecycled)
RecycleCardToSharedPool ==
    /\ cardState = "CACHED_VIEW"
    /\ cardState' = "POOLED"
    /\ cardDrawable' = FALSE
    /\ cardBindingOwner' = 0
    /\ cardBoundViewOwner' = IF Patched THEN "NONE" ELSE cardBoundViewOwner
    /\ UNCHANGED <<pageOwner, screen, previewAttached, previewUrlSet,
                   previewDrawable, previewPending>>

\* Action 4: Another tab/grid binds the pooled holder onto GRID_B (onBindViewHolder)
BindPooledCardOnGridB ==
    /\ screen = "CATALOG"
    /\ cardState = "POOLED"
    /\ cardState' = "ATTACHED"
    /\ cardBoundViewOwner' = "GRID_B"
    /\ cardBindingOwner' = pageOwner
    /\ cardDrawable' = FALSE
    /\ UNCHANGED <<pageOwner, screen, previewAttached, previewUrlSet,
                   previewDrawable, previewPending>>

\* Action 5: SeriesPreview.show(series) starts debounced load or hits RAM cache
PreviewShowSeries(ramHit) ==
    /\ screen = "CATALOG"
    /\ previewAttached = TRUE
    /\ previewUrlSet' = TRUE
    /\ IF ramHit THEN
           /\ previewDrawable' = TRUE
           /\ previewPending' = FALSE
       ELSE
           /\ previewDrawable' = FALSE
           /\ previewPending' = TRUE
    /\ UNCHANGED <<pageOwner, screen, cardState, cardDrawable, cardBindingOwner,
                   cardBoundViewOwner, previewAttached>>

\* Action 6: SeriesPreview 80ms debounced thumb load completes while attached
PreviewLoadCompletes ==
    /\ screen = "CATALOG"
    /\ previewAttached = TRUE
    /\ previewPending = TRUE
    /\ previewDrawable' = TRUE
    /\ previewPending' = FALSE
    /\ UNCHANGED <<pageOwner, screen, cardState, cardDrawable, cardBindingOwner,
                   cardBoundViewOwner, previewAttached, previewUrlSet>>

\* Action 7: Navigate Catalog -> Detail: detaches catalogShell and runs ArtworkLoader.cancelPage(clearMemory = false)
\* cancelPage clears ImageView drawable & unbinds ALL tracked bindings (including offscreen mCachedViews!).
NavigateCatalogToDetail ==
    /\ screen = "CATALOG"
    /\ pageOwner < 2
    /\ screen' = "DETAIL"
    /\ pageOwner' = pageOwner + 1
    /\ cardDrawable' = FALSE
    /\ cardBindingOwner' = 0
    /\ previewAttached' = FALSE
    /\ previewDrawable' = FALSE
    /\ previewPending' = FALSE
    /\ UNCHANGED <<cardState, cardBoundViewOwner, previewUrlSet>>

\* Action 8: Return Detail -> Catalog: re-attaches catalogShell and runs rebindMissingCovers() on attached children
\* Note: rebindMissingCovers() only iterates recyclerView.childCount (NOT mCachedViews!).
ReturnDetailToCatalog(previewRamHit) ==
    /\ screen = "DETAIL"
    /\ screen' = "CATALOG"
    /\ previewAttached' = TRUE
    /\ IF cardState = "ATTACHED" THEN
           cardBindingOwner' = pageOwner
       ELSE
           UNCHANGED cardBindingOwner
    /\ IF previewUrlSet /\ ~previewDrawable THEN
           IF Patched THEN
               \* Patched: SeriesPreview.onAttachedToWindow() restores from RAM or re-posts thumbLoadRunnable
               IF previewRamHit THEN
                   /\ previewDrawable' = TRUE
                   /\ previewPending' = FALSE
               ELSE
                   /\ previewDrawable' = FALSE
                   /\ previewPending' = TRUE
           ELSE
               \* Unpatched BUG-A2: no onAttachedToWindow recovery -> hero thumb stays blank!
               UNCHANGED <<previewDrawable, previewPending>>
       ELSE
           UNCHANGED <<previewDrawable, previewPending>>
    /\ UNCHANGED <<pageOwner, cardState, cardDrawable, cardBoundViewOwner, previewUrlSet>>

\* Action 9: User scrolls back to a cached mCachedViews card (onViewAttachedToWindow WITHOUT onBindViewHolder)
ScrollCachedCardIntoView(ramHit) ==
    /\ screen = "CATALOG"
    /\ cardState = "CACHED_VIEW"
    /\ cardState' = "ATTACHED"
    /\ IF ~cardDrawable /\ cardBoundViewOwner # "NONE" THEN
           IF Patched THEN
               \* Patched BUG-A1: CardAdapter.onViewAttachedToWindow rebinds cleared cover (0ms RAM hit or load)
               /\ cardBindingOwner' = pageOwner
               /\ cardDrawable' = ramHit
           ELSE
               \* Unpatched BUG-A1: mCachedViews holder re-attaches permanently blank after cancelPage()!
               UNCHANGED <<cardDrawable, cardBindingOwner>>
       ELSE
           UNCHANGED <<cardDrawable, cardBindingOwner>>
    /\ UNCHANGED <<pageOwner, screen, cardBoundViewOwner, previewAttached,
                   previewUrlSet, previewDrawable, previewPending>>

Next ==
    \/ CardDecodeCompletes
    \/ ScrollCardToCachedViews
    \/ RecycleCardToSharedPool
    \/ BindPooledCardOnGridB
    \/ \E hit \in BOOLEAN : PreviewShowSeries(hit)
    \/ PreviewLoadCompletes
    \/ NavigateCatalogToDetail
    \/ \E hit \in BOOLEAN : ReturnDetailToCatalog(hit)
    \/ \E hit \in BOOLEAN : ScrollCachedCardIntoView(hit)

Spec == Init /\ [][Next]_vars

\* =========================================================================
\* SAFETY INVARIANTS (Pure Operational Predicates — Zero Synthetic Flags)
\* =========================================================================

\* INV-1 (BUG-A1): Every attached catalog card either displays a bitmap or has an active current-page load
NoBlankAttachedCard ==
    (screen = "CATALOG" /\ cardState = "ATTACHED") =>
        (cardDrawable \/ cardBindingOwner = pageOwner)

\* INV-2: Every recycled ViewHolder in shared RecycledViewPool has its boundOwner cleared
NoCrossGridOwnerLeak ==
    (cardState = "POOLED") => (cardBoundViewOwner = "NONE")

\* INV-3 (BUG-A2): Every attached SeriesPreview with a selected series either displays its bitmap or is loading it
NoBlankAttachedPreview ==
    (screen = "CATALOG" /\ previewAttached /\ previewUrlSet) =>
        (previewDrawable \/ previewPending)

AllSafetyInvariants ==
    /\ TypeOK
    /\ NoBlankAttachedCard
    /\ NoCrossGridOwnerLeak
    /\ NoBlankAttachedPreview

=============================================================================
