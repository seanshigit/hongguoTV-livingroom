// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.parser.Parser
import java.io.IOException

/** Read the website's serialized data only; never execute its scripts. */
internal object ComicRank {
    private fun parseScriptDataAttrs(html: String, start: Int): Triple<String?, String?, Int> {
        var i = start
        val n = html.length
        var fnName: String? = null
        var fnArgs: String? = null
        while (i < n) {
            while (i < n && html[i].isWhitespace()) i++
            if (i >= n) break
            val c = html[i]
            if (c == '>') return Triple(fnName, fnArgs, i + 1)
            if (c == '/') {
                if (i + 1 < n && html[i + 1] == '>') return Triple(fnName, fnArgs, i + 2)
                i++
                continue
            }
            val nameStart = i
            while (i < n && !html[i].isWhitespace() && html[i] != '=' && html[i] != '>' && html[i] != '/') i++
            val nameEnd = i
            while (i < n && html[i].isWhitespace()) i++
            var valueStart = -1
            var valueEnd = -1
            if (i < n && html[i] == '=') {
                i++
                while (i < n && html[i].isWhitespace()) i++
                if (i < n) {
                    val quote = html[i]
                    if (quote == '"' || quote == '\'') {
                        i++
                        valueStart = i
                        val close = html.indexOf(quote, i)
                        if (close < 0) return Triple(fnName, fnArgs, n)
                        valueEnd = close
                        i = close + 1
                    } else {
                        valueStart = i
                        while (i < n && !html[i].isWhitespace() && html[i] != '>') i++
                        valueEnd = i
                    }
                }
            }
            if (valueStart >= 0 && nameEnd - nameStart == 12) {
                if (html.regionMatches(nameStart, "data-fn-name", 0, 12, ignoreCase = true)) {
                    fnName = html.substring(valueStart, valueEnd)
                } else if (html.regionMatches(nameStart, "data-fn-args", 0, 12, ignoreCase = true)) {
                    fnArgs = html.substring(valueStart, valueEnd)
                }
            }
        }
        return Triple(fnName, fnArgs, n)
    }

