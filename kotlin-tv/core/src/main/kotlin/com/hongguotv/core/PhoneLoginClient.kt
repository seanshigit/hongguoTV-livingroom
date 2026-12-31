// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

data class PhoneCountry(val code: String, val name: String, val minDigits: Int, val maxDigits: Int)

/** Reusable device identity for overseas SMS passport login. */
data class PassportDevice(
    val deviceId: String,
    val installId: String,
    val cdid: String,
    val openudid: String,
    val clientUdid: String,
    val cookies: Map<String, String> = emptyMap(),
) {
    val registered: Boolean get() = deviceId.isNotBlank() && installId.isNotBlank() && cdid.isNotBlank()

    fun encode(): String = JSONObject()
        .put("device_id", deviceId)
        .put("install_id", installId)
        .put("cdid", cdid)
        .put("openudid", openudid)
        .put("clientudid", clientUdid)
        .put("cookies", JSONObject(cookies))
        .toString()

    companion object {
        fun decode(raw: String): PassportDevice? = runCatching {
            val json = JSONObject(raw)
            val did = json.optString("device_id")
            val iid = json.optString("install_id")
            val cdid = json.optString("cdid")
            if (!isPositiveNumericId(did) || !isPositiveNumericId(iid) || !cdid.matches(Regex("[0-9a-fA-F-]{36}"))) {
                return null
            }
            val cookieMap = linkedMapOf<String, String>()
            json.optJSONObject("cookies")?.let { obj ->
                obj.keys().forEach { key ->
                    val value = obj.optString(key)
                    if (value.isNotBlank()) cookieMap[key] = value
                }
            }
            PassportDevice(
                deviceId = did,
                installId = iid,
                cdid = cdid,
                openudid = json.optString("openudid"),
                clientUdid = json.optString("clientudid"),
                cookies = cookieMap,
            )
        }.getOrNull()
    }
}

/**
 * Country-code + phone SMS login via official app passport endpoints:
 * - Mainland (+86) uses branch-0 app signing against security.snssdk.com without device_id/iid in query.
 * - Overseas (+852/+853/+886/+60/+65/...) registers a passport device identity and uses mode-4 signing
 *   with XOR-5 wire encoding, then retrieves account profile via api5-normal-lq.fqnovel.com so users
 *   outside mainland China do not depend on the web QR host.
 */
