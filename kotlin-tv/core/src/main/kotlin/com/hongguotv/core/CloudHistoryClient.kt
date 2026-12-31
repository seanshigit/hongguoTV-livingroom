// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.math.BigInteger
import java.net.URI
import java.util.concurrent.TimeUnit

class CloudMetadataUnavailableException: IOException("剧集资料待确认，进度已保留")
class CloudClockException: IOException("电视时间不准确，请校准后重试")
class CloudIdentityException: IOException("红果云端账号验证未通过")
object CloudSyncDiagnostics {
    private val approved = setOf(
        "云端账号响应为空", "云端账号响应过大", "云端账号响应无效", "云端未确认同步，请重试",
        "云端历史缺少数据", "云端历史缺少列表", "云端历史分页状态无效", "云端历史分页重复",
        "云端历史条目无效", "云端历史编号无效", "云端历史进度无效", "云端历史分页未完整读取",
        "云端进度缺少列表", "云端进度条目无效", "云端播放位置无效", "剧集资料响应无效",
        "播放进度无效", "本机记录保存失败", "登录账号已变化，请重新扫码",
        "云端收藏响应无效", "云端收藏数据格式已变化", "云端收藏夹数据格式已变化", "剧集编号无效",
    )
    fun describe(problem: Throwable): String = when (problem) {
        is java.net.SocketTimeoutException -> "网络请求超时"
        is java.net.UnknownHostException -> "无法解析服务器地址"
        is javax.net.ssl.SSLException -> "安全连接失败"
        is IOException -> problem.message?.takeIf { it in approved || it.matches(Regex("云端账号接口连接失败（HTTP [0-9]{3}）")) ||
            it.matches(Regex("云端(历史|进度|系列|收藏|收藏夹)接口错误（代码 -?[0-9]{1,10}）")) } ?: "网络或数据异常"
        else -> "数据处理异常"
    }
}

private class AccountEndpointStatusException(val statusCode: Int, message: String) : IOException(message)

