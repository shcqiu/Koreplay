package com.github.tvbox.osc.mobile.data

import com.github.tvbox.osc.bean.Movie
import com.github.tvbox.osc.bean.VodInfo
import com.github.tvbox.osc.cache.RoomDataManger
import com.github.tvbox.osc.mobile.data.history.SharedHistoryStore
import com.github.tvbox.osc.mobile.data.history.SharedProgress
import com.github.tvbox.osc.mobile.data.history.WorkIdentity
import com.github.tvbox.osc.mobile.data.history.episodeNumberOf
import com.github.tvbox.osc.mobile.data.history.seasonOf
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors

/** Keep the displayed identity when a source's detail response only contains episode URLs. */
internal fun playbackHistoryInfo(
    video: Movie.Video,
    sourceKey: String,
    fallbackId: String,
    fallbackName: String,
    fallbackPic: String,
): VodInfo = VodInfo().apply {
    setVideo(video)
    this.sourceKey = sourceKey
    id = id.orEmpty().ifBlank { fallbackId }
    name = name.orEmpty().ifBlank { fallbackName }
    pic = pic.orEmpty().ifBlank { fallbackPic }
}

internal fun VodInfo.recordEpisode(source: PlaySource, index: Int) {
    playFlag = source.flag
    playIndex = index
    watchedEpisodeName = source.episodes.getOrNull(index)?.name.orEmpty()
    watchedEpisodeIndex = index
    watchedEpisodeCount = source.episodes.size
    playNote = watchedEpisodeName
}

internal object PlaybackHistory {
    private val queue = Executors.newSingleThreadExecutor()
    private val dispatcher = queue.asCoroutineDispatcher()
    private val owners = java.util.WeakHashMap<Session, Triple<String, String, String>>()

    suspend fun read(api: String, key: String, id: String): VodInfo? = withContext(dispatcher) {
        try {
            RoomDataManger.getVodInfo(api, key, id)
        } catch (error: Exception) {
            android.util.Log.e("PlaybackHistory", "History read failed", error)
            null
        }
    }

    class Session(private val request: PlayRequest) {
        private var started = false
        private var lastCheckpoint = 0L

        fun start() {
            if (started || request.isLive || request.historyEntry == null) return
            started = true
            lastCheckpoint = android.os.SystemClock.elapsedRealtime()
            write(request.startPositionMs.takeIf { it > 0 }, 0, true)
        }

        fun checkpoint(position: Long, duration: Long) {
            val now = android.os.SystemClock.elapsedRealtime()
            if (!started || position <= 0 || now - lastCheckpoint < 10000L) return
            lastCheckpoint = now
            save(position, duration)
        }

        fun save(position: Long, duration: Long) {
            if (started) write(position.coerceAtLeast(0), duration, false)
        }

        private fun write(position: Long?, duration: Long, initial: Boolean) {
            val entry = request.historyEntry ?: return
            val api = request.historyApi
            if (entry.id.isNullOrBlank() || entry.name.isNullOrBlank()) return
            queue.execute {
                try {
                    val key = Triple(api, entry.sourceKey, entry.id)
                    if (initial) {
                        owners.entries.removeAll { it.value == key }
                        owners[this] = key
                    } else if (owners[this] != key) return@execute
                    val previous = RoomDataManger.getVodInfo(api, entry.sourceKey, entry.id)?.takeIf {
                        it.playFlag == entry.playFlag && it.playIndex == entry.playIndex &&
                            (it.watchedEpisodeName.isNullOrBlank() || it.watchedEpisodeName == entry.watchedEpisodeName)
                    }
                    if (!initial && previous == null) return@execute
                    entry.playPosition = position ?: previous?.playPosition?.coerceAtLeast(0L) ?: 0L
                    entry.totalDuration = duration.takeIf { it > 0 } ?: previous?.totalDuration ?: 0L
                    RoomDataManger.insertVodRecord(api, entry.sourceKey, entry)
                    // 跨源共享表双写（开关关时 store 内部直接返回）
                    val ep = episodeNumberOf(entry.watchedEpisodeName.orEmpty())
                        ?: (entry.watchedEpisodeIndex + 1).takeIf { it > 0 }
                    if (ep != null && entry.playPosition > 0) {
                        SharedHistoryStore.record(
                            WorkIdentity(
                                tmdbId = request.sharedTmdbId.takeIf { it > 0 }?.toLong(),
                                title = entry.name.orEmpty(),
                                year = entry.year,
                                season = seasonOf(entry.name.orEmpty()),
                            ),
                            SharedProgress(ep, entry.playPosition, entry.totalDuration, System.currentTimeMillis()),
                            request.sharedSourceName.ifBlank { entry.sourceKey.orEmpty() },
                        )
                    }
                } catch (error: Exception) {
                    android.util.Log.e("PlaybackHistory", "History write failed", error)
                }
            }
        }
    }
}
