package com.fnmusic.tv

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 三屏车机 UI 的设备级持久化状态。
 * 播放队列/进度/播放模式由 PlaybackSnapshot 负责；这里只保存页面位置与随机播放范围。
 */
internal class CarUiPreferences(context: Context) {
    private val preferences = context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    private val _randomScopeFavorites = MutableStateFlow(
        preferences.getBoolean(KEY_RANDOM_SCOPE_FAVORITES, false),
    )
    val randomScopeFavorites: StateFlow<Boolean> = _randomScopeFavorites.asStateFlow()

    private val _recentTrackIds = MutableStateFlow(readRecentTrackIds())
    val recentTrackIds: StateFlow<List<String>> = _recentTrackIds.asStateFlow()

    var lastPage: Int
        get() = preferences.getInt(KEY_LAST_PAGE, 0).coerceIn(0, 2)
        set(value) {
            preferences.edit().putInt(KEY_LAST_PAGE, value.coerceIn(0, 2)).apply()
        }

    var lastShuffleSignature: String
        get() = preferences.getString(KEY_LAST_SHUFFLE_SIGNATURE, "").orEmpty()
        set(value) {
            preferences.edit().putString(KEY_LAST_SHUFFLE_SIGNATURE, value).apply()
        }

    fun setRandomScopeFavorites(value: Boolean) {
        preferences.edit().putBoolean(KEY_RANDOM_SCOPE_FAVORITES, value).apply()
        _randomScopeFavorites.value = value
    }

    /** 记录一次播放：最新在最前，去重，最多保留 50 首。 */
    fun recordTrackPlayed(trackId: String) {
        if (trackId.isBlank()) return
        val updated = (listOf(trackId) + _recentTrackIds.value.filterNot { it == trackId })
            .take(MAX_RECENT_TRACKS)
        preferences.edit().putString(KEY_RECENT_TRACK_IDS, updated.joinToString("|")).apply()
        _recentTrackIds.value = updated
    }

    private fun readRecentTrackIds(): List<String> = preferences
        .getString(KEY_RECENT_TRACK_IDS, "")
        .orEmpty()
        .split('|')
        .filter(String::isNotBlank)
        .distinct()
        .take(MAX_RECENT_TRACKS)

    private companion object {
        const val FILE_NAME = "car_three_screen_preferences"
        const val KEY_LAST_PAGE = "last_page"
        const val KEY_RANDOM_SCOPE_FAVORITES = "random_scope_favorites"
        const val KEY_LAST_SHUFFLE_SIGNATURE = "last_shuffle_signature"
        const val KEY_RECENT_TRACK_IDS = "recent_track_ids"
        const val MAX_RECENT_TRACKS = 50
    }
}
