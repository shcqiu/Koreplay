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
        "huya" -> HuyaDanmakuDriver()
        "bilibili" -> BilibiliDanmakuDriver()
        "douyin" -> DouyinDanmakuDriver()
        else -> null
    }
}

/** 通用驱动基类：连接/心跳/代际管理，子类只管握手包与解帧。 */
abstract class BaseLiveDanmakuDriver(
    private val heartbeatSeconds: Long,
) : LiveDanmakuDriver {
    @Volatile protected var socket: WebSocket? = null
    @Volatile protected var generation = 0L
    private val scheduler = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "live-danmaku-heartbeat").apply { isDaemon = true }
    }
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    protected abstract fun onOpen(webSocket: WebSocket, ticket: LiveDanmakuTicket)
    protected abstract fun heartbeat(webSocket: WebSocket)
    protected abstract fun onBytes(data: ByteArray, emit: (String, Int, Int, Float) -> Unit)

    override fun start(ticket: LiveDanmakuTicket, emit: (String, Int, Int, Float) -> Unit) {
        stop()
        val gen = ++generation
        val builder = Request.Builder().url(ticket.url)
        ticket.headers.forEach { (k, v) -> builder.header(k, v) }
        socket = client.newWebSocket(builder.build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (generation != gen) return
                runCatching { onOpen(webSocket, ticket) }
                scheduler.scheduleWithFixedDelay({
                    if (generation == gen) runCatching { heartbeat(webSocket) }
                }, heartbeatSeconds, heartbeatSeconds, TimeUnit.SECONDS)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (generation != gen) return
                runCatching { onBytes(bytes.toByteArray(), emit) }
            }
        })
    }

    override fun stop() {
        generation++
        runCatching { socket?.close(1000, null) }
        socket = null
    }
}

/**
 * 哔哩哔哩驱动：16 字节大端包头（总长/头长/版本/操作/序号）。
 * 认证 op=7（protover=2 zlib），心跳 op=2 每 30s，消息 op=5，DANMU_MSG 取文本与颜色。
 */
class BilibiliDanmakuDriver : BaseLiveDanmakuDriver(30) {
    @Volatile private var ticket: LiveDanmakuTicket? = null

    override fun onOpen(webSocket: WebSocket, ticket: LiveDanmakuTicket) {
        this.ticket = ticket
        val auth = JSONObject()
            .put("uid", ticket.extras["uid"]?.toLongOrNull() ?: 0)
            .put("roomid", ticket.roomId.toLongOrNull() ?: 0)
            .put("protover", 2)
            .put("buvid", ticket.extras["buvid"].orEmpty())
            .put("platform", "web")
            .put("type", 2)
            .put("key", ticket.extras["token"].orEmpty())
        webSocket.send(packet(7, auth.toString().toByteArray(Charsets.UTF_8)))
        webSocket.send(packet(2, ByteArray(0)))
    }

    override fun heartbeat(webSocket: WebSocket) {
        webSocket.send(packet(2, ByteArray(0)))
    }

    override fun onBytes(data: ByteArray, emit: (String, Int, Int, Float) -> Unit) {
        parsePackets(data).forEach { (version, op, body) ->
            if (op != 5) return@forEach
            val payload = if (version == 2) inflate(body) else body
            if (payload.isEmpty()) return@forEach
            // 解压后仍是包序列（或直接 JSON），递归一层
            val inner = parsePackets(payload)
            if (inner.isEmpty()) {
                emitJson(String(payload, Charsets.UTF_8), emit)
            } else {
                inner.forEach { (_, innerOp, innerBody) ->
                    if (innerOp == 5) emitJson(String(innerBody, Charsets.UTF_8), emit)
                }
            }
        }
    }

