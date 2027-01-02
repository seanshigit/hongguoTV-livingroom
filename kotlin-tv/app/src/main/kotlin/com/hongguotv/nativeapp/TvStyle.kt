// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Process
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger

/** Pine-Slate Darkroom design tokens and zero-allocation state-driven shapes for 10-foot Android TV. */
object TvStyle {
    const val background = 0xFF0E1B18.toInt()
    const val surface = 0xFF162A25.toInt()
    const val raised = 0xFF233F38.toInt()
    const val selected = 0xFF1D332D.toInt()
    const val outline = 0xFF3C6358.toInt()
    const val accent = 0xFFE8C563.toInt()
    const val onAccent = 0xFF0E1B18.toInt()
    const val text = 0xFFF2F6F4.toInt()
    const val muted = 0xFFA8C0B8.toInt()
    const val urgent = 0xFFB8342A.toInt()
    const val urgentText = 0xFFEB8377.toInt()
    const val comicAccent = 0xFF5CCBB7.toInt()
    const val coverMatte = 0xFF0B1513.toInt()
    const val scrimMid = 0xB80E1B18.toInt()
    const val scrimBottom = 0xF20E1B18.toInt()
    const val panel = 0xFF12211E.toInt()
    const val spotlightStart = 0xFF1B332D.toInt()
    const val spotlightEnd = 0xFF12211E.toInt()
    const val playerDock = 0xE60E1B18.toInt()

    const val POSTER_ASPECT = .7f
    const val FOCUS_BORDER_DP = 3
    const val HAIRLINE_DP = 1
    const val FOCUS_ELEVATION_DP = 6f
    const val RADIUS_SM = 6
    const val RADIUS_MD = 10
    const val RADIUS_PANEL = 12
    const val RADIUS_LG = 14
    const val MIN_TARGET_DP = 40
    const val TEXT_TITLE_SP = 26f
    const val TEXT_HEADING_SP = 22f
    const val TEXT_SUBHEAD_SP = 18f
    const val TEXT_CONTROL_SP = 15f
    const val TEXT_META_SP = 14f
    const val TEXT_BADGE_SP = 13f

    fun captionHeight(card: LinearLayout) = card.paddingTop + card.paddingBottom + (1 until card.childCount).sumOf { index ->
        val view = card.getChildAt(index)
        val params = view.layoutParams as LinearLayout.LayoutParams
        view.measuredHeight + params.topMargin + params.bottomMargin
    }

    fun shape(
        context: Context,
        color: Int,
        border: Int = Color.TRANSPARENT,
        radius: Int = RADIUS_MD,
        borderDp: Int = 2,
    ) = GradientDrawable().apply {
        val density = context.resources.displayMetrics.density
        setColor(color)
        cornerRadius = radius * density
        if (borderDp > 0 && border != Color.TRANSPARENT) {
            setStroke((borderDp * density).toInt().coerceAtLeast(1), border)
        }
    }

    fun card(context: Context, focused: Boolean) =
        shape(context, if (focused) raised else surface, if (focused) accent else outline, radius = RADIUS_MD, borderDp = if (focused) FOCUS_BORDER_DP else HAIRLINE_DP)

