// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

internal fun readCommentBytes(input: InputStream, limit: Int): ByteArray {
    val output = DirectByteArrayOutputStream(minOf(limit, 32768).coerceAtLeast(1024))
    val buffer = ByteArray(8192)
    while (output.size() <= limit) {
        val count = input.read(buffer, 0, minOf(buffer.size, limit + 1 - output.size()))
        if (count < 0) break
        output.write(buffer, 0, count)
    }
    return output.toExactByteArray()
}

/** Shared anonymous transport for read-only timed danmaku lists. Never accepts account credentials. */
internal class CommentTransport(
    private val playbackSession: PlaybackDeviceSession = PlaybackDeviceSession.shared,
    private val http: OkHttpClient = OkHttpClient.Builder()
        .callTimeout(20, TimeUnit.SECONDS)
        .followRedirects(false)
        .build(),
    private val signer: PlaybackV5Signer = PlaybackV5Signer(),
) {
    fun read(episode: String, payload: JSONObject, source: Int, channel: Int): JSONObject {
        val identity = playbackSession.profile(http)
        val values = linkedMapOf(
            "aid" to "8662",
            "app_name" to "novelread",
            "version_code" to "74732",
            "version_name" to "7.4.7.32",
            "update_version_code" to "74732",
            "manifest_version_code" to "74732",
            "pv_player" to "74732",
            "os" to "android",
            "ssmix" to "a",
            "channel" to "update_64",
            "device_platform" to "android",
            "device_type" to "25053RT47C",
            "device_brand" to "Redmi",
            "os_version" to "16",
            "os_api" to "36",
            "ac" to "wifi",
            "language" to "zh",
            "host_abi" to "arm64-v8a",
            "iid" to identity.values.getValue("iid"),
            "cdid" to identity.values.getValue("cdid"),
            "device_id" to identity.values.getValue("device_id"),
        )
        val body = payload.toString().toByteArray(Charsets.UTF_8)
        var lastFailure: IOException? = null
        for (host in HOSTS) {
            RequestScope.ensureActive()
            val base = "https://$host/novel/commentapi/comment/list/$episode/v1/"
            val signed = signer.signJsonPost(base, values, body)
            val request = Request.Builder()
                .url(signed.url)
                .header("User-Agent", "com.phoenix.read/74732 (Linux; U; Android 16; zh_CN; 25053RT47C; Build/BP2A.250605.031.A3)")
                .header("Accept", "application/json")
                .header("X-XS-From-Web", "0")
                .header("Sdk-Version", "2")
                .header("Comment-Source", source.toString())
                .header("Server-Channel", channel.toString())
                .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
            signed.headers.forEach { (k, v) -> request.header(k, v) }
            if (identity.cookie.isNotBlank()) request.header("Cookie", identity.cookie)
            try {
                return RequestScope.execute(http.newCall(request.build())) { response ->
                    if (!response.isSuccessful) {
                        throw HttpStatusException(
                            response.code,
                            response.header("Retry-After"),
                            "弹幕读取失败（HTTP ${response.code}）",
                        )
                    }
                    val bytes = response.body?.byteStream()?.let { readCommentBytes(it, 2 * 1024 * 1024) }
                        ?: throw IOException("弹幕响应为空")
                    if (bytes.size > 2 * 1024 * 1024) throw IOException("弹幕响应过大")
                    JSONObject(String(bytes, Charsets.UTF_8))
                }
            } catch (error: IOException) {
                RequestScope.ensureActive()
                if (!NetworkRetry.isTransient(error)) throw error
                if (lastFailure == null) lastFailure = error
                else if (error !== lastFailure) lastFailure.addSuppressed(error)
            }
        }
        throw lastFailure ?: IOException("弹幕读取失败")
    }

    companion object {
        internal val HOSTS = listOf(
            "api5-normal-sinfonlineb.fqnovel.com",
            "api5-normal-sinfonlinec.fqnovel.com",
            "api5-normal-lf.fqnovel.com",
            "api5-normal-sinfonlinea.fqnovel.com",
        )
    }
}

