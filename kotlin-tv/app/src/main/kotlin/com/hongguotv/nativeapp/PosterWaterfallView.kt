// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Rect
import android.graphics.Typeface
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
 * Reusable zero-jank Android TV poster waterfall backed by RecyclerView + TvGridLayoutManager:
 * - Pre-computed fixed poster dimensions (0 OnGlobalLayoutListener passes, 0 fitArtwork() relayouts)
 * - Shared RecycledViewPool + itemAnimator = null + stable IDs (0 View inflation on channel/tab switches)
 * - Strict 4-edge TV D-pad focus clamping so rapid scrolling or last-row appends never lose focus
 * - Exact card -> FrameLayout -> ImageView hierarchy and Cinema Obsidian M1-M6 design compliance
 */
class PosterWaterfallView(
    context: Context,
    private val columns: Int,
    private val reservedWidthDp: Int,
    private val gapDp: Int = 12,
    private val verticalChromeDp: Int = 180,
    private val loadCover: (ImageView, String, Int, Int, Int) -> Unit,
    sharedPool: RecyclerView.RecycledViewPool? = null,
    private val clearCover: ((ImageView) -> Unit)? = null,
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
    private fun spPx(sp: Float) = (sp * fontScale * density)

    private val gapPx = dp(gapDp)
    private val halfGapPx = gapPx / 2
    private val rowGapPx = dp(10)

    private val posterWidthPx: Int
    private val posterHeightPx: Int
    private val estimatedRowHeightPx: Int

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
        val screenW = resources.displayMetrics.widthPixels
        val screenH = resources.displayMetrics.heightPixels
        val usableW = (screenW * 0.90f - dp(reservedWidthDp)).toInt().coerceAtLeast(dp(320))
        val cardW = ((usableW - gapPx * (columns - 1)) / columns).coerceAtLeast(dp(80))
        posterWidthPx = (cardW - dp(12)).coerceAtLeast(dp(64))
        val desiredPosterH = (posterWidthPx / TvStyle.POSTER_ASPECT).toInt()
        val usableH = (screenH * 0.90f - dp(verticalChromeDp)).toInt().coerceAtLeast(dp(180))
        val captionEstPx = (
            dp(15) +
                (2f * spPx(14f) * 1.25f).toInt() +
                dp(7) +
                maxOf(dp(19), (spPx(TvStyle.TEXT_BADGE_SP) * 1.25f).toInt()) +
                dp(10)
            )
        val minPosterH = dp(88)
        posterHeightPx = minOf(desiredPosterH, maxOf(minPosterH, usableH - captionEstPx))
        estimatedRowHeightPx = posterHeightPx + captionEstPx + rowGapPx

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
            setPadding(dp(2), dp(4), dp(2), dp(8))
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
        if (cur.badgeText == badgeText && cur.badgeAccent == nextAccent) return
        items[idx] = cur.copy(badgeText = badgeText, badgeAccent = nextAccent)
        val holder = recyclerView.findViewHolderForAdapterPosition(idx) as? CardHolder
        if (holder != null) {
            holder.badge.text = badgeText
            holder.badge.setTextColor(if (nextAccent) TvStyle.accent else TvStyle.muted)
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
        val rankTop3Bg: android.graphics.drawable.Drawable,
        val rankNormalBg: android.graphics.drawable.Drawable,
        val title: TextView,
        val badge: TextView,
        val progressBar: ProgressBar,
    ) : RecyclerView.ViewHolder(card) {
        var boundOwner: PosterWaterfallView? = null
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
                orientation = LinearLayout.VERTICAL
                id = View.generateViewId()
                isFocusable = true
                isFocusableInTouchMode = true
                setPadding(dp(6), dp(6), dp(6), dp(9))
                background = TvStyle.cardBackground(ctx)
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
            }
            val artwork = FrameLayout(ctx)
            card.addView(artwork, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, posterHeightPx))
            val image = FixedSizeImageView(ctx, fixedBounds = true).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                background = TvStyle.shape(ctx, TvStyle.background, radius = TvStyle.RADIUS_SM, borderDp = 0)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            artwork.addView(image, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            val rankTop3Bg = TvStyle.shape(ctx, TvStyle.accent, radius = TvStyle.RADIUS_SM, borderDp = 0)
            val rankNormalBg = TvStyle.shape(ctx, TvStyle.surface, TvStyle.outline, radius = TvStyle.RADIUS_SM, borderDp = TvStyle.HAIRLINE_DP)
            val rankBadge = TextView(ctx).apply {
                textSize = 15f
                includeFontPadding = false
                setTypeface(null, Typeface.BOLD)
                setPadding(dp(8), dp(5), dp(8), dp(5))
                visibility = View.GONE
            }
            artwork.addView(
                rankBadge,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.START,
                ),
            )
            val title = TextView(ctx).apply {
                textSize = 14f
                setTextColor(TvStyle.text)
                includeFontPadding = false
                maxLines = 2
                minLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(3), dp(7), dp(3), 0)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }
            card.addView(title, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            val badge = TextView(ctx).apply {
                textSize = TvStyle.TEXT_BADGE_SP
                setTextColor(TvStyle.muted)
                includeFontPadding = false
                maxLines = 1
                minLines = 1
                minimumHeight = dp(19)
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(3), dp(2), 0, 0)
            }
            card.addView(badge, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            val progressBar = ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                progressTintList = ColorStateList.valueOf(TvStyle.accent)
                visibility = View.GONE
            }
            card.addView(
                progressBar,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)).apply { topMargin = dp(3) },
            )
            val holder = CardHolder(card, artwork, image, rankBadge, rankTop3Bg, rankNormalBg, title, badge, progressBar)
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
            val artLp = holder.artwork.layoutParams
            if (artLp != null && artLp.height != posterHeightPx) {
                artLp.height = posterHeightPx
                holder.artwork.layoutParams = artLp
            }
            val item = items[position]
            holder.card.tag = item.key
            holder.card.contentDescription = item.contentDesc
            holder.title.text = item.series.title
            holder.badge.text = item.badgeText
            holder.badge.setTextColor(if (item.badgeAccent) TvStyle.accent else TvStyle.muted)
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
            val prog = item.progress
            if (prog != null) {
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
