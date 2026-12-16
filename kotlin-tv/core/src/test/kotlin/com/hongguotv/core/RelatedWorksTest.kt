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
}
