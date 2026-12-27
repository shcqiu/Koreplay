package com.github.tvbox.osc.mobile.ui.player

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveDanmakuTest {
    private fun ticket(url: String, platform: String = "douyu") = JSONObject()
        .put("version", 1).put("platform", platform).put("roomId", "12345")
        .put("url", url)
        .put("headers", JSONObject().put("Origin", "https://www.douyu.com").put("X-Evil", "1"))

    @Test fun validTicketParsesAndFiltersHeaders() {
        val t = LiveDanmakuTicketParser.parse(ticket("wss://danmuproxy.douyu.com:8506/"))!!
        assertEquals("douyu", t.platform)
        assertEquals(setOf("Origin"), t.headers.keys)
    }

    @Test fun rejectsNonWssAndForeignHostAndBadVersion() {
        assertNull(LiveDanmakuTicketParser.parse(ticket("ws://danmuproxy.douyu.com/")))
        assertNull(LiveDanmakuTicketParser.parse(ticket("wss://evil.example.com/")))
        assertNull(LiveDanmakuTicketParser.parse(ticket("wss://douyu.com.evil.com/")))
        assertNull(LiveDanmakuTicketParser.parse(ticket("wss://danmuproxy.douyu.com/").put("version", 2)))
        assertNull(LiveDanmakuTicketParser.parse(ticket("wss://danmuproxy.douyu.com/", "unknown")))
    }

    @Test fun douyuFrameRoundTripAndSttEscapes() {
        val bytes = DouyuDanmakuDriver.frame("type@=chatmsg/txt@=hi@Sthere@Ahome/col@=1/").toByteArray()
        val msgs = DouyuDanmakuDriver.parseFrames(bytes + bytes)
        assertEquals(2, msgs.size)
        val fields = DouyuDanmakuDriver.parseStt(msgs[0])
        assertEquals("chatmsg", fields["type"])
        assertEquals("hi/there@home", fields["txt"])
        assertTrue(DouyuDanmakuDriver.douyuColor("1") == 0xFF0000)
    }
}
