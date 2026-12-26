package com.github.tvbox.osc.mobile.data.history

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SharedHistoryMatchTest {

    @Test fun seasonParsing() {
        assertEquals(2, seasonOf("庆余年 第二季"))
        assertEquals(12, seasonOf("庆余年 第十二季"))
        assertEquals(3, seasonOf("Breaking Bad Season 3"))
        assertEquals(5, seasonOf("绝命毒师 S05E16"))
        assertEquals(1, seasonOf("庆余年"))
    }

    @Test fun titleNormalizationAlignsAcrossSources() {
        assertEquals(normalizeTitle("庆余年 第二季"), normalizeTitle("庆余年-第2季 4K"))
        assertEquals("thelastofus", normalizeTitle("The Last of Us"))
    }

    @Test fun episodeParsing() {
        assertEquals(12, episodeNumberOf("第12集"))
        assertEquals(12, episodeNumberOf("EP12"))
        assertEquals(12, episodeNumberOf("12"))
        assertEquals(3, episodeNumberOf("S02E03"))
        assertNull(episodeNumberOf("预告片"))
        assertNull(episodeNumberOf("2024特别篇"))
    }

    @Test fun identityKeys() {
        assertEquals("tmdb:123:s2", WorkIdentity(123, "庆余年", 2024, 2).strongKey)
        assertNull(WorkIdentity(null, "庆余年", 2024, 2).strongKey)
        assertEquals(
            WorkIdentity(null, "庆余年 第二季", 2024, 2).weakKey,
            WorkIdentity(null, "庆余年-第2季", 2024, 2).weakKey,
        )
    }

    @Test fun progressMergeAndLocate() {
        val older = SharedProgress(5, 600_000, 2_700_000, 1000)
        val newer = SharedProgress(5, 900_000, 2_700_000, 2000)
        assertEquals(newer, mergeProgress(older, newer))
        val names = listOf("第1集", "第2集", "第3集", "第4集", "第5集", "第6集")
        assertEquals(4, locateEpisode(names, newer))
        val finished = SharedProgress(5, 2_650_000, 2_700_000, 3000)
        assertEquals(5, locateEpisode(names, finished))
        assertNull(locateEpisode(listOf("预告", "花絮"), newer))
    }
}