    private fun emitJson(text: String, emit: (String, Int, Int, Float) -> Unit) {
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return
        if (!json.optString("cmd").startsWith("DANMU_MSG")) return
        val info = json.optJSONArray("info") ?: return
        val content = info.optString(1).trim()
        if (content.isEmpty()) return
        val color = info.optJSONArray(0)?.optInt(3, 0xFFFFFF) ?: 0xFFFFFF
        emit(content, 1, color and 0xFFFFFF, 25f)
    }

    companion object {
        fun packet(op: Int, body: ByteArray): ByteString {
            val buf = ByteBuffer.allocate(16 + body.size)
            buf.putInt(16 + body.size).putShort(16).putShort(1).putInt(op).putInt(1)
            buf.put(body)
            return ByteString.of(*buf.array())
        }

        /** 返回 (version, op, body) 列表；粘包逐个拆，坏包停止。 */
        fun parsePackets(data: ByteArray): List<Triple<Int, Int, ByteArray>> {
            val out = ArrayList<Triple<Int, Int, ByteArray>>()
            var offset = 0
            while (offset + 16 <= data.size) {
                val buf = ByteBuffer.wrap(data, offset, 16)
                val len = buf.int
                val headerLen = buf.short.toInt()
                val version = buf.short.toInt()
                val op = buf.int
                if (len < headerLen || headerLen < 16 || offset + len > data.size) break
                out.add(Triple(version, op, data.copyOfRange(offset + headerLen, offset + len)))
                offset += len
            }
            return out
        }

        fun inflate(data: ByteArray): ByteArray = runCatching {
            java.util.zip.InflaterInputStream(data.inputStream()).readBytes()
        }.getOrDefault(ByteArray(0))
    }
}

/** 最小 TARS/JCE 编解码（虎牙用）：head = tag<<4|type，tag>=15 时 0xF0|type 后跟 tag 字节。 */
object Tars {
    const val TYPE_INT8 = 0
    const val TYPE_INT16 = 1
    const val TYPE_INT32 = 2
    const val TYPE_INT64 = 3
    const val TYPE_STRING1 = 6
    const val TYPE_STRING4 = 7
    const val TYPE_STRUCT_BEGIN = 10
    const val TYPE_STRUCT_END = 11
    const val TYPE_ZERO = 12
    const val TYPE_SIMPLE_LIST = 13

    class Writer {
        private val out = java.io.ByteArrayOutputStream()
        private fun head(tag: Int, type: Int) {
            if (tag < 15) out.write((tag shl 4) or type)
            else { out.write(0xF0 or type); out.write(tag) }
        }
        fun int64(tag: Int, value: Long): Writer {
            when {
                value == 0L -> head(tag, TYPE_ZERO)
                value in -128..127 -> { head(tag, TYPE_INT8); out.write(value.toInt()) }
                value in -32768..32767 -> { head(tag, TYPE_INT16); out.write(ByteBuffer.allocate(2).putShort(value.toShort()).array()) }
                value in Int.MIN_VALUE..Int.MAX_VALUE -> { head(tag, TYPE_INT32); out.write(ByteBuffer.allocate(4).putInt(value.toInt()).array()) }
                else -> { head(tag, TYPE_INT64); out.write(ByteBuffer.allocate(8).putLong(value).array()) }
            }
            return this
        }
        fun int32(tag: Int, value: Int): Writer = int64(tag, value.toLong())
        fun bool(tag: Int, value: Boolean): Writer {
            if (!value) head(tag, TYPE_ZERO) else { head(tag, TYPE_INT8); out.write(1) }
            return this
        }
        fun string(tag: Int, value: String): Writer {
            val bytes = value.toByteArray(Charsets.UTF_8)
            if (bytes.size <= 255) { head(tag, TYPE_STRING1); out.write(bytes.size) }
            else { head(tag, TYPE_STRING4); out.write(ByteBuffer.allocate(4).putInt(bytes.size).array()) }
            out.write(bytes)
            return this
        }
        fun bytes(tag: Int, value: ByteArray): Writer {
            head(tag, TYPE_SIMPLE_LIST)
            head(0, TYPE_INT8)
            int32(0, value.size)
            out.write(value)
            return this
        }
        fun build(): ByteArray = out.toByteArray()
    }