    private fun parsePayload(
        payload: JSONObject,
        page: Int,
        updatedText: String,
        boardTitle: String,
        fallbackPageNum: Int = page,
    ): CatalogPage {
        if (payload.has("isSuccess") && !payload.optBoolean("isSuccess")) throw IOException("${boardTitle}暂不可用")
        val rows = payload.optJSONArray("rankList") ?: throw IOException("${boardTitle}格式已变化")
        val pagination = payload.optJSONObject("pagination") ?: throw IOException("${boardTitle}分页信息缺失")
        val totalPages = pagination.optInt("totalPages", 0)
        if (totalPages < 1 || pagination.optInt("pageNum", fallbackPageNum) != page) {
            throw IOException("${boardTitle}分页信息异常")
        }
        val positions = linkedMapOf<String, RankPosition>()
        val items = ArrayList<Series>(rows.length())
        val seenIds = HashSet<String>(rows.length() * 2)
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            val id = row.str("seriesId").ifEmpty { row.str("id") }
            val title = row.str("title")
            if (!isNumericId(id) || title.isBlank() || !seenIds.add(id)) continue
            val count = row.optInt("episodeCount", row.optJSONArray("episodeVids")?.length() ?: 0)
            val tags = row.optJSONArray("tags")
            val tagText = if (tags == null || tags.length() == 0) "" else {
                (0 until minOf(tags.length(), 5)).joinToString(" · ") { tags.optString(it) }
            }
            positions[id] = RankPosition(row.optInt("rank").takeIf { it > 0 }, row.str("heatText"))
            items += Series(
                id,
                title,
                cleanUrl(row.str("cover")),
                row.str("description"),
                if (count > 0) "全 $count 集" else row.str("heatText"),
                tagText,
            )
        }
        val cappedPages = minOf(totalPages, MAX_CATALOG_PAGES)
        return CatalogPage(
            items,
            items.isNotEmpty() && page < cappedPages,
            ComicRanking(positions, cappedPages, updatedText),
        )
    }

    private fun parseFromScriptTags(
        html: String,
        page: Int,
        updatedText: String,
        board: RankBoard,
        ignoreCase: Boolean,
        fallbackPageNum: Int,
    ): CatalogPage? {
        var pos = 0
        val n = html.length
        while (pos < n) {
            val idx = if (ignoreCase) html.indexOf("<script", pos, ignoreCase = true) else html.indexOf("<script", pos)
            if (idx < 0) break
            val afterTag = idx + 7
            if (afterTag >= n) break
            val sep = html[afterTag]
            if (!sep.isWhitespace() && sep != '>' && sep != '/') {
                pos = afterTag
                continue
            }
            val (rawName, rawArgs, nextPos) = parseScriptDataAttrs(html, afterTag)
            pos = nextPos
            if (rawName == null || rawArgs == null) continue
            val name = if ('&' in rawName) Parser.unescapeEntities(rawName, true) else rawName
            if (name != "r" && name != "mergeLoaderData") continue
            val unescapedArgs = if ('&' in rawArgs) Parser.unescapeEntities(rawArgs, true) else rawArgs
            val args = JSONArray(unescapedArgs)
            if (args.optString(0) != board.routeKey) continue
            val raw = if (name == "r" && args.optString(1) == "content") args.opt(2) else if (name == "mergeLoaderData") {
                args.optJSONArray(1)?.objects()?.firstOrNull { it.str("key") == "content" && it.str("routerDataFnName") == "p" }
                    ?.optJSONArray("routerDataFnArgs")?.opt(0)
            } else null
            val payload = when (raw) { is JSONObject -> raw; is String -> JSONObject(raw); else -> continue }
            return parsePayload(payload, page, updatedText, board.title, fallbackPageNum)
        }
        return null
    }

    fun parse(html: String, page: Int): CatalogPage = parse(html, page, CatalogTaxonomy.DEFAULT_COMIC_RANK)

    fun parse(html: String, page: Int, board: RankBoard): CatalogPage {
        try {
            val route = runCatching {
                ContentRepository.extractRouter(html).optJSONObject("loaderData")?.optJSONObject(board.routeKey)
            }.getOrNull()
            if (route != null) {
                val rk = route.str("rankKey")
                if (rk.isNotEmpty() && rk != board.rankKey) throw IOException("${board.title}数据不匹配")
            }
            val updatedText = route?.str("updatedText").orEmpty()
            val routePageNum = route?.optInt("pageNum", page) ?: page
            val inlinePayload = when (val raw = route?.opt("content")) {
                is JSONObject -> raw
                is String -> raw.trim().takeIf { it.startsWith("{") }?.let { runCatching { JSONObject(it) }.getOrNull() }
                else -> null
            }
            if (inlinePayload != null && (inlinePayload.has("isSuccess") || inlinePayload.has("rankList"))) {
                return parsePayload(inlinePayload, page, updatedText, board.title, routePageNum)
            }
            parseFromScriptTags(html, page, updatedText, board, ignoreCase = false, fallbackPageNum = routePageNum)?.let { return it }
            parseFromScriptTags(html, page, updatedText, board, ignoreCase = true, fallbackPageNum = routePageNum)?.let { return it }
            return renderedPage(Jsoup.parse(html), html, page, board, route)
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("${board.title}格式已变化", e)
        }
    }

    private fun renderedPage(
        document: Document,
        html: String,
        page: Int,
        board: RankBoard,
        parsedRoute: JSONObject? = null,
    ): CatalogPage {
        // Some responses contain rendered cards while the deferred JSON is still unresolved.
        val route = parsedRoute ?: ContentRepository.extractRouter(html).optJSONObject("loaderData")
            ?.optJSONObject(board.routeKey) ?: throw IOException("页面没有${board.title}数据")
        if (route.str("rankKey") != board.rankKey || route.optInt("pageNum") != page) {
            throw IOException("${board.title}分页信息异常")
        }
        val positions = linkedMapOf<String, RankPosition>()
        val items = document.select("article[aria-labelledby^=rank-title-]").mapNotNull { article ->
            val heading = article.attr("aria-labelledby")
            val id = heading.removePrefix("rank-title-")
            val title = article.getElementById(heading)?.text().orEmpty()
            if (!isNumericId(id) || title.isBlank()) return@mapNotNull null
            if (id !in positions) positions[id] = RankPosition(
                article.selectFirst("[class*=badge-number-]")?.text()?.toIntOrNull()?.takeIf { it > 0 },
                article.selectFirst("p[class*=metrics-]")?.text().orEmpty(),
            )
            Series(
                id,
                title,
                article.selectFirst("img[src]")?.attr("src").orEmpty(),
                article.selectFirst("p[class*=description-]")?.text().orEmpty(),
                article.selectFirst("p[class*=metrics-]")?.text().orEmpty(),
                article.select("p[class*=categories-] > span").take(5).joinToString(" · ") { it.text() },
            )
        }.distinctBy { it.id }
        if (items.isEmpty()) throw IOException("页面没有${board.title}数据")
        val paging = document.selectFirst("nav[aria-label=榜单分页]") ?: throw IOException("${board.title}分页信息缺失")
        if (paging.selectFirst("[aria-current=page]")?.text()?.toIntOrNull() != page) {
            throw IOException("${board.title}分页信息异常")
        }
        val lastPage = maxOf(
            page,
            paging.select("a[href]").mapNotNull {
                it.attr("href").substringAfter("?page=", "").substringBefore('&').toIntOrNull()
            }.maxOrNull() ?: page,
        )
        val cappedPages = minOf(lastPage, MAX_CATALOG_PAGES)
        return CatalogPage(items, page < cappedPages, ComicRanking(positions, cappedPages, route.str("updatedText")))
    }
}
