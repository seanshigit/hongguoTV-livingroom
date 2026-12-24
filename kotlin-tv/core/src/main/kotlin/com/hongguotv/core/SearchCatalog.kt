// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.text.Normalizer

/** Freeze displayed pages so later results never move an earlier selection. */
class SearchCatalog(
    private val load: (String,Int,ContentType)->CatalogPage,
    private val clock: ()->Long=System::currentTimeMillis,
    private val supplement: ((String,Int,ContentType)->CatalogPage)? = null,
) {
    private class Session(
        var touched: Long,
        var supplementMore: Boolean,
        val pages: MutableList<CatalogPage> = mutableListOf(),
        val pending: MutableList<Series> = mutableListOf(),
        val seen: MutableSet<String> = mutableSetOf(),
        var sourcePage: Int = 1,
        var supplementPage: Int = 1,
        var more: Boolean = true,
        var notice: String = "",
    ) {
        fun copyState(now: Long) = Session(
            touched = now,
            supplementMore = supplementMore,
            pages = pages.toMutableList(),
            pending = pending.toMutableList(),
            seen = seen.toMutableSet(),
            sourcePage = sourcePage,
            supplementPage = supplementPage,
            more = more,
            notice = notice,
        )
    }
    private val sessions=linkedMapOf<Pair<ContentType,String>,Session>()

    @Synchronized fun page(keyword: String,page: Int,type: ContentType): CatalogPage {
        require(keyword.isNotBlank() && keyword.length<=80 && page in 1..MAX_CATALOG_PAGES)
        val key=type to keyword
        val now=clock()
        sessions.entries.removeAll { now-it.value.touched>300_000 }
        val existing=sessions[key]
        if(existing==null && page!=1) throw SearchSessionExpiredException()
        if(existing!=null) {
            if(page<=existing.pages.size) {
                existing.touched=now
                return existing.pages[page-1].copy(foundCount=existing.seen.size)
            }
            if(page!=existing.pages.size+1) {
                sessions.remove(key)
                throw SearchSessionExpiredException()
            }
        }
        // Work on an isolated snapshot so mid-flight cancellation or transient network failure
        // never leaves a half-advanced cursor or phantom 0-page session in [sessions].
        val session=existing?.copyState(now) ?: Session(now,supplement!=null)
        var notice=session.notice
        // Bounded work keeps an upstream loop or empty advertising page from hanging the TV.
        for(attempt in 1..3) {
            if(session.pending.size>=24 || !session.more) break
            RequestScope.ensureActive()
            val result=try { load(keyword,session.sourcePage,type) } catch(e: Exception) {
                RequestScope.ensureActive()
                if(e is SearchSessionExpiredException || session.pending.isEmpty()) throw e
                notice="部分结果加载失败，下一页可重试"
                break
            }
            session.pending+=result.items.filter { session.seen.add(it.id) }
            if(result.notice.isNotBlank()) { session.notice=result.notice; notice=result.notice }
            if(result.notice=="官网关键词搜索（公开接口）" || result.notice=="官网关键词搜索") session.supplementMore=false
            session.sourcePage++
            session.more=result.hasMore && session.sourcePage<=MAX_CATALOG_PAGES
            if(result.hasMore && !session.more) notice="已达到公开片库安全分页上限，可换更具体的剧名继续查找"
        }
        RequestScope.ensureActive()
        if(supplement!=null) for(attempt in 1..3) {
            if(!session.supplementMore || (attempt>1 && session.pending.size>=24)) break
            val result=try { supplement.invoke(keyword,session.supplementPage,type) } catch(e: Exception) {
                RequestScope.ensureActive()
                session.supplementMore=false
                val blocked = e is WebsiteSearchBlockedException || (e is HttpStatusException && e.status == 444)
                if (!blocked || session.pending.isEmpty()) {
                    notice="官网补充搜索暂不可用，结果可能不完整"
                    session.notice=notice
                }
                break
            }
            session.pending+=result.items.filter { session.seen.add(it.id) }
            session.supplementPage++
            session.supplementMore=result.hasMore && session.supplementPage<=MAX_CATALOG_PAGES
            if(result.hasMore && !session.supplementMore) notice="已达到公开片库安全分页上限，可换更具体的剧名继续查找"
        }
        val pq=prepareQuery(keyword)
        if(page==1) {
            fun expandRelated(expanded: String): List<Series> =
                if (supplement != null) {
                    try { supplement.invoke(expanded, 1, type).items }
                    catch (e: Exception) {
                        RequestScope.ensureActive()
                        if (e is WebsiteSearchBlockedException || (e is HttpStatusException && e.status == 444)) {
                            load(expanded, 1, type).items
                        } else {
                            throw e
                        }
                    }
                } else {
                    load(expanded, 1, type).items
                }
            val season=pq.season
            if(season!=null) {
                val expansions=session.pending.mapNotNull { expandSeason(it,season) }
                    .filter { normalized(it)!=pq.query }.distinct().take(3)
                for(expanded in expansions) {
                    RequestScope.ensureActive()
                    val related=try { expandRelated(expanded) } catch(e: Exception) {
                        RequestScope.ensureActive()
                        continue
                    }
                    session.pending+=related.filter { matchesSeason(it,season) && session.seen.add(it.id) }
                }
            } else {
                val root=pq.query
                for((expanded,target) in nextSeasonQueries(session.pending,root)) {
                    RequestScope.ensureActive()
                    val related=try { expandRelated(expanded) } catch(e: Exception) {
                        RequestScope.ensureActive()
                        continue
                    }
                    val normExpanded=normalized(expanded)
                    session.pending.addAll(0,related.filter {
                        val normTitle=normalized(it.title)
                        matchesSeasonNormalized(normTitle,target) && normTitle==normExpanded && session.seen.add(it.id)
                    })
                }
            }
        }
        if(session.pending.size>1) {
            val buckets=Array(5) { ArrayList<Series>() }
            for(item in session.pending) {
                buckets[relevance(item,pq).coerceIn(0,4)].add(item)
            }
            session.pending.clear()
            for(bucket in buckets) {
                session.pending.addAll(bucket)
            }
        }
        val items=session.pending.take(24)
        session.pending.subList(0,items.size).clear()
        if(items.isEmpty() && (session.more || session.supplementMore)) notice="接口本批未返回新剧，下一页继续查找"
        return CatalogPage(items,session.pending.isNotEmpty() || session.more || session.supplementMore,notice=notice,foundCount=session.seen.size).also {
            session.pages+=it
            sessions[key]=session
            while(sessions.size>6) {
                val evict=sessions.keys.firstOrNull { k -> k!=key } ?: break
                sessions.remove(evict)
            }
        }
    }

    companion object {
        private fun normalized(value: String): String {
            if (value.isEmpty()) return ""
            var needsNfkc = false
            var hasNonAsciiUpper = false
            for (i in 0 until value.length) {
                val c = value[i]
                if (c.code >= 128) {
                    if (c !in '\u4E00'..'\u9FFF' && c != '\u00B7' && c != '\u3001' && c != '\u3002') {
                        needsNfkc = true
                        break
                    }
                }
            }
            val nfkc = if (!needsNfkc || Normalizer.isNormalized(value, Normalizer.Form.NFKC)) {
                value
            } else {
                Normalizer.normalize(value, Normalizer.Form.NFKC)
            }
            if (needsNfkc) {
                for (i in 0 until nfkc.length) {
                    val c = nfkc[i]
                    if (c.code >= 128 && (c.isUpperCase() || c.isTitleCase())) {
                        hasNonAsciiUpper = true
                        break
                    }
                }
            }
            val lowered = if (hasNonAsciiUpper) nfkc.lowercase(java.util.Locale.ROOT) else nfkc
            val sb = StringBuilder(lowered.length)
            for (i in 0 until lowered.length) {
                val ch = lowered[i]
                if (ch.isLetterOrDigit()) {
                    sb.append(if (ch in 'A'..'Z') (ch.code + 32).toChar() else ch)
                }
            }
            return sb.toString()
        }
        private val seasonPattern=Regex("第?([0-9一二三四五六七八九十百零〇两]{1,4})季")
        private data class SeasonQuery(val root: String,val number: Int)
        private data class PreparedQuery(val query: String,val season: SeasonQuery?)
        private fun seasonNumber(value: String): Int? {
            value.toIntOrNull()?.let { return it.takeIf { n -> n in 1..999 } }
            val digits="零一二三四五六七八九"
            var total=0; var current=0
            for(ch in value) when(ch) {
                '十' -> { total+=(if(current==0) 1 else current)*10; current=0 }
                '百' -> { total+=(if(current==0) 1 else current)*100; current=0 }
                '〇' -> current=0
                '两' -> current=2
                else -> { val digit=digits.indexOf(ch); if(digit<0) return null; current=digit }
            }
            return (total+current).takeIf { it in 1..999 }
        }
        private fun seasonQueryFromNormalized(text: String): SeasonQuery? {
            if(text.length<5 || text[text.lastIndex]!='季') return null
            val match=seasonPattern.findAll(text).lastOrNull()?.takeIf { it.range.last==text.lastIndex } ?: return null
            val root=text.substring(0,match.range.first).takeIf { it.length>=3 } ?: return null
            return SeasonQuery(root,seasonNumber(match.groupValues[1]) ?: return null)
        }
        private fun prepareQuery(keyword: String): PreparedQuery {
            val query=normalized(keyword)
            return PreparedQuery(query,seasonQueryFromNormalized(query))
        }
        private fun matchesRootNormalized(value: String,root: String): Boolean {
            if(value.startsWith(root)) return true
            if(root.length<4 || value.length<root.length) return false
            var diff=0
            for(i in 0 until root.length) {
                if(root[i]!=value[i] && ++diff>1) return false
            }
            return true
        }
        private fun matchesRoot(title: String,root: String): Boolean =
            matchesRootNormalized(normalized(title),root)
        private fun matchesSeasonNormalized(title: String,season: SeasonQuery): Boolean {
            if(title.isEmpty() || title[title.lastIndex]!='季') return false
            if(!matchesRootNormalized(title,season.root)) return false
            val found=seasonPattern.findAll(title).lastOrNull()?.takeIf { it.range.last==title.lastIndex } ?: return false
            return seasonNumber(found.groupValues[1])==season.number
        }
        private fun matchesSeason(series: Series,season: SeasonQuery): Boolean =
            matchesSeasonNormalized(normalized(series.title),season)
        private fun expandSeason(series: Series,season: SeasonQuery): String? {
            if(!matchesRoot(series.title,season.root)) return null
            val match=seasonPattern.findAll(series.title).lastOrNull()?.takeIf { it.range.last==series.title.lastIndex } ?: return null
            val number=season.number
            val digits="零一二三四五六七八九"
            val suffix=when(number) {
                in 1..9 -> digits[number].toString()
                in 10..19 -> "十"+(if(number%10==0) "" else digits[number%10].toString())
                in 20..99 -> "${digits[number/10]}十"+(if(number%10==0) "" else digits[number%10].toString())
                else -> number.toString()
            }
            return series.title.substring(0,match.range.first)+"第${suffix}季"
        }
        private fun nextSeasonQueries(items: List<Series>,root: String): List<Pair<String,SeasonQuery>> {
            if(root.length<3) return emptyList()
            val latest=linkedMapOf<String,Pair<Series,Int>>()
            for(series in items) {
                if(!matchesRoot(series.title,root)) continue
                val match=seasonPattern.findAll(series.title).lastOrNull()?.takeIf { it.range.last==series.title.lastIndex } ?: continue
                val number=seasonNumber(match.groupValues[1]) ?: continue
                if(number>=999) continue
                val stem=normalized(series.title.substring(0,match.range.first))
                if(number>(latest[stem]?.second ?: 0)) latest[stem]=series to number
            }
            return latest.values.take(3).mapNotNull { (series,number) ->
                val target=SeasonQuery(root,number+1)
                expandSeason(series,target)?.let { it to target }
            }
        }
        private fun relevance(series: Series,pq: PreparedQuery): Int {
            val query=pq.query
            if(query.isEmpty()) return 4
            val title=normalized(series.title)
            return when {
                title==query -> 0
                pq.season!=null && matchesSeasonNormalized(title,pq.season) -> 1
                title.startsWith(query) -> 1
                title.contains(query) -> 2
                normalized(if(series.tags.isEmpty()) series.description else if(series.description.isEmpty()) series.tags else series.tags+series.description).contains(query) -> 3
                else -> 4
            }
        }
        fun relevance(series: Series,keyword: String): Int = relevance(series,prepareQuery(keyword))
    }
}
