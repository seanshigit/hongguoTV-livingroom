// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.*
import androidx.recyclerview.widget.RecyclerView
import com.hongguotv.core.Series

/**
 * Cinema Spotlight header with live poster thumbnail and 4 pre-allocated pill chips:
 * - Zero removeAllViews() / zero View or Drawable allocations / zero requestLayout storms per keystroke
 * - 80ms debounced hero thumb fetch with 0ms synchronous RAM-cache bypass
 */
class SeriesPreview(
    context: Context,
    compact: Boolean = false,
    metadata: Boolean = true,
    private val onLoadCover: ((ImageView, String) -> Unit)? = null,
    private val getCachedThumb: ((String) -> Bitmap?)? = null,
    private val onClearCover: ((ImageView, Boolean) -> Unit)? = null,
) : LinearLayout(context) {
    private val dp = resources.displayMetrics.density
    private fun d(n: Int) = (n * dp).toInt()
    private fun label(size: Float, color: Int) = TextView(context).apply {
        textSize = size; setTextColor(color); includeFontPadding = false
    }

    private val title = label(if (compact) 19f else 22f, TvStyle.text).apply {
        minLines = 1; maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }
    private val chips = LinearLayout(context).apply {
        orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        minimumHeight = d(26); visibility = if (metadata) VISIBLE else GONE
    }
    private val highlightedChipBgs = List(4) { TvStyle.chipBackground(context, highlighted = true) }
    private val normalChipBgs = List(4) { TvStyle.chipBackground(context, highlighted = false) }
    private val chipViews = List(4) {
        label(TvStyle.TEXT_BADGE_SP, TvStyle.muted).apply {
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            setPadding(d(8), d(3), d(8), d(3))
            visibility = GONE
        }
    }
    private val description = label(TvStyle.TEXT_META_SP, TvStyle.muted).apply {
        minLines = 2; maxLines = 2; ellipsize = TextUtils.TruncateAt.END
    }
    private val thumb: ImageView? = if (!compact && onLoadCover != null) ImageView(context).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
        background = TvStyle.shape(context, TvStyle.surface, TvStyle.outline, radius = TvStyle.RADIUS_SM, borderDp = TvStyle.HAIRLINE_DP)
        clipToOutline = true; importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    } else null

    private var lastThumbUrl = ""
    private var pendingThumbUrl = ""
    private var lastChipsKey = ""
    private val thumbLoadRunnable = Runnable {
        val iv = thumb ?: return@Runnable
        val url = pendingThumbUrl
        if (url.isNotBlank() && url == lastThumbUrl && isAttachedToWindow) onLoadCover?.invoke(iv, url)
    }

    init {
        orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        background = TvStyle.spotlightBackground(context)
        if (compact) setPadding(d(12), d(6), d(12), d(6)) else setPadding(d(14), d(9), d(14), d(9))
        thumb?.let { addView(it, LayoutParams(d(52), d(72)).apply { rightMargin = d(14) }) }
        chipViews.forEachIndexed { idx, chip ->
            chips.addView(chip, LayoutParams(-2, -2).apply { if (idx < 3) rightMargin = d(6) })
        }
        val details = LinearLayout(context).apply {
            orientation = VERTICAL
            addView(title)
            addView(chips, LayoutParams(-1, -2).apply { topMargin = d(6) })
        }
        addView(details, LayoutParams(0, -2, 1f))
        if (!compact && resources.displayMetrics.widthPixels / dp >= 900 && resources.configuration.fontScale <= 1.2f) {
            addView(description, LayoutParams(d(260), -2).apply { leftMargin = d(20) })
        }
        show(null, "")
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        thumb?.let { iv ->
            val url = lastThumbUrl
            if (url.isNotBlank() && iv.drawable == null) {
                removeCallbacks(thumbLoadRunnable)
                pendingThumbUrl = url
                val cached = getCachedThumb?.invoke(url)
                if (cached != null) {
                    onClearCover?.invoke(iv, false)
                    iv.setImageBitmap(cached)
                } else {
                    postDelayed(thumbLoadRunnable, 80L)
                }
            }
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(thumbLoadRunnable)
        thumb?.let { onClearCover?.invoke(it, false) }
        super.onDetachedFromWindow()
    }

    fun show(series: Series?, status: String) {
        val nextTitle = series?.title ?: "选一部，开始看"
        if (title.text.toString() != nextTitle) title.text = nextTitle
        val statusParts = status.split('·').map(String::trim).filter { it.isNotBlank() && !it.all(Char::isDigit) }.distinct()
        val tagParts = if (series == null) emptyList() else listOf(series.badge, series.tags)
            .flatMap { it.split('·') }.map(String::trim)
            .filter { it.isNotBlank() && !it.all(Char::isDigit) && it !in statusParts }.distinct()
        val rendered = if (series == null) listOf("确认查看剧集 · 长按管理片单" to false)
        else (statusParts.take(2).map { it to true } + tagParts.take(3).map { it to false }).take(4)
        val chipsKey = rendered.joinToString("|") { "${it.first}:${it.second}" }
        if (chipsKey != lastChipsKey) {
            lastChipsKey = chipsKey
            for (i in chipViews.indices) {
                val chip = chipViews[i]
                if (i < rendered.size) {
                    val (labelText, hi) = rendered[i]
                    if (chip.text.toString() != labelText) chip.text = labelText
                    chip.setTextColor(if (hi) TvStyle.accent else TvStyle.muted)
                    chip.setTypeface(null, if (hi) Typeface.BOLD else Typeface.NORMAL)
                    chip.background = if (hi) highlightedChipBgs[i] else normalChipBgs[i]
                    if (chip.visibility != VISIBLE) chip.visibility = VISIBLE
                } else if (chip.visibility != GONE) {
                    chip.visibility = GONE
                }
            }
        }
        val nextDesc = series?.description.orEmpty().replace('\n', ' ')
        if (description.text.toString() != nextDesc) description.text = nextDesc
        thumb?.let { iv ->
            val url = series?.cover.orEmpty()
            if (url != lastThumbUrl || (url.isNotBlank() && iv.drawable == null)) {
                lastThumbUrl = url
                removeCallbacks(thumbLoadRunnable)
                pendingThumbUrl = url
                if (url.isBlank()) {
                    onClearCover?.invoke(iv, true) ?: iv.setImageDrawable(null)
                } else {
                    val cached = getCachedThumb?.invoke(url)
                    if (cached != null) {
                        onClearCover?.invoke(iv, false)
                        iv.setImageBitmap(cached)
                    } else {
                        onClearCover?.invoke(iv, true) ?: iv.setImageDrawable(null)
                        postDelayed(thumbLoadRunnable, 80L)
                    }
                }
            }
        }
    }
}

