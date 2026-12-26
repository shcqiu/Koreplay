package com.github.tvbox.osc.mobile.data.history

/**
 * 跨站源播放记录共享的匹配逻辑（原型）。
 *
 * 现有历史主键是 (api, sourceKey, vodId) 三元组，同一部作品换源就对不上。
 * 这里给作品算一个跨源统一身份：优先 TMDB ID，其次规范化标题+年份+季号的弱身份。
 * 弱身份只用于「提示续播」，不自动跳转，避免误匹配串进度。
 */

data class WorkIdentity(
    val tmdbId: Long? = null,
    val title: String,
    val year: Int = 0,
    val season: Int = 1,
) {
    /** 强身份键；无 TMDB ID 时为 null，调用方应退到弱身份并要求用户确认。 */
    val strongKey: String? get() = tmdbId?.takeIf { it > 0 }?.let { "tmdb:$it:s$season" }

    val weakKey: String
        get() = "title:${normalizeTitle(title)}:${if (year > 0) year else 0}:s$season"
}

private val SEASON_PATTERNS = listOf(
    Regex("""第\s*([0-9一二三四五六七八九十]+)\s*季"""),
    Regex("""(?i)\bseason\s*(\d+)\b"""),
    Regex("""(?i)\bs(\d{1,2})(?:e\d+)?\b"""),
)

private val CN_NUM = mapOf(
    '一' to 1, '二' to 2, '三' to 3, '四' to 4, '五' to 5,
    '六' to 6, '七' to 7, '八' to 8, '九' to 9, '十' to 10,
)

internal fun seasonOf(title: String): Int {
    for (p in SEASON_PATTERNS) {
        val g = p.find(title)?.groupValues?.get(1) ?: continue
        g.toIntOrNull()?.let { if (it in 1..99) return it }
        CN_NUM[g.firstOrNull()]?.let { base ->
            // 十一/十二 这类组合
            val rest = g.drop(1).firstOrNull()?.let { CN_NUM[it] } ?: 0
            return if (base == 10) 10 + rest else base
        }
    }
    return 1
}

/** 规范化标题：去季号后缀、标点、空格、全半角差异，统一小写。 */
internal fun normalizeTitle(raw: String): String {
    var s = raw.trim()
    for (p in SEASON_PATTERNS) s = p.replace(s, " ")
    s = s.replace(Regex("""(?i)\b(4k|1080p|720p|hdr|杜比|国语|粤语|中字|双字|完结|更新至.*|全\d+集)\b"""), " ")
    s = s.lowercase()
    return s.filter { it.isLetterOrDigit() }
}

/** 从集名解析集号：「第12集」「EP12」「12」「12话」；解析不出返回 null。 */
internal fun episodeNumberOf(name: String): Int? {
    val s = name.trim()
    Regex("""第\s*(\d+)\s*[集话期]""").find(s)?.let { return it.groupValues[1].toIntOrNull() }
    Regex("""(?i)\bep(?:isode)?\.?\s*(\d+)\b""").find(s)?.let { return it.groupValues[1].toIntOrNull() }
    Regex("""(?i)\bs\d{1,2}e(\d+)\b""").find(s)?.let { return it.groupValues[1].toIntOrNull() }
    // 裸数字集名；>500 多半是年份/特别篇，避免误判
    Regex("""^(\d{1,4})(?:\D|$)""").find(s)?.groupValues?.get(1)?.toIntOrNull()
        ?.takeIf { it in 1..500 }?.let { return it }
    return null
}

data class SharedProgress(
    val episode: Int,
    val positionMs: Long,
    val durationMs: Long,
    val updatedAt: Long,
) {
    val fraction: Double
        get() = if (durationMs > 0) positionMs.toDouble() / durationMs else 0.0
    /** 看到 95% 以上视为看完，续播应指向下一集。 */
    val finished: Boolean get() = fraction >= 0.95
}

/** 多源进度冲突合并：取更新时间最新；同集同时间取进度较大者。 */
internal fun mergeProgress(a: SharedProgress?, b: SharedProgress?): SharedProgress? = when {
    a == null -> b
    b == null -> a
    a.updatedAt != b.updatedAt -> if (a.updatedAt > b.updatedAt) a else b
    a.episode != b.episode -> if (a.episode > b.episode) a else b
    else -> if (a.positionMs >= b.positionMs) a else b
}

/** 在目标源的集列表里定位共享进度对应的下标；找不到返回 null。 */
internal fun locateEpisode(episodeNames: List<String>, progress: SharedProgress): Int? {
    val target = if (progress.finished) progress.episode + 1 else progress.episode
    episodeNames.forEachIndexed { i, name ->
        if (episodeNumberOf(name) == target) return i
    }
    // 集名全解析不出时按下标兜底（集数一致才可信）
    if (episodeNames.none { episodeNumberOf(it) != null } && target in 1..episodeNames.size) {
        return target - 1
    }
    return null
}
