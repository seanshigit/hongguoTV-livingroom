// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM audit verifying Living-Room Cinema 2.0 focus clarity, explicit D-pad wiring,
 * AAA Warm Persimmon contrast, and acceptance invariants for Hongguo account dialogs in TvTools.kt.
 */
class AccountDialogFocusAuditTest {
    private fun appMainDir(): File {
        val candidates = listOf(
            File("src/main"),
            File("app/src/main"),
            File("kotlin-tv/app/src/main"),
        )
        return candidates.firstOrNull { File(it, "kotlin/com/hongguotv/nativeapp/TvTools.kt").isFile }
            ?: error("Could not locate app/src/main from ${File(".").absolutePath}")
    }

    private fun readSource(name: String): String =
        File(appMainDir(), "kotlin/com/hongguotv/nativeapp/$name").readText()

    private fun extractFunctionBody(source: String, startIndex: Int): String {
        val openParen = source.indexOf('(', startIndex)
        if (openParen < 0) return extractBraceBlock(source, startIndex)
        var depth = 0
        var i = openParen
        while (i < source.length) {
            when (source[i]) {
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) return extractBraceBlock(source, i + 1)
                }
            }
            i++
        }
        return extractBraceBlock(source, startIndex)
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
        return (max(l1, l2) + 0.05) / (min(l1, l2) + 0.05)
    }

    @Test
    fun accountDialogUsesCinemaModalButtonsWithExplicitDpadAndSyncFocus() {
        val toolsSrc = readSource("TvTools.kt")
        val accountIdx = toolsSrc.indexOf("fun account(")
        assertTrue("TvTools.kt must define fun account(...)", accountIdx >= 0)
        val accountBody = extractFunctionBody(toolsSrc, accountIdx)

        assertFalse(
            "account(...) must not construct unstyled Button(activity) views",
            accountBody.contains("Button(activity)"),
        )
        assertTrue(
            "TvTools.kt must define modalButton(...) using TvStyle.dialogActionBackground",
            toolsSrc.contains("private fun modalButton(") &&
                toolsSrc.contains("TvStyle.dialogActionBackground(") &&
                toolsSrc.contains("TvStyle.accentFocusTextColor()"),
        )
        assertTrue(
            "TvTools.kt must style AlertDialog windows and buttons via styleDialogWindowAndButtons",
            toolsSrc.contains("private fun styleDialogWindowAndButtons(next: AlertDialog)") &&
                toolsSrc.contains("TvStyle.sheetBackground(activity)"),
        )

        val modalIdx = toolsSrc.indexOf("private fun modalButton(")
        val modalBody = extractFunctionBody(toolsSrc, modalIdx)
        assertTrue(
            "modalButton must use TvStyle.dialogActionBackground",
            modalBody.contains("TvStyle.dialogActionBackground("),
        )
        assertTrue(
            "modalButton must use TvStyle.accentFocusTextColor()",
            modalBody.contains("TvStyle.accentFocusTextColor()"),
        )

        assertTrue(
            "account(...) must build signed-in and QR actions via modalButton",
            listOf("立即同步", "合并本机记录", "退出登录", "刷新二维码", "关闭").all { label ->
                accountBody.contains("\"$label\"")
            } && accountBody.contains("modalButton("),
        )
        assertTrue(
            "account(...) must wire explicit D-pad nextFocusLeftId/RightId/UpId/DownId links",
            accountBody.contains("nextFocusLeftId") &&
                accountBody.contains("nextFocusRightId") &&
                accountBody.contains("nextFocusUpId") &&
                accountBody.contains("nextFocusDownId"),
        )
        assertTrue(
            "account(...) must request immediate and posted focus on syncBtn (立即同步)",
            accountBody.contains("syncBtn.requestFocus()") &&
                Regex("""syncBtn\.post\s*\{[^}]*syncBtn\.requestFocus\(\)[^}]*\}""").containsMatchIn(accountBody),
        )
        assertFalse(
            "syncBtn must stay focusable and enabled while syncing",
            Regex("""syncBtn\.(?:isFocusable|isEnabled)\s*=\s*false""").containsMatchIn(accountBody),
        )
        assertTrue(
            "QR dialog must post initial focus to closeBtn and shift focus to refreshBtn on expiry/cancel/failure",
            Regex("""closeBtn\.post\s*\{[^}]*closeBtn\.requestFocus\(\)[^}]*\}""").containsMatchIn(accountBody) &&
                accountBody.contains("refreshBtn.requestFocus()"),
        )
        assertTrue(
            "QR dialog must offer 手机号登录 entry and phoneAccount must use modalButton with country code picker",
            accountBody.contains("\"手机号登录\"") &&
                toolsSrc.contains("private fun phoneAccount(") &&
                toolsSrc.contains("PhoneLoginClient.COUNTRIES") &&
                !extractFunctionBody(toolsSrc, toolsSrc.indexOf("private fun phoneAccount(")).contains("Button(activity)"),
        )

        val closeBody = extractFunctionBody(toolsSrc, toolsSrc.indexOf("fun close("))
        assertTrue(
            "TvTools.close() must synchronously run dialogCleanup, clear dialog, close phone, and dismiss previous (BUG-C1)",
            closeBody.contains("val previous = dialog") &&
                closeBody.contains("val cleanup = dialogCleanup") &&
                closeBody.contains("cleanup?.invoke()") &&
                closeBody.contains("previous?.dismiss()"),
        )
        val phoneBody = extractFunctionBody(toolsSrc, toolsSrc.indexOf("private fun phoneAccount("))
        assertTrue(
            "TvTools.phoneAccount() must track per-target monotonic cooldown via SystemClock.elapsedRealtime() and cooldownTarget (BUG-C4), guard SMS phone mismatch via sentTarget, set IME actions/filters, and hide soft keyboard (BUG-REG-1)",
            phoneBody.contains("SystemClock.elapsedRealtime()") &&
                phoneBody.contains("cooldownTarget") &&
                phoneBody.contains("sentTarget") &&
                phoneBody.contains("IME_ACTION_NEXT") &&
                phoneBody.contains("IME_ACTION_DONE") &&
                phoneBody.contains("hideSoftInputFromWindow") &&
                phoneBody.contains("LengthFilter(maxLength)") &&
                phoneBody.contains("hintDesc.isNotEmpty()") &&
                !phoneBody.contains("System.currentTimeMillis()"),
        )

        val accountMgrSrc = readSource("OfficialAccountManager.kt")
        val startQrBody = extractFunctionBody(accountMgrSrc, accountMgrSrc.indexOf("fun startQr("))
        val sendBody = extractFunctionBody(accountMgrSrc, accountMgrSrc.indexOf("fun sendPhoneCode("))
        val verifyBody = extractFunctionBody(accountMgrSrc, accountMgrSrc.indexOf("fun verifyPhoneCode("))
        assertTrue(
            "OfficialAccountManager.startQr() must cancelPhoneLogin() first and assign qrFuture inside synchronized(lock) (BUG-C3/C4)",
            startQrBody.contains("cancelPhoneLogin()") &&
                startQrBody.contains("qrFuture = submitted"),
        )
        assertTrue(
            "sendPhoneCode() and verifyPhoneCode() must invoke events.failed on early return, load passportPrefs on phoneWorker, and guard phoneFuture under lock (BUG-C2/C4)",
            sendBody.contains("events.failed(\"当前状态暂不可发送验证码\", canRetryCode = false)") &&
                verifyBody.contains("events.failed(\"当前状态暂不可验证登录\", canRetryCode = false)") &&
                sendBody.indexOf("phoneWorker.submit") in 0 until sendBody.indexOf("passportPrefs.getString(\"intl_device\"") &&
                sendBody.contains("phoneFuture = submitted") &&
                verifyBody.contains("phoneFuture = submitted"),
        )
    }

    @Test
    fun tvToolsPreservesAcceptanceLifecycleAndDesignSystemInvariants() {
        val toolsSrc = readSource("TvTools.kt")

        assertTrue(
            "QR login dialog must keep exact live text '请用红果 App 扫码' for AccountAcceptance",
            toolsSrc.contains("请用红果 App 扫码"),
        )
        assertTrue(
            "TvTools.open must preserve exact reflected signature for DialogLifecycleAcceptance",
            Regex("""private\s+fun\s+open\(\s*next:\s*AlertDialog\s*,\s*anchor:\s*View\?\s*,\s*onClose:\s*\(\)\s*->\s*Unit\s*=\s*\{\s*\}\s*\)""")
                .containsMatchIn(toolsSrc),
        )
        assertTrue(
            "TvTools.kt must preserve AlertDialog.Builder usage",
            toolsSrc.contains("AlertDialog.Builder"),
        )

        val openIdx = toolsSrc.indexOf("private fun open(")
        val openBody = extractFunctionBody(toolsSrc, openIdx)
        assertTrue(
            "open(...) must call styleDialogWindowAndButtons(next) after next.show()",
            openBody.indexOf("next.show()") in 0 until openBody.indexOf("styleDialogWindowAndButtons(next)"),
        )

        val allocRegex = Regex("""GradientDrawable\s*\(|TvStyle\.shape\s*\(|TvStyle\.card\s*\(""")
        val listenerRegex = Regex("""setOnFocusChangeListener\s*\{""")
        for (match in listenerRegex.findAll(toolsSrc)) {
            val body = extractBraceBlock(toolsSrc, match.range.first)
            assertFalse(
                "Focus change listener in TvTools.kt must not allocate drawables: $body",
                allocRegex.containsMatchIn(body),
            )
        }
    }

    @Test
    fun dialogActionBackgroundFocusedContrastMeetsAaaStandard() {
        val styleSrc = readSource("TvStyle.kt")
        val dialogBgIdx = styleSrc.indexOf("fun dialogActionBackground(")
        assertTrue("TvStyle.kt must define dialogActionBackground", dialogBgIdx >= 0)
        val dialogBgBody = extractFunctionBody(styleSrc, dialogBgIdx)
        assertTrue(
            "dialogActionBackground focused state must fill with TvStyle.accent",
            Regex("""state_focused\)\s*,\s*shape\(context\s*,\s*accent\b""").containsMatchIn(dialogBgBody),
        )

        val accentTextIdx = styleSrc.indexOf("fun accentFocusTextColor(")
        assertTrue("TvStyle.kt must define accentFocusTextColor", accentTextIdx >= 0)
        val accentTextSnippet = styleSrc.substring(accentTextIdx, min(styleSrc.length, accentTextIdx + 360))
        assertTrue(
            "accentFocusTextColor focused state must use TvStyle.onAccent",
            accentTextSnippet.contains("state_focused") && accentTextSnippet.contains("onAccent"),
        )

        val focusedContrast = contrastRatio(TvStyle.onAccent, TvStyle.accent)
        assertTrue(
            "dialogActionBackground focused pill contrast (onAccent on accent) must be >= 7.50 AAA, got $focusedContrast",
            focusedContrast >= 7.50,
        )
        assertTrue(
            "Resting modal button text on surface must be >= 7.0 AAA",
            contrastRatio(TvStyle.text, TvStyle.surface) >= 7.0,
        )
        assertTrue(
            "Primary modal button text on raised must be >= 7.0 AAA",
            contrastRatio(TvStyle.text, TvStyle.raised) >= 7.0,
        )
        assertTrue(
            "Status panel secondary text (muted on panel) must be >= 4.5 AA",
            contrastRatio(TvStyle.muted, TvStyle.panel) >= 4.5,
        )
    }
}
