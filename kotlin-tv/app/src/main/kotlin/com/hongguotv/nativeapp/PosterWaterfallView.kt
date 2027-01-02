// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.hongguotv.core.Series

/**
 * Reusable zero-jank Android TV horizontal intelligence-brick waterfall backed by RecyclerView + TvGridLayoutManager:
 * - Direction C Skeleton (3x4 = 12 complete bricks at 1.0x, 3x3 = 9 at 1.4x) + Direction A Pine-Slate Darkroom palette
 * - Pre-computed fixed cover & brick dimensions (0 OnGlobalLayoutListener passes, 0 fitArtwork() relayouts)
 * - Shared RecycledViewPool + itemAnimator = null + stable IDs (0 View inflation on channel/tab switches)
 * - Strict 4-edge TV D-pad focus clamping + zero-overlap cover/rank layout + mCachedViews cover recovery
 */
class PosterWaterfallView(
    context: Context,
    private val columns: Int = 3,
    private val reservedWidthDp: Int = 64,
    private val gapDp: Int = 10,
    private val verticalChromeDp: Int = 76,
    private val loadCover: (ImageView, String, Int, Int, Int) -> Unit,
    sharedPool: RecyclerView.RecycledViewPool? = null,
    private val clearCover: ((ImageView) -> Unit)? = null,
    private val targetRows: Int = if (context.resources.configuration.fontScale > 1.2f) 3 else 4,
    private val pillarColor: Int = TvStyle.accent,
    private val comicArtwork: Boolean = false,
) : FrameLayout(context) {

    data class CardItem(
        val key: String,
        val series: Series,
        val badgeText: String,
        val badgeAccent: Boolean = false,
        val rankNumber: Int? = null,
        val rankLabel: String? = null,
        val progress: Int? = null,
        val contentDesc: String = series.title,
        val resume: Boolean = false,
        val badgeUrgent: Boolean = false,
    )

    var onCardFocused: ((CardItem, Int, View) -> Unit)? = null
    var onCardClicked: ((CardItem, View) -> Unit)? = null
    var onCardLongClicked: ((CardItem, View) -> Unit)? = null
    var onNearBottom: ((Int, Int) -> Unit)? = null
    var onLeftEdgeFocus: (() -> View?)? = null
    var onTopEdgeFocus: (() -> View?)? = null
    var onBottomEdgeFocus: (() -> View?)? = null

    private val density = resources.displayMetrics.density
    private val fontScale = resources.configuration.fontScale
    private fun dp(n: Int) = (n * density).toInt()

    private val gapPx = dp(gapDp)
    private val halfGapPx = gapPx / 2
    private val rowGapPx = dp(if (fontScale > 1.2f) 7 else 6)

    val brickHeightPx: Int
    val posterWidthPx: Int
    val posterHeightPx: Int
    private val estimatedRowHeightPx: Int
    private val compactBrick: Boolean

    private val items = ArrayList<CardItem>(64)
    private var lastFocusedKey = ""
    private var lastFocusedIndex = 0
    private var suppressFocusCallbacks = false
    private var pendingLayoutAfterSubmit = false
    private var submitGen = 0L

    private val emptyView = TextView(context).apply {
        textSize = 16f
        setTextColor(TvStyle.muted)
        includeFontPadding = false
        setPadding(dp(8), dp(28), dp(8), dp(16))
        visibility = GONE
    }

    private val gridLayoutManager: TvGridLayoutManager
    private val cardAdapter: CardAdapter

    val recyclerView: RecyclerView

    init {
        val screenH = resources.displayMetrics.heightPixels
        val usableH = (screenH * 0.90f - dp(verticalChromeDp)).toInt().coerceAtLeast(dp(260))
        val rows = targetRows.coerceIn(2, 4)
        val rawBrickH = (usableH - rowGapPx * (rows - 1)) / rows
        val minBrickH = dp(if (fontScale > 1.2f) 114 else 88)
        val maxBrickH = dp(if (fontScale > 1.2f) 136 else 104)
        brickHeightPx = rawBrickH.coerceIn(minBrickH, maxBrickH)
        compactBrick = brickHeightPx < dp(94)
        posterHeightPx = (brickHeightPx - dp(8)).coerceAtLeast(dp(80))
        posterWidthPx = if (comicArtwork) {
            dp(86)
        } else {
            (posterHeightPx * TvStyle.POSTER_ASPECT).toInt().coerceIn(dp(60), dp(74))
        }
        estimatedRowHeightPx = brickHeightPx + rowGapPx

        gridLayoutManager = TvGridLayoutManager(context, columns)
        cardAdapter = CardAdapter()
        recyclerView = RecyclerView(context).apply {
            layoutManager = gridLayoutManager
            adapter = cardAdapter
            itemAnimator = null
            setHasFixedSize(true)
            setItemViewCacheSize(4)
            if (sharedPool != null) setRecycledViewPool(sharedPool)
            isFocusable = false
            isFocusableInTouchMode = false
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            clipToPadding = false
            clipChildren = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setPadding(0, 0, 0, dp(2))
            addItemDecoration(object : RecyclerView.ItemDecoration() {
                override fun getItemOffsets(
                    outRect: Rect,
                    view: View,
                    parent: RecyclerView,
                    state: RecyclerView.State,
                ) {
                    val pos = parent.getChildAdapterPosition(view)
                    if (pos == RecyclerView.NO_POSITION) return
                    val col = pos % columns
                    outRect.left = if (col == 0) 0 else halfGapPx
                    outRect.right = if (col == columns - 1) 0 else halfGapPx
                    outRect.bottom = rowGapPx
                }
            })
        }
        addView(recyclerView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(emptyView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    private fun stableIdFor(key: String): Long {
        var h = -3750763034362895579L // FNV-1a 64-bit offset basis
        for (i in 0 until key.length) {
            h = h xor key[i].code.toLong()
            h *= 1099511628211L
        }
        return h
    }

    private fun triggerNearBottomIfNeeded(focusedPos: Int) {
        if (items.isEmpty()) return
        val totalRows = (items.size + columns - 1) / columns
        val row = focusedPos / columns
        if (row >= (totalRows - 3).coerceAtLeast(0)) {
            onNearBottom?.invoke(focusedPos, items.size)
        }
    }

    fun submitItems(
        newItems: List<CardItem>,
        focusKey: String? = null,
        scrollPos: Int = 0,
        requestFocus: Boolean = false,
        emptyText: String? = null,
    ) {
        submitGen++
        suppressFocusCallbacks = true
        items.clear()
        items.addAll(newItems)
        if (items.isEmpty()) {
            lastFocusedKey = ""
            lastFocusedIndex = 0
            recyclerView.visibility = GONE
            emptyView.text = emptyText.orEmpty()
            emptyView.visibility = if (emptyText.isNullOrBlank()) GONE else VISIBLE
            cardAdapter.notifyDataSetChanged()
            suppressFocusCallbacks = false
            return
        }
        emptyView.visibility = GONE
        recyclerView.visibility = VISIBLE
        val resolvedIndex = when {
            !focusKey.isNullOrBlank() -> items.indexOfFirst { it.key == focusKey }.takeIf { it >= 0 }
                ?: scrollPos.coerceIn(0, items.lastIndex)
            lastFocusedKey.isNotBlank() -> items.indexOfFirst { it.key == lastFocusedKey }.takeIf { it >= 0 }
                ?: scrollPos.coerceIn(0, items.lastIndex)
            else -> scrollPos.coerceIn(0, items.lastIndex)
        }
        lastFocusedIndex = resolvedIndex
        lastFocusedKey = items[resolvedIndex].key
        pendingLayoutAfterSubmit = true
        cardAdapter.notifyDataSetChanged()
        gridLayoutManager.scrollToPositionWithOffset(resolvedIndex, 0)
        suppressFocusCallbacks = false
        if (requestFocus) {
            requestCardFocus(lastFocusedKey, deferForLayout = true)
        } else {
            recyclerView.post { pendingLayoutAfterSubmit = false }
        }
    }

    /** Incremental zero-jank append: never rebuilds existing ViewHolders or disrupts last-row focus. */
    fun appendItems(added: List<CardItem>) {
        if (added.isEmpty()) return
        val start = items.size
        items.addAll(added)
        if (start == 0) {
            emptyView.visibility = GONE
            recyclerView.visibility = VISIBLE
            lastFocusedIndex = 0
            lastFocusedKey = items[0].key
        }
        cardAdapter.notifyItemRangeInserted(start, added.size)
    }

    fun setEmptyMessage(message: String?) {
        if (items.isEmpty()) {
            emptyView.text = message.orEmpty()
            emptyView.visibility = if (message.isNullOrBlank()) GONE else VISIBLE
            recyclerView.visibility = GONE
        }
    }

    fun updateItemBadge(key: String, badgeText: String, badgeAccent: Boolean? = null) {
        val idx = items.indexOfFirst { it.key == key }
        if (idx < 0) return
        val cur = items[idx]
        val nextAccent = badgeAccent ?: cur.badgeAccent
        val nextUrgent = badgeText.contains("新增")
        if (cur.badgeText == badgeText && cur.badgeAccent == nextAccent && cur.badgeUrgent == nextUrgent) return
        items[idx] = cur.copy(badgeText = badgeText, badgeAccent = nextAccent, badgeUrgent = nextUrgent)
        val holder = recyclerView.findViewHolderForAdapterPosition(idx) as? CardHolder
        if (holder != null) {
            bindBadgeVisual(holder, items[idx])
        } else {
            cardAdapter.notifyItemChanged(idx)
        }
    }

    /** Re-binds artwork only for currently attached visible holders (0 ms RAM cache hit on shell re-attach). */
    fun rebindMissingCovers() {
        for (i in 0 until recyclerView.childCount) {
            val child = recyclerView.getChildAt(i) ?: continue
            val holder = recyclerView.getChildViewHolder(child) as? CardHolder ?: continue
            val pos = holder.bindingAdapterPosition
            if (pos in items.indices) {
                val item = items[pos]
                val priority = if (holder.card.hasFocus()) ArtworkLoader.PRIORITY_FOCUSED else ArtworkLoader.PRIORITY_VISIBLE
                loadCover(holder.image, item.series.cover, priority, posterWidthPx, posterHeightPx)
            }
        }
    }

    fun requestCardFocus(preferredKey: String? = null, deferForLayout: Boolean = false): Boolean {
        if (items.isEmpty()) return false
        val targetIndex = when {
            !preferredKey.isNullOrBlank() -> items.indexOfFirst { it.key == preferredKey }.takeIf { it >= 0 }
            lastFocusedKey.isNotBlank() -> items.indexOfFirst { it.key == lastFocusedKey }.takeIf { it >= 0 }
            else -> null
        } ?: lastFocusedIndex.coerceIn(0, items.lastIndex)
        lastFocusedIndex = targetIndex
        lastFocusedKey = items[targetIndex].key
        val existing = recyclerView.findViewHolderForAdapterPosition(targetIndex)?.itemView
        if (!deferForLayout && !pendingLayoutAfterSubmit && !recyclerView.isLayoutRequested && existing != null && existing.isAttachedToWindow) {
            return existing.requestFocus()
        }
        gridLayoutManager.scrollToPositionWithOffset(targetIndex, 0)
        recyclerView.post {
            pendingLayoutAfterSubmit = false
            if (!isAttachedToWindow || targetIndex !in items.indices) return@post
            recyclerView.findViewHolderForAdapterPosition(targetIndex)?.itemView?.requestFocus()
        }
        return true
    }

    fun isInDeepScroll(): Boolean {
        val idx = captureFocusedIndex()
        return idx >= columns
    }

    fun scrollToTopAndFocusFirst(): Boolean {
        if (items.isEmpty()) return false
        lastFocusedIndex = 0
        lastFocusedKey = items[0].key
        gridLayoutManager.scrollToPositionWithOffset(0, 0)
        return requestCardFocus(lastFocusedKey, deferForLayout = true)
    }

    fun firstFocusableId(): Int {
        if (items.isEmpty()) return View.NO_ID
        val idx = items.indexOfFirst { it.key == lastFocusedKey }.takeIf { it >= 0 } ?: 0
        val holder = recyclerView.findViewHolderForAdapterPosition(idx)
            ?: recyclerView.getChildAt(0)?.let { recyclerView.getChildViewHolder(it) }
        return holder?.itemView?.id ?: View.NO_ID
    }

    fun captureFocusedIndex(): Int {
        val focused = recyclerView.focusedChild
        if (focused != null) {
            val pos = recyclerView.getChildAdapterPosition(focused)
            if (pos in items.indices) {
                lastFocusedIndex = pos
                lastFocusedKey = items[pos].key
                return pos
            }
        }
        return lastFocusedIndex.coerceIn(0, (items.size - 1).coerceAtLeast(0))
    }

    fun captureFocusedKey(): String {
        val idx = captureFocusedIndex()
        return items.getOrNull(idx)?.key ?: lastFocusedKey
    }

    fun currentItemCount(): Int = items.size
    fun getItem(index: Int): CardItem? = items.getOrNull(index)
    fun getItemByKey(key: String): CardItem? = items.firstOrNull { it.key == key }
    fun columnCount(): Int = columns

    private class CardHolder(
        val card: LinearLayout,
        val artwork: FrameLayout,
        val image: ImageView,
        val rankBadge: TextView,
        val rankTop3Bg: Drawable,
        val rankNormalBg: Drawable,
        val urgentBadgeBg: Drawable,
        val title: TextView,
        val badge: TextView,
        val tags: TextView,
        val progressBar: ProgressBar,
    ) : RecyclerView.ViewHolder(card) {
        var boundOwner: PosterWaterfallView? = null
    }

    private fun bindBadgeVisual(holder: CardHolder, item: CardItem) {
        val textVal = item.badgeText
        val isUrgent = item.badgeUrgent || textVal.contains("新增")
        holder.badge.text = textVal
        when {
            isUrgent -> {
                holder.badge.background = holder.urgentBadgeBg
                holder.badge.setTextColor(TvStyle.text)
                holder.badge.setPadding(dp(5), dp(1), dp(5), dp(1))
            }
            item.badgeAccent || item.resume -> {
                holder.badge.background = null
                holder.badge.setTextColor(TvStyle.accent)
                holder.badge.setPadding(0, 0, 0, 0)
            }
            else -> {
                holder.badge.background = null
                holder.badge.setTextColor(TvStyle.muted)
                holder.badge.setPadding(0, 0, 0, 0)
            }
        }
    }

    private fun handleCardClick(holder: CardHolder) {
        val pos = holder.bindingAdapterPosition
        if (pos in items.indices) {
            val item = items[pos]
            lastFocusedIndex = pos
            lastFocusedKey = item.key
            onCardClicked?.invoke(item, holder.card)
        }
    }

    private fun handleCardLongClick(holder: CardHolder): Boolean {
        val pos = holder.bindingAdapterPosition
        if (pos in items.indices) {
            val item = items[pos]
            lastFocusedIndex = pos
            lastFocusedKey = item.key
            onCardLongClicked?.invoke(item, holder.card)
            return true
        }
        return false
    }

    private fun handleCardFocus(holder: CardHolder, focused: Boolean) {
        TvStyle.applyFocusElevation(holder.card, focused)
        if (focused && !suppressFocusCallbacks) {
            val pos = holder.bindingAdapterPosition
            if (pos in items.indices) {
                val item = items[pos]
                lastFocusedIndex = pos
                lastFocusedKey = item.key
                if (holder.image.drawable == null) {
                    loadCover(holder.image, item.series.cover, ArtworkLoader.PRIORITY_FOCUSED, posterWidthPx, posterHeightPx)
                }
                onCardFocused?.invoke(item, pos, holder.card)
                triggerNearBottomIfNeeded(pos)
            }
        }
    }

    private inner class CardAdapter : RecyclerView.Adapter<CardHolder>() {
        init {
            setHasStableIds(true)
        }

        override fun getItemCount(): Int = items.size

        override fun getItemId(position: Int): Long = stableIdFor(items[position].key)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CardHolder {
            val ctx = parent.context
            val card = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                id = View.generateViewId()
                isFocusable = true
                isFocusableInTouchMode = true
                setPadding(dp(8), dp(4), dp(8), dp(4))
                background = TvStyle.brickBackground(ctx, pillarColor)
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    brickHeightPx,
                )
            }
            val artwork = FrameLayout(ctx)
            card.addView(artwork, LinearLayout.LayoutParams(posterWidthPx, posterHeightPx))
            val image = FixedSizeImageView(ctx, fixedBounds = true).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                background = TvStyle.shape(ctx, TvStyle.coverMatte, radius = TvStyle.RADIUS_SM, borderDp = 0)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            artwork.addView(image, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

            val infoCol = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
            }
            card.addView(
                infoCol,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { leftMargin = dp(9) },
            )

            val title = TextView(ctx).apply {
                textSize = if (compactBrick) 14.5f else 15f
                setTextColor(TvStyle.text)
                includeFontPadding = false
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }
            infoCol.addView(title, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

            val statusRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val rankTop3Bg = TvStyle.shape(ctx, TvStyle.accent, radius = 4, borderDp = 0)
            val rankNormalBg = TvStyle.shape(ctx, TvStyle.raised, TvStyle.outline, radius = 4, borderDp = TvStyle.HAIRLINE_DP)
            val urgentBadgeBg = TvStyle.urgentBadgeBackground(ctx)
            val rankBadge = TextView(ctx).apply {
                textSize = TvStyle.TEXT_BADGE_SP
                includeFontPadding = false
                typeface = Typeface.MONOSPACE
                setPadding(dp(5), dp(1), dp(5), dp(1))
                visibility = View.GONE
            }
            statusRow.addView(
                rankBadge,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    rightMargin = dp(5)
                },
            )
            val badge = TextView(ctx).apply {
                textSize = TvStyle.TEXT_BADGE_SP
                setTextColor(TvStyle.muted)
                includeFontPadding = false
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            statusRow.addView(badge, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            infoCol.addView(
                statusRow,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(3)
                },
            )

            val tags = TextView(ctx).apply {
                textSize = TvStyle.TEXT_BADGE_SP
                setTextColor(TvStyle.muted)
                includeFontPadding = false
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            infoCol.addView(
                tags,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(2)
                },
            )

            val progressBar = ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                progressTintList = ColorStateList.valueOf(TvStyle.accent)
                progressBackgroundTintList = ColorStateList.valueOf(TvStyle.outline)
                visibility = View.GONE
            }
            infoCol.addView(
                progressBar,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)).apply { topMargin = dp(3) },
            )

            val holder = CardHolder(
                card = card,
                artwork = artwork,
                image = image,
                rankBadge = rankBadge,
                rankTop3Bg = rankTop3Bg,
                rankNormalBg = rankNormalBg,
                urgentBadgeBg = urgentBadgeBg,
                title = title,
                badge = badge,
                tags = tags,
                progressBar = progressBar,
            )
            card.setOnClickListener { holder.boundOwner?.handleCardClick(holder) }
            card.setOnLongClickListener { holder.boundOwner?.handleCardLongClick(holder) == true }
            card.setOnKeyListener { _, keyCode, event ->
                val owner = holder.boundOwner ?: return@setOnKeyListener false
                val pos = holder.bindingAdapterPosition
                if (pos !in owner.items.indices) return@setOnKeyListener false
                when (keyCode) {
                    KeyEvent.KEYCODE_MENU -> {
                        if (event.action == KeyEvent.ACTION_UP) owner.handleCardLongClick(holder)
                        true
                    }
                    else -> false
                }
            }
            card.setOnFocusChangeListener { _, focused ->
                val owner = holder.boundOwner
                if (owner != null) owner.handleCardFocus(holder, focused)
                else TvStyle.applyFocusElevation(card, focused)
            }
            return holder
        }

        override fun onBindViewHolder(holder: CardHolder, position: Int) {
            holder.boundOwner = this@PosterWaterfallView
            val cardLp = holder.card.layoutParams
            if (cardLp != null && cardLp.height != brickHeightPx) {
                cardLp.height = brickHeightPx
                holder.card.layoutParams = cardLp
            }
            val artLp = holder.artwork.layoutParams
            if (artLp != null && (artLp.width != posterWidthPx || artLp.height != posterHeightPx)) {
                artLp.width = posterWidthPx
                artLp.height = posterHeightPx
                holder.artwork.layoutParams = artLp
            }
            val item = items[position]
            holder.card.tag = item.key
            holder.card.contentDescription = item.contentDesc
            holder.title.text = item.series.title
            bindBadgeVisual(holder, item)
            val rankLabel = item.rankLabel
            if (rankLabel != null) {
                val isTop3 = (item.rankNumber ?: Int.MAX_VALUE) <= 3
                holder.rankBadge.text = rankLabel
                holder.rankBadge.setTextColor(if (isTop3) TvStyle.onAccent else TvStyle.text)
                holder.rankBadge.background = if (isTop3) holder.rankTop3Bg else holder.rankNormalBg
                holder.rankBadge.visibility = View.VISIBLE
            } else {
                holder.rankBadge.visibility = View.GONE
            }
            val rawTags = item.series.tags.trim()
            if (rawTags.isNotEmpty()) {
                holder.tags.text = rawTags
                holder.tags.visibility = View.VISIBLE
            } else {
                holder.tags.text = ""
                holder.tags.visibility = View.GONE
            }
            val prog = item.progress
            if (prog != null && prog > 0) {
                holder.progressBar.progress = prog
                holder.progressBar.visibility = View.VISIBLE
            } else {
                holder.progressBar.visibility = View.GONE
            }
            val priority = if (holder.card.hasFocus()) ArtworkLoader.PRIORITY_FOCUSED else ArtworkLoader.PRIORITY_VISIBLE
            loadCover(holder.image, item.series.cover, priority, posterWidthPx, posterHeightPx)
        }

        override fun onViewAttachedToWindow(holder: CardHolder) {
            super.onViewAttachedToWindow(holder)
            if (holder.boundOwner === this@PosterWaterfallView && holder.image.drawable == null) {
                val pos = holder.bindingAdapterPosition
                if (pos in items.indices) {
                    val item = items[pos]
                    if (item.series.cover.isNotBlank()) {
                        val priority = if (holder.card.hasFocus()) ArtworkLoader.PRIORITY_FOCUSED else ArtworkLoader.PRIORITY_VISIBLE
                        loadCover(holder.image, item.series.cover, priority, posterWidthPx, posterHeightPx)
                    }
                }
            }
        }

        override fun onViewRecycled(holder: CardHolder) {
            holder.boundOwner = null
            holder.card.tag = null
            clearCover?.invoke(holder.image) ?: holder.image.setImageDrawable(null)
            super.onViewRecycled(holder)
        }
    }

    private inner class TvGridLayoutManager(context: Context, spanCount: Int) : GridLayoutManager(context, spanCount) {
        @Deprecated("Deprecated in RecyclerView")
        override fun calculateExtraLayoutSpace(state: RecyclerView.State, extraLayoutSpace: IntArray) {
            extraLayoutSpace[0] = 0
            extraLayoutSpace[1] = (estimatedRowHeightPx / 2).coerceAtLeast(dp(120))
        }

        override fun onInterceptFocusSearch(focused: View, direction: Int): View? {
            val itemView = findContainingItemView(focused) ?: return super.onInterceptFocusSearch(focused, direction)
            val pos = getPosition(itemView)
            val count = itemCount
            if (pos == RecyclerView.NO_POSITION || count <= 0) return focused
            val span = spanCount.coerceAtLeast(1)
            return when (direction) {
                View.FOCUS_LEFT -> {
                    if (pos % span == 0) {
                        onLeftEdgeFocus?.invoke() ?: focused
                    } else {
                        findViewByPosition(pos - 1) ?: focused
                    }
                }
                View.FOCUS_RIGHT -> {
                    if (pos % span == span - 1 || pos == count - 1) {
                        focused
                    } else {
                        findViewByPosition(pos + 1) ?: focused
                    }
                }
                View.FOCUS_UP -> {
                    if (pos < span) {
                        onTopEdgeFocus?.invoke() ?: focused
                    } else {
                        val targetPos = pos - span
                        findViewByPosition(targetPos) ?: run {
                            val gen = submitGen
                            scrollToPositionWithOffset(targetPos, 0)
                            recyclerView.post {
                                if (isAttachedToWindow && submitGen == gen && targetPos in items.indices) {
                                    recyclerView.findViewHolderForAdapterPosition(targetPos)?.itemView?.requestFocus()
                                }
                            }
                            focused
                        }
                    }
                }
                View.FOCUS_DOWN -> {
                    val lastRow = (count - 1) / span
                    val currentRow = pos / span
                    if (currentRow >= lastRow) {
                        triggerNearBottomIfNeeded(pos)
                        onBottomEdgeFocus?.invoke() ?: focused
                    } else {
                        val targetPos = minOf(pos + span, count - 1)
                        findViewByPosition(targetPos) ?: run {
                            val gen = submitGen
                            scrollToPositionWithOffset(targetPos, (recyclerView.height - estimatedRowHeightPx).coerceAtLeast(0))
                            recyclerView.post {
                                if (isAttachedToWindow && submitGen == gen && targetPos in items.indices) {
                                    recyclerView.findViewHolderForAdapterPosition(targetPos)?.itemView?.requestFocus()
                                }
                            }
                            focused
                        }
                    }
                }
                else -> super.onInterceptFocusSearch(focused, direction)
            }
        }
    }
}
