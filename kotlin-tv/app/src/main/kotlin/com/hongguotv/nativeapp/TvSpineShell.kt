// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextView

/**
 * Pure-Canvas crisp vector icon for the 48dp collapsed TV spine rail and 208dp drawer items.
 * Zero extra drawable XML files, zero per-focus allocation, zero layout thrash.
 */
internal class TvNavIconView(
    context: Context,
    private val kind: Int,
    private val sizeDp: Int = 18,
) : View(context) {
    private val dp = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.8f * dp
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = TvStyle.muted
    }
    private val path = Path()
    private val rect = RectF()

    var iconColor: Int = TvStyle.muted
        set(value) {
            if (field != value) {
                field = value
                paint.color = value
                invalidate()
            }
        }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val px = (sizeDp * dp).toInt().coerceAtLeast(1)
        setMeasuredDimension(px, px)
    }

    override fun onDraw(canvas: Canvas) {
        val s = minOf(width, height).toFloat()
        if (s <= 0f) return
        val u = s / 24f
        path.reset()
        when (kind) {
            0 -> { // Home
                path.moveTo(3f * u, 10.5f * u)
                path.lineTo(12f * u, 3f * u)
                path.lineTo(21f * u, 10.5f * u)
                path.lineTo(21f * u, 20f * u)
                path.lineTo(14.5f * u, 20f * u)
                path.lineTo(14.5f * u, 14f * u)
                path.lineTo(9.5f * u, 14f * u)
                path.lineTo(9.5f * u, 20f * u)
                path.lineTo(3f * u, 20f * u)
                path.close()
                canvas.drawPath(path, paint)
            }
            1 -> { // Category (2x2 grid)
                val r = 1.8f * u
                rect.set(3.5f * u, 3.5f * u, 10.5f * u, 10.5f * u); canvas.drawRoundRect(rect, r, r, paint)
                rect.set(13.5f * u, 3.5f * u, 20.5f * u, 10.5f * u); canvas.drawRoundRect(rect, r, r, paint)
                rect.set(3.5f * u, 13.5f * u, 10.5f * u, 20.5f * u); canvas.drawRoundRect(rect, r, r, paint)
                rect.set(13.5f * u, 13.5f * u, 20.5f * u, 20.5f * u); canvas.drawRoundRect(rect, r, r, paint)
            }
            2 -> { // Ranking (3 bars)
                canvas.drawLine(4f * u, 20f * u, 20f * u, 20f * u, paint)
                canvas.drawLine(7f * u, 20f * u, 7f * u, 11f * u, paint)
                canvas.drawLine(12f * u, 20f * u, 12f * u, 5f * u, paint)
                canvas.drawLine(17f * u, 20f * u, 17f * u, 13f * u, paint)
            }
            3 -> { // Favorites (star)
                path.moveTo(12f * u, 3.2f * u)
                path.lineTo(14.8f * u, 8.8f * u)
                path.lineTo(21f * u, 9.7f * u)
                path.lineTo(16.5f * u, 14.1f * u)
                path.lineTo(17.6f * u, 20.3f * u)
                path.lineTo(12f * u, 17.3f * u)
                path.lineTo(6.4f * u, 20.3f * u)
                path.lineTo(7.5f * u, 14.1f * u)
                path.lineTo(3f * u, 9.7f * u)
                path.lineTo(9.2f * u, 8.8f * u)
                path.close()
                canvas.drawPath(path, paint)
            }
            4 -> { // History (clock)
                canvas.drawCircle(12f * u, 12f * u, 8.5f * u, paint)
                canvas.drawLine(12f * u, 7.5f * u, 12f * u, 12.2f * u, paint)
                canvas.drawLine(12f * u, 12.2f * u, 15.5f * u, 14.2f * u, paint)
            }
            5 -> { // Search (magnifier)
                canvas.drawCircle(10.8f * u, 10.8f * u, 6.8f * u, paint)
                canvas.drawLine(15.8f * u, 15.8f * u, 20.5f * u, 20.5f * u, paint)
            }
            else -> { // Settings (gear ring)
                canvas.drawCircle(12f * u, 12f * u, 3.2f * u, paint)
                canvas.drawCircle(12f * u, 12f * u, 7.6f * u, paint)
                canvas.drawLine(12f * u, 2.2f * u, 12f * u, 4.4f * u, paint)
                canvas.drawLine(12f * u, 19.6f * u, 12f * u, 21.8f * u, paint)
                canvas.drawLine(2.2f * u, 12f * u, 4.4f * u, 12f * u, paint)
                canvas.drawLine(19.6f * u, 12f * u, 21.8f * u, 12f * u, paint)
            }
        }
    }
}