    fun interactiveBackground(
        context: Context,
        normalFill: Int = surface,
        selectedFill: Int = selected,
        focusedFill: Int = raised,
        normalBorder: Int = Color.TRANSPARENT,
        selectedBorder: Int = Color.TRANSPARENT,
        focusedBorder: Int = accent,
        radiusDp: Int = RADIUS_MD,
        normalBorderDp: Int = HAIRLINE_DP,
        focusedBorderDp: Int = FOCUS_BORDER_DP,
    ) = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), shape(context, focusedFill, focusedBorder, radiusDp, focusedBorderDp))
        addState(intArrayOf(android.R.attr.state_selected), shape(context, selectedFill, selectedBorder, radiusDp, normalBorderDp))
        addState(intArrayOf(), shape(context, normalFill, normalBorder, radiusDp, normalBorderDp))
    }

    fun accentPillBackground(
        context: Context,
        normalFill: Int = surface,
        selectedFill: Int = selected,
        radiusDp: Int = RADIUS_MD,
    ) = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), shape(context, accent, Color.TRANSPARENT, radiusDp, 0))
        addState(intArrayOf(android.R.attr.state_selected), shape(context, selectedFill, Color.TRANSPARENT, radiusDp, 0))
        addState(intArrayOf(), shape(context, normalFill, Color.TRANSPARENT, radiusDp, 0))
    }

    fun dialogActionBackground(
        context: Context,
        normalFill: Int = surface,
        selectedFill: Int = selected,
        radiusDp: Int = RADIUS_MD,
    ): StateListDrawable = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), shape(context, accent, Color.TRANSPARENT, radiusDp, 0))
        addState(intArrayOf(android.R.attr.state_selected), shape(context, selectedFill, accent, radiusDp, HAIRLINE_DP))
        addState(intArrayOf(), shape(context, normalFill, outline, radiusDp, HAIRLINE_DP))
    }

    /** Framed cinema card container: crisp pine-slate tile at rest, elevated accent ring on focus. */
    fun cardBackground(context: Context) = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), shape(context, raised, accent, radius = RADIUS_MD, borderDp = FOCUS_BORDER_DP))
        addState(intArrayOf(), shape(context, surface, outline, radius = RADIUS_MD, borderDp = HAIRLINE_DP))
    }

    /** Horizontal intelligence brick: borderless matte slate at rest, 3dp warm-gold frame + 4dp left light pillar on focus. */
    fun brickBackground(context: Context, pillarColor: Int = accent): StateListDrawable {
        val density = context.resources.displayMetrics.density
        val barWidth = (4 * density).toInt().coerceAtLeast(2)
        val insetV = (5 * density).toInt()
        val focusedLayer = LayerDrawable(
            arrayOf(
                shape(context, raised, pillarColor, radius = 8, borderDp = FOCUS_BORDER_DP),
                GradientDrawable().apply {
                    setColor(pillarColor)
                    cornerRadii = floatArrayOf(0f, 0f, 2f * density, 2f * density, 2f * density, 2f * density, 0f, 0f)
                },
            ),
        ).apply {
            setLayerGravity(1, Gravity.START or Gravity.FILL_VERTICAL)
            setLayerWidth(1, barWidth)
            setLayerInset(1, 0, insetV, 0, insetV)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focusedLayer)
            addState(intArrayOf(), shape(context, surface, Color.TRANSPARENT, radius = 8, borderDp = 0))
        }
    }

    /** Top single-line channel/filter pill: filled gold on focus, subtle pine-raised pill when selected. */
    fun filterPillBackground(context: Context): StateListDrawable = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), shape(context, accent, Color.TRANSPARENT, radius = 7, borderDp = 0))
        addState(intArrayOf(android.R.attr.state_selected), shape(context, raised, outline, radius = 7, borderDp = HAIRLINE_DP))
        addState(intArrayOf(), shape(context, Color.TRANSPARENT, Color.TRANSPARENT, radius = 7, borderDp = 0))
    }

    /** Compact drawer/spine nav item: filled gold on focus, 3dp left accent bar when active. */
    fun drawerItemBackground(context: Context): StateListDrawable {
        val density = context.resources.displayMetrics.density
        val barWidth = (3 * density).toInt().coerceAtLeast(2)
        val insetV = (8 * density).toInt()
        val selectedLayer = LayerDrawable(
            arrayOf(
                shape(context, raised, Color.TRANSPARENT, radius = 8, borderDp = 0),
                GradientDrawable().apply { setColor(accent); cornerRadius = 2f * density },
            ),
        ).apply {
            setLayerGravity(1, Gravity.START or Gravity.FILL_VERTICAL)
            setLayerWidth(1, barWidth)
            setLayerInset(1, 0, insetV, 0, insetV)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), shape(context, accent, Color.TRANSPARENT, radius = 8, borderDp = 0))
            addState(intArrayOf(android.R.attr.state_selected), selectedLayer)
            addState(intArrayOf(), shape(context, Color.TRANSPARENT, Color.TRANSPARENT, radius = 8, borderDp = 0))
        }
    }

    fun whisperBackground(context: Context) =
        shape(context, surface, outline, radius = RADIUS_SM, borderDp = HAIRLINE_DP)

    fun urgentBadgeBackground(context: Context) =
        shape(context, urgent, Color.TRANSPARENT, radius = 4, borderDp = 0)

    /** Left sidebar channel item with 4dp left accent bar when selected and 3dp accent ring when focused. */
    fun channelItemBackground(context: Context): StateListDrawable {
        val density = context.resources.displayMetrics.density
        val barWidth = (4 * density).toInt().coerceAtLeast(2)
        val insetH = (2 * density).toInt()
        val insetV = (6 * density).toInt()
        val selectedLayer = LayerDrawable(
            arrayOf(
                shape(context, selected, Color.TRANSPARENT, radius = 8, borderDp = 0),
                GradientDrawable().apply { setColor(accent); cornerRadius = 2f * density },
            ),
        ).apply {
            setLayerGravity(1, Gravity.START or Gravity.FILL_VERTICAL)
            setLayerWidth(1, barWidth)
            setLayerInset(1, insetH, insetV, 0, insetV)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), shape(context, raised, accent, radius = 8, borderDp = FOCUS_BORDER_DP))
            addState(intArrayOf(android.R.attr.state_selected), selectedLayer)
            addState(intArrayOf(), shape(context, Color.TRANSPARENT, Color.TRANSPARENT, radius = 8, borderDp = 0))
        }
    }

    fun panelBackground(context: Context, radiusDp: Int = RADIUS_PANEL) =
        shape(context, panel, outline, radius = radiusDp, borderDp = HAIRLINE_DP)

    fun spotlightBackground(context: Context): GradientDrawable {
        val density = context.resources.displayMetrics.density
        return GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(spotlightStart, spotlightEnd),
        ).apply {
            cornerRadius = RADIUS_LG * density
            setStroke((HAIRLINE_DP * density).toInt().coerceAtLeast(1), outline)
        }
    }

    fun playerDockBackground(context: Context) =
        shape(context, playerDock, outline, radius = RADIUS_LG, borderDp = HAIRLINE_DP)

    fun chipBackground(context: Context, highlighted: Boolean = false) =
        shape(
            context,
            if (highlighted) selected else raised,
            if (highlighted) Color.TRANSPARENT else outline,
            radius = RADIUS_SM,
            borderDp = if (highlighted) 0 else HAIRLINE_DP,
        )

    fun inputBackground(context: Context) = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), shape(context, surface, accent, radius = RADIUS_MD, borderDp = FOCUS_BORDER_DP))
        addState(intArrayOf(), shape(context, surface, outline, radius = RADIUS_MD, borderDp = HAIRLINE_DP))
    }

    fun accentFocusTextColor(defaultColor: Int = text, selectedColor: Int = accent) = ColorStateList(
        arrayOf(
            intArrayOf(android.R.attr.state_focused),
            intArrayOf(android.R.attr.state_selected),
            intArrayOf(),
        ),
        intArrayOf(onAccent, selectedColor, defaultColor),
    )

    fun surfaceFocusTextColor(defaultColor: Int = text, selectedColor: Int = accent) = ColorStateList(
        arrayOf(
            intArrayOf(android.R.attr.state_focused),
            intArrayOf(android.R.attr.state_selected),
            intArrayOf(),
        ),
        intArrayOf(text, selectedColor, defaultColor),
    )

    fun hudScrim() = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(Color.TRANSPARENT, scrimMid, scrimBottom),
    )

    fun progressDrawable(context: Context): LayerDrawable {
        val radius = 4f * context.resources.displayMetrics.density
        val track = GradientDrawable().apply { setColor(surface); cornerRadius = radius }
        val buffered = ClipDrawable(
            GradientDrawable().apply { setColor(outline); cornerRadius = radius },
            Gravity.START,
            ClipDrawable.HORIZONTAL,
        )
        val fill = ClipDrawable(
            GradientDrawable().apply { setColor(accent); cornerRadius = radius },
            Gravity.START,
            ClipDrawable.HORIZONTAL,
        )
        return LayerDrawable(arrayOf(track, buffered, fill)).apply {
            setId(0, android.R.id.background)
            setId(1, android.R.id.secondaryProgress)
            setId(2, android.R.id.progress)
        }
    }

    fun sheetBackground(context: Context) = shape(context, surface, outline, radius = RADIUS_LG, borderDp = HAIRLINE_DP)

    fun applyFocusElevation(view: View, focused: Boolean) {
        // Intentional no-op: dark obsidian surfaces rely on the crisp 3dp accent focus ring + raised fill
        // without triggering per-keystroke HWUI ambient/spot shadow tessellation on TV GPUs.
    }

    internal fun bgThreadFactory(prefix: String): ThreadFactory {
        val seq = AtomicInteger(0)
        return ThreadFactory { task ->
            Thread({
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
                task.run()
            }, "$prefix-${seq.incrementAndGet()}").apply { isDaemon = true }
        }
    }
}
