package com.hongguotv.core

import org.junit.Assert.*
import org.junit.Test

class RelatedWorksTest {
    @Test fun seasonCollectionGroupsSameSeriesAndExcludesUnrelatedSameIp() {
        val raw = """
        {
          "code": 0,
          "data": [{
            "show_type": 547,
            "cell_name": "相关作品",
            "video_data": [
              {"series_id":"101","title":"公路求生榜一第一季","content_type":1004,"episode_cnt":132,"season_index":1,"tag_info":{"text":"第1季"}},
              {"series_id":"102","title":"公路求生榜一第二季","content_type":1004,"episode_cnt":172,"season_index":2,"tag_info":{"text":"第2季"}},
              {"series_id":"103","title":"公路求生榜一第三季","content_type":1004,"episode_cnt":207,"season_index":3,"tag_info":{"text":"第3季"}},
              {"series_id":"105","title":"公路求生榜一第五季","content_type":1007,"episode_cnt":0,"season_index":5,"tag_info":{"text":"第5季"}},
              {"series_id":"901","title":"去公路尽头第一季","content_type":1004,"episode_cnt":80,"season_index":1,"tag_info":{"text":"同IP"}},
              {"series_id":"902","title":"车粉人狠2","content_type":1004,"episode_cnt":186,"season_index":2,"tag_info":{"text":"同IP"}}
            ]
          }]
        }
        """.trimIndent()
        val current = Series("104", "公路求生榜一第四季", badge = "全191集")
        val related = RelatedWorks.parse(raw, current.id)
        val col = RelatedWorks.seasonCollection(current, related, 191)
        assertNotNull(col)
        assertEquals("公路求生榜一", col!!.title)
        assertEquals(listOf("101", "102", "103", "104", "105"), col.seasons.map { it.series.id })
        assertEquals(4, col.playableCount)
        assertEquals("104", col.latestPlayable?.series?.id)

        val decoded = RelatedWorks.decodeCollection(RelatedWorks.encodeCollection(col))
        assertEquals(col, decoded)
    }

    @Test fun singleSeasonWithOnlySameIpRelatedReturnsNullCollection() {
        val raw = """
        {
          "code": 0,
          "data": [{
            "show_type": 547,
            "video_data": [
              {"series_id":"201","title":"迟爱也很甜","content_type":1004,"episode_cnt":106,"season_index":1,"tag_info":{"text":"同IP"}}
            ]
          }]
        }
        """.trimIndent()
        val current = Series("200", "闪婚老公动了心")
        val related = RelatedWorks.parse(raw, current.id)
        assertNull(RelatedWorks.seasonCollection(current, related, 84))
    }

    @Test fun nextSeasonFindsConsecutivePlayableSeason() {
        val current = Series("101", "公路求生榜一第一季")
        val rows = listOf(
            RelatedWork(Series("102", "公路求生榜一第二季"), "第2季", upcoming = false, seasonIndex = 2, rawTag = "第2季", episodeCount = 172),
            RelatedWork(Series("103", "公路求生榜一第三季"), "第3季", upcoming = true, seasonIndex = 3, rawTag = "第3季", episodeCount = 0),
        )
        assertEquals("102", RelatedWorks.nextSeason(current, rows)?.series?.id)
        assertNull(RelatedWorks.nextSeason(Series("102", "公路求生榜一第二季"), rows))
    }

    @Test fun excludesSameIpEvenWithIdenticalTitleStem() {
        val raw = """
        {
          "code": 0,
          "data": [{
            "show_type": 547,
            "video_data": [
              {"series_id":"301","title":"贴地武夫，谁教他练剑起飞的！","content_type":1004,"episode_cnt":90,"season_index":0,"tag_info":{"text":"同IP"}},
              {"series_id":"302","title":"贴地武夫，谁教他练剑起飞的！第二季","content_type":1004,"episode_cnt":100,"season_index":2,"tag_info":{"text":"第2季"}}
            ]
          }]
        }
        """.trimIndent()
        val current = Series("300", "贴地武夫，谁教他练剑起飞的！第一季")
        val col = RelatedWorks.seasonCollection(current, RelatedWorks.parse(raw, current.id), 80)
        assertNotNull(col)
        assertEquals(listOf("300", "302"), col!!.seasons.map { it.series.id })
        assertEquals(listOf("第1季", "第2季"), col.seasons.map { it.season })
    }