class PhoneLoginClient(
    http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .build(),
    intlDevice: PassportDevice? = null,
    private val onIntlDevice: ((PassportDevice) -> Unit)? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    internal val passportBase: String = PASSPORT_HOST,
    internal val deviceBase: String = DEVICE_HOST,
    internal val accountInfoBase: String = ACCOUNT_INFO_HOST,
) {
    class Failure(
        message: String,
        val errorCode: Int? = null,
        val canRetryCode: Boolean = false,
        val needsWebsite: Boolean = false,
    ) : IOException(message)

    data class Sent(val maskedMobile: String, val retrySeconds: Int)

    private data class PassportReply(
        val json: JSONObject?,
        val httpCode: Int,
        val cookies: Map<String, String?>,
    )

    private val http = http.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .cookieJar(CookieJar.NO_COOKIES)
        .build()
    private val signer = Signer(clock = clock)
    private val random = SecureRandom()
    private val stateLock = Any()
    private var attemptGen = 0L
    private var mobile = ""
    private var ticket = ""
    private var sent = false
    private var pendingLoginData: JSONObject? = null
    private val nextSmsAtByMobile = HashMap<String, Long>()
    private val cookies = linkedMapOf<String, String>()
    private val submittedCodes = mutableSetOf<String>()
    private var device: PassportDevice? = intlDevice?.takeIf { it.registered }

    private fun hasValidSessionCookie(jar: Map<String, String>): Boolean =
        jar["sessionid"]?.let { it.isNotBlank() && it.none(Char::isISOControl) } == true ||
            jar["sessionid_ss"]?.let { it.isNotBlank() && it.none(Char::isISOControl) } == true

    private fun applyCookiesLocked(updates: Map<String, String?>) {
        for ((k, v) in updates) {
            if (v == null) cookies.remove(k) else cookies[k] = v
        }
    }

    fun sendCode(countryCode: String, number: String): Sent {
        val formatted = format(countryCode, number)
        val startGen = synchronized(stateLock) {
            val now = clock()
            val nextAllowed = nextSmsAtByMobile[formatted] ?: 0L
            if (now < nextAllowed) {
                val waitSec = ((nextAllowed - now + 999L) / 1000L).coerceAtLeast(1L)
                throw Failure("请等待 ${waitSec} 秒后再重新获取验证码")
            }
            attemptGen
        }

        val reply = callPassport(
            formatted,
            "/passport/mobile/send_code/v1/",
            mapOf("mobile" to formatted, "type" to LOGIN_CODE_TYPE),
            form = false,
            cookieSnap = emptyMap(),
        )
        val json = reply.json ?: JSONObject().put("http", reply.httpCode)
        val data = json.optJSONObject("data") ?: JSONObject()
        val retry: Int
        synchronized(stateLock) {
            if (attemptGen != startGen) throw IOException("登录已取消")
            if (needsWebsite(data)) {
                throw Failure("平台要求滑块等额外验证，电视上无法完成；请改用扫码登录", data.optInt("error_code", 1105), needsWebsite = true)
            }
            if (!json.optString("message").equals("success", true)) throw failureFrom(data)
            attemptGen++
            mobile = formatted
            ticket = data.optString("mobile_ticket")
            cookies.clear()
            applyCookiesLocked(reply.cookies)
            submittedCodes.clear()
            pendingLoginData = null
            retry = data.optInt("retry_time", 60).coerceIn(1, 3600)
            nextSmsAtByMobile[formatted] = clock() + retry * 1000L
            sent = true
        }
        return Sent(maskMobile(formatted), retry)
    }

    fun verifyCode(rawCode: String): AccountSession {
        val pendingRecovery: Triple<Long, String, JSONObject?>? = synchronized(stateLock) {
            if (hasValidSessionCookie(cookies)) {
                Triple(attemptGen, mobile, pendingLoginData)
            } else {
                null
            }
        }
        if (pendingRecovery != null) {
            return buildSession(pendingRecovery.first, pendingRecovery.second, pendingRecovery.third)
        }
        val code = rawCode.trim()
        val gen: Long
        val snapMobile: String
        var curTicket: String
        var snapCookies: Map<String, String>
        synchronized(stateLock) {
            if (!sent) throw Failure("请先获取短信验证码")
            if (!code.matches(Regex("[0-9]{4,8}"))) {
                throw Failure("请输入 4—8 位数字验证码", canRetryCode = true)
            }
            if (!submittedCodes.add(code)) {
                throw Failure("该验证码已提交过，请输入新的验证码", canRetryCode = true)
            }
            sent = false
            gen = attemptGen
            snapMobile = mobile
            curTicket = ticket
            snapCookies = LinkedHashMap(cookies)
        }

        var sawExpired = false
        var sawNonJsonOr5xx = false
        for ((path, form) in VERIFY_ATTEMPTS) {
            RequestScope.ensureActive()
            synchronized(stateLock) {
                if (attemptGen != gen) throw IOException("登录已取消")
            }
            val reply = try {
                callPassport(
                    snapMobile,
                    path,
                    mapOf("mobile" to snapMobile, "code" to code, "type" to LOGIN_CODE_TYPE, "mobile_ticket" to curTicket),
                    form = form,
                    cookieSnap = snapCookies,
                )
            } catch (e: IOException) {
                synchronized(stateLock) {
                    if (attemptGen == gen && !hasValidSessionCookie(cookies)) {
                        sent = true
                        submittedCodes.remove(code)
                    }
                }
                throw e
            }
            val data = reply.json?.optJSONObject("data")
            val hasSession = synchronized(stateLock) {
                if (attemptGen != gen) throw IOException("登录已取消")
                applyCookiesLocked(reply.cookies)
                snapCookies = LinkedHashMap(cookies)
                val sessionPresent = hasValidSessionCookie(cookies)
                if (sessionPresent) {
                    pendingLoginData = data
                } else {
                    data?.optString("mobile_ticket")?.takeIf { it.isNotBlank() }?.let {
                        ticket = it
                        curTicket = it
                    }
                }
                sessionPresent
            }
            if (hasSession) {
                return buildSession(gen, snapMobile, data)
            }
            if (data == null) {
                if (reply.json == null || reply.httpCode >= 500) sawNonJsonOr5xx = true
                continue
            }
            when (data.optInt("error_code", 0)) {
                0 -> continue
                1 -> {
                    sawExpired = true
                    continue
                }
                else -> {
                    val problem = failureFrom(data)
                    synchronized(stateLock) {
                        if (attemptGen == gen) {
                            sent = problem.canRetryCode
                        }
                    }
                    throw problem
                }
            }
        }
        if (!sawExpired && sawNonJsonOr5xx) {
            synchronized(stateLock) {
                if (attemptGen == gen && !hasValidSessionCookie(cookies)) {
                    sent = true
                    submittedCodes.remove(code)
                }
            }
            throw Failure("短信登录服务暂时异常，请重试验证码", canRetryCode = true)
        }
        throw Failure(
            if (sawExpired) "登录会话已失效，请重新获取验证码" else "登录未成功，平台未返回登录会话",
            if (sawExpired) 1 else null,
        )
    }

    fun cancel() {
        synchronized(stateLock) {
            attemptGen++
            sent = false
            ticket = ""
            pendingLoginData = null
            cookies.clear()
            submittedCodes.clear()
        }
    }

    private fun buildSession(gen: Long, snapMobile: String, loginData: JSONObject?): AccountSession {
        val deviceMap = LinkedHashMap(VendorConstants.device)
        val mergedCookies = linkedMapOf<String, String>()
        synchronized(stateLock) {
            if (attemptGen != gen) throw IOException("登录已取消")
            val intl = if (snapMobile.startsWith("+")) device else null
            if (intl != null && intl.registered) {
                deviceMap["device_id"] = intl.deviceId
                deviceMap["iid"] = intl.installId
                deviceMap["cdid"] = intl.cdid
                if (intl.openudid.isNotBlank()) deviceMap["openudid"] = intl.openudid
                mergedCookies.putAll(intl.cookies)
            } else {
                deviceMap["device_id"] = FIXED_DEVICE_ID
                deviceMap["iid"] = FIXED_INSTALL_ID
                deviceMap["cdid"] = UUID.randomUUID().toString()
            }
            mergedCookies.putAll(cookies)
            if (!hasValidSessionCookie(mergedCookies)) throw Failure("登录会话已失效，请重新获取验证码")
        }
        val cookieHeader = mergedCookies.entries
            .filter { (k, v) -> k.isNotBlank() && v.isNotBlank() && k.none(Char::isISOControl) && v.none(Char::isISOControl) }
            .joinToString("; ") { (k, v) -> "$k=$v" }

        val profile = runCatching { fetchAccountInfo(cookieHeader, deviceMap) }.getOrNull() ?: loginData
        RequestScope.ensureActive()
        val uid = listOfNotNull(profile, loginData)
            .firstNotNullOfOrNull { obj ->
                obj.str("user_id_str").ifBlank { obj.str("user_id") }.takeIf { isPositiveNumericId(it) }
            } ?: throw Failure("登录成功但未获取到账号编号，请重试", canRetryCode = true)
        val name = listOfNotNull(profile, loginData)
            .flatMap { obj -> listOf(obj.str("name"), obj.str("screen_name"), obj.str("username")) }
            .firstOrNull { it.isNotBlank() }
            ?.filterNot(Char::isISOControl)
            ?.take(100)
            ?.ifBlank { null }
            ?: "红果用户"
        val session = AccountSession(uid, name, cookieHeader, deviceMap)
        synchronized(stateLock) {
            if (attemptGen != gen) throw IOException("登录已取消")
            attemptGen++
            sent = false
            ticket = ""
            pendingLoginData = null
            cookies.clear()
            submittedCodes.clear()
        }
        return session
    }

    private fun fetchAccountInfo(cookieHeader: String, deviceMap: Map<String, String>): JSONObject? {
        val values = deviceMap.toMutableMap()
        listOf("version_code", "manifest_version_code", "update_version_code", "pv_player").forEach { values[it] = VERSION_CODE }
        values["version_name"] = VERSION_NAME
        val signed = signer.sign("$accountInfoBase/passport/account/info/v2/", values)
        val req = Request.Builder().url(signed.url)
        signed.headers.forEach { (k, v) -> req.header(k, v) }
        req.header("User-Agent", VendorConstants.VIDEO_UA.replace("/71332", "/$VERSION_CODE"))
            .header("Accept", "application/json")
            .header("Cookie", cookieHeader)
            .header("x-ss-dp", "8662")
            .header("x-tt-store-region", "cn")
            .header("x-tt-store-region-src", "did")
        return RequestScope.execute(http.newCall(req.build())) { response ->
            if (response.code != 200) return@execute null
            val body = response.body ?: return@execute null
            val bytes = readBoundedBytes(body.byteStream(), body.contentLength(), MAX_RESPONSE_BYTES)
            if (bytes.size > MAX_RESPONSE_BYTES) return@execute null
            val json = runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull() ?: return@execute null
            if (!json.optString("message").equals("success", true)) return@execute null
            json.optJSONObject("data")
        }
    }

    private fun callPassport(
        targetMobile: String,
        path: String,
        params: Map<String, String>,
        form: Boolean,
        cookieSnap: Map<String, String>,
    ): PassportReply {
        if (targetMobile.startsWith("+")) return callInternational(path, params, cookieSnap)
        val dev = LinkedHashMap(VendorConstants.device).apply {
            put("device_id", FIXED_DEVICE_ID)
            put("iid", FIXED_INSTALL_ID)
            for (k in listOf("version_code", "manifest_version_code", "update_version_code", "pv_player")) put(k, "73932")
            put("version_name", "7.3.9.32")
        }
        val passportParams = mapOf("aid" to "8662", "app_name" to "novelread", "device_platform" to "android") +
            params.filterValues { it.isNotBlank() }
        val payload = if (form) Signer.encode(passportParams).toByteArray(Charsets.UTF_8) else null
        val signed = signer.sign(
            base = passportBase + path,
            values = if (form) dev else dev + passportParams,
            body = payload,
            includeDeviceInQuery = false,
        )
        val request = Request.Builder().url(signed.url)
        signed.headers.forEach { (k, v) -> request.header(k, v) }
        if (cookieSnap.isNotEmpty()) {
            request.header("Cookie", cookieSnap.entries.joinToString("; ") { "${it.key}=${it.value}" })
        }
        if (payload != null) {
            request.post(payload.toRequestBody("application/x-www-form-urlencoded".toMediaType()))
        }
        return executePassport(request)
    }

    private fun callInternational(path: String, params: Map<String, String>, cookieSnap: Map<String, String>): PassportReply {
        val dev = ensureIntlDevice()
        val wireParams = LinkedHashMap<String, String>().apply {
            put("account_sdk_source", "app")
            put("passport_support_flow", "captcha,verify")
            put("mix_mode", "1")
            if (path.contains("send_code")) {
                put("auto_read", "0")
                put("unbind_exist", "34")
            }
            params.forEach { (key, value) ->
                if (value.isBlank()) return@forEach
                if (key == "type" && !path.contains("send_code")) return@forEach
                put(
                    key,
                    when (key) {
                        "mobile" -> xorWire(wire(value))
                        "code", "type", "mobile_ticket" -> xorWire(value)
                        else -> value
                    },
                )
            }
        }
        val body = Signer.encode(wireParams.toSortedMap()).toByteArray(Charsets.UTF_8)
        val (query, headers) = signInternational(deviceQuery(dev), body, clock(), random)
        val request = Request.Builder().url("$passportBase$path?$query")
            .header("User-Agent", PASSPORT_UA)
            .header("Accept", "application/json")
            .header("X-XS-From-Web", "0")
            .header("Sdk-Version", "2")
            .header("Passport-Sdk-Version", "5051452")
            .header("X-SS-DP", "8662")
            .header("X-Vc-Bdturing-Sdk-Version", "4.0.3.cn")
            .header("Lc", "101")
        val jar = LinkedHashMap<String, String>().apply {
            putAll(dev.cookies)
            putAll(cookieSnap)
        }
        request.header("X-Tt-Store-Region", jar["store-region"] ?: "cn")
            .header("X-Tt-Store-Region-Src", "did")
        headers.forEach { (k, v) -> request.header(k, v) }
        if (jar.isNotEmpty()) {
            request.header("Cookie", jar.entries.joinToString("; ") { "${it.key}=${it.value}" })
        }
        request.post(body.toRequestBody("application/x-www-form-urlencoded; charset=UTF-8".toMediaType()))
        return executePassport(request)
    }

    private fun ensureIntlDevice(): PassportDevice {
        synchronized(stateLock) { device?.takeIf { it.registered } }?.let { return it }
        val registered = try {
            registerInternationalDevice(http, deviceBase, clock, random)
        } catch (e: Exception) {
            RequestScope.ensureActive()
            throw Failure("境外号码初始化失败（${e.message ?: "设备注册未完成"}），请稍后重试或改用扫码登录")
        }
        val publish = synchronized(stateLock) {
            val existing = device?.takeIf { it.registered }
            if (existing != null) return existing
            device = registered
            true
        }
        if (publish) onIntlDevice?.invoke(registered)
        return registered
    }

    private fun executePassport(builder: Request.Builder): PassportReply =
        RequestScope.execute(http.newCall(builder.build())) { response ->
            val parsedCookies = linkedMapOf<String, String?>()
            response.headers("Set-Cookie").forEach { line ->
                val parts = line.split(';')
                val pair = parts.firstOrNull().orEmpty()
                val name = pair.substringBefore('=').trim()
                val value = pair.substringAfter('=', "").trim()
                if (name.isEmpty()) return@forEach
                val expired = value.isEmpty() || parts.drop(1).any { attr ->
                    val trimmed = attr.trim()
                    trimmed.startsWith("Max-Age=", ignoreCase = true) &&
                        (trimmed.substringAfter('=').trim().toLongOrNull() ?: 1L) <= 0L
                }
                parsedCookies[name] = if (expired) null else value
            }
            val body = response.body ?: return@execute PassportReply(null, response.code, parsedCookies)
            val bytes = readBoundedBytes(body.byteStream(), body.contentLength(), MAX_RESPONSE_BYTES)
            if (bytes.size > MAX_RESPONSE_BYTES) throw IOException("短信登录响应过大")
            val text = String(bytes, Charsets.UTF_8)
            val parsedJson = runCatching { JSONObject(text) }.getOrNull()
            PassportReply(parsedJson, response.code, parsedCookies)
        }

    private fun needsWebsite(data: JSONObject): Boolean =
        data.has("verify_center_decision_conf") || data.optString("captcha").isNotBlank() || data.optInt("error_code", 0) == 1105

    private fun failureFrom(data: JSONObject): Failure {
        val code = data.optInt("error_code", -1)
        val website = needsWebsite(data)
        val text = when {
            website -> "平台要求滑块等额外验证，电视上无法完成；请改用扫码登录"
            code == 1102 || code == 1202 -> "验证码有误，请检查后重新输入"
            code == 1103 || code == 1104 -> "验证码已失效，请重新获取后再试"
            code == 1106 || code == 1107 -> "获取验证码过于频繁，请稍后再试"
            code == 1203 -> "错误次数过多或验证码已过期，请重新获取验证码"
            else -> data.optString("description")
                .replace(Regex("[0-9]{7,}"), "***")
                .take(100)
                .ifBlank { "手机号登录失败，请稍后重试" }
        }
        val full = if (code > 0 && !text.contains("错误码")) "$text（错误码 $code）" else text
        return Failure(full, code.takeIf { it >= 0 }, canRetryCode = !website && (code == 1102 || code == 1202), needsWebsite = website)
    }

    companion object {
        private const val PASSPORT_HOST = "https://security.snssdk.com"
        private const val DEVICE_HOST = "https://log.snssdk.com"
        private const val ACCOUNT_INFO_HOST = "https://api5-normal-lq.fqnovel.com"
        private const val VERSION_NAME = "7.3.5.32"
        private const val VERSION_CODE = "73532"
        private const val PASSPORT_UA =
            "com.phoenix.read/$VERSION_CODE (Linux; U; Android 16; zh_CN; 25053RT47C; Build/BP2A.250605.031.A3; Cronet/TTNetVersion:04657795 2026-01-23 QuicVersion:c67e9834 2025-09-08)"
        private const val FIXED_DEVICE_ID = "1905892595378490"
        private const val FIXED_INSTALL_ID = "1905892595382586"
        private const val LOGIN_CODE_TYPE = "24"
        private const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024
        private val TT_MAGIC = byteArrayOf(0x74, 0x63, 0x05, 0x10, 0x00, 0x00)
        private val KDF_SALT = hex(
            "4dd4c2e6b83162090e52b3c7a6733ba41cb2462b829ab58a196b39db57177524f49baf7f08e8d68d26a72e37c1a95a2f1f05a51892aef2949732b62a38aadd58",
        )
        private val VERIFY_ATTEMPTS = listOf(
            "/passport/mobile/sms_login/" to true,
            "/passport/mobile/sms_login_only/" to true,
            "/passport/mobile/sms_login_continue/" to true,
            "/passport/mobile/validate_code/v1/" to false,
            "/passport/mobile/validate_code/v1/" to true,
        )

        val COUNTRIES = listOf(
            PhoneCountry("+86", "中国大陆", 11, 11),
            PhoneCountry("+852", "中国香港", 8, 8),
            PhoneCountry("+853", "中国澳门", 8, 8),
            PhoneCountry("+886", "中国台湾", 9, 10),
            PhoneCountry("+60", "马来西亚", 9, 10),
            PhoneCountry("+65", "新加坡", 8, 8),
            PhoneCountry("+62", "印度尼西亚", 10, 13),
            PhoneCountry("+95", "缅甸", 9, 10),
            PhoneCountry("+63", "菲律宾", 7, 10),
            PhoneCountry("+84", "越南", 9, 10),
            PhoneCountry("+855", "柬埔寨", 8, 9),
            PhoneCountry("+81", "日本", 9, 11),
            PhoneCountry("+82", "韩国", 8, 11),
            PhoneCountry("+971", "阿联酋", 9, 9),
        )

        fun countryForCode(code: String): PhoneCountry? {
            val clean = code.filter(Char::isDigit)
            return COUNTRIES.firstOrNull { it.code == "+$clean" }
        }

        fun format(countryCode: String, number: String): String {
            val cc = countryCode.filter(Char::isDigit)
            val rawDigits = number.filter(Char::isDigit)
            if (cc == "86") {
                require(rawDigits.matches(Regex("1\\d{10}"))) { "大陆手机号需为 1 开头的 11 位数字" }
                return rawDigits
            }
            val digits = if (cc == "81" || cc == "82") rawDigits else rawDigits.removePrefix("0")
            require(cc.matches(Regex("[1-9]\\d{0,2}"))) { "区号需为 1—3 位数字" }
            val country = countryForCode("+$cc")
            if (country != null) {
                require(digits.length in country.minDigits..country.maxDigits) {
                    val range = if (country.minDigits == country.maxDigits) "${country.minDigits}" else "${country.minDigits}—${country.maxDigits}"
                    "${country.name}（${country.code}）手机号需为 $range 位数字"
                }
            } else {
                require(digits.length >= 4 && cc.length + digits.length <= 15) { "手机号长度有误：区号与号码合计不超过 15 位" }
            }
            return "+$cc $digits"
        }

        internal fun maskMobile(formatted: String): String {
            val prefix = if (formatted.startsWith("+")) formatted.substringBefore(' ') + " " else ""
            val digits = formatted.substringAfter(' ', formatted)
            val masked = if (digits.length >= 7) digits.take(3) + "****" + digits.takeLast(4)
            else if (digits.length >= 4) digits.take(2) + "**" + digits.takeLast(2)
            else "你的手机"
            return prefix + masked
        }

        fun wire(internalMobile: String): String {
            val text = internalMobile.trim()
            if (!text.startsWith("+")) return text
            val code = text.drop(1).takeWhile(Char::isDigit)
            val local = text.drop(1 + code.length).filter(Char::isDigit)
            val country = countryForCode("+$code") ?: return "+$code$local"
            val widths = when (country.maxDigits) {
                10 -> listOf(3, 4, 3)
                11 -> listOf(3, 4, 4)
                else -> {
                    val width = if (country.maxDigits % 4 == 0) 4 else 3
                    generateSequence(country.maxDigits) { it - width }.takeWhile { it > 0 }.map { width }.toList()
                }
            }
            val groups = mutableListOf<String>()
            var rest = local
            for (width in widths) {
                if (rest.isEmpty()) break
                val take = minOf(width, rest.length)
                groups += rest.take(take)
                rest = rest.drop(take)
            }
            if (rest.isNotEmpty()) groups += rest
            return "+$code" + groups.joinToString(" ")
        }

        fun xorWire(value: String): String =
            value.toByteArray(Charsets.UTF_8).map { (it.u() xor 5).toByte() }.toByteArray().hex()

        internal fun deviceQuery(device: PassportDevice?): LinkedHashMap<String, String> {
            val base = linkedMapOf(
                "ac" to "wifi", "aid" to "8662", "app_name" to "novelread", "channel" to "update_64",
                "device_brand" to "Redmi", "device_platform" to "android", "device_type" to "25053RT47C",
                "dpi" to "520", "language" to "zh", "manifest_version_code" to VERSION_CODE, "os" to "android",
                "os_api" to "36", "os_version" to "16", "resolution" to "1280*2772", "ssmix" to "a",
                "update_version_code" to VERSION_CODE, "version_code" to VERSION_CODE, "version_name" to VERSION_NAME,
            )
            if (device != null && device.registered) {
                base["device_id"] = device.deviceId
                base["iid"] = device.installId
                base["cdid"] = device.cdid
                if (device.openudid.isNotBlank()) base["openudid"] = device.openudid
            }
            return base
        }

        internal fun branchIv(query: String, body: ByteArray, ts: Long): Int {
            var value = 0x20230928
            fun feed(data: ByteArray) {
                for (index in data.indices) {
                    val x = data[index].u()
                    value = if (index and 1 == 0) (value ushr 4) xor value xor (value shl 6) xor x
                    else ((value ushr 7) xor value xor (x or (value shl 12))).inv()
                }
            }
            feed(sm3(query.toByteArray()))
            feed(if (body.isEmpty()) ByteArray(16) else digest("MD5", body))
            feed(le32(ts.toInt()))
            return value
        }

        internal fun tuneBranch2Query(queryBase: Map<String, String>, body: ByteArray, stampMs: Long): String {
            for (offset in 0 until 256) {
                val query = Signer.encode(queryBase + ("_rticket" to (stampMs + offset).toString()))
                if ((branchIv(query, body, stampMs / 1000) and 15) % 3 == 2) return query
            }
            error("无法生成登录签名参数")
        }

        internal fun passportHelios(ts: Long, nonce: Int): String {
            val ascii = digest("MD5", le32(nonce) + "8662".toByteArray()).hex().toByteArray()
            val rounds = ArrayList<Long>(34)
            var k = ascii.i64(0, true)
            val pending = ArrayDeque(listOf(ascii.i64(8, true), ascii.i64(16, true), ascii.i64(24, true)))
            rounds.add(k)
            repeat(33) { i ->
                val x = (java.lang.Long.rotateRight(pending.removeFirst(), 8) + k) xor i.toLong()
                pending.addLast(x)
                k = x xor java.lang.Long.rotateLeft(k, 3)
                rounds.add(k)
            }
            val text = "$ts-1588093228-8662".toByteArray()
            val pad = 16 - text.size % 16
            val plain = text + ByteArray(pad) { pad.toByte() }
            var out = le32(nonce)
            var at = 0
            while (at < plain.size) {
                var a = plain.i64(at, true)
                var b = plain.i64(at + 8, true)
                for (r in rounds) {
                    b = r xor (a + java.lang.Long.rotateRight(b, 8))
                    a = b xor java.lang.Long.rotateLeft(a, 3)
                }
                out += le64(a) + le64(b)
                at += 16
            }
            return out.base64()
        }

        internal fun standardRc4Gorgon(query: String, body: ByteArray?, ts: Long, nonce: Int): String {
            val q = digest("MD5", query.toByteArray())
            val m = if (body == null || body.isEmpty()) ByteArray(16) else digest("MD5", body)
            val data = q.copyOf(4) + m.copyOf(4) + ByteArray(4) + le32(67503104) + be32(ts.toInt())
            val key = byteArrayOf(0x4a, 0x40, 0x16, (nonce ushr 8).toByte(), 0x47, 0x6c, 1, nonce.toByte())
            val s = IntArray(256) { it }
            var j = 0
            for (i in 0..255) {
                j = (j + s[i] + key[i % 8].u()) and 255
                val t = s[i]; s[i] = s[j]; s[j] = t
            }
            j = 0
            var i = 0
            val out = ByteArray(data.size) { n ->
                i = (i + 1) and 255
                j = (j + s[i]) and 255
                val t = s[i]; s[i] = s[j]; s[j] = t
                (data[n].u() xor s[(s[i] + s[j]) and 255]).toByte()
            }
            for (n in out.indices) {
                val rotated = ((out[n].u() shl 4) or (out[n].u() ushr 4)) and 255
                val next = out[if (n + 1 < out.size) n + 1 else 0].u()
                out[n] = (((Integer.reverse((rotated xor next) and 255) ushr 24) xor 20).inv()).toByte()
            }
            return (hex("8404") + byteArrayOf(nonce.toByte(), (nonce ushr 8).toByte(), 0x40, 1) + out).hex()
        }

        internal fun signInternational(
            queryBase: Map<String, String>,
            body: ByteArray,
            stampMs: Long,
            random: SecureRandom = SecureRandom(),
        ): Pair<String, Map<String, String>> {
            val query = tuneBranch2Query(queryBase, body, stampMs)
            val ts = stampMs / 1000
            val r14 = ByteArray(14).also { random.nextBytes(it) }
            val gorgonNonce = r14[0].u() or (r14[1].u() shl 8)
            val heliosNonce = r14[2].u() or (r14[3].u() shl 8) or (r14[4].u() shl 16) or (r14[5].u() shl 24)
            val stampHex = String.format("%08x", stampMs.toInt())
            val trace = "${stampHex}10${r14.copyOfRange(6, 14).hex()}"
            val headers = linkedMapOf(
                "X-Khronos" to ts.toString(),
                "X-SS-Req-Ticket" to query.substringAfter("_rticket=").substringBefore('&'),
                "X-Argus" to le32(ts.toInt()).base64(),
                "X-Ladon" to be32(ts.toInt()).base64(),
                "X-Helios" to passportHelios(ts, heliosNonce),
                "X-Gorgon" to standardRc4Gorgon(query, if (body.isEmpty()) null else body, ts, gorgonNonce),
                "X-TT-Trace-Id" to "00-$trace-${trace.take(16)}-01",
            )
            if (body.isNotEmpty()) headers["X-SS-STUB"] = digest("MD5", body).hex().uppercase()
            return query to headers
        }

        fun registerInternationalDevice(
            http: OkHttpClient,
            deviceBase: String = DEVICE_HOST,
            clock: () -> Long = System::currentTimeMillis,
            random: SecureRandom = SecureRandom(),
        ): PassportDevice {
            fun randUuid(): String {
                val b = ByteArray(16).also { random.nextBytes(it) }
                b[6] = ((b[6].u() and 15) or 64).toByte()
                b[8] = ((b[8].u() and 63) or 128).toByte()
                val h = b.hex()
                return "${h.substring(0, 8)}-${h.substring(8, 12)}-${h.substring(12, 16)}-${h.substring(16, 20)}-${h.substring(20)}"
            }
            val cdid = randUuid()
            val clientUdid = randUuid()
            val openudid = ByteArray(8).also { random.nextBytes(it) }.hex()
            val now = clock()
            val seed = ByteArray(32).also { random.nextBytes(it) }
            val payload = JSONObject()
                .put("magic_tag", "ss_app_log")
                .put(
                    "header",
                    JSONObject()
                        .put("aid", 8662).put("access", "wifi").put("app_version", VERSION_NAME).put("app_version_minor", "")
                        .put("channel", "update_64").put("device_brand", "Redmi").put("device_manufacturer", "Redmi")
                        .put("device_model", "25053RT47C").put("device_category", "phone").put("device_platform", "android")
                        .put("os", "Android").put("os_api", 36).put("os_version", "16").put("density_dpi", 520)
                        .put("display_density", "xxxhdpi").put("resolution", "2772x1280").put("language", "zh")
                        .put("timezone", 8).put("tz_name", "Asia/Shanghai").put("tz_offset", 28800).put("region", "CN")
                        .put("package", "com.phoenix.read").put("version_code", 73532).put("manifest_version_code", 73532)
                        .put("update_version_code", 73532).put("apk_first_install_time", now)
                        .put("cdid", cdid).put("clientudid", clientUdid).put("openudid", openudid)
                        .put("cpu_abi", "arm64-v8a").put("display_name", "红果短剧")
                        .put("sdk_version", "3.7.2").put("sdk_target_version", 29).put("sdk_flavor", "china")
                        .put("guest_mode", 0).put("is_system_app", 0).put("not_request_sender", 0).put("oaid_may_support", true)
                        .put("ipv6_list", JSONArray()).put("sim_serial_number", JSONArray())
                        .put("custom", JSONObject().put("is_android_fold", 0).put("filter_warn", 0).put("web_ua", "").put("is_android_pad", 0).put("client_ipv4", "")),
                )
                .put("_gen_time", now)
                .toString()
                .toByteArray(Charsets.UTF_8)
            val body = ttEncryptFixed(gzipFixed(payload), seed)
            val query = Signer.encode(
                deviceQuery(null) + mapOf(
                    "tt_data" to "a",
                    "ts" to (now / 1000).toString(),
                    "_rticket" to now.toString(),
                    "package" to "com.phoenix.read",
                ),
            )
            val request = Request.Builder()
                .url("$deviceBase/service/2/device_register/?$query")
                .post(body.toRequestBody("application/octet-stream;tt-data=a".toMediaType()))
                .header("User-Agent", PASSPORT_UA)
                .header("Content-Encoding", "gzip")
                .header("Accept", "application/json; charset=utf-8,application/x-protobuf")
                .header("X-Tt-Request-Tag", "t=0;n=1")
                .header("Log-Encode-Type", "gzip")
                .header("Lc", "102")
                .header("Sdk-Version", "2")
                .header("Passport-Sdk-Version", "60755")
                .header("Passport-Sdk-Settings", "device_transfer_s_0,device_transfer_ab_1")
                .header("X-SS-DP", "8662")
                .header("X-Vc-Bdturing-Sdk-Version", "4.0.3.cn")
                .header("X-Tt-Store-Region", "cn")
                .header("X-Tt-Store-Region-Src", "did")
                .header("X-Khronos", (now / 1000).toString())
                .header("X-Argus", le32((now / 1000).toInt()).base64())
                .header("X-SS-Req-Ticket", now.toString())
                .header("X-SS-STUB", digest("MD5", body).hex())
                .header("X-Gorgon", Signer().gorgon(query, body, (now / 1000).toInt(), random.nextInt() and 0xffff))
                .build()
            return RequestScope.execute(http.newCall(request)) { resp ->
                if (resp.code != 200) throw IOException("设备注册返回 HTTP ${resp.code}")
                val respBody = resp.body ?: throw IOException("设备注册响应为空")
                val raw = readBoundedBytes(respBody.byteStream(), respBody.contentLength(), MAX_RESPONSE_BYTES)
                if (raw.size > MAX_RESPONSE_BYTES) throw IOException("设备注册响应过大")
                val text = if (raw.size >= 38 && raw.copyOfRange(0, 6).contentEquals(TT_MAGIC)) ttDecryptFixed(raw) else raw
                val json = JSONObject(String(text, Charsets.UTF_8))
                val did = json.optString("device_id_str", "").ifBlank { json.opt("device_id")?.toString().orEmpty() }
                val iid = json.optString("install_id_str", "").ifBlank { json.opt("install_id")?.toString().orEmpty() }
                if (!isPositiveNumericId(did) || !isPositiveNumericId(iid)) throw IOException("设备注册未返回有效身份")
                val jar = linkedMapOf<String, String>()
                resp.headers("Set-Cookie").forEach { line ->
                    val pair = line.substringBefore(';')
                    val name = pair.substringBefore('=').trim()
                    val value = pair.substringAfter('=', "").trim()
                    if (name in setOf("store-region", "store-region-src", "ttreq", "odin_tt") && value.isNotEmpty()) {
                        jar[name] = value
                    }
                }
                jar["install_id"] = iid
                PassportDevice(did, iid, cdid, openudid, clientUdid, jar)
            }
        }

        private fun gzipFixed(data: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            GZIPOutputStream(out).use { it.write(data) }
            val z = out.toByteArray()
            System.arraycopy(byteArrayOf(0x1f, 0x8b.toByte(), 8, 0, 0, 0, 0, 0, 0, 0), 0, z, 0, 10)
            return z
        }

        private fun ttEncryptFixed(z: ByteArray, seed: ByteArray): ByteArray {
            val p = digest("SHA-512", z) + z
            val padding = 16 - p.size % 16
            val padded = p + ByteArray(padding) { padding.toByte() }
            val derived = digest("SHA-512", digest("SHA-512", seed) + KDF_SALT)
            val encrypted = Cipher.getInstance("AES/CBC/NoPadding").run {
                init(Cipher.ENCRYPT_MODE, SecretKeySpec(derived.copyOfRange(0, 16), "AES"), IvParameterSpec(derived.copyOfRange(16, 32)))
                doFinal(padded)
            }
            return TT_MAGIC + seed + encrypted
        }

        private fun ttDecryptFixed(raw: ByteArray): ByteArray {
            if (raw.size < 118 || (raw.size - 38) % 16 != 0) throw IOException("设备注册加密响应无效")
            val derived = digest("SHA-512", digest("SHA-512", raw.copyOfRange(6, 38)) + KDF_SALT)
            val p = Cipher.getInstance("AES/CBC/NoPadding").run {
                init(Cipher.DECRYPT_MODE, SecretKeySpec(derived.copyOfRange(0, 16), "AES"), IvParameterSpec(derived.copyOfRange(16, 32)))
                doFinal(raw.copyOfRange(38, raw.size))
            }
            val padding = p.last().u()
            if (padding !in 1..16 || !p.copyOfRange(p.size - padding, p.size).all { it.u() == padding }) {
                throw IOException("设备注册加密响应无效")
            }
            val content = p.copyOfRange(0, p.size - padding)
            if (content.size < 64 || !digest("SHA-512", content.copyOfRange(64, content.size)).contentEquals(content.copyOfRange(0, 64))) {
                throw IOException("设备注册响应校验失败")
            }
            val plain = GZIPInputStream(content.copyOfRange(64, content.size).inputStream()).use { gzip ->
                readBoundedBytes(gzip, -1L, MAX_RESPONSE_BYTES)
            }
            if (plain.size > MAX_RESPONSE_BYTES) throw IOException("设备注册解压响应过大")
            return plain
        }
    }
}
