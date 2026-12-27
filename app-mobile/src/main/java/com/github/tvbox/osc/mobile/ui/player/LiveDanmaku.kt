package com.github.tvbox.osc.mobile.ui.player

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 直播实时弹幕「订阅票据」协议（extra.liveDanmaku）：
 * 站源负责登录态/签名/取票，客户端负责直连平台 WS、握手订阅、心跳与解帧。
 * 票据格式与站源职责见 docs/source-protocol/直播实时弹幕票据协议.md。
 *
 * 安全边界：只接受 wss://、按 platform 域名白名单、headers 白名单键；
 * 校验不过一律静默降级为无弹幕，绝不影响播放。
 */
data class LiveDanmakuTicket(
    val platform: String,
    val roomId: String,
    val url: String,
    val headers: Map<String, String>,
    val extras: Map<String, String>,
)

object LiveDanmakuTicketParser {
    private val HOST_ALLOWLIST = mapOf(
        "douyu" to listOf("douyu.com"),
        "huya" to listOf("huya.com"),
        "bilibili" to listOf("bilibili.com"),
        "douyin" to listOf("douyin.com", "amemv.com"),
    )
    private val HEADER_ALLOWLIST = setOf("user-agent", "origin", "referer", "cookie")
    private val ROOM_ID = Regex("^[A-Za-z0-9_-]{1,64}$")

    fun parse(raw: JSONObject?): LiveDanmakuTicket? {
        if (raw == null) return null
        if (raw.optInt("version", 0) != 1) return null
        val platform = raw.optString("platform").trim().lowercase()
        val domains = HOST_ALLOWLIST[platform] ?: return null
        val roomId = raw.optString("roomId").trim()
        if (!ROOM_ID.matches(roomId)) return null
        val url = raw.optString("url").trim()
        if (!url.startsWith("wss://")) return null
        val host = runCatching { java.net.URI(url).host?.lowercase() }.getOrNull() ?: return null
        if (domains.none { host == it || host.endsWith(".$it") }) return null
        val headers = LinkedHashMap<String, String>()
        raw.optJSONObject("headers")?.let { h ->
            h.keys().forEach { k ->
                if (k.lowercase() in HEADER_ALLOWLIST) {
                    h.optString(k).takeIf { it.isNotBlank() && it.length <= 4096 }
                        ?.let { headers[k] = it }
                }
            }
        }
        val extras = LinkedHashMap<String, String>()
        raw.keys().forEach { k ->
            if (k !in setOf("version", "platform", "roomId", "url", "headers")) {
                raw.optString(k).takeIf { it.isNotBlank() && it.length <= 8192 }
                    ?.let { extras[k] = it }
            }
        }
        return LiveDanmakuTicket(platform, roomId, url, headers, extras)
    }
}

/** 平台驱动：握手订阅 + 心跳 + 解帧，统一输出弹幕四元组。 */
interface LiveDanmakuDriver {
    fun start(ticket: LiveDanmakuTicket, emit: (String, Int, Int, Float) -> Unit)
    fun stop()
}

/**
 * 斗鱼驱动：二进制帧头（小端长度×2 + 类型 689/690 + 保留字节）+ STT 文本协议。
 * 登录 loginreq → 入组 joingroup(gid=-9999) → 45s 心跳 mrkl；chatmsg 取 txt/col。
 */
class DouyuDanmakuDriver(
    private val socketFactory: WebSocket.Factory = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build(),
) : LiveDanmakuDriver {
    @Volatile private var socket: WebSocket? = null
    @Volatile private var generation = 0L
    private val heartbeat = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "douyu-danmaku-heartbeat").apply { isDaemon = true }
    }

    override fun start(ticket: LiveDanmakuTicket, emit: (String, Int, Int, Float) -> Unit) {
        stop()
        val gen = ++generation
        val builder = Request.Builder().url(ticket.url)
        ticket.headers.forEach { (k, v) -> builder.header(k, v) }
        socket = socketFactory.newWebSocket(builder.build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (generation != gen) return
                webSocket.send(frame("type@=loginreq/roomid@=${ticket.roomId}/"))
                webSocket.send(frame("type@=joingroup/rid@=${ticket.roomId}/gid@=-9999/"))
                heartbeat.scheduleWithFixedDelay({
                    if (generation == gen) runCatching { webSocket.send(frame("type@=mrkl/")) }
                }, 45, 45, TimeUnit.SECONDS)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (generation != gen) return
                parseFrames(bytes.toByteArray()).forEach { msg ->
                    val fields = parseStt(msg)
                    if (fields["type"] == "chatmsg") {
                        val text = fields["txt"]?.trim().orEmpty()
                        if (text.isNotEmpty()) {
                            emit(text, 1, douyuColor(fields["col"]), 25f)
                        }
                    }
                }
            }
        })
    }

    override fun stop() {
        generation++
        runCatching { socket?.close(1000, null) }
        socket = null
    }

    companion object {
        fun frame(body: String): ByteString {
            val payload = body.toByteArray(Charsets.UTF_8)
            val len = payload.size + 9
            val buf = ByteBuffer.allocate(len + 4).order(ByteOrder.LITTLE_ENDIAN)
            buf.putInt(len).putInt(len).putShort(689).put(0).put(0)
            buf.put(payload).put(0)
            return ByteString.of(*buf.array())
        }

        /** 一条 WS 消息可能粘连多帧，逐帧拆出 STT 正文。 */
        fun parseFrames(data: ByteArray): List<String> {
            val out = ArrayList<String>()
            var offset = 0
            while (offset + 12 <= data.size) {
                val len = ByteBuffer.wrap(data, offset, 4)
                    .order(ByteOrder.LITTLE_ENDIAN).int
                if (len < 9 || offset + 4 + len > data.size) break
                val bodyStart = offset + 12
                val bodyEnd = offset + 4 + len - 1
                if (bodyEnd > bodyStart) {
                    out.add(String(data, bodyStart, bodyEnd - bodyStart, Charsets.UTF_8))
                }
                offset += 4 + len
            }
            return out
        }

        /** STT：k@=v/k2@=v2/，值内 @A→@、@S→/ 转义。 */
        fun parseStt(msg: String): Map<String, String> {
            val map = LinkedHashMap<String, String>()
            msg.split('/').forEach { part ->
                val idx = part.indexOf("@=")
                if (idx > 0) {
                    map[part.substring(0, idx)] = part.substring(idx + 2)
                        .replace("@S", "/").replace("@A", "@")
                }
            }
            return map
        }

        fun douyuColor(col: String?): Int = when (col) {
            "1" -> 0xFF0000; "2" -> 0x1E87F0; "3" -> 0x7AC84B
            "4" -> 0xFF7F00; "5" -> 0x9B39F4; "6" -> 0xFF69B4
            else -> 0xFFFFFF
        }
    }
}

/** 按 platform 分发驱动；未实现的平台返回 null（静默降级）。 */
object LiveDanmakuDrivers {
    fun create(platform: String): LiveDanmakuDriver? = when (platform) {
        "douyu" -> DouyuDanmakuDriver()
        else -> null // huya / bilibili / douyin 后续分期
    }
}