/** Official history endpoints; session cookies never follow redirects or leave the fixed API host. */
class CloudHistoryClient(
    private val session: AccountSession,
    http: OkHttpClient = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).callTimeout(25, TimeUnit.SECONDS).build(),
) {
    private val http = http.newBuilder().cookieJar(CookieJar.NO_COOKIES).followRedirects(false).followSslRedirects(false).build()
    private val signer = Signer()
    private val host = "https://api5-normal-lq.fqnovel.com"
    private val accountHost = "https://api5-normal-sinfonlinea.fqnovel.com"
    private val permitted = setOf("/passport/account/info/v2/", "/reading/bookapi/plan/v", "/novel/player/multi_video_detail/preload/v1", "/reading/bookapi/read_history/list/v", "/reading/bookapi/read_progress/get/v",
        "/reading/bookapi/read_history/update/v", "/reading/bookapi/read_progress/upload/v")
    private val accountPermitted = setOf(
        "/reading/bookapi/bookshelf/video/list/v1/",
        "/reading/bookapi/bookshelf/video/info/v1/",
        "/reading/distribution/bookshelf_folder/list/v1/",
        "/reading/distribution/bookshelf_folder/detail/v1/",
        "/reading/bookapi/bookshelf/video/update/v1/",
    )
    @Volatile private var verified = false
    private fun confirmedZero(value: Any?): Boolean = when (value) {
        is Number -> value.toString().toBigDecimalOrNull()?.compareTo(java.math.BigDecimal.ZERO) == 0
        is String -> value == "0"
        else -> false
    }

    private fun call(path: String, query: Map<String, String> = emptyMap(), value: JSONObject? = null): JSONObject {
        require(path in permitted)
        val values = session.device.toMutableMap()
        listOf("version_code", "manifest_version_code", "update_version_code", "pv_player").forEach { values[it] = "73532" }
        values["version_name"] = "7.3.5.32"
        values.putAll(query)
        val bytes = value?.toString()?.toByteArray(Charsets.UTF_8)
        val signed = signer.sign(host + path, values, bytes)
        val request = Request.Builder().url(signed.url)
        signed.headers.forEach { (key, header) -> request.header(key, header) }
        request.header("User-Agent", VendorConstants.VIDEO_UA.replace("/71332", "/73532"))
            .header("Accept", "application/json").header("Cookie", session.cookieHeader)
            .header("x-ss-dp", "8662").header("x-tt-store-region", "cn").header("x-tt-store-region-src", "did")
        if (bytes != null) request.post(bytes.toRequestBody("application/json; charset=utf-8".toMediaType()))
        val built = request.build()
        val action: () -> JSONObject = {
            RequestScope.execute(http.newCall(built)) { response ->
                if (response.code != 200) {
                    throw HttpStatusException(response.code, response.header("Retry-After"), "云端账号接口连接失败（HTTP ${response.code}）")
                }
                val serverTime = response.header("Date")?.let { header -> runCatching {
                    java.time.ZonedDateTime.parse(header, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
                }.getOrNull() }
                if (serverTime != null && kotlin.math.abs(System.currentTimeMillis() - serverTime) > 5 * 60_000) throw CloudClockException()
                val body = response.body ?: throw IOException("云端账号响应为空")
                val output = ByteArrayOutputStream(); val buffer = ByteArray(8192)
                body.byteStream().use { input ->
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        if (output.size() + n > 4 * 1024 * 1024) throw IOException("云端账号响应过大")
                        output.write(buffer, 0, n)
                    }
                }
                val result = try { JSONObject(output.toString("UTF-8")) } catch (_: Exception) { throw IOException("云端账号响应无效") }
                val data = result.optJSONObject("data")
                if (path == "/passport/account/info/v2/") {
                    if (!result.optString("message").equals("success", true) || data == null) throw CloudIdentityException()
                } else if (!confirmedZero(result.opt("code")) || (data?.has("error_code") == true && !confirmedZero(data.opt("error_code")))) {
                    val codeVal = if (!confirmedZero(result.opt("code"))) result.opt("code") else data?.opt("error_code")
                    val code = codeVal?.toString()?.takeIf { ERROR_CODE_REGEX.matches(it) }
                    val operation = when {
                        path.contains("read_history") -> "历史"
                        path.contains("read_progress") -> "进度"
                        else -> "系列"
                    }
                    if (code == null) throw IOException("云端未确认同步，请重试")
                    throw IOException("云端${operation}接口错误（代码 $code）")
                }
                result
            }
        }
        return if (bytes == null) NetworkRetry.execute(built, action) else action()
    }

    fun verifyIdentity() {
        if (verified) return
        val profile = call("/passport/account/info/v2/").optJSONObject("data") ?: throw CloudIdentityException()
        val uid = profile.str("user_id_str").ifBlank { profile.str("user_id") }
        if (uid != session.userId) throw CloudIdentityException()
        verified = true
    }

    private fun epoch(value: Long) = if (value in 1..99_999_999_999L) value * 1000 else value
    private fun cover(value: String): String = runCatching {
        val clean = LibraryBackup.cleanCover(cleanUrl(value))
        val url = URI(clean)
        if (url.port in listOf(-1, 443)) clean else ""
    }.getOrDefault("")

    private fun metadata(row: JSONObject): CloudSeriesMetadata? {
        if (!row.has("is_multi_season") || !row.has("season_index") || !row.has("episode_cnt")) return null
        val multi = when (val value = row.opt("is_multi_season")) {
            is Boolean -> value
            is Number -> when (value.toInt()) { 0 -> false; 1 -> true; else -> return null }
            else -> return null
        }
        return runCatching { CloudSeriesMetadata(row.getInt("episode_cnt"), row.getInt("season_index"), multi) }.getOrNull()
    }

    private fun seriesMetadata(id: String): CloudSeriesMetadata? {
        val query = linkedMapOf("scene" to "10", "from" to "single_col_same_ip_series", "offset" to "0", "limit" to "0",
            "total_chapter_num" to "0", "current_chapter_num" to "0", "post_id" to "0", "is_horizontal_screen" to "false",
            "bookstore_tab" to "0", "bookstore_tab_type" to "0", "book_id" to id, "filter_ids" to id)
        val blocks = call("/reading/bookapi/plan/v", query).optJSONArray("data") ?: throw IOException("剧集资料响应无效")
        var hasSeasonRows = false
        for (i in 0 until blocks.length()) {
            val block = blocks.optJSONObject(i) ?: throw IOException("剧集资料响应无效")
            if (!block.has("video_data")) continue
            val rows = block.optJSONArray("video_data") ?: throw IOException("剧集资料响应无效")
            if (rows.length() > 0) hasSeasonRows = true
            val valid = (0 until rows.length()).map { rows.optJSONObject(it) ?: throw IOException("剧集资料响应无效") }
            val ids = valid.map { it.str("series_id_str").ifBlank { it.str("series_id") } }.filter(ID_REGEX::matches).toSet()
            if (ids.size < 2) continue
            val target = valid.firstOrNull { it.str("series_id_str").ifBlank { it.str("series_id") } == id } ?: continue
            val count = target.optInt("episode_cnt", target.optInt("episode_total_cnt", 0))
            return runCatching { CloudSeriesMetadata(count, target.getInt("season_index"), true) }.getOrNull()
        }
        if (blocks.length() == 0 || hasSeasonRows) return null
        val biz = JSONObject().put("detail_page_version", 0).put("disable_digg_stat", false)
            .put("need_all_video_definition", false).put("need_mp4_align", false).put("source", 7)
            .put("use_os_player", false).put("use_server_dns", false)
        val detail = call("/novel/player/multi_video_detail/preload/v1",
            value = JSONObject().put("dr_scene", "preload").put("series_id", id).put("biz_param", biz))
            .optJSONObject("data")?.optJSONObject(id)?.optJSONObject("video_data") ?: return null
        val detailId = detail.str("series_id_str").ifBlank { detail.str("series_id") }
        if (detailId != id || (detail.has("season_index") && detail.opt("season_index") !in listOf(0, "0"))) return null
        if (detail.has("is_multi_season") && detail.opt("is_multi_season") !in listOf(false, 0)) return null
        return runCatching { CloudSeriesMetadata(detail.getInt("episode_cnt"), 0, false) }.getOrNull()
    }

    private fun progressBatch(batch: List<String>): List<JSONObject> {
        val numbers = JSONArray()
        batch.forEach { numbers.put(BigInteger(it)) }
        val result = call("/reading/bookapi/read_progress/get/v", value = JSONObject().put("book_ids", JSONObject().put("2", numbers)))
        val data = result.optJSONArray("video_data") ?: result.optJSONObject("data")?.optJSONArray("video_data")
            ?: throw IOException("云端进度缺少列表")
        return (0 until data.length()).map { data.optJSONObject(it) ?: throw IOException("云端进度条目无效") }
    }

    fun readHistory(): List<BackupProgress> {
        verifyIdentity()
        val rows = linkedMapOf<String, BackupProgress>()
        val seenPages = mutableSetOf<String>()
        var offset = 0
        var complete = false
        for (page in 0 until 200) {
            RequestScope.ensureActive()
            val data = call("/reading/bookapi/read_history/list/v", linkedMapOf("limit" to "0", "offset" to offset.toString(),
                "book_type" to "2", "full_field" to "false", "query_soft_deleted" to "false", "last_min_read_timestamp_ms" to "0",
                "is_first_load" to (offset == 0).toString())).optJSONObject("data") ?: throw IOException("云端历史缺少数据")
            val list = data.optJSONArray("data_list") ?: throw IOException("云端历史缺少列表")
            val more = when (val flag = data.opt("has_more")) {
                true, 1, "true", "1" -> true
                false, 0, "false", "0" -> false
                else -> throw IOException("云端历史分页状态无效")
            }
            if (list.length() > 0 && !seenPages.add(digest("SHA-256", list.toString().toByteArray()).hex())) throw IOException("云端历史分页重复")
            for (i in 0 until list.length()) {
                val row = list.optJSONObject(i) ?: throw IOException("云端历史条目无效")
                if (row.optBoolean("is_delete", false)) continue
                val id = row.str("book_id_str").ifBlank { row.str("book_id") }
                if (!ID_REGEX.matches(id)) throw IOException("云端历史编号无效")
                val index = row.optInt("vid_index", 0)
                val timestamp = epoch(row.optLong("read_timestamp_ms", 0))
                if (index !in 1..10000 || timestamp <= 0) throw IOException("云端历史进度无效")
                val episode = row.str("vid").takeIf { ID_REGEX.matches(it) }.orEmpty()
                val title = org.jsoup.Jsoup.parse(row.str("book_name").ifBlank { row.str("series_title") }).text().ifBlank { "剧集 $id" }.take(200)
                val series = Series(id, title, cover(row.str("thumb_url").ifBlank { row.str("series_cover_url") }), badge = row.optInt("episode_cnt").takeIf { it > 0 }?.let { "全 $it 集" }.orEmpty())
                val position = row.optLong("current_play_position", 0).coerceIn(0, 604_800_000)
                // The history duration can describe the whole series, not the current episode.
                val item = BackupProgress(series, episode, index - 1, position, 0, false, timestamp, metadata(row))
                if (timestamp > (rows[id]?.updatedAt ?: -1)) rows[id] = item
            }
            if (!more) { complete = true; break }
            if (list.length() == 0 || page == 199) throw IOException("云端历史分页未完整读取")
            val next = data.optInt("next_offset", 0)
            offset = if (next > offset) next else offset + 500
        }
        if (!complete) throw IOException("云端历史分页未完整读取")
        val ids = rows.keys.toList()
        for (batch in ids.chunked(200)) {
            for (item in progressBatch(batch)) {
                val id = item.str("series_id")
                val previous = rows[id] ?: continue
                val index = item.optInt("vid_index", 0)
                val time = epoch(item.optLong("last_watch_time", 0))
                if (index in 1..10000 && time > previous.updatedAt) {
                    val changedEpisode = index - 1 != previous.episodeIndex
                    val episode = item.str("vid").ifBlank { item.str("item_id") }.takeIf(ID_REGEX::matches)
                        ?: if (changedEpisode) "" else previous.episodeId
                    val key = listOf("current_play_time", "current_play_position").firstOrNull { item.has(it) && !item.isNull(it) }
                    val position = if (key == null) {
                        if (changedEpisode) 0 else previous.position
                    } else {
                        val value = item.opt(key)
                        if (value !is Number || value.toDouble() != value.toLong().toDouble() || value.toLong() !in 0..604_800_000)
                            throw IOException("云端播放位置无效")
                        value.toLong()
                    }
                    rows[id] = previous.copy(episodeIndex = index - 1, episodeId = episode,
                        position = position, duration = if (changedEpisode) 0 else previous.duration, updatedAt = time)
                }
            }
        }
        return rows.values.sortedByDescending { it.updatedAt }
    }

    fun upload(progress: BackupProgress) {
        if (!ID_REGEX.matches(progress.series.id) || !ID_REGEX.matches(progress.episodeId) || progress.episodeIndex !in 0..9999 ||
            progress.position !in 0..604_800_000 || progress.duration !in 0..604_800_000 || progress.updatedAt <= 0) throw IOException("播放进度无效")
        if (progress.updatedAt > System.currentTimeMillis() + 5 * 60_000) throw CloudClockException()
        verifyIdentity()
        val metadata = progress.cloudMetadata ?: seriesMetadata(progress.series.id) ?: throw CloudMetadataUnavailableException()
        val history = JSONObject().put("book_id", BigInteger(progress.series.id)).put("book_type", 2)
            .put("vid", BigInteger(progress.episodeId)).put("vid_index", progress.episodeIndex + 1).put("chapter_index", 0)
            .put("current_play_position", progress.position).put("player_accumulate_total_time", progress.position)
            .put("read_timestamp_ms", progress.updatedAt).put("update_timestamp_ms", progress.updatedAt)
            .put("is_delete", false).put("is_interactive_game", false).put("is_listen_mode", false).put("is_multi_season", if (metadata.multiSeason) 1 else 0)
            .put("season_index", metadata.seasonIndex).put("duration", progress.duration).put("episode_cnt", metadata.episodeCount).put("digged_count", 0)
            .put("user_digg", false).put("origin_novel_book_id", 0).put("recent_reads", 0).put("retain_video_play_time", 0)
            .put("series_play_cnt", 0).put("tone_id", 0).put("use_soft_delete", false).put("meet_guide_comment_tag", false)
            .put("user_playlet_comment_flag", false)
        call("/reading/bookapi/read_history/update/v", value = JSONObject().put("update_datas", JSONArray().put(history)))
        val item = JSONObject().put("book_id", progress.series.id).put("book_type", 2).put("item_id", progress.episodeId)
            .put("vid_index", progress.episodeIndex + 1).put("current_play_time", progress.position)
            .put("player_cumulative_total_duration", progress.position).put("read_timestamp_ms", progress.updatedAt)
            .put("progress_type", 0).put("channel_id", 0).put("cur_channel_id", 0).put("check_timestamp", false)
            .put("is_listen_mode", false).put("is_local_book", false).put("listen_and_read", false)
            .put("page_index", 0).put("page_progress_rate", 0).put("paragraph_offset", 0).put("tone_id", 0)
        call("/reading/bookapi/read_progress/upload/v", value = JSONObject().put("books", JSONArray().put(item)))
    }

    private fun callAccount(
        path: String,
        query: Map<String, String> = emptyMap(),
        value: JSONObject? = null,
        retryOnConnectionFailure: Boolean = true,
    ): JSONObject {
        require(path in accountPermitted)
        val isWrite = value != null
        val versionCode = if (isWrite) "73932" else "72232"
        val versionName = if (isWrite) "7.3.9.32" else "7.2.2.32"
        val values = session.device.toMutableMap()
        listOf("version_code", "manifest_version_code", "update_version_code", "pv_player").forEach { values[it] = versionCode }
        values["version_name"] = versionName
        values.putAll(query)
        val bytes = value?.toString()?.toByteArray(Charsets.UTF_8)
        val signed = signer.sign(accountHost + path, values, bytes)
        val request = Request.Builder().url(signed.url)
        signed.headers.forEach { (key, header) -> request.header(key, header) }
        request.header("User-Agent", VendorConstants.APP_UA.replace("/72232", "/$versionCode"))
            .header("Accept", "application/json").header("Cookie", session.cookieHeader)
            .header("x-ss-dp", "8662").header("x-tt-store-region", "cn").header("x-tt-store-region-src", "did")
        if (bytes != null) request.post(bytes.toRequestBody("application/json; charset=utf-8".toMediaType()))
        val transport = if (retryOnConnectionFailure) http else http.newBuilder().retryOnConnectionFailure(false).build()
        val built = request.build()
        val action: () -> JSONObject = {
            RequestScope.execute(transport.newCall(built)) { response ->
                if (response.code != 200) {
                    val msg = "云端账号接口连接失败（HTTP ${response.code}）"
                    if (bytes == null && response.code in listOf(408, 500, 502, 503, 504)) {
                        throw HttpStatusException(response.code, response.header("Retry-After"), msg)
                    }
                    throw AccountEndpointStatusException(response.code, msg)
                }
                val serverTime = response.header("Date")?.let { header -> runCatching {
                    java.time.ZonedDateTime.parse(header, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
                }.getOrNull() }
                if (serverTime != null && kotlin.math.abs(System.currentTimeMillis() - serverTime) > 5 * 60_000) throw CloudClockException()
                val body = response.body ?: throw IOException("云端账号响应为空")
                val output = ByteArrayOutputStream(); val buffer = ByteArray(8192)
                body.byteStream().use { input ->
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        if (output.size() + n > 4 * 1024 * 1024) throw IOException("云端账号响应过大")
                        output.write(buffer, 0, n)
                    }
                }
                val result = try { JSONObject(output.toString("UTF-8")) } catch (_: Exception) { throw IOException("云端收藏响应无效") }
                val data = result.optJSONObject("data")
                if (!confirmedZero(result.opt("code")) || (data?.has("error_code") == true && !confirmedZero(data.opt("error_code")))) {
                    val codeValue = if (!confirmedZero(result.opt("code"))) result.opt("code") else data?.opt("error_code")
                    val code = codeValue?.toString()?.takeIf { ERROR_CODE_REGEX.matches(it) }
                    val operation = if (path.contains("bookshelf_folder")) "收藏夹" else "收藏"
                    if (code == null) throw IOException("云端未确认同步，请重试")
                    throw IOException("云端${operation}接口错误（代码 $code）")
                }
                result
            }
        }
        return if (bytes == null) NetworkRetry.execute(built, action) else action()
    }

    fun readFavorites(): List<CloudFavorite> {
        verifyIdentity()
        val shelfRows = readShelfFavorites()
        var folderRows = emptyList<CloudFavorite>()
        var folderError: IOException? = null
        try {
            folderRows = readFolderFavorites()
        } catch (error: IOException) {
            RequestScope.ensureActive()
            folderError = error
        }
        val merged = mergeFavorites(shelfRows, folderRows)
        if (merged.isEmpty() && folderError != null &&
            (folderError as? AccountEndpointStatusException)?.statusCode !in listOf(404, 405)
        ) {
            throw folderError
        }
        return merged
    }

    private fun readShelfFavorites(): List<CloudFavorite> {
        var listError: IOException? = null
        try {
            val params = mapOf("target_user_id" to session.userId)
            val rows = parseFavorites(callAccount("/reading/bookapi/bookshelf/video/list/v1/", params))
            if (rows.isNotEmpty()) return rows
        } catch (error: IOException) {
            RequestScope.ensureActive()
            listError = error
        }
        return try {
            parseFavorites(callAccount("/reading/bookapi/bookshelf/video/info/v1/"))
        } catch (error: IOException) {
            throw listError ?: error
        }
    }

    private fun readFolderFavorites(): List<CloudFavorite> {
        data class FolderMeta(val id: String, val name: String)
        val folders = mutableListOf<FolderMeta>()
        var offset = 0
        for (page in 0 until 10) {
            RequestScope.ensureActive()
            val raw = callAccount(
                "/reading/distribution/bookshelf_folder/list/v1/",
                value = JSONObject().put("offset", offset).put("count", 50).put("preview_items_limit", 4).put("has_detail", true),
            )
            val data = raw.optJSONObject("data") ?: break
            val rows = data.optJSONArray("folders") ?: JSONArray()
            for (i in 0 until rows.length()) {
                val row = rows.optJSONObject(i) ?: continue
                val id = row.str("folder_id_str").ifBlank { row.str("folder_id") }
                val name = org.jsoup.Jsoup.parse(row.str("folder_name").ifBlank { row.str("name") }).text().trim().take(80)
                if (ID_REGEX.matches(id) && name.isNotBlank()) folders += FolderMeta(id, name)
            }
            if (data.optBoolean("has_more", false) != true) break
            val next = data.optInt("next_offset", -1)
            if (next <= offset) break
            offset = next
        }
        val items = mutableListOf<CloudFavorite>()
        for (folder in folders) {
            var itemOffset = 0
            for (page in 0 until 10) {
                RequestScope.ensureActive()
                val raw = callAccount(
                    "/reading/distribution/bookshelf_folder/detail/v1/",
                    value = JSONObject().put("folder_id", BigInteger(folder.id)).put("offset", itemOffset).put("limit", 50).put("has_detail", true),
                )
                val data = raw.optJSONObject("data") ?: break
                val list = data.optJSONArray("items") ?: JSONArray()
                for (i in 0 until list.length()) {
                    parseFolderItem(list.optJSONObject(i) ?: continue, folder.id, folder.name)?.let { items += it }
                }
                if (data.optBoolean("has_more", false) != true) break
                val next = data.optInt("next_offset", -1)
                if (next <= itemOffset) break
                itemOffset = next
            }
        }
        return items
    }

    internal fun parseFavorites(raw: JSONObject): List<CloudFavorite> {
        val data = raw.optJSONObject("data") ?: return emptyList()
        if (!data.has("video_shelf_info")) throw IOException("云端收藏数据格式已变化")
        if (data.isNull("video_shelf_info")) return emptyList()
        val rows = data.optJSONArray("video_shelf_info") ?: throw IOException("云端收藏数据格式已变化")
        val parsed = rows.objects().mapNotNull { row ->
            val video = row.optJSONObject("video_data") ?: row
            val id = video.str("series_id_str").ifBlank { video.str("series_id") }
                .ifBlank { row.str("series_id_str").ifBlank { row.str("series_id") } }
                .ifBlank { row.str("book_id_str").ifBlank { row.str("book_id") } }
            val title = row.str("series_title").ifBlank { video.str("title") }.ifBlank { row.str("book_name") }
            if (!ID_REGEX.matches(id) || title.isBlank()) return@mapNotNull null
            val cleanTitle = org.jsoup.Jsoup.parse(title).text().trim().ifBlank { "剧集 $id" }.take(200)
            val coverUrl = cover(
                row.str("series_cover_url")
                    .ifBlank { video.str("cover").ifBlank { video.str("cover_url").ifBlank { video.str("thumb_url") } } }
                    .ifBlank { row.str("thumb_url") }
            )
            val count = maxOf(video.optInt("episode_cnt"), video.optInt("episode_count"), row.optInt("episode_cnt"))
            val intro = org.jsoup.Jsoup.parse(
                row.str("series_intro").ifBlank { video.str("video_desc") }.ifBlank { row.str("abstract") }
            ).text().trim()
            val tags = runCatching {
                JSONArray(row.str("category_schema")).objects().map { it.str("name") }.filter(String::isNotBlank).take(5).joinToString(" · ")
            }.getOrDefault("").ifBlank { video.str("category") }
            val stamp = epoch(maxOf(row.optLong("collect_time", 0L), row.optLong("modify_time", 0L)).coerceAtLeast(0L))
            CloudFavorite(
                series = Series(id, cleanTitle, coverUrl, intro, if (count > 0) "全 $count 集" else "", tags),
                collectedAt = stamp,
            )
        }
        return parsed.sortedByDescending { it.collectedAt }.distinctBy { it.series.id }
    }

    private fun parseFolderItem(row: JSONObject, folderId: String, folderName: String): CloudFavorite? {
        val videoDetail = row.optJSONObject("video_detail")
        val videoData = videoDetail?.optJSONObject("video_data")
        val id = listOfNotNull(videoData, videoDetail, row)
            .firstNotNullOfOrNull { src ->
                listOf("series_id_str", "series_id", "book_id_str", "book_id")
                    .map { src.str(it) }
                    .firstOrNull { ID_REGEX.matches(it) }
            } ?: return null
        val title = listOf(
            row.str("series_title"), row.str("book_name"), row.str("title"),
            videoDetail?.str("series_title").orEmpty(), videoDetail?.str("book_name").orEmpty(), videoDetail?.str("title").orEmpty(),
            videoData?.str("title").orEmpty(), videoData?.str("book_name").orEmpty(), videoData?.str("series_title").orEmpty(),
        ).firstOrNull { it.isNotBlank() }?.let { org.jsoup.Jsoup.parse(it).text().trim().take(200) } ?: "剧集 $id"
        val coverUrl = cover(
            listOf(
                row.str("series_cover_url"), row.str("thumb_url"), row.str("cover_url"), row.str("cover"),
                videoDetail?.str("series_cover_url").orEmpty(), videoDetail?.str("thumb_url").orEmpty(),
                videoDetail?.str("cover_url").orEmpty(), videoDetail?.str("cover").orEmpty(),
                videoData?.str("cover").orEmpty(), videoData?.str("cover_url").orEmpty(), videoData?.str("thumb_url").orEmpty(),
            ).firstOrNull { it.isNotBlank() }.orEmpty()
        )
        val count = maxOf(
            row.optInt("episode_cnt"), row.optInt("episode_count"),
            videoDetail?.optInt("episode_cnt") ?: 0, videoDetail?.optInt("episode_count") ?: 0,
            videoData?.optInt("episode_cnt") ?: 0, videoData?.optInt("episode_count") ?: 0,
        )
        val intro = org.jsoup.Jsoup.parse(
            videoDetail?.str("series_intro").orEmpty().ifBlank { videoData?.str("video_desc").orEmpty() }
        ).text().trim()
        return CloudFavorite(
            series = Series(id, title, coverUrl, intro, if (count > 0) "全 $count 集" else ""),
            collectedAt = 0L,
            folderId = folderId,
            folderName = folderName,
        )
    }

    internal fun mergeFavorites(shelfRows: List<CloudFavorite>, folderRows: List<CloudFavorite>): List<CloudFavorite> {
        val byId = linkedMapOf<String, CloudFavorite>()
        for (row in shelfRows + folderRows) {
            val existing = byId[row.series.id]
            if (existing == null) {
                byId[row.series.id] = row
            } else {
                val mergedSeries = existing.series.copy(
                    cover = existing.series.cover.ifBlank { row.series.cover },
                    badge = existing.series.badge.ifBlank { row.series.badge },
                    description = existing.series.description.ifBlank { row.series.description },
                    tags = existing.series.tags.ifBlank { row.series.tags },
                )
                byId[row.series.id] = existing.copy(
                    series = mergedSeries,
                    collectedAt = maxOf(existing.collectedAt, row.collectedAt),
                    folderId = existing.folderId.ifBlank { row.folderId },
                    folderName = existing.folderName.ifBlank { row.folderName },
                )
            }
        }
        return byId.values.sortedByDescending { it.collectedAt }
    }

    fun setFavorite(seriesId: String, add: Boolean) {
        if (!ID_REGEX.matches(seriesId)) throw IOException("剧集编号无效")
        verifyIdentity()
        val entry = JSONObject()
            .put("book_id", seriesId)
            .put("book_type", 2)
            .put("modify_time", System.currentTimeMillis())
            .put("video_shelf_operate_type", if (add) 0 else 1)
        if (!add) entry.put("group_name", "")
        val body = JSONObject()
            .put("is_cancelled", false)
            .put("update_bookshelf_video_list", JSONArray().put(entry))
        if (add) {
            body.put(
                "shark_extra",
                JSONObject()
                    .put("enter_from", "MainFragmentActivity")
                    .put("previous_page", "")
                    .put("page_list", "MainFragmentActivity")
                    .put("is_active_behavior", "true")
                    .put("inactive_type", "0"),
            )
        }
        callAccount("/reading/bookapi/bookshelf/video/update/v1/", value = body, retryOnConnectionFailure = false)
    }

    companion object {
        private val ID_REGEX = Regex("[1-9][0-9]{0,29}")
        private val ERROR_CODE_REGEX = Regex("-?[0-9]{1,10}")
    }
}