    /** 顺序读取字段：返回 tag -> 值（Long/String/ByteArray/嵌套字段表）。 */
    fun readFields(data: ByteArray): Map<Int, Any> {
        val (fields, _) = readStruct(data, 0, topLevel = true)
        return fields
    }

    private fun readStruct(data: ByteArray, start: Int, topLevel: Boolean): Pair<Map<Int, Any>, Int> {
        val fields = LinkedHashMap<Int, Any>()
        var pos = start
        while (pos < data.size) {
            val (tag, type, next) = readHead(data, pos); pos = next
            if (type == TYPE_STRUCT_END) break
            if (type == TYPE_STRUCT_BEGIN) {
                val (inner, after) = readStruct(data, pos, topLevel = false)
                fields[tag] = inner; pos = after; continue
            }
            val (value, after) = readValue(data, type, pos); pos = after
            fields[tag] = value
        }
        return fields to pos
    }

    private fun readHead(data: ByteArray, pos: Int): Triple<Int, Int, Int> {
        val b = data[pos].toInt() and 0xFF
        val tag = b shr 4
        val type = b and 0x0F
        return if (tag == 15) Triple(data[pos + 1].toInt() and 0xFF, type, pos + 2)
        else Triple(tag, type, pos + 1)
    }

    private fun readValue(data: ByteArray, type: Int, start: Int): Pair<Any, Int> {
        var pos = start
        val value: Any = when (type) {
            TYPE_ZERO -> 0L
            TYPE_INT8 -> data[pos].toLong().also { pos += 1 }
            TYPE_INT16 -> ByteBuffer.wrap(data, pos, 2).short.toLong().also { pos += 2 }
            TYPE_INT32 -> ByteBuffer.wrap(data, pos, 4).int.toLong().also { pos += 4 }
            TYPE_INT64 -> ByteBuffer.wrap(data, pos, 8).long.also { pos += 8 }
            TYPE_STRING1 -> {
                val len = data[pos].toInt() and 0xFF; pos += 1
                String(data, pos, len, Charsets.UTF_8).also { pos += len }
            }
            TYPE_STRING4 -> {
                val len = ByteBuffer.wrap(data, pos, 4).int; pos += 4
                String(data, pos, len, Charsets.UTF_8).also { pos += len }
            }
            TYPE_SIMPLE_LIST -> {
                val (_, innerType, afterHead) = readHead(data, pos); pos = afterHead
                val (size, afterSize) = readValue(data, innerType, pos); pos = afterSize
                val len = (size as Long).toInt()
                require(len >= 0 && pos + len <= data.size) { "tars simple list overflow" }
                data.copyOfRange(pos, pos + len).also { pos += len }
            }
            else -> throw IllegalArgumentException("unsupported tars type $type")
        }
        return value to pos
    }
}

/**
 * 虎牙驱动：TARS 编码。注册包 WebSocketCommand(iCmdType=1, vData=WSUserInfo)，
 * 心跳为固定 WUP 包（60s）；推送 iCmdType=7 → WSPushMessage，iUri=1400 为弹幕。
 */
class HuyaDanmakuDriver : BaseLiveDanmakuDriver(60) {
    override fun onOpen(webSocket: WebSocket, ticket: LiveDanmakuTicket) {
        val userInfo = Tars.Writer()
            .int64(0, ticket.extras["uid"]?.toLongOrNull() ?: 0)
            .bool(1, true)
            .string(2, "")
            .string(3, "")
            .int64(4, ticket.extras["channelId"]?.toLongOrNull() ?: 0)
            .int64(5, ticket.extras["subChannelId"]?.toLongOrNull() ?: 0)
            .int64(6, 0)
            .int64(7, 0)
            .build()
        val cmd = Tars.Writer().int32(0, 1).bytes(1, userInfo).build()
        webSocket.send(ByteString.of(*cmd))
    }

