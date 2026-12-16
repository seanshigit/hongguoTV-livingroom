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
}