    @Test fun doesNotMisparseYearEndingTitleAsSeasonNumber() {
        assertNull(RelatedWorks.marker("重返2026"))
        assertNull(RelatedWorks.marker("梦回1988"))
        assertEquals(3, RelatedWorks.marker("神明弃我（第三季）")?.second)
        assertEquals(4, RelatedWorks.marker("公路求生第四季完结篇")?.second)
        assertEquals(10, RelatedWorks.marker("觉醒伪神10")?.second)
    }

    @Test fun infersCurrentSeasonFromUniqueGapWhenTitleOmitsNumber() {
        val rows = listOf(
            RelatedWork(Series("1", "破界之战"), "第1季", upcoming = false, seasonIndex = 1, rawTag = "第1季", episodeCount = 60),
            RelatedWork(Series("2", "破界之战第二季"), "第2季", upcoming = false, seasonIndex = 2, rawTag = "第2季", episodeCount = 60),
            RelatedWork(Series("4", "破界之战第四季"), "第4季", upcoming = false, seasonIndex = 4, rawTag = "第4季", episodeCount = 60),
        )
        val current = Series("3", "破界之战：终极觉醒")
        val col = RelatedWorks.seasonCollection(current, rows, 65)!!
        assertEquals(listOf("1", "2", "3", "4"), col.seasons.map { it.series.id })
        assertEquals(listOf("第1季", "第2季", "第3季", "第4季"), col.seasons.map { it.season })
    }

    @Test fun finishingSeason12NeverJumpsToSeason13OfAnotherSameIpVersion() {
        val current = Series("812", "凡人仙葫之问道第十二季")
        val rows = (1..11).map { n ->
            RelatedWork(
                series = Series("80$n", "凡人仙葫之问道第${n}季"),
                season = "第${n}季",
                upcoming = false,
                seasonIndex = n,
                rawTag = "第${n}季",
                episodeCount = 60,
            )
        } + listOf(
            // Another studio's 同IP adaptation has a unique playable seasonIndex = 13!
            RelatedWork(
                series = Series("913", "凡人仙葫第十三季"),
                season = "同IP",
                upcoming = false,
                seasonIndex = 13,
                rawTag = "同IP",
                episodeCount = 107,
            ),
            RelatedWork(
                series = Series("902", "凡人仙葫之问道第二季"),
                season = "同IP",
                upcoming = false,
                seasonIndex = 13,
                rawTag = "同IP",
                episodeCount = 80,
            ),
        )
        val col = RelatedWorks.seasonCollection(current, rows, 12)!!
        assertEquals(12, col.seasons.size)
        assertFalse(col.containsSeries("913"))
        assertNull(col.nextPlayableAfter(current.id))
        assertNull(RelatedWorks.nextSeason(current, rows))
    }

    @Test fun twoSameStemAdaptationsHaveDisjointCanonicalKeysAndNeverCrossContaminateCounts() {
        val a1 = Series("A1", "逆天萌兽:绝世妖女倾天下")
        val a2 = Series("A2", "逆天萌兽:绝世妖女倾天下第二季")
        val b1 = Series("B1", "逆天萌兽：绝世妖女倾天下！第一季")
        val b2 = Series("B2", "逆天萌兽：绝世妖女倾天下！第二季")
        assertEquals(RelatedWorks.stem(a1.title), RelatedWorks.stem(b1.title))

        val colA = RelatedWorks.seasonCollection(
            a1,
            listOf(RelatedWork(a2, "第2季", upcoming = false, seasonIndex = 2, rawTag = "第2季", episodeCount = 150)),
            currentEpisodeCount = 187,
        )!!
        val colB = RelatedWorks.seasonCollection(
            b1,
            listOf(RelatedWork(b2, "第2季", upcoming = false, seasonIndex = 2, rawTag = "第2季", episodeCount = 80)),
            currentEpisodeCount = 12,
        )!!

        assertNotEquals(colA.stem, colB.stem)
        assertEquals("series:A1", colA.stem)
        assertEquals("series:B1", colB.stem)
        assertEquals(337, colA.totalPlayableEpisodes)
        assertEquals(92, colB.totalPlayableEpisodes)
        // Passing alien colA for series B1 must be ignored rather than summing colA's 337 episodes.
        assertEquals(12, trackedCollectionEpisodes("B1", singleSeasonCount = 12, collection = colA))
        // Authoritative standalone confirmation self-heals previously polluted existingTrackedTotal.
        assertEquals(12, trackedCollectionEpisodes("S1", singleSeasonCount = 12, collection = null, existingTrackedTotal = 1800, authoritativeStandalone = true))
    }