    override fun heartbeat(webSocket: WebSocket) {
        webSocket.send(ByteString.of(*HEARTBEAT))
    }

    override fun onBytes(data: ByteArray, emit: (String, Int, Int, Float) -> Unit) {
        val cmd = Tars.readFields(data)
        if ((cmd[0] as? Long) != 7L) return
        val pushData = cmd[1] as? ByteArray ?: return
        val push = Tars.readFields(pushData)
        if ((push[1] as? Long) != 1400L) return
        val msgData = push[2] as? ByteArray ?: return
        val msg = Tars.readFields(msgData)
        val content = (msg[3] as? String)?.trim().orEmpty()
        if (content.isNotEmpty()) emit(content, 1, 0xFFFFFF, 25f)
    }

    companion object {
        // 虎牙 web 端固定心跳包（OnUserHeartBeat WUP 请求），各开源实现一致
        val HEARTBEAT: ByteArray = byteArrayOf(
            0x00, 0x03, 0x1d, 0x00, 0x00, 0x69, 0x00, 0x00, 0x00, 0x69, 0x10, 0x03, 0x2c, 0x3c,
            0x4c, 0x56, 0x08, 0x6f, 0x6e, 0x6c, 0x69, 0x6e, 0x65, 0x75, 0x69, 0x66, 0x0f, 0x4f,
            0x6e, 0x55, 0x73, 0x65, 0x72, 0x48, 0x65, 0x61, 0x72, 0x74, 0x42, 0x65, 0x61, 0x74,
            0x7d, 0x00, 0x00, 0x3c, 0x08, 0x00, 0x01, 0x06, 0x04, 0x74, 0x52, 0x65, 0x71, 0x1d,
            0x00, 0x00, 0x2f, 0x0a, 0x0a, 0x0c, 0x16, 0x00, 0x26, 0x00, 0x36, 0x07, 0x61, 0x64,
            0x72, 0x5f, 0x77, 0x61, 0x70, 0x46, 0x00, 0x0b, 0x12, 0x03, 0xae.toByte(),
            0xf0.toByte(), 0x0f, 0x22, 0x03, 0xae.toByte(), 0xf0.toByte(), 0x0f, 0x3c, 0x42,
            0x6d, 0x52, 0x02, 0x60, 0x5c, 0x60, 0x01, 0x7c, 0x82.toByte(), 0x00, 0x0b,
            0xb0.toByte(), 0x1f, 0x9c.toByte(), 0xac.toByte(), 0x0b, 0x8c.toByte(),
            0x98.toByte(), 0x0c, 0xa8.toByte(), 0x0c, 0x20,
        )
    }
}

/** 最小 protobuf 读取：只取 varint 与 length-delimited 字段。 */
object Proto {
    fun fields(data: ByteArray): Map<Int, List<Any>> {
        val out = LinkedHashMap<Int, MutableList<Any>>()
        var pos = 0
        while (pos < data.size) {
            val (key, afterKey) = varint(data, pos); pos = afterKey
            val field = (key shr 3).toInt()
            when ((key and 7).toInt()) {
                0 -> { val (v, after) = varint(data, pos); pos = after
                    out.getOrPut(field) { ArrayList() }.add(v) }
                2 -> { val (len, afterLen) = varint(data, pos); pos = afterLen
                    val end = pos + len.toInt()
                    if (end > data.size) return out
                    out.getOrPut(field) { ArrayList() }.add(data.copyOfRange(pos, end)); pos = end }
                5 -> pos += 4
                1 -> pos += 8
                else -> return out
            }
        }
        return out
    }

    fun varint(data: ByteArray, start: Int): Pair<Long, Int> {
        var result = 0L
        var shift = 0
        var pos = start
        while (pos < data.size) {
            val b = data[pos].toInt() and 0xFF; pos++
            result = result or ((b and 0x7F).toLong() shl shift)
            if (b and 0x80 == 0) break
            shift += 7
            if (shift > 63) break
        }
        return result to pos
    }

