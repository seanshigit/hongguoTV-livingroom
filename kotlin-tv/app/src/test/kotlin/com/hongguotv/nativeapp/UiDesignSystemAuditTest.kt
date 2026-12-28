// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM quantitative audit for the Android TV design system (M1-M6).
 * Parses live source tokens, XML theme, focus handlers, typography/targets, and 1.4x vertical math
 * identically before and after the Stitch V3 UI refactor.
 */
class UiDesignSystemAuditTest {
    private fun appMainDir(): File {
        val candidates = listOf(
            File("src/main"),
            File("app/src/main"),
            File("kotlin-tv/app/src/main"),
        )
        return candidates.firstOrNull { File(it, "kotlin/com/hongguotv/nativeapp/TvStyle.kt").isFile }
            ?: error("Could not locate app/src/main from ${File(".").absolutePath}")
    }

    private fun ktDir(): File = File(appMainDir(), "kotlin/com/hongguotv/nativeapp")

    private fun readSource(name: String): String = File(ktDir(), name).readText()

    private fun readStylesXml(): String = File(appMainDir(), "res/values/styles.xml").readText()

    private fun parseTvStyleColors(source: String): Map<String, Int> {
        val colors = linkedMapOf<String, Int>()
        val hexRegex = Regex("""(?:const\s+)?val\s+(\w+)\s*=\s*0x([0-9A-Fa-f]{8})\.toInt\(\)""")
        for (match in hexRegex.findAll(source)) {
            colors[match.groupValues[1]] = match.groupValues[2].toLong(16).toInt()
        }
        val rgbRegex = Regex("""val\s+(\w+)\s*=\s*Color\.rgb\(\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)\s*\)""")
        for (match in rgbRegex.findAll(source)) {
            val r = match.groupValues[2].toInt()
            val g = match.groupValues[3].toInt()
            val b = match.groupValues[4].toInt()
            colors[match.groupValues[1]] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return colors
    }

    private fun parseTvStyleIntConstants(source: String): Map<String, Int> {
        val out = linkedMapOf<String, Int>()
        val intRegex = Regex("""const\s+val\s+(\w+)\s*=\s*(\d+)\b""")
        for (match in intRegex.findAll(source)) {
            out[match.groupValues[1]] = match.groupValues[2].toInt()
        }
        return out
    }

    private fun parseHexColor(hex: String): Int {
        val clean = hex.removePrefix("#")
        return when (clean.length) {
            6 -> (0xFF000000L or clean.toLong(16)).toInt()
            8 -> clean.toLong(16).toInt()
            else -> error("Unsupported hex color: $hex")
        }
    }

    private fun toHex6(argb: Int): String = String.format(Locale.US, "#%06X", argb and 0xFFFFFF)

    private fun srgbChannel(byteVal: Int): Double {
        val c = byteVal / 255.0
        return if (c <= 0.03928) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
    }

    private fun relativeLuminance(argb: Int): Double {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return 0.2126 * srgbChannel(r) + 0.7152 * srgbChannel(g) + 0.0722 * srgbChannel(b)
    }

    private fun contrastRatio(fgArgb: Int, bgArgb: Int): Double {
        val l1 = relativeLuminance(fgArgb)
        val l2 = relativeLuminance(bgArgb)
        val lighter = max(l1, l2)
        val darker = min(l1, l2)
        return (lighter + 0.05) / (darker + 0.05)
    }

    private fun hslSaturationPct(argb: Int): Double {
        val r = ((argb ushr 16) and 0xFF) / 255.0
        val g = ((argb ushr 8) and 0xFF) / 255.0
        val b = (argb and 0xFF) / 255.0
        val mx = max(r, max(g, b))
        val mn = min(r, min(g, b))
        val delta = mx - mn
        if (delta == 0.0) return 0.0
        val l = (mx + mn) / 2.0
        return (delta / (1.0 - abs(2.0 * l - 1.0))) * 100.0
    }

    private fun extractBraceBlock(source: String, startIndex: Int): String {
        val open = source.indexOf('{', startIndex)
        if (open < 0) return ""
        var depth = 0
        var i = open
        while (i < source.length) {
            when (source[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return source.substring(open, i + 1)
                }
            }
            i++
        }
        return source.substring(open)
    }

    @Test
    fun auditM1AndM2ContrastAndPaletteCompliance() {
        val tvStyleSrc = readSource("TvStyle.kt")
        val episodeSrc = readSource("EpisodePanel.kt")
        val mainSrc = readSource("MainActivity.kt")
        val waterfallSrc = readSource("PosterWaterfallView.kt")
        val toolsSrc = readSource("TvTools.kt")
        val stylesXml = readStylesXml()

        val colors = parseTvStyleColors(tvStyleSrc)
        val bg = colors.getValue("background")
        val surface = colors.getValue("surface")
        val raised = colors.getValue("raised")
        val accent = colors.getValue("accent")
        val text = colors.getValue("text")
        val muted = colors.getValue("muted")
        val outline = colors.getValue("outline")
        val onAccent = colors["onAccent"] ?: text

        // M1: Actual foreground/background pairs at the 3 historically failing accent sites.
        val episodeFocusFg = if (episodeSrc.contains("accentFocusTextColor")) onAccent else text
        val episodePanelContrast = contrastRatio(episodeFocusFg, accent)

        val rankLines = (waterfallSrc + "\n" + mainSrc).lines()
        val rankStart = rankLines.indexOfFirst { it.contains("val rankLabel =") || it.contains("val rankLabel=") }.coerceAtLeast(0)
        val rankSnippet = rankLines.subList(rankStart, min(rankLines.size, rankStart + 8)).joinToString("\n")
        val rankTop3Fg = if (rankSnippet.contains("onAccent")) onAccent else text
        val rankTop3Contrast = contrastRatio(rankTop3Fg, accent)

        val keypadFocusedBg = Regex("""Color\.rgb\(\s*255\s*,\s*99\s*,\s*76\s*\)""").find(toolsSrc)?.let {
            (0xFF shl 24) or (255 shl 16) or (99 shl 8) or 76
        } ?: accent
        val keypadFocusFg = if (toolsSrc.contains("accentFocusTextColor")) onAccent else 0xFFFFFFFF.toInt()
        val keypadContrast = contrastRatio(keypadFocusFg, keypadFocusedBg)

        val minAccentFocus = min(episodePanelContrast, min(rankTop3Contrast, keypadContrast))
        val textOnBg = contrastRatio(text, bg)
        val textOnSurface = contrastRatio(text, surface)
        val textOnRaised = contrastRatio(text, raised)
        val mutedOnBg = contrastRatio(muted, bg)
        val mutedOnSurface = contrastRatio(muted, surface)
        val mutedOnRaised = contrastRatio(muted, raised)

        println(
            String.format(
                Locale.US,
                "UIBENCH|M1|minAccentFocus=%.2f|episodePanel=%.2f|rankTop3=%.2f|keypad=%.2f|textOnBg=%.2f|textOnSurface=%.2f|textOnRaised=%.2f|mutedOnBg=%.2f|mutedOnSurface=%.2f|mutedOnRaised=%.2f",
                minAccentFocus,
                episodePanelContrast,
                rankTop3Contrast,
                keypadContrast,
                textOnBg,
                textOnSurface,
                textOnRaised,
                mutedOnBg,
                mutedOnSurface,
                mutedOnRaised,
            ),
        )

        // M2: taste-design saturation, styles.xml alignment, and LCD elevation ladder.
        val accentSatPct = hslSaturationPct(accent)
        val notPureBlack = (bg and 0xFFFFFF) != 0x000000
        val xmlBgHex = Regex("""name="android:windowBackground">([^<]+)<""").find(stylesXml)?.groupValues?.get(1).orEmpty()
        val xmlAccentHex = Regex("""name="android:colorAccent">([^<]+)<""").find(stylesXml)?.groupValues?.get(1).orEmpty()
        val stylesBgMatch = xmlBgHex.isNotEmpty() && parseHexColor(xmlBgHex) == bg
        val stylesAccentMatch = xmlAccentHex.isNotEmpty() && parseHexColor(xmlAccentHex) == accent
        val surfaceOverBg = contrastRatio(surface, bg)
        val raisedOverSurface = contrastRatio(raised, surface)
        val outlineOverBg = contrastRatio(outline, bg)

        println(
            String.format(
                Locale.US,
                "UIBENCH|M2|accentSatPct=%.1f|bgHex=%s|xmlBgHex=%s|stylesBgMatch=%s|accentHex=%s|xmlAccentHex=%s|stylesAccentMatch=%s|surfaceOverBg=%.2f|raisedOverSurface=%.2f|outlineOverBg=%.2f|notPureBlack=%s",
                accentSatPct,
                toHex6(bg),
                xmlBgHex,
                stylesBgMatch,
                toHex6(accent),
                xmlAccentHex,
                stylesAccentMatch,
                surfaceOverBg,
                raisedOverSurface,
                outlineOverBg,
                notPureBlack,
            ),
        )

        // M1 hard gates (including direct live compiled TvStyle const val parity).
        assertEquals(bg, TvStyle.background)
        assertEquals(surface, TvStyle.surface)
        assertEquals(raised, TvStyle.raised)
        assertEquals(colors.getValue("selected"), TvStyle.selected)
        assertEquals(outline, TvStyle.outline)
        assertEquals(accent, TvStyle.accent)
        assertEquals(onAccent, TvStyle.onAccent)
        assertEquals(text, TvStyle.text)
        assertEquals(muted, TvStyle.muted)
        assertTrue("M1 minAccentFocus must be >= 7.50 AAA, got $minAccentFocus", minAccentFocus >= 7.50)
        assertTrue("M1 textOnBg must be >= 7.0 AAA, got $textOnBg", textOnBg >= 7.0)
        assertTrue("M1 textOnSurface must be >= 7.0 AAA, got $textOnSurface", textOnSurface >= 7.0)
        assertTrue("M1 textOnRaised must be >= 7.0 AAA, got $textOnRaised", textOnRaised >= 7.0)
        assertTrue("M1 mutedOnBg must be >= 4.5 AA, got $mutedOnBg", mutedOnBg >= 4.5)
        assertTrue("M1 mutedOnSurface must be >= 4.5 AA, got $mutedOnSurface", mutedOnSurface >= 4.5)
        assertTrue("M1 mutedOnRaised must be >= 4.5 AA, got $mutedOnRaised", mutedOnRaised >= 4.5)
        assertTrue("M1 accentOnSelected must be >= 4.5 AA", contrastRatio(TvStyle.accent, TvStyle.selected) >= 4.5)

        // M2 hard gates (taste-design saturation, styles.xml sync, and LCD elevation ladder).
        assertTrue("M2 accentSatPct must be < 80.0%, got $accentSatPct", accentSatPct < 80.0)
        assertTrue("M2 background must not be pure #000000", notPureBlack)
        assertTrue("M2 styles.xml windowBackground must match TvStyle.background", stylesBgMatch)
        assertTrue("M2 styles.xml colorAccent must match TvStyle.accent", stylesAccentMatch)
        assertTrue("M2 surface/bg must be >= 1.14, got $surfaceOverBg", surfaceOverBg >= 1.14)
        assertTrue("M2 raised/surface must be >= 1.25, got $raisedOverSurface", raisedOverSurface >= 1.25)
        assertTrue("M2 outline/bg must be >= 2.20, got $outlineOverBg", outlineOverBg >= 2.20)
    }

    @Test
    fun auditM3HardcodedRogueChromeColors() {
        val ktFiles = ktDir().listFiles { f -> f.isFile && f.name.endsWith(".kt") }?.sortedBy { it.name }.orEmpty()
        val rogueRegex = Regex("""Color\.(?:rgb|argb|parseColor)\([^)]*\)|0x[0-9A-Fa-f]{8}\.toInt\(\)|Color\.WHITE""")
        val hits = mutableListOf<String>()

        for (file in ktFiles) {
            if (file.name == "TvStyle.kt" || file.name == "TvDanmaku.kt") continue
            val lines = file.readLines()
            for (idx in lines.indices) {
                val line = lines[idx]
                // Exclude ZXing QR matrix bitmap pixel generation in TvTools.qr().
                if (file.name == "TvTools.kt" && line.contains("bits[") && line.contains("Color.BLACK")) continue
                for (match in rogueRegex.findAll(line)) {
                    hits += "${file.name}:${idx + 1}:${match.value}"
                }
            }
        }

        println("UIBENCH|M3|rogueChromeColorCount=${hits.size}|sites=${hits.joinToString(",")}")
        assertEquals("M3 rogue hardcoded UI chrome colors must be 0: $hits", 0, hits.size)
    }

    @Test
    fun auditM4PerFocusDrawableAllocationSites() {
        val ktFiles = ktDir().listFiles { f -> f.isFile && f.name.endsWith(".kt") }?.sortedBy { it.name }.orEmpty()
        val allocRegex = Regex("""GradientDrawable\s*\(|rounded\s*\(|TvStyle\.shape\s*\(|TvStyle\.card\s*\(""")
        val sites = mutableListOf<String>()

        for (file in ktFiles) {
            if (file.name == "TvStyle.kt") continue
            val src = file.readText()
            val listenerRegex = Regex("""setOnFocusChangeListener\s*\{""")
            for (match in listenerRegex.findAll(src)) {
                val lineNum = src.substring(0, match.range.first).count { it == '\n' } + 1
                val body = extractBraceBlock(src, match.range.first)
                val directAlloc = allocRegex.containsMatchIn(body)
                val callsPaintHelper = Regex("""\bpaint\s*\(""").containsMatchIn(body)
                val callsPaintChannels = body.contains("paintChannels()")
                var helperAlloc = false
                if (callsPaintHelper) {
                    val windowStart = max(0, match.range.first - 400)
                    val preceding = src.substring(windowStart, match.range.first)
                    val paintIdx = preceding.lastIndexOf("fun paint(")
                    if (paintIdx >= 0) {
                        val paintBody = extractBraceBlock(preceding, paintIdx)
                        helperAlloc = allocRegex.containsMatchIn(paintBody)
                    }
                }
                if (callsPaintChannels) {
                    val fnIdx = src.indexOf("fun paintChannels(")
                    if (fnIdx >= 0) {
                        val fnBody = extractBraceBlock(src, fnIdx)
                        helperAlloc = allocRegex.containsMatchIn(fnBody)
                    }
                }
                if (directAlloc || helperAlloc) {
                    sites += "${file.name}:$lineNum"
                }
            }
        }

        println("UIBENCH|M4|perFocusDrawableAllocSites=${sites.size}|sites=${sites.joinToString(",")}")
        assertEquals("M4 per-focus drawable allocation sites must be 0: $sites", 0, sites.size)
    }

    @Test
    fun auditM5TypographyAndFocusTargets() {
        val tvStyleConsts = parseTvStyleIntConstants(readSource("TvStyle.kt"))
        val uiFiles = listOf("HomeScreen.kt", "PosterWaterfallView.kt", "MainActivity.kt", "TvTools.kt", "EpisodePanel.kt", "AppUpdater.kt")
        val text12Regex = Regex("""(?:textSize\s*=\s*12f|(?:\blabel|\btext)\s*\([^;\n]*?,\s*12f\b|if\s*\([^)]*\)\s*12f\b)""")
        val sites12sp = mutableListOf<String>()
        val undersizedTargets = mutableListOf<String>()

        val minHeightRegex = Regex("""minHeight\s*=\s*dp\(([^)]+)\)""")
        for (name in uiFiles) {
            val file = File(ktDir(), name)
            if (!file.isFile) continue
            val lines = file.readLines()
            for (idx in lines.indices) {
                val line = lines[idx]
                if (text12Regex.containsMatchIn(line)) {
                    sites12sp += "$name:${idx + 1}"
                }
                if (line.contains("val badge=")) continue
                for (match in minHeightRegex.findAll(line)) {
                    val expr = match.groupValues[1].trim()
                    val dpVal = expr.toIntOrNull()
                        ?: expr.removePrefix("TvStyle.").let { tvStyleConsts[it] }
                    if (dpVal != null && dpVal < 40) {
                        undersizedTargets += "$name:${idx + 1}:dp($dpVal)"
                    }
                }
            }
        }

        // Check HomeScreen.moreButton specifically for missing minHeight.
        val homeSrc = readSource("HomeScreen.kt")
        val moreIdx = homeSrc.indexOf("private val moreButton")
        if (moreIdx >= 0) {
            val moreBlock = extractBraceBlock(homeSrc, moreIdx)
            if (!moreBlock.contains("minHeight")) {
                val lineNum = homeSrc.substring(0, moreIdx).count { it == '\n' } + 1
                undersizedTargets += "HomeScreen.kt:$lineNum:moreButton(no-minHeight)"
            }
        }

        println(
            "UIBENCH|M5|sites12sp=${sites12sp.size}|undersizedTargets=${undersizedTargets.size}|targets=${undersizedTargets.joinToString(",")}",
        )
        assertEquals("M5 12sp text sites must be 0: $sites12sp", 0, sites12sp.size)
        assertEquals("M5 undersized interactive targets (<40dp) must be 0: $undersizedTargets", 0, undersizedTargets.size)
        assertTrue("M5 TvStyle.MIN_TARGET_DP must be >= 40", TvStyle.MIN_TARGET_DP >= 40)
        assertTrue("M5 TvStyle.TEXT_META_SP must be >= 14f", TvStyle.TEXT_META_SP >= 14f)
        assertTrue("M5 TvStyle.TEXT_BADGE_SP must be >= 13f", TvStyle.TEXT_BADGE_SP >= 13f)
    }

    @Test
    fun auditM6FontScale14xBudgetAndTvAcceptanceInvariants() {
        val mainSrc = readSource("MainActivity.kt")
        val homeSrc = readSource("HomeScreen.kt")
        val waterfallSrc = readSource("PosterWaterfallView.kt")
        val toolsSrc = readSource("TvTools.kt")
        val styleSrc = readSource("TvStyle.kt")

        // Compute 1.4x fontScale Search screen vertical poster budget on standard 1080p TV (960x540dp).
        val fontScale = 1.4
        val lineHeightFactor = 1.25
        val screenHeightDp = 540.0
        val screenWidthDp = 960.0
        val usableHeightDp = screenHeightDp * 0.90 // 5% top + 5% bottom overscan safe padding
        val topNavDp = 44.0 + 8.0 + 1.0 + 6.0 // 59dp (inlineContentFilters == true at widthDp=960, fontScale=1.4)
        val searchRowDp = 45.0
        val previewDp = 5.0 + 8.0 + (20.0 * fontScale * lineHeightFactor) // compact=true, metadata=false
        val foundSp = if (mainSrc.contains(""""找到 ${'$'}foundCount""") && mainSrc.lineSequence().any { it.contains("找到 ") && it.contains(",12f,") }) 12.0 else 14.0
        val foundCountDp = (2.0 * foundSp * fontScale * lineHeightFactor) + 6.0
        val pagingDp = 0.0 // Pagination-free infinite waterfall (no 上一页/下一页 bar)
        val scrollHeightDp = usableHeightDp - topNavDp - searchRowDp - previewDp - foundCountDp - pagingDp

        val badgeSp = if (mainSrc.lineSequence().any { it.contains("val badge=text(") && it.contains(",12f,") }) 12.0 else 13.0
        val cardCaptionDp = 4.0 + 9.0 + (2.0 * 14.0 * fontScale * lineHeightFactor) + 7.0 + max(19.0, badgeSp * fontScale * lineHeightFactor)
        val cardCount = 5 // fontScale > 1.2f -> 5 columns
        val gapDp = 14.0
        val cardWidthDp = (screenWidthDp * 0.90 - gapDp * (cardCount - 1)) / cardCount
        val desiredPosterDp = (cardWidthDp - 8.0) / TvStyle.POSTER_ASPECT
        val fittedPosterDp = min(desiredPosterDp, max(48.0, scrollHeightDp - cardCaptionDp - 10.0))

        // Count any scaleX / scaleY usage on cards in HomeScreen, PosterWaterfallView, or MainActivity.
        val scaleRegex = Regex("""\bscale[XY]\b""")
        val scaleMatches = scaleRegex.findAll(homeSrc).count() + scaleRegex.findAll(waterfallSrc).count() + scaleRegex.findAll(mainSrc).count()

        // Verify all critical TvAcceptance invariants are intact.
        val invariants = mapOf(
            "HomeScreen.refresh" to homeSrc.contains("val refresh="),
            "channelTag" to homeSrc.contains(""""channel:${'$'}{shelf.key}""""),
            "homeRefreshTag" to homeSrc.contains(""""home:refresh""""),
            "homeMoreTag" to homeSrc.contains(""""home:more""""),
            "confirmOnlyChannelSwitch" to run {
                val tagIdx = homeSrc.indexOf("tag=\"channel:")
                val applyIdx = if (tagIdx >= 0) homeSrc.lastIndexOf(".apply {", tagIdx) else -1
                if (applyIdx < 0) false else {
                    val blk = extractBraceBlock(homeSrc, applyIdx)
                    val focusIdx = blk.indexOf("setOnFocusChangeListener")
                    focusIdx >= 0 && !extractBraceBlock(blk, focusIdx).contains("showChannel(")
                }
            },
            "catalogCardTag" to (mainSrc.contains("card.tag=item.id") || waterfallSrc.contains("holder.card.tag = item.key")),
            "posterParentChain" to (
                (mainSrc.contains("val artwork=FrameLayout(this); card.addView(artwork") && mainSrc.contains("artwork.addView(image")) ||
                    (waterfallSrc.contains("val artwork = FrameLayout(ctx)") && waterfallSrc.contains("card.addView(artwork") && waterfallSrc.contains("artwork.addView(image"))
                ),
            "navTabs" to listOf("首页", "搜索", "排行榜", "收藏", "最近观看", "设置").all { mainSrc.contains("\"$it\"") },
            "detailLabels" to (mainSrc.contains("\"开始观看\"") && mainSrc.contains("\"继续第 ")),
            "waterfallGrid" to (mainSrc.contains("PosterWaterfallView") && !mainSrc.contains("\"上一页\"") && !mainSrc.contains("\"下一页\"")),
            "playerLabels" to (mainSrc.contains("\"下一集\"") && mainSrc.contains("\"返回详情\"")),
            "tvToolsAlertDialog" to toolsSrc.contains("AlertDialog.Builder"),
            "tvStyleCaptionHeight" to styleSrc.contains("fun captionHeight("),
        )
        val missingInvariants = invariants.filterValues { !it }.keys

        println(
            String.format(
                Locale.US,
                "UIBENCH|M6|poster14xDp=%.1f|scrollHeightDp=%.1f|cardScaleCount=%d|invariantsOk=%d/%d|missing=%s",
                fittedPosterDp,
                scrollHeightDp,
                scaleMatches,
                invariants.size - missingInvariants.size,
                invariants.size,
                missingInvariants.joinToString(","),
            ),
        )
        assertTrue("M6 1.4x Search poster height must be >= 80dp, got $fittedPosterDp", fittedPosterDp >= 80.0)
        assertEquals("M6 scaleX/scaleY must not be used on cards", 0, scaleMatches)
        assertTrue("Missing TvAcceptance invariants: $missingInvariants", missingInvariants.isEmpty())
    }
}