/**
 * Collapsible 48dp Icon Spine + 208dp Zero-Relayout Overlay Drawer Shell (Direction C Skeleton + Direction A Palette):
 * - Base layer: 48dp collapsed icon rail + 16dp gap + 800dp full-height tab host (zero top global nav bar)
 * - Overlay layer: pre-laid-out 208dp drawer toggled strictly via INVISIBLE <-> VISIBLE (0 requestLayout on main wall)
 * - Right key / Back key cleanly dismisses drawer and restores focus to the exact originating content brick
 */
class TvSpineShell(
    context: Context,
    private val tabLabels: List<String>,
    private val onSelectTab: (Int) -> Unit,
    private val onToggleContentType: () -> Unit,
) : FrameLayout(context) {
    private val density = resources.displayMetrics.density
    private val large = resources.configuration.fontScale > 1.2f
    private fun dp(n: Int) = (n * density).toInt()

    val spineWidthDp: Int = 48
    val spineGapDp: Int = 16
    val reservedWidthDp: Int = spineWidthDp + spineGapDp

    val contentHost: FrameLayout = FrameLayout(context)
    val navButtons: List<View>
    val drawerModeButton: TextView

    private val spineIcons = ArrayList<TvNavIconView>(tabLabels.size)
    private val spineCells = ArrayList<LinearLayout>(tabLabels.size)
    private val spineActiveBars = ArrayList<View>(tabLabels.size)
    private val spineModeBadge: TextView
    private val drawerOverlay: LinearLayout
    private val drawerIcons = ArrayList<TvNavIconView>(tabLabels.size)
    private val drawerTexts = ArrayList<TextView>(tabLabels.size)

    private var activeTabIndex = 0
    private var isComicMode = false
    private var returnFocusTarget: View? = null
    var onDrawerDismissFocusFallback: (() -> View?)? = null

    init {
        val hPad = (resources.displayMetrics.widthPixels * 0.05f).toInt()
        val vPad = (resources.displayMetrics.heightPixels * 0.05f).toInt()
        setPadding(hPad, vPad, hPad, vPad)
        setBackgroundColor(TvStyle.background)
        clipChildren = false
        clipToPadding = false

        // Layer 0: collapsed 48dp icon spine + full-height content host
        val baseRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            clipChildren = false
        }
        val spineRail = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(4), dp(8), dp(4), dp(8))
            background = TvStyle.shape(context, TvStyle.surface, radius = 10, borderDp = 0)
            isFocusable = false
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        }
        tabLabels.forEachIndexed { idx, label ->
            val cellBg = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_selected), TvStyle.shape(context, TvStyle.raised, radius = 7, borderDp = 0))
                addState(intArrayOf(), TvStyle.shape(context, TvStyle.surface, radius = 7, borderDp = 0))
            }
            val cell = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(2), dp(6), dp(2), dp(6))
                background = cellBg
                contentDescription = label
            }
            val bar = View(context).apply {
                background = TvStyle.shape(context, TvStyle.accent, radius = 2, borderDp = 0)
                visibility = View.INVISIBLE
            }
            val icon = TvNavIconView(context, idx, sizeDp = 18)
            cell.addView(bar, LinearLayout.LayoutParams(dp(3), dp(22)).apply { rightMargin = dp(6) })
            cell.addView(icon, LinearLayout.LayoutParams(dp(18), dp(18)))
            spineRail.addView(
                cell,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(42)).apply {
                    if (idx < tabLabels.lastIndex) bottomMargin = dp(4)
                },
            )
            spineCells += cell
            spineIcons += icon
            spineActiveBars += bar
        }
        spineRail.addView(Space(context), LinearLayout.LayoutParams(1, 0, 1f))
        spineModeBadge = TextView(context).apply {
            text = "短剧"
            textSize = TvStyle.TEXT_BADGE_SP
            setTextColor(TvStyle.accent)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            includeFontPadding = false
            background = TvStyle.shape(context, TvStyle.raised, TvStyle.accent, radius = 7, borderDp = TvStyle.HAIRLINE_DP)
        }
        spineRail.addView(spineModeBadge, LinearLayout.LayoutParams(dp(38), dp(38)))

        baseRow.addView(spineRail, LinearLayout.LayoutParams(dp(spineWidthDp), LinearLayout.LayoutParams.MATCH_PARENT).apply {
            rightMargin = dp(spineGapDp)
        })
        baseRow.addView(contentHost, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
        addView(baseRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))

        // Layer 1: pre-laid-out 208dp (240dp at 1.4x) overlay drawer toggled via INVISIBLE <-> VISIBLE
        val drawerW = dp(if (large) 240 else 208)
        drawerOverlay = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(12), dp(10), dp(10))
            background = TvStyle.panelBackground(context, radiusDp = TvStyle.RADIUS_PANEL)
            visibility = View.INVISIBLE
            clipChildren = false
        }
        val brandRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(2), dp(6), dp(10))
        }
        val brandIcon = ImageView(context).apply {
            setImageResource(R.drawable.app_icon)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val brandText = TextView(context).apply {
            text = "红果客厅影院"
            textSize = 16f
            setTextColor(TvStyle.text)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        brandRow.addView(brandIcon, LinearLayout.LayoutParams(dp(24), dp(24)).apply { rightMargin = dp(8) })
        brandRow.addView(brandText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        drawerOverlay.addView(brandRow)
        drawerOverlay.addView(
            View(context).apply { setBackgroundColor(TvStyle.outline) },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply { bottomMargin = dp(8) },
        )

        val buttons = ArrayList<View>(tabLabels.size)
        val focusTextColors = TvStyle.accentFocusTextColor(defaultColor = TvStyle.muted, selectedColor = TvStyle.text)
        tabLabels.forEachIndexed { idx, label ->
            val icon = TvNavIconView(context, idx, sizeDp = 18)
            val txt = TextView(context).apply {
                text = label
                textSize = if (large) TvStyle.TEXT_META_SP else TvStyle.TEXT_CONTROL_SP
                setTextColor(focusTextColors)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
            }
            val item = LinearLayout(context).apply {
                id = View.generateViewId()
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isFocusable = true
                isFocusableInTouchMode = true
                minimumHeight = dp(TvStyle.MIN_TARGET_DP)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                background = TvStyle.drawerItemBackground(context)
                contentDescription = label
                addView(icon, LinearLayout.LayoutParams(dp(18), dp(18)).apply { rightMargin = dp(10) })
                addView(txt, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                setOnClickListener {
                    closeDrawer(restoreFocus = false)
                    onSelectTab(idx)
                }
                setOnFocusChangeListener { _, focused ->
                    if (focused && drawerOverlay.visibility != View.VISIBLE) {
                        drawerOverlay.visibility = View.VISIBLE
                    }
                    syncDrawerItemTint(idx, focused)
                    if (!focused) post { autoCloseIfUnfocused() }
                }
                setOnKeyListener { _, keyCode, event ->
                    if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_RIGHT -> {
                            closeDrawer(restoreFocus = true)
                            true
                        }
                        KeyEvent.KEYCODE_DPAD_LEFT -> true
                        else -> false
                    }
                }
            }
            drawerOverlay.addView(
                item,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(4)
                },
            )
            buttons += item
            drawerIcons += icon
            drawerTexts += txt
        }
        navButtons = buttons

        drawerOverlay.addView(Space(context), LinearLayout.LayoutParams(1, 0, 1f))

        drawerModeButton = TextView(context).apply {
            id = View.generateViewId()
            text = "当前：短剧 · 切漫剧 ⇄"
            textSize = TvStyle.TEXT_META_SP
            setTextColor(TvStyle.accentFocusTextColor(defaultColor = TvStyle.text, selectedColor = TvStyle.accent))
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            gravity = Gravity.CENTER_VERTICAL
            minHeight = dp(TvStyle.MIN_TARGET_DP)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = TvStyle.dialogActionBackground(context)
            isFocusable = true
            isFocusableInTouchMode = true
            setOnClickListener {
                closeDrawer(restoreFocus = false)
                onToggleContentType()
            }
            setOnFocusChangeListener { _, focused ->
                if (focused && drawerOverlay.visibility != View.VISIBLE) {
                    drawerOverlay.visibility = View.VISIBLE
                }
                if (!focused) post { autoCloseIfUnfocused() }
            }
            setOnKeyListener { _, keyCode, event ->
                if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        closeDrawer(restoreFocus = true)
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_DOWN -> true
                    else -> false
                }
            }
        }
        drawerOverlay.addView(
            drawerModeButton,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )
        val hintView = TextView(context).apply {
            text = "按右键或返回回到剧目"
            textSize = TvStyle.TEXT_BADGE_SP
            setTextColor(TvStyle.muted)
            gravity = Gravity.CENTER
            includeFontPadding = false
            setPadding(0, dp(6), 0, 0)
        }
        drawerOverlay.addView(hintView)

        // Wire clean vertical D-pad chain inside drawer
        buttons.forEachIndexed { idx, btn ->
            btn.nextFocusUpId = buttons.getOrNull(idx - 1)?.id ?: btn.id
            btn.nextFocusDownId = buttons.getOrNull(idx + 1)?.id ?: drawerModeButton.id
            btn.nextFocusLeftId = btn.id
        }
        drawerModeButton.nextFocusUpId = buttons.last().id
        drawerModeButton.nextFocusDownId = drawerModeButton.id
        drawerModeButton.nextFocusLeftId = drawerModeButton.id

        addView(drawerOverlay, LayoutParams(drawerW, LayoutParams.MATCH_PARENT, Gravity.START))
        setActiveTab(0)
        setContentMode(comic = false)
    }

    private fun syncDrawerItemTint(index: Int, focused: Boolean) {
        val selected = index == activeTabIndex
        val color = when {
            focused -> TvStyle.onAccent
            selected -> TvStyle.accent
            else -> TvStyle.muted
        }
        drawerIcons.getOrNull(index)?.iconColor = color
        drawerTexts.getOrNull(index)?.isSelected = selected
    }

    private fun autoCloseIfUnfocused() {
        if (drawerOverlay.visibility == View.VISIBLE && !drawerOverlay.hasFocus()) {
            drawerOverlay.visibility = View.INVISIBLE
        }
    }

    fun isDrawerOpen(): Boolean = drawerOverlay.visibility == View.VISIBLE

    fun setActiveTab(index: Int) {
        activeTabIndex = index.coerceIn(0, navButtons.lastIndex)
        navButtons.forEachIndexed { idx, btn ->
            val selected = idx == activeTabIndex
            if (btn.isSelected != selected) btn.isSelected = selected
            syncDrawerItemTint(idx, btn.hasFocus())
            spineActiveBars[idx].visibility = if (selected) View.VISIBLE else View.INVISIBLE
            spineIcons[idx].iconColor = if (selected) TvStyle.accent else TvStyle.muted
            if (spineCells[idx].isSelected != selected) spineCells[idx].isSelected = selected
        }
    }

    fun setContentMode(comic: Boolean) {
        isComicMode = comic
        val pillar = if (comic) TvStyle.comicAccent else TvStyle.accent
        spineModeBadge.text = if (comic) "漫剧" else "短剧"
        spineModeBadge.setTextColor(pillar)
        spineModeBadge.background = TvStyle.shape(context, TvStyle.raised, pillar, radius = 7, borderDp = TvStyle.HAIRLINE_DP)
        drawerModeButton.text = if (comic) "当前：漫剧 · 切短剧 ⇄" else "当前：短剧 · 切漫剧 ⇄"
    }

    fun openDrawer(tabIndex: Int = activeTabIndex, fromView: View? = null): Boolean {
        if (fromView != null && fromView !== drawerOverlay && !isDescendantOfDrawer(fromView)) {
            returnFocusTarget = fromView
        }
        drawerOverlay.visibility = View.VISIBLE
        drawerOverlay.bringToFront()
        val target = navButtons.getOrNull(tabIndex) ?: navButtons.first()
        return target.requestFocus()
    }

    fun closeDrawer(restoreFocus: Boolean = true) {
        if (drawerOverlay.visibility != View.INVISIBLE) {
            drawerOverlay.visibility = View.INVISIBLE
        }
        if (restoreFocus) {
            val saved = returnFocusTarget
            if (saved != null && saved.isAttachedToWindow && saved.isFocusable && saved.visibility == View.VISIBLE) {
                if (saved.requestFocus()) return
            }
            onDrawerDismissFocusFallback?.invoke()?.requestFocus()
        }
    }

    private fun isDescendantOfDrawer(v: View): Boolean {
        var cur: Any? = v
        while (cur is View) {
            if (cur === drawerOverlay) return true
            cur = cur.parent
        }
        return false
    }
}