    fun encodeVarintField(field: Int, value: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        writeVarint(out, (field shl 3).toLong())
        writeVarint(out, value)
        return out.toByteArray()
    }

    fun encodeBytesField(field: Int, value: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        writeVarint(out, ((field shl 3) or 2).toLong())
        writeVarint(out, value.size.toLong())
        out.write(value)
        return out.toByteArray()
    }

    fun encodeStringField(field: Int, value: String): ByteArray =
        encodeBytesField(field, value.toByteArray(Charsets.UTF_8))

    private fun writeVarint(out: java.io.ByteArrayOutputStream, value: Long) {
        var v = value
        while (true) {
            if (v and 0x7F.inv() == 0L) { out.write(v.toInt()); return }
            out.write(((v and 0x7F) or 0x80).toInt())
            v = v ushr 7
        }
    }
}

/**
 * 抖音驱动：签名后的 webcast wss 地址由站源下发，客户端只连不签。
 * PushFrame(payloadType=msg, payload=gzip(Response))；Response.messagesList 中
 * method=WebcastChatMessage 的 payload 为 ChatMessage(content=field 3)。
 * needAck 时回 ack 帧；每 10s 发 hb 心跳帧。
 */
class DouyinDanmakuDriver : BaseLiveDanmakuDriver(10) {
    @Volatile private var socketRef: WebSocket? = null

    override fun onOpen(webSocket: WebSocket, ticket: LiveDanmakuTicket) {
        socketRef = webSocket
    }

    override fun heartbeat(webSocket: WebSocket) {
        val frame = Proto.encodeStringField(7, "hb")
        webSocket.send(ByteString.of(*frame))
    }

    override fun onBytes(data: ByteArray, emit: (String, Int, Int, Float) -> Unit) {
        val frame = Proto.fields(data)
        val payloadType = (frame[7]?.firstOrNull() as? ByteArray)
            ?.let { String(it, Charsets.UTF_8) } ?: return
        if (payloadType != "msg") return
        val payload = frame[8]?.firstOrNull() as? ByteArray ?: return
        val encoding = (frame[6]?.firstOrNull() as? ByteArray)
            ?.let { String(it, Charsets.UTF_8) }
        val responseBytes = if (encoding == "gzip") gunzip(payload) else payload
        if (responseBytes.isEmpty()) return
        val response = Proto.fields(responseBytes)
        val needAck = (response[9]?.firstOrNull() as? Long) == 1L
        if (needAck) {
            val internalExt = (response[5]?.firstOrNull() as? ByteArray)
                ?.let { String(it, Charsets.UTF_8) }.orEmpty()
            val ack = Proto.encodeStringField(7, "ack") +
                Proto.encodeBytesField(8, internalExt.toByteArray(Charsets.UTF_8))
            runCatching { socketRef?.send(ByteString.of(*ack)) }
        }
        val messages = response[1].orEmpty()
        messages.forEach { raw ->
            val msg = Proto.fields(raw as? ByteArray ?: return@forEach)
            val method = (msg[1]?.firstOrNull() as? ByteArray)
                ?.let { String(it, Charsets.UTF_8) }
            if (method != "WebcastChatMessage") return@forEach
            val chatPayload = msg[2]?.firstOrNull() as? ByteArray ?: return@forEach
            val chat = Proto.fields(chatPayload)
            val content = (chat[3]?.firstOrNull() as? ByteArray)
                ?.let { String(it, Charsets.UTF_8) }?.trim().orEmpty()
            if (content.isNotEmpty()) emit(content, 1, 0xFFFFFF, 25f)
        }
    }

    companion object {
        fun gunzip(data: ByteArray): ByteArray = runCatching {
            java.util.zip.GZIPInputStream(data.inputStream()).readBytes()
        }.getOrDefault(ByteArray(0))
    }
}
