// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout

/** Cinema Obsidian design tokens and zero-allocation state-driven shapes for 10-foot Android TV. */
object TvStyle {
    const val background = 0xFF0C0F14.toInt()
    const val surface = 0xFF171E29.toInt()
    const val raised = 0xFF263142.toInt()
    const val selected = 0xFF35231E.toInt()
    const val outline = 0xFF435066.toInt()
    const val accent = 0xFFEB8A68.toInt()
    const val onAccent = 0xFF0C0F14.toInt()
    const val text = 0xFFF4F6F9.toInt()
    const val muted = 0xFFAEB8C7.toInt()
    const val scrimMid = 0xB80C0F14.toInt()
    const val scrimBottom = 0xF20C0F14.toInt()

    const val POSTER_ASPECT = .7f
    const val FOCUS_BORDER_DP = 3
    const val HAIRLINE_DP = 1
    const val FOCUS_ELEVATION_DP = 6f
    const val RADIUS_SM = 6
    const val RADIUS_MD = 10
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
        shape(context, if (focused) raised else background, if (focused) accent else Color.TRANSPARENT, radius = 8, borderDp = FOCUS_BORDER_DP)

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

    fun cardBackground(context: Context) = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), shape(context, raised, accent, radius = 8, borderDp = FOCUS_BORDER_DP))
        addState(intArrayOf(), shape(context, background, Color.TRANSPARENT, radius = 8, borderDp = 0))
    }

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
        val radius = 3f * context.resources.displayMetrics.density
        val track = GradientDrawable().apply { setColor(surface); cornerRadius = radius }
        val fill = GradientDrawable().apply { setColor(accent); cornerRadius = radius }
        val clip = ClipDrawable(fill, Gravity.START, ClipDrawable.HORIZONTAL)
        return LayerDrawable(arrayOf(track, clip)).apply {
            setId(0, android.R.id.background)
            setId(1, android.R.id.progress)
        }
    }

    fun sheetBackground(context: Context) = shape(context, surface, outline, radius = RADIUS_LG, borderDp = HAIRLINE_DP)

    fun applyFocusElevation(view: View, focused: Boolean) {
        view.elevation = if (focused) FOCUS_ELEVATION_DP * view.resources.displayMetrics.density else 0f
    }
}