/**
 * One active topic waterfall with independent channel positions, shared RecyclerView pool,
 * confirm-only rail switching, and direct infinite-waterfall append hooks.
 */
class HomeScreen(
    context: Context,
    private val top: View,
    private val preview: SeriesPreview,
    private val loadCover: (ImageView, String, Int, Int, Int) -> Unit,
    private val selected: (Series, String) -> Unit,
    private val open: (Series, Boolean) -> Unit,
    private val actions: (Series, View) -> Unit,
    private val remember: (String) -> Unit,
    private val connectTop: (Int) -> Unit,
    sharedPool: RecyclerView.RecycledViewPool? = null,
    private val onChannelActivated: (String) -> Unit = {},
    private val onNearBottom: (String, Int, Int, Int) -> Unit = { _, _, _, _ -> },
    private val clearCover: ((ImageView) -> Unit)? = null,
) : LinearLayout(context) {
    data class Entry(val series: Series, val label: String, val resume: Boolean = false, val progress: Int? = null)
    data class Shelf(val key: String, val title: String, val entries: List<Entry>, val more: (() -> Unit)? = null)
    data class ChannelPosition(val focus: String, val index: Int, val vertical: Int)
    data class Position(val focus: String, val shelf: String?, val column: Int, val row: Int, val vertical: Int, val channels: Map<String, ChannelPosition>)

    private val large = resources.configuration.fontScale > 1.2f
    private val columns = if (large || resources.displayMetrics.widthPixels / resources.displayMetrics.density < 900) 4 else 5
    private val railWidth = if (large) 182 else 160
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun label(value: String, size: Float, color: Int = TvStyle.text) = TextView(context).apply {
        text = value; textSize = size; setTextColor(color); includeFontPadding = false
    }

    private val railScroll = ScrollView(context).apply { isVerticalScrollBarEnabled = false }
    private val rail = LinearLayout(context).apply { orientation = VERTICAL }
    private val channelHeading = label("题材频道", TvStyle.TEXT_META_SP, TvStyle.muted).apply {
        setPadding(dp(8), dp(2), 0, dp(8)); setTypeface(null, Typeface.BOLD)
    }
    private val side = LinearLayout(context).apply {
        orientation = VERTICAL; setPadding(dp(8), dp(8), dp(8), dp(8)); background = TvStyle.panelBackground(context)
    }
    private val pane = LinearLayout(context).apply { orientation = VERTICAL }
    private val heading = label("热门发现", 20f).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL); maxLines = 1; ellipsize = TextUtils.TruncateAt.END
    }
    private val count = label("", TvStyle.TEXT_META_SP, TvStyle.muted)
    private val waterfall = PosterWaterfallView(
        context = context,
        columns = columns,
        reservedWidthDp = railWidth + 16 + 4,
        gapDp = 12,
        verticalChromeDp = if (large) 205 else 185,
        loadCover = loadCover,
        sharedPool = sharedPool,
        clearCover = clearCover,
    )
    private val channels = linkedMapOf<String, TextView>()
    private val positions = linkedMapOf<String, ChannelPosition>()
    private val shelfMap = linkedMapOf<String, Shelf>()
    private var shelves = mutableListOf<Shelf>()
    private var lastRailSig: List<Pair<String, String>> = emptyList()
    private var lastActiveChannelSig: String = ""
    private var active = "hot"
    private var lastFocus = ""
    private var footerMore: (() -> Unit)? = null
    private var footerOpenCategories: (() -> Unit)? = null
    private val footer = LinearLayout(context).apply { orientation = VERTICAL; setPadding(0, dp(6), 0, 0) }

    val refresh=label("正在更新热门…", TvStyle.TEXT_META_SP, TvStyle.muted).apply {
        id = View.generateViewId(); tag = "home:refresh"; isFocusable = true; isFocusableInTouchMode = true
        maxLines = 3; ellipsize = TextUtils.TruncateAt.END; minHeight = dp(TvStyle.MIN_TARGET_DP); gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(10), dp(6), dp(10), dp(6)); background = TvStyle.cardBackground(context)
        setOnFocusChangeListener { _, f -> TvStyle.applyFocusElevation(this, f) }
    }
    private val categoriesButton = label("全部分类 ›", TvStyle.TEXT_META_SP).apply {
        id = View.generateViewId(); tag = "home:categories"; isFocusable = true; isFocusableInTouchMode = true
        minHeight = dp(TvStyle.MIN_TARGET_DP); gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(10), dp(8), dp(10), dp(8)); background = TvStyle.cardBackground(context)
        setOnFocusChangeListener { _, f -> TvStyle.applyFocusElevation(this, f) }; setOnClickListener { footerOpenCategories?.invoke() }
    }
    private val moreButton = label("更多热门 ›", TvStyle.TEXT_META_SP).apply {
        id = View.generateViewId(); tag = "home:more"; isFocusable = true; isFocusableInTouchMode = true
        minHeight = dp(TvStyle.MIN_TARGET_DP); gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(10), dp(8), dp(10), dp(8)); background = TvStyle.cardBackground(context)
        setOnFocusChangeListener { _, f -> TvStyle.applyFocusElevation(this, f) }; setOnClickListener { footerMore?.invoke() }
        visibility = GONE
    }

    init {
        orientation = HORIZONTAL; clipChildren = false
        railScroll.addView(rail)
        side.addView(channelHeading)
        side.addView(railScroll, LayoutParams(-1, 0))
        side.addView(Space(context), LayoutParams(-1, 0, 1f)); side.addView(footer)
        footer.addOnLayoutChangeListener { _, _, topY, _, bottomY, _, oldTop, _, oldBottom ->
            if (bottomY - topY != oldBottom - oldTop) post { fitChannels() }
        }
        rail.addOnLayoutChangeListener { _, _, topY, _, bottomY, _, oldTop, _, oldBottom ->
            if (bottomY - topY != oldBottom - oldTop) post { fitChannels() }
        }
        addView(side, LayoutParams(dp(railWidth), -1).apply { rightMargin = dp(16) })
        addView(pane, LayoutParams(0, -1, 1f))
        val titleRow = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        titleRow.addView(heading, LayoutParams(0, -2, 1f)); titleRow.addView(count)
        pane.addView(titleRow)
        pane.addView(preview, LayoutParams(-1, -2).apply { topMargin = dp(6); bottomMargin = dp(10) })
        pane.addView(waterfall, LayoutParams(-1, 0, 1f))
        footer.addView(refresh, LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
        footer.addView(categoriesButton, LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
        footer.addView(moreButton, LayoutParams(-1, -2))

        waterfall.onLeftEdgeFocus = { channels[active] ?: top }
        waterfall.onTopEdgeFocus = { top }
        waterfall.onCardFocused = { card, _, view ->
            lastFocus = card.key
            remember(card.key)
            selected(card.series, card.badgeText)
            top.nextFocusDownId = view.id
            connectTop(view.id)
            refresh.nextFocusRightId = view.id
            categoriesButton.nextFocusRightId = view.id
            moreButton.nextFocusRightId = view.id
        }
        waterfall.onCardClicked = { card, _ ->
            lastFocus = card.key
            remember(card.key)
            open(card.series, card.resume)
        }
        waterfall.onCardLongClicked = { card, view ->
            lastFocus = card.key
            remember(card.key)
            actions(card.series, view)
        }
        waterfall.onNearBottom = { focusedPos, total ->
            onNearBottom(active, focusedPos, total, columns)
        }
    }

    private fun toCardItem(shelfKey: String, shelfTitle: String, entry: Entry) = PosterWaterfallView.CardItem(
        key = "$shelfKey:${entry.series.id}",
        series = entry.series,
        badgeText = entry.label,
        progress = entry.progress,
        contentDesc = "$shelfTitle，${entry.series.title}，${entry.label}，${if (entry.resume) "确认继续观看" else "确认查看剧集"}",
        resume = entry.resume,
    )

    private fun saveChannel() {
        val focusedIdx = waterfall.captureFocusedIndex()
        val focusedKey = waterfall.captureFocusedKey().ifBlank { lastFocus }
        positions[active] = ChannelPosition(focusedKey, focusedIdx, focusedIdx)
    }

    fun activeShelfKey(): String = active

    fun activeEntries(): List<Entry> = shelfMap[active]?.entries.orEmpty()

    fun capturePosition(): Position {
        saveChannel()
        val index = waterfall.captureFocusedIndex()
        return Position(
            findFocus()?.tag?.toString() ?: lastFocus,
            active,
            index % columns,
            index / columns,
            index,
            positions.toMap(),
        )
    }

    private fun channelSignature(key: String, entries: List<Entry>): String {
        val sb = StringBuilder(entries.size * 48 + 16)
        sb.append(key).append('#').append(entries.size)
        for (i in entries.indices) {
            val e = entries[i]
            sb.append('|').append(e.series.id).append(':').append(e.series.cover).append(':').append(e.label).append(':').append(e.progress ?: -1).append(':').append(if (e.resume) '1' else '0')
        }
        return sb.toString()
    }

    fun updateShelves(next: List<Shelf>, requestFocus: Boolean = hasFocus()) {
        val filtered = next.filter { it.entries.isNotEmpty() || it.key == "hot" }
        val nextRailSig = filtered.map { it.key to it.title }
        val nextActiveShelf = filtered.firstOrNull { it.key == active }
        if (nextRailSig == lastRailSig && nextActiveShelf != null) {
            val nextSig = channelSignature(active, nextActiveShelf.entries)
            if (nextSig == lastActiveChannelSig) {
                this.shelves = filtered.toMutableList()
                shelfMap.clear()
                filtered.forEach { shelf ->
                    shelfMap[shelf.key] = shelf
                    channels[shelf.key]?.contentDescription = "${shelf.title}，${shelf.entries.size} 部，确认切换频道"
                }
                if (requestFocus && !hasFocus()) enterContent()
                return
            }
        }
        val position = capturePosition()
        render(next, position.focus, requestFocus, footerMore, position, footerOpenCategories)
    }

    fun refreshSelection() {
        val card = waterfall.getItemByKey(lastFocus) ?: waterfall.getItem(0)
        if (card != null) selected(card.series, card.badgeText)
    }

    fun reloadArtwork() = waterfall.rebindMissingCovers()

    /** In-place incremental waterfall append for active or background channel without rebuilding Views. */
    fun appendChannelEntries(shelfKey: String, added: List<Entry>) {
        if (added.isEmpty()) return
        val existing = shelfMap[shelfKey] ?: return
        val seenIds = existing.entries.mapTo(HashSet(existing.entries.size + added.size)) { it.series.id }
        val uniqueAdded = added.filter { seenIds.add(it.series.id) }
        if (uniqueAdded.isEmpty()) return
        val updated = existing.copy(entries = existing.entries + uniqueAdded)
        shelfMap[shelfKey] = updated
        val idx = shelves.indexOfFirst { it.key == shelfKey }
        if (idx >= 0) shelves[idx] = updated
        channels[shelfKey]?.contentDescription = "${updated.title}，${updated.entries.size} 部，确认切换频道"
        if (shelfKey == active) {
            lastActiveChannelSig = channelSignature(active, updated.entries)
            count.text = "${updated.entries.size} 部"
            waterfall.appendItems(uniqueAdded.map { toCardItem(shelfKey, updated.title, it) })
        }
    }

    fun render(
        shelves: List<Shelf>,
        focus: String,
        requestFocus: Boolean,
        more: (() -> Unit)?,
        position: Position? = null,
        openCategories: (() -> Unit)? = null,
    ) {
        val filtered = shelves.filter { it.entries.isNotEmpty() || it.key == "hot" }
        this.shelves = filtered.toMutableList()
        shelfMap.clear()
        filtered.forEach { shelfMap[it.key] = it }
        footerMore = more
        footerOpenCategories = openCategories
        positions.clear()
        position?.let { positions.putAll(it.channels) }
        active = position?.shelf?.takeIf { key -> key in shelfMap }
            ?: focus.substringBefore(':').takeIf { key -> key in shelfMap } ?: "hot"
        if (active !in shelfMap) active = filtered.firstOrNull()?.key ?: "hot"

        val nextRailSig = filtered.map { it.key to it.title }
        if (nextRailSig != lastRailSig) {
            lastRailSig = nextRailSig
            rail.removeAllViews()
            channels.clear()
            filtered.forEach { shelf ->
                val button = label(shelf.title, TvStyle.TEXT_META_SP).apply {
                    id = View.generateViewId(); tag="channel:${shelf.key}"; isFocusable = true; isFocusableInTouchMode = true
                    minHeight = dp(42); maxLines = 2; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(12), dp(8), dp(8), dp(8))
                    background = TvStyle.channelItemBackground(context)
                    setTextColor(TvStyle.surfaceFocusTextColor())
                    contentDescription = "${shelf.title}，${shelf.entries.size} 部，确认切换频道"
                    setOnFocusChangeListener { _, f -> TvStyle.applyFocusElevation(this, f); paintChannels() }
                    setOnClickListener {
                        if (active != shelf.key) {
                            saveChannel()
                            active = shelf.key
                            showChannel(requestFocus = false)
                        }
                        paintChannels()
                    }
                    setOnKeyListener { _, key, event ->
                        if (key == KeyEvent.KEYCODE_DPAD_RIGHT) {
                            if (event.action == KeyEvent.ACTION_DOWN) enterContent()
                            true
                        } else false
                    }
                }
                rail.addView(button, LayoutParams(-1, -2).apply { bottomMargin = dp(4) })
                channels[shelf.key] = button
            }
            val railList = channels.values.toList()
            railList.forEachIndexed { i, v ->
                v.nextFocusUpId = railList.getOrNull(i - 1)?.id ?: top.id
                v.nextFocusDownId = railList.getOrNull(i + 1)?.id ?: refresh.id
                v.nextFocusLeftId = v.id
            }
            post { fitChannels() }
        } else {
            filtered.forEach { shelf ->
                channels[shelf.key]?.contentDescription = "${shelf.title}，${shelf.entries.size} 部，确认切换频道"
            }
        }

        categoriesButton.visibility = if (openCategories == null) GONE else VISIBLE
        moreButton.visibility = if (more == null) GONE else VISIBLE
        showChannel(requestFocus = false)

        val preferred = position?.focus ?: focus
        if (requestFocus) when {
            preferred.startsWith("channel:") -> (channels[preferred.removePrefix("channel:")] ?: channels[active])?.requestFocus()
            preferred == "home:refresh" -> refresh.requestFocus()
            preferred == "home:categories" && openCategories != null -> categoriesButton.requestFocus()
            preferred == "home:more" && more != null -> moreButton.requestFocus()
            else -> {
                if (waterfall.getItemByKey(preferred) != null) lastFocus = preferred
                enterContent()
            }
        }
        wireFooterFocus()
        val entryId = firstId()
        top.nextFocusDownId = entryId
        connectTop(entryId)
    }

    private fun paintChannels() {
        channels.forEach { (key, v) ->
            v.isSelected = key == active
            v.setTypeface(null, if (key == active || v.hasFocus()) Typeface.BOLD else Typeface.NORMAL)
        }
    }

    private fun wireFooterFocus() {
        val lastRailId = channels.values.lastOrNull()?.id ?: top.id
        refresh.nextFocusUpId = lastRailId
        refresh.nextFocusDownId = when {
            categoriesButton.visibility == VISIBLE -> categoriesButton.id
            moreButton.visibility == VISIBLE -> moreButton.id
            else -> refresh.id
        }
        val rightTarget = firstId()
        refresh.nextFocusLeftId = refresh.id; refresh.nextFocusRightId = rightTarget
        categoriesButton.nextFocusUpId = refresh.id
        categoriesButton.nextFocusDownId = if (moreButton.visibility == VISIBLE) moreButton.id else categoriesButton.id
        categoriesButton.nextFocusLeftId = categoriesButton.id; categoriesButton.nextFocusRightId = rightTarget
        moreButton.nextFocusUpId = if (categoriesButton.visibility == VISIBLE) categoriesButton.id else refresh.id
        moreButton.nextFocusDownId = moreButton.id; moreButton.nextFocusLeftId = moreButton.id; moreButton.nextFocusRightId = rightTarget
    }

    private fun showChannel(requestFocus: Boolean) {
        val shelf = shelfMap[active]
        val shelfTitle = shelf?.title ?: "热门发现"
        val entries = shelf?.entries.orEmpty()
        lastActiveChannelSig = channelSignature(active, entries)
        heading.text = shelfTitle
        count.text = "${entries.size} 部"
        val saved = positions[active]
        val cardItems = entries.map { toCardItem(active, shelfTitle, it) }
        val preferredKey = saved?.focus?.takeIf { key -> cardItems.any { it.key == key } }
            ?: cardItems.getOrNull((saved?.index ?: 0).coerceIn(0, (cardItems.size - 1).coerceAtLeast(0)))?.key
        lastFocus = preferredKey.orEmpty()
        waterfall.submitItems(
            newItems = cardItems,
            focusKey = preferredKey,
            scrollPos = saved?.index ?: 0,
            requestFocus = requestFocus,
            emptyText = if (cardItems.isEmpty()) "还没有可显示的剧集。可刷新片库，或在设置中恢复隐藏推荐。" else null,
        )
        if (cardItems.isEmpty()) preview.show(null, "") else refreshSelection()
        paintChannels()
        wireFooterFocus()
        val entryId = firstId()
        top.nextFocusDownId = entryId
        connectTop(entryId)
        waterfall.post {
            if (!isAttachedToWindow) return@post
            val laidOutId = firstId()
            top.nextFocusDownId = laidOutId
            connectTop(laidOutId)
            wireFooterFocus()
        }
        onChannelActivated(active)
    }

    private fun enterContent() {
        if (!waterfall.requestCardFocus(lastFocus)) {
            refresh.requestFocus()
        }
    }

    /** Keep the fixed footer from cutting the final visible channel in half. */
    private fun fitChannels() {
        val available = side.height - side.paddingTop - side.paddingBottom - channelHeading.height - footer.height
        if (available <= 0 || rail.childCount == 0) return
        val complete = (0 until rail.childCount).map { index ->
            val child = rail.getChildAt(index)
            child.bottom + (child.layoutParams as LayoutParams).bottomMargin
        }.lastOrNull { it <= available } ?: available
        if (railScroll.layoutParams.height != complete) {
            railScroll.layoutParams = railScroll.layoutParams.apply { height = complete }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        post { fitChannels(); reloadArtwork() }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w != oldw || h != oldh) post { fitChannels() }
    }

    fun firstId(): Int {
        val gridId = waterfall.firstFocusableId()
        return if (gridId != View.NO_ID) gridId else channels[active]?.id ?: refresh.id
    }
}