    @Test fun standalone12EpisodeDramaNeverMergesWithUnnumberedSameNameOrConflictingSeason1Remake() {
        val current = Series("500", "斩神")
        val unnumberedRemake = RelatedWork(Series("501", "斩神"), "", upcoming = false, seasonIndex = 0, rawTag = "", episodeCount = 60)
        val sameIpS2 = RelatedWork(Series("502", "斩神第二季"), "同IP", upcoming = false, seasonIndex = 2, rawTag = "同IP", episodeCount = 60)
        assertNull(RelatedWorks.seasonCollection(current, listOf(unnumberedRemake, sameIpS2), 12))
        assertNull(RelatedWorks.nextSeason(current, listOf(unnumberedRemake, sameIpS2)))

        // Current explicitly says 第一季 while related rows already have another 第一季 -> conflicting version, must not fabricate Season 2!
        val curS1 = Series("600", "贴地武夫，谁教他练剑起飞的！第一季")
        val otherS1 = RelatedWork(Series("601", "贴地武夫谁教他练剑起飞的第一季"), "", upcoming = false, seasonIndex = 1, rawTag = "", episodeCount = 670)
        assertNull(RelatedWorks.seasonCollection(curS1, listOf(otherS1), 12))
    }

    @Test fun officialSeriesSeasonsResolvesUnnumberedLateSeasonAndStopsAtUpcomingGap() {
        val raw = """
        {
          "code": 0,
          "data": [{
            "show_type": 547,
            "cell_name": "系列剧",
            "video_data": [
              {"series_id":"701","title":"聚宝仙盆之杂灵根才是真BOSS","content_type":1004,"episode_cnt":99,"season_index":1,"tag_info":{"text":""}},
              {"series_id":"718","title":"聚宝仙盆之杂灵根才是真BOSS第十八季","content_type":1004,"episode_cnt":200,"season_index":18,"tag_info":{"text":""}},
              {"series_id":"719","title":"聚宝仙盆之杂灵根才是真BOSS第十九季","content_type":1007,"episode_cnt":0,"season_index":19,"tag_info":{"text":""}},
              {"series_id":"720","title":"聚宝仙盆之杂灵根才是真BOSS逆命归来","content_type":1004,"episode_cnt":99,"season_index":20,"tag_info":{"text":""}}
            ]
          }]
        }
        """.trimIndent()
        val official = RelatedWorks.parseSeriesSeasons(raw)
        val s20 = Series("720", "聚宝仙盆之杂灵根才是真BOSS逆命归来")
        val col = RelatedWorks.fromOfficialSeasons(s20, official, currentEpisodeCount = 99)!!
        assertEquals("series:701", col.stem)
        assertEquals("聚宝仙盆之杂灵根才是真BOSS", col.title)
        assertEquals(398, col.totalPlayableEpisodes)
        // Finishing Season 20 must NOT misidentify as Season 1 and jump to Season 2!
        assertNull(col.nextPlayableAfter("720"))
        assertNull(RelatedWorks.nextSeason(s20, official))
        // Finishing Season 18 must NOT skip unreleased Season 19 (upcoming=true) to jump to Season 20!
        assertNull(col.nextPlayableAfter("718"))
    }

    @Test fun parseSeriesSeasonsFallsBackToEpisodeTotalCntWhenEpisodeCntIsZero() {
        val raw = """
        {
          "code": 0,
          "data": [{
            "show_type": 547,
            "cell_name": "系列剧",
            "video_data": [
              {"series_id":"801","title":"修仙奇谈第一季","content_type":1004,"episode_cnt":0,"episode_total_cnt":60,"season_index":1,"tag_info":{"text":"第1季"}}
            ]
          }]
        }
        """.trimIndent()
        val parsed = RelatedWorks.parseSeriesSeasons(raw)
        assertEquals(1, parsed.size)
        assertEquals("801", parsed.single().series.id)
        assertEquals(60, parsed.single().episodeCount)
        assertEquals("全60集", parsed.single().series.badge)

        val relatedRaw = raw.replace("系列剧", "相关作品")
        val relatedParsed = RelatedWorks.parse(relatedRaw, "999")
        assertEquals(1, relatedParsed.size)
        assertEquals(60, relatedParsed.single().episodeCount)
    }

    @Test fun parseSeriesSeasonsTreats101116AndNullDataAsAuthoritativeEmptyStandalone() {
        assertEquals(emptyList<RelatedWork>(), RelatedWorks.parseSeriesSeasons("""{"code":101116,"message":"no collection"}"""))
        assertEquals(emptyList<RelatedWork>(), RelatedWorks.parseSeriesSeasons("""{"code":0,"data":null}"""))
        assertThrows(java.io.IOException::class.java) {
            RelatedWorks.parseSeriesSeasons("""{"code":500,"message":"internal error"}""")
        }
    }
}
