// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.text.TextPaint
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.*
import androidx.recyclerview.widget.RecyclerView
import com.hongguotv.core.Series
import kotlin.math.ceil

/**
 * ImageView with pre-determined fixed layout bounds that suppresses redundant requestLayout() passes
 * during bitmap/drawable swaps once laid out, preventing ancestor measure/layout cascades on TV focus moves.
 */
internal class FixedSizeImageView(
    context: Context,
    private val fixedBounds: Boolean = true,
) : ImageView(context) {
    private var inImageSwap = false

    override fun setImageDrawable(drawable: Drawable?) {
        inImageSwap = true
        try {
            super.setImageDrawable(drawable)
        } finally {
            inImageSwap = false
        }
    }

    override fun setImageBitmap(bm: Bitmap?) {
        inImageSwap = true
        try {
            super.setImageBitmap(bm)
        } finally {
            inImageSwap = false
        }
    }

    override fun requestLayout() {
        if (inImageSwap && fixedBounds && isLaidOut && width > 0 && height > 0) return
        super.requestLayout()
    }
}

/**
 * Zero-relayout single-View Canvas pill chip bar for SeriesPreview:
 * - Draws up to 4 rounded chips directly using TvStyle tokens (0 child Views, 0 requestLayout, 0 setTypeface)
 * - Updates via invalidate() only when chip labels or highlight flags actually change
 */
internal class ChipRowView(context: Context) : View(context) {
    private val dp = resources.displayMetrics.density
    private val sp = resources.configuration.fontScale * dp
    private val chipHeightPx = maxOf((26 * dp).toInt(), ceil(1.30 * TvStyle.TEXT_BADGE_SP * sp).toInt() + (4 * dp).toInt()).coerceAtLeast(1)
    private val radiusPx = TvStyle.RADIUS_SM * dp
    private val padHPx = 8f * dp
    private val gapPx = 6f * dp
    private val strokePx = (TvStyle.HAIRLINE_DP * dp).coerceAtLeast(1f)

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = TvStyle.outline
        strokeWidth = strokePx
    }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = TvStyle.TEXT_BADGE_SP * sp
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val rect = RectF()
    private var labels: List<Pair<String, Boolean>> = emptyList()

    fun setChips(items: List<Pair<String, Boolean>>) {
        if (labels == items) return
        labels = items
        contentDescription = items.joinToString("，") { it.first }
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, chipHeightPx)
    }

    override fun onDraw(canvas: Canvas) {
        if (labels.isEmpty() || width <= 0 || height <= 0) return
        val fm = textPaint.fontMetrics
        val baseline = (height - (fm.bottom + fm.top)) * 0.5f
        var x = 0f
        val maxRight = width.toFloat()
        for (i in labels.indices) {
            val (raw, highlighted) = labels[i]
            if (raw.isEmpty()) continue
            val available = maxRight - x
            if (available < padHPx * 2f + textPaint.textSize) break
            val maxTextW = (available - padHPx * 2f).coerceAtLeast(0f)
            val textW = textPaint.measureText(raw)
            val drawn = if (textW <= maxTextW) raw else {
                TextUtils.ellipsize(raw, textPaint, maxTextW, TextUtils.TruncateAt.END).toString()
            }
            val actualTextW = if (drawn === raw) textW else textPaint.measureText(drawn)
            val chipW = (actualTextW + padHPx * 2f).coerceAtMost(available)
            val inset = if (highlighted) 0f else strokePx * 0.5f
            rect.set(x + inset, inset, x + chipW - inset, height.toFloat() - inset)
            bgPaint.color = if (highlighted) TvStyle.selected else TvStyle.raised
            canvas.drawRoundRect(rect, radiusPx, radiusPx, bgPaint)
            if (!highlighted) canvas.drawRoundRect(rect, radiusPx, radiusPx, borderPaint)
            textPaint.color = if (highlighted) TvStyle.accent else TvStyle.muted
            canvas.drawText(drawn, x + padHPx, baseline, textPaint)
            x += chipW + gapPx
        }
    }
}

