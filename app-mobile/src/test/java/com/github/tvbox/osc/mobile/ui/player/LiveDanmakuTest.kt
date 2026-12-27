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

class LiveDanmakuDriversTest {
    @Test fun bilibiliPacketRoundTrip() {
        val body = """{"cmd":"DANMU_MSG","info":[[0,1,25,16711680],"hello"]}"""
        val bytes = BilibiliDanmakuDriver.packet(5, body.toByteArray()).toByteArray()
        val packets = BilibiliDanmakuDriver.parsePackets(bytes + bytes)
        assertEquals(2, packets.size)
        assertEquals(5, packets[0].second)
        assertEquals(body, String(packets[0].third, Charsets.UTF_8))
    }

    @Test fun tarsRoundTrip() {
        val inner = Tars.Writer().int64(0, 123456789L).bool(1, true)
            .string(3, "弹幕内容").build()
        val outer = Tars.Writer().int32(0, 7).bytes(1, inner).build()
        val cmd = Tars.readFields(outer)
        assertEquals(7L, cmd[0])
        val fields = Tars.readFields(cmd[1] as ByteArray)
        assertEquals(123456789L, fields[0])
        assertEquals("弹幕内容", fields[3])
    }

    @Test fun protoRoundTrip() {
        val frame = Proto.encodeStringField(7, "msg") +
            Proto.encodeBytesField(8, byteArrayOf(1, 2, 3))
        val fields = Proto.fields(frame)
        assertEquals("msg", String(fields[7]!![0] as ByteArray, Charsets.UTF_8))
        assertTrue((fields[8]!![0] as ByteArray).contentEquals(byteArrayOf(1, 2, 3)))
    }
}