/** Anonymous, read-only timed comments (danmaku). No account session or write endpoint. */
class TimedComments(
    http: OkHttpClient = OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS).followRedirects(false).build(),
    playbackSession: PlaybackDeviceSession = PlaybackDeviceSession.shared,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val transport = CommentTransport(playbackSession, http, PlaybackV5Signer(clock))
    private val cache = linkedMapOf<String, Pair<Long, String>>()

    fun clearCache() = synchronized(cache) { cache.clear() }

    fun read(series: String, episode: String, start: Long, duration: Long, cursor: String = ""): JSONObject {
        require(isNumericId(series, minLen = 6) && isNumericId(episode, minLen = 6))
        require(start >= 0 && duration > start && duration <= 86400000)
        require(cursor.length <= 16384)
        val key = "$series/$episode/$start/$duration/$cursor"
        synchronized(cache) {
            cache[key]
                ?.takeIf { clock() - it.first in 0L until 60000L }
                ?.let { return JSONObject(it.second) }
        }
        val payload = JSONObject()
            .put("comment_source", 601)
            .put("server_channel", 1000)
            .put("group_id", episode)
            .put("group_type", 30)
            .put("comment_type", 20)
            .put("sort", 1)
            .put("count", 90)
            .put("cursor", cursor)
            .put("aid", 8662)
            .put("compliance_status", 0)
            .put(
                "business_param",
                JSONObject()
                    .put("book_id", series)
                    .put("start_offset_time", start)
                    .put("playlet_item_duration", duration)
                    .put("need_danmaku_guide_type", JSONArray(listOf(1, 3, 4, 2))),
            )
        val result = parse(transport.read(episode, payload, 601, 1000), series, episode, start, duration)
        synchronized(cache) {
            cache[key] = clock() to result.toString()
            while (cache.size > 64) cache.remove(cache.keys.first())
        }
        return result
    }

    companion object {
        private val CONTROL_CHARS = Regex("[\\p{Cc}\\u2028\\u2029]")

        fun parse(
            result: JSONObject,
            series: String,
            episode: String,
            start: Long,
            duration: Long,
        ): JSONObject {
            require(result.has("code") && result.getInt("code") == 0) { "弹幕接口未返回成功数据" }
            val data = result.getJSONObject("data")
            val next = data.getJSONObject("extra").getLong("next_query_danmaku_list_time")
            require(next > start && next <= 86400000) { "弹幕时间段无效" }
            val end = minOf(next, duration)
            val atEnd = next >= duration
            val items = ArrayList<JSONObject>(90)
            val seen = HashSet<String>(128)
            val rows = data.optJSONArray("data_list") ?: JSONArray()
            for (i in 0 until minOf(rows.length(), 300)) {
                val comment = rows.optJSONObject(i)?.optJSONObject("comment") ?: continue
                val common = comment.optJSONObject("common") ?: continue
                val expand = comment.optJSONObject("expand") ?: continue
                if (common.optString("group_id") != episode || common.optInt("status", -1) != 1)
                    continue
                val time = expand.optLong("offset_time", -1)
                if (time < start || time >= end) continue
                val id = comment.optString("comment_id").take(120)
                val rawText = common.optJSONObject("content")?.optString("text").orEmpty()
                var hasControl = false
                for (j in 0 until rawText.length) {
                    val c = rawText[j]
                    if (c.isISOControl() || c == '\u2028' || c == '\u2029') {
                        hasControl = true
                        break
                    }
                }
                val text = (if (hasControl) rawText.replace(CONTROL_CHARS, " ") else rawText)
                    .trim()
                    .take(180)
                if (id.isBlank() || text.isBlank() || !seen.add(id)) continue
                items.add(JSONObject().put("id", id).put("text", text).put("timeMS", time))
                if (items.size >= 90) break
            }
            if (items.size > 1) items.sortBy { it.getLong("timeMS") }
            val continuation = data.optJSONObject("common_list_info")
            return JSONObject()
                .put("rawCount", rows.length())
                .put("nextCursor", if (atEnd) "" else continuation?.optString("cursor").orEmpty())
                .put("hasMore", !atEnd && (continuation?.optBoolean("has_more", false) ?: false))
                .put("seriesID", series)
                .put("episodeID", episode)
                .put("startMS", start)
                .put("nextMS", end)
                .put("items", JSONArray(items))
        }
    }
}