/**
 * Dual-mode Focus Intelligence Bar:
 * - whisper = true (default for C+A layout): ultra-slim 28dp (32dp at 1.4x) bottom whisper strip freeing 70dp for 3x4 bricks
 * - whisper = false: legacy fixed-height spotlight header with FixedSizeImageView thumb and Canvas ChipRowView
 * - Strictly 0 requestLayout() passes per focus keystroke + 80ms debounced cover fetch with 0ms RAM cache bypass
 */
class SeriesPreview(
    context: Context,
    compact: Boolean = false,
    metadata: Boolean = true,
    private val onLoadCover: ((ImageView, String) -> Unit)? = null,
    private val getCachedThumb: ((String) -> Bitmap?)? = null,
    private val onClearCover: ((ImageView, Boolean) -> Unit)? = null,
    private val whisper: Boolean = false,
) : LinearLayout(context) {
    private val dp = resources.displayMetrics.density
    private val sp = resources.configuration.fontScale * dp
    private val large = resources.configuration.fontScale > 1.2f
    private fun d(n: Int) = (n * dp).toInt()
    private fun label(size: Float, color: Int) = TextView(context).apply {
        textSize = size; setTextColor(color); includeFontPadding = false
    }

    private val titleSizeSp = when {
        whisper -> TvStyle.TEXT_META_SP
        compact -> 19f
        else -> 22f
    }
    private val titleHeightPx = ceil(1.30 * titleSizeSp * sp).toInt().coerceAtLeast(d(if (whisper) 20 else 26))
    private val chipHeightPx = maxOf(d(26), ceil(1.30 * TvStyle.TEXT_BADGE_SP * sp).toInt() + d(4))
    private val descHeightPx = ceil(2.0 * 1.32 * TvStyle.TEXT_META_SP * sp).toInt().coerceAtLeast(d(36))
    private val padV = if (whisper) d(4) else if (compact) d(6) else d(9)
    val fixedHeightPx: Int = if (whisper) {
        maxOf(d(if (large) 32 else 28), titleHeightPx + padV * 2)
    } else {
        val textColH = titleHeightPx + if (metadata) (d(6) + chipHeightPx) else 0
        val contentH = maxOf(textColH, if (!compact && onLoadCover != null) d(72) else 0)
        contentH + padV * 2
    }

    private val title = label(titleSizeSp, TvStyle.text).apply {
        minLines = 1; maxLines = 1; ellipsize = TextUtils.TruncateAt.END; gravity = Gravity.CENTER_VERTICAL
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }
    private val whisperMeta = label(TvStyle.TEXT_BADGE_SP, TvStyle.muted).apply {
        minLines = 1; maxLines = 1; ellipsize = TextUtils.TruncateAt.END; gravity = Gravity.CENTER_VERTICAL
    }
    private val whisperHint = label(TvStyle.TEXT_BADGE_SP, TvStyle.muted).apply {
        minLines = 1; maxLines = 1; gravity = Gravity.CENTER_VERTICAL
        text = "[确认] 观看  [长按/菜单] 管理  [首列按左] 导航"
    }
    private val chipRow = ChipRowView(context).apply {
        visibility = if (!whisper && metadata) VISIBLE else GONE
    }
    private val description = label(TvStyle.TEXT_META_SP, TvStyle.muted).apply {
        minLines = 2; maxLines = 2; ellipsize = TextUtils.TruncateAt.END; gravity = Gravity.CENTER_VERTICAL
    }
    private val thumb: ImageView? = if (!whisper && !compact && onLoadCover != null) FixedSizeImageView(context, fixedBounds = true).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
        background = TvStyle.shape(context, TvStyle.surface, TvStyle.outline, radius = TvStyle.RADIUS_SM, borderDp = TvStyle.HAIRLINE_DP)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    } else null

    private var lastThumbUrl = ""
    private var pendingThumbUrl = ""
    private var lastTitle = ""
    private var lastDesc = ""
    private var lastChipsKey = ""
    private var lastWhisperMeta = ""
    private val thumbLoadRunnable = Runnable {
        val iv = thumb ?: return@Runnable
        val url = pendingThumbUrl
        if (url.isNotBlank() && url == lastThumbUrl && isAttachedToWindow) onLoadCover?.invoke(iv, url)
    }

    init {
        orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        if (whisper) {
            background = TvStyle.whisperBackground(context)
            setPadding(d(10), padV, d(10), padV)
            val star = label(TvStyle.TEXT_META_SP, TvStyle.accent).apply {
                text = "◆"
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            }
            addView(star, LayoutParams(LayoutParams.WRAP_CONTENT, titleHeightPx).apply { rightMargin = d(6) })
            addView(title, LayoutParams(LayoutParams.WRAP_CONTENT, titleHeightPx).apply { rightMargin = d(8) })
            addView(whisperMeta, LayoutParams(0, titleHeightPx, 1f).apply { rightMargin = d(10) })
            if (!large) {
                addView(whisperHint, LayoutParams(LayoutParams.WRAP_CONTENT, titleHeightPx))
            }
        } else {
            background = TvStyle.spotlightBackground(context)
            if (compact) setPadding(d(12), padV, d(12), padV) else setPadding(d(14), padV, d(14), padV)
            thumb?.let { addView(it, LayoutParams(d(52), d(72)).apply { rightMargin = d(14) }) }
            val details = LinearLayout(context).apply {
                orientation = VERTICAL
                addView(title, LayoutParams(LayoutParams.MATCH_PARENT, titleHeightPx))
                addView(chipRow, LayoutParams(LayoutParams.MATCH_PARENT, chipHeightPx).apply { topMargin = d(6) })
            }
            addView(details, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            if (!compact && resources.displayMetrics.widthPixels / dp >= 900 && !large) {
                addView(description, LayoutParams(d(260), descHeightPx).apply { leftMargin = d(20) })
            }
        }
        show(null, "")
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(fixedHeightPx, MeasureSpec.EXACTLY))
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

    private fun appendSplitTokens(source: String, dest: MutableList<String>, limit: Int, exclude: List<String>? = null) {
        if (source.isEmpty() || dest.size >= limit) return
        var start = 0
        val len = source.length
        while (start <= len && dest.size < limit) {
            val dot = source.indexOf('·', start)
            val end = if (dot < 0) len else dot
            var a = start
            var b = end
            while (a < b && source[a].isWhitespace()) a++
            while (b > a && source[b - 1].isWhitespace()) b--
            if (b > a) {
                var allDigits = true
                for (i in a until b) {
                    if (!source[i].isDigit()) { allDigits = false; break }
                }
                if (!allDigits) {
                    val token = source.substring(a, b)
                    if (token !in dest && (exclude == null || token !in exclude)) dest += token
                }
            }
            if (dot < 0) break
            start = dot + 1
        }
    }

    fun show(series: Series?, status: String) {
        val nextTitle = series?.title ?: "选一部，开始看"
        if (nextTitle != lastTitle) {
            lastTitle = nextTitle
            title.text = nextTitle
        }
        if (whisper) {
            val metaText = if (series == null) {
                status.ifBlank { "按方向键浏览，按确认观看，长按或菜单键管理片单" }
            } else {
                val parts = ArrayList<String>(4)
                if (status.isNotBlank()) parts += status.trim()
                if (series.badge.isNotBlank() && parts.none { it.contains(series.badge.trim()) }) parts += series.badge.trim()
                if (series.tags.isNotBlank()) parts += series.tags.trim()
                val desc = series.description.trim()
                if (desc.isNotEmpty()) parts += desc
                parts.joinToString(" · ")
            }
            if (metaText != lastWhisperMeta) {
                lastWhisperMeta = metaText
                whisperMeta.text = metaText
            }
            return
        }
        if (chipRow.visibility == VISIBLE) {
            val rendered = if (series == null) {
                if (status.isBlank()) listOf("按方向键选剧，确认键直达详情或续播" to false) else listOf(status to false)
            } else {
                val statusList = ArrayList<String>(2)
                appendSplitTokens(status, statusList, 2)
                val metaList = ArrayList<String>(4)
                appendSplitTokens(series.badge, metaList, 4, statusList)
                appendSplitTokens(series.tags, metaList, 4, statusList)
                val combined = ArrayList<Pair<String, Boolean>>(4)
                for (s in statusList) {
                    if (combined.size < 4) combined += (s to true)
                }
                for (m in metaList) {
                    if (combined.size < 4) combined += (m to false)
                }
                combined
            }
            val key = rendered.joinToString("|") { if (it.second) "*${it.first}" else it.first }
            if (key != lastChipsKey) {
                lastChipsKey = key
                chipRow.setChips(rendered)
            }
        }
        if (description.parent != null) {
            val desc = series?.description?.trim().orEmpty()
            val nextDesc = desc.ifEmpty { if (series == null) "" else "确认进入详情与分集，长按确认或菜单键管理片单" }
            if (nextDesc != lastDesc) {
                lastDesc = nextDesc
                description.text = nextDesc
            }
        }
        thumb?.let { iv ->
            val url = series?.cover.orEmpty()
            if (url == lastThumbUrl && (url.isBlank() || iv.drawable != null)) return@let
            lastThumbUrl = url
            pendingThumbUrl = url
            removeCallbacks(thumbLoadRunnable)
            if (url.isBlank()) {
                onClearCover?.invoke(iv, true) ?: iv.setImageDrawable(null)
            } else {
                val cached = getCachedThumb?.invoke(url)
                if (cached != null) {
                    onClearCover?.invoke(iv, false)
                    iv.setImageBitmap(cached)
                } else {
                    onClearCover?.invoke(iv, true) ?: iv.setImageDrawable(null)
                    if (isAttachedToWindow) postDelayed(thumbLoadRunnable, 80L)
                }
            }
        }
    }
}

/**
 * High-Density Full-Width Home Screen (Direction C Skeleton + Direction A Pine-Slate Palette):
 * - Top 34dp single-line bar: [短剧⇄] mode switch + horizontal scrollable channel pills + compact refresh + full brand lockup
 * - Middle: 3x4 = 12 complete horizontal intelligence bricks (3x3 = 9 at 1.4x), Col 0 Left opens 208dp Spine Drawer
 * - Bottom: 28dp Focus Whisper Strip (zero 98dp spotlight chrome tax)
 * - Preserves confirm-only channel switching, independent channel positions, and all TvAcceptance tags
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
    private val onOpenSpine: ((View?) -> View?)? = null,
    private val onToggleContentType: (() -> Unit)? = null,
    private val comicMode: Boolean = false,
) : LinearLayout(context) {
    data class Entry(val series: Series, val label: String, val resume: Boolean = false, val progress: Int? = null)
    data class Shelf(val key: String, val title: String, val entries: List<Entry>, val more: (() -> Unit)? = null)
    data class ChannelPosition(val focus: String, val index: Int, val vertical: Int)
    data class Position(val focus: String, val shelf: String?, val column: Int, val row: Int, val vertical: Int, val channels: Map<String, ChannelPosition>)

    private val large = resources.configuration.fontScale > 1.2f
    private val columns = 3
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun label(value: String, size: Float, color: Int = TvStyle.text) = TextView(context).apply {
        text = value; textSize = size; setTextColor(color); includeFontPadding = false
    }

    private val modeToggleButton = label(if (comicMode) "漫剧 ⇄" else "短剧 ⇄", TvStyle.TEXT_META_SP).apply {
        id = View.generateViewId()
        tag = "home:mode"
        isFocusable = true
        isFocusableInTouchMode = true
        maxLines = 1
        minHeight = dp(TvStyle.MIN_TARGET_DP)
        gravity = Gravity.CENTER
        setPadding(dp(11), dp(6), dp(11), dp(6))
        background = TvStyle.accentPillBackground(context, normalFill = TvStyle.raised, selectedFill = TvStyle.raised, radiusDp = 7)
        setTextColor(TvStyle.accentFocusTextColor(defaultColor = if (comicMode) TvStyle.comicAccent else TvStyle.accent, selectedColor = TvStyle.accent))
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        setOnClickListener { onToggleContentType?.invoke() }
        setOnKeyListener { _, keyCode, event ->
            // Top-bar left damping: never accidentally punch through into spine drawer while scrubbing filters left
            keyCode == KeyEvent.KEYCODE_DPAD_LEFT && event.action == KeyEvent.ACTION_DOWN
        }
    }

    private val railScroll = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        clipToPadding = false
    }
    private val rail = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val count = label("", TvStyle.TEXT_BADGE_SP, TvStyle.muted).apply {
        maxLines = 1
        setPadding(dp(6), 0, dp(6), 0)
    }

    val refresh=label("刷新", TvStyle.TEXT_META_SP, TvStyle.muted).apply {
        id = View.generateViewId(); tag = "home:refresh"; isFocusable = true; isFocusableInTouchMode = true
        maxLines = 1; ellipsize = TextUtils.TruncateAt.END; minHeight = dp(TvStyle.MIN_TARGET_DP); gravity = Gravity.CENTER
        setPadding(dp(10), dp(6), dp(10), dp(6))
        background = TvStyle.filterPillBackground(context)
        setTextColor(TvStyle.accentFocusTextColor(defaultColor = TvStyle.muted, selectedColor = TvStyle.accent))
        setOnFocusChangeListener { _, f -> TvStyle.applyFocusElevation(this, f) }
    }
    private val categoriesButton = label("分类 ›", TvStyle.TEXT_META_SP).apply {
        id = View.generateViewId(); tag = "home:categories"; isFocusable = true; isFocusableInTouchMode = true
        minHeight = dp(TvStyle.MIN_TARGET_DP); gravity = Gravity.CENTER
        setPadding(dp(10), dp(6), dp(10), dp(6))
        background = TvStyle.filterPillBackground(context)
        setTextColor(TvStyle.accentFocusTextColor(defaultColor = TvStyle.muted, selectedColor = TvStyle.accent))
        setOnFocusChangeListener { _, f -> TvStyle.applyFocusElevation(this, f) }
        setOnClickListener { footerOpenCategories?.invoke() }
        visibility = GONE
    }
    private val moreButton = label("更多 ›", TvStyle.TEXT_META_SP).apply {
        id = View.generateViewId(); tag = "home:more"; isFocusable = true; isFocusableInTouchMode = true
        minHeight = dp(TvStyle.MIN_TARGET_DP); gravity = Gravity.CENTER
        setPadding(dp(10), dp(6), dp(10), dp(6))
        background = TvStyle.filterPillBackground(context)
        setTextColor(TvStyle.accentFocusTextColor(defaultColor = TvStyle.muted, selectedColor = TvStyle.accent))
        setOnFocusChangeListener { _, f -> TvStyle.applyFocusElevation(this, f) }
        setOnClickListener { footerMore?.invoke() }
        visibility = GONE
    }

    private val waterfall = PosterWaterfallView(
        context = context,
        columns = columns,
        reservedWidthDp = 64,
        gapDp = 10,
        verticalChromeDp = if (large) 92 else 82,
        loadCover = loadCover,
        sharedPool = sharedPool,
        clearCover = clearCover,
        targetRows = if (large) 3 else 4,
        pillarColor = if (comicMode) TvStyle.comicAccent else TvStyle.accent,
        comicArtwork = comicMode,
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

    init {
        orientation = VERTICAL
        clipChildren = false
        railScroll.addView(rail)

        // Top 34dp single-line Channel & Brand bar
        val topBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
        }
        topBar.addView(modeToggleButton, LayoutParams(LayoutParams.WRAP_CONTENT, dp(if (large) 40 else 34)))
        topBar.addView(
            View(context).apply { setBackgroundColor(TvStyle.outline) },
            LayoutParams(dp(1), dp(18)).apply { leftMargin = dp(8); rightMargin = dp(8) },
        )
        topBar.addView(railScroll, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        topBar.addView(refresh, LayoutParams(LayoutParams.WRAP_CONTENT, dp(if (large) 40 else 34)).apply { leftMargin = dp(6) })
        topBar.addView(categoriesButton, LayoutParams(LayoutParams.WRAP_CONTENT, dp(if (large) 40 else 34)).apply { leftMargin = dp(4) })
        topBar.addView(moreButton, LayoutParams(LayoutParams.WRAP_CONTENT, dp(if (large) 40 else 34)).apply { leftMargin = dp(4) })

        val brandLock = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), 0, 0, 0)
        }
        brandLock.addView(
            ImageView(context).apply {
                setImageResource(R.drawable.app_icon)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            },
            LayoutParams(dp(20), dp(20)).apply { rightMargin = dp(6) },
        )
        brandLock.addView(
            label("红果客厅影院", TvStyle.TEXT_META_SP, TvStyle.text).apply {
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                maxLines = 1
            },
        )
        topBar.addView(brandLock, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        addView(topBar, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })
        addView(waterfall, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        addView(preview, LayoutParams(LayoutParams.MATCH_PARENT, preview.fixedHeightPx).apply { topMargin = dp(6) })

        waterfall.onLeftEdgeFocus = { onOpenSpine?.invoke(waterfall.recyclerView.focusedChild) ?: top }
        waterfall.onTopEdgeFocus = { channels[active] ?: modeToggleButton }
        waterfall.onCardFocused = { card, _, view ->
            lastFocus = card.key
            remember(card.key)
            selected(card.series, card.badgeText)
            top.nextFocusDownId = view.id
            connectTop(view.id)
            wireTopBarDownTarget(view.id)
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

    fun setContentModeLabel(comic: Boolean) {
        modeToggleButton.text = if (comic) "漫剧 ⇄" else "短剧 ⇄"
        val tint = if (comic) TvStyle.comicAccent else TvStyle.accent
        modeToggleButton.setTextColor(TvStyle.accentFocusTextColor(defaultColor = tint, selectedColor = tint))
    }

    fun isInDeepScroll(): Boolean = waterfall.isInDeepScroll()

    fun focusActiveChannelBar(): Boolean {
        waterfall.scrollToTopAndFocusFirst()
        return (channels[active] ?: modeToggleButton).requestFocus()
    }

    private fun wireTopBarDownTarget(targetId: Int) {
        if (targetId == View.NO_ID) return
        modeToggleButton.nextFocusDownId = targetId
        channels.values.forEach { it.nextFocusDownId = targetId }
        refresh.nextFocusDownId = targetId
        categoriesButton.nextFocusDownId = targetId
        moreButton.nextFocusDownId = targetId
    }

    private fun toCardItem(shelfKey: String, shelfTitle: String, entry: Entry) = PosterWaterfallView.CardItem(
        key = "$shelfKey:${entry.series.id}",
        series = entry.series,
        badgeText = entry.label,
        badgeAccent = entry.resume || entry.label.startsWith("看到") || entry.label.startsWith("▶"),
        badgeUrgent = entry.label.contains("新增"),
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
                    minHeight = dp(TvStyle.MIN_TARGET_DP); maxLines = 1; gravity = Gravity.CENTER; setPadding(dp(10), dp(6), dp(10), dp(6))
                    background = TvStyle.filterPillBackground(context)
                    setTextColor(TvStyle.accentFocusTextColor(defaultColor = TvStyle.muted, selectedColor = TvStyle.accent))
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    contentDescription = "${shelf.title}，${shelf.entries.size} 部，确认切换频道"
                    setOnFocusChangeListener { _, f -> TvStyle.applyFocusElevation(this, f) }
                    setOnClickListener {
                        if (active != shelf.key) {
                            saveChannel()
                            active = shelf.key
                            showChannel(requestFocus = false)
                        }
                        paintChannels()
                    }
                }
                rail.addView(button, LayoutParams(LayoutParams.WRAP_CONTENT, dp(if (large) 40 else 34)).apply { rightMargin = dp(4) })
                channels[shelf.key] = button
            }
            wireTopBarHorizontalChain()
        } else {
            filtered.forEach { shelf ->
                channels[shelf.key]?.contentDescription = "${shelf.title}，${shelf.entries.size} 部，确认切换频道"
            }
        }

        categoriesButton.visibility = GONE
        moreButton.visibility = if (more == null) GONE else VISIBLE
        wireTopBarHorizontalChain()
        showChannel(requestFocus = false)

        val preferred = position?.focus ?: focus
        if (requestFocus) when {
            preferred.startsWith("channel:") -> (channels[preferred.removePrefix("channel:")] ?: channels[active])?.requestFocus()
            preferred == "home:refresh" -> refresh.requestFocus()
            preferred == "home:mode" -> modeToggleButton.requestFocus()
            preferred == "home:categories" && openCategories != null -> categoriesButton.requestFocus()
            preferred == "home:more" && more != null -> moreButton.requestFocus()
            else -> {
                if (waterfall.getItemByKey(preferred) != null) lastFocus = preferred
                enterContent()
            }
        }
        val entryId = firstId()
        top.nextFocusDownId = entryId
        connectTop(entryId)
        wireTopBarDownTarget(entryId)
    }

    private fun wireTopBarHorizontalChain() {
        val row = ArrayList<View>(channels.size + 4)
        row += modeToggleButton
        row.addAll(channels.values)
        row += refresh
        if (categoriesButton.visibility == VISIBLE) row += categoriesButton
        if (moreButton.visibility == VISIBLE) row += moreButton
        row.forEachIndexed { idx, v ->
            v.nextFocusLeftId = row.getOrNull(idx - 1)?.id ?: v.id
            v.nextFocusRightId = row.getOrNull(idx + 1)?.id ?: v.id
            v.nextFocusUpId = v.id
        }
    }

    private fun paintChannels() {
        channels.forEach { (key, v) ->
            val sel = key == active
            if (v.isSelected != sel) v.isSelected = sel
        }
    }

    private fun showChannel(requestFocus: Boolean) {
        val shelf = shelfMap[active]
        val shelfTitle = shelf?.title ?: "热门发现"
        val entries = shelf?.entries.orEmpty()
        lastActiveChannelSig = channelSignature(active, entries)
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
        val entryId = firstId()
        top.nextFocusDownId = entryId
        connectTop(entryId)
        wireTopBarDownTarget(entryId)
        waterfall.post {
            if (!isAttachedToWindow) return@post
            val laidOutId = firstId()
            top.nextFocusDownId = laidOutId
            connectTop(laidOutId)
            wireTopBarDownTarget(laidOutId)
        }
        onChannelActivated(active)
    }

    private fun enterContent() {
        if (!waterfall.requestCardFocus(lastFocus)) {
            refresh.requestFocus()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        post { reloadArtwork() }
    }

    fun firstId(): Int {
        val gridId = waterfall.firstFocusableId()
        return if (gridId != View.NO_ID) gridId else channels[active]?.id ?: refresh.id
    }
}
