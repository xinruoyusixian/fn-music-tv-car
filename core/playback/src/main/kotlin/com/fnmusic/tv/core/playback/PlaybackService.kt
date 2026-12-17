package com.fnmusic.tv.core.playback

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheEvictor
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ShuffleOrder.DefaultShuffleOrder
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.fnmusic.tv.core.model.ConnectionRuntime
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import java.io.File
import java.util.ArrayList

internal const val FORWARD_BUFFER_DURATION_MS = 50_000
internal const val BACK_BUFFER_DURATION_MS = 15_000
private const val LEGACY_AUDIO_CACHE_DIRECTORY = "media"
private const val TAG = "PlaybackService"

internal fun validatedShuffleIndices(
    canonicalIds: List<String>,
    requestedIds: List<String>,
): IntArray? {
    if (
        requestedIds.size != canonicalIds.size ||
        requestedIds.any(String::isBlank) ||
        canonicalIds.any(String::isBlank) ||
        requestedIds.distinct().size != requestedIds.size ||
        canonicalIds.distinct().size != canonicalIds.size ||
        requestedIds.toSet() != canonicalIds.toSet()
    ) {
        return null
    }
    val indexById = canonicalIds.withIndex().associate { (index, id) -> id to index }
    return requestedIds.map { id -> indexById.getValue(id) }.toIntArray()
}

@androidx.annotation.OptIn(UnstableApi::class)
internal fun createPlaybackLoadControl(): DefaultLoadControl = DefaultLoadControl.Builder()
    .setBufferDurationsMs(
        FORWARD_BUFFER_DURATION_MS,
        FORWARD_BUFFER_DURATION_MS,
        DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS,
        DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS,
    )
    .setBackBuffer(BACK_BUFFER_DURATION_MS, false)
    .build()

@androidx.annotation.OptIn(UnstableApi::class)
internal fun createPlaybackRenderersFactory(context: Context): DefaultRenderersFactory =
    DefaultRenderersFactory(context)
        .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER)

/**
 * 把固化在媒体 URL 里的旧服务器地址重写为当前生效地址。
 *
 * 歌曲/封面 URL 是在加入播放队列时根据当时的 apiBase 生成的绝对地址。FNID 登录
 * 后网络从局域网切到数据（或反之）会换到不同的可达端点，旧 URL 里的 host 就失效了。
 * 这里在每个实际网络请求发出前，用进程内共享的 [ConnectionRuntime] 把 origin
 * (scheme://host:port) 换掉，路径与查询参数原样保留，从而让正在播放的歌在新地址续播。
 */
internal fun rewriteMediaUri(uri: Uri): Uri {
    val activeBase = ConnectionRuntime.activeApiBase ?: return uri
    val base = Uri.parse(activeBase)
    if (base.host.isNullOrBlank()) return uri
    // 必须用 encoded* 系列保留原始编码：若用 path()/query()，query 里的 '=' 会被
    // 二次编码成 %3D（guid=xxx → guid%3Dxxx），服务器解析不到参数而返回错误，导致播放失败。
    return base.buildUpon()
        .encodedPath(uri.encodedPath)
        .encodedQuery(uri.encodedQuery)
        .encodedFragment(uri.encodedFragment)
        .build()
}

/** 播放数据源工厂：外层做 URL 重写，内层保留引用以便动态更新鉴权请求头。 */
@androidx.annotation.OptIn(UnstableApi::class)
internal class PlaybackDataSourceFactory(
    val resolving: ResolvingDataSource.Factory,
    private val http: DefaultHttpDataSource.Factory,
) {
    fun setRequestProperties(headers: Map<String, String>) = http.setDefaultRequestProperties(headers)
}

@androidx.annotation.OptIn(UnstableApi::class)
internal fun createPlaybackHttpDataSourceFactory(): PlaybackDataSourceFactory {
    val httpFactory = DefaultHttpDataSource.Factory()
        .setAllowCrossProtocolRedirects(false)
        .setUserAgent("FnMusicTV/0.1")
    val resolving = ResolvingDataSource.Factory(httpFactory) { dataSpec: DataSpec ->
        val rewritten = rewriteMediaUri(dataSpec.uri)
        // 鉴权头直接附加到每个媒体请求，避免只依赖 factory 的默认头在切网/重建数据源时丢失。
        // 与 TrimMusicApi 共用同一套规则（Authorization / relay Cookie / accessCode）。
        val headers = buildMap {
            putAll(dataSpec.httpRequestHeaders)
            putAll(ConnectionRuntime.mediaHeaders())
        }
        val changed = rewritten != dataSpec.uri
        val builder = if (changed) dataSpec.buildUpon().setUri(rewritten) else dataSpec.buildUpon()
        Log.d("FNDEBUG", "media req uri=${dataSpec.uri} -> ${if (changed) rewritten.toString() else "(same)"} " +
            "rewrite=${changed} auth=${headers.containsKey("Authorization")} relay=${headers.containsKey("Cookie")}")
        builder.setHttpRequestHeaders(headers).build()
    }
    return PlaybackDataSourceFactory(resolving, httpFactory)
}

/**
 * 音频缓存：预缓存后续歌曲，临时断网时仍可继续播放。
 *
 * 缓存键只取 URI 的路径+查询（不含 host），因为切网会把 origin 重写到不同地址；
 * 用完整 URI 做键会导致缓存的歌在切换局域网/P2P/中继后失效。
 */
@androidx.annotation.OptIn(UnstableApi::class)
internal fun audioCacheKey(uri: Uri): String = buildString {
    append(uri.encodedPath.orEmpty())
    uri.encodedQuery?.let { append('?').append(it) }
}

/** Media3 内置的 LRU 淘汰器容量不可变；这里做一份可动态调整上限的版本。 */
@androidx.annotation.OptIn(UnstableApi::class)
private class MutableLruCacheEvictor(initialMaxBytes: Long) : CacheEvictor {
    @Volatile private var maxBytes = initialMaxBytes
    private val leastRecentlyUsed = java.util.TreeSet<CacheSpan> { left, right ->
        val byTouch = java.lang.Long.compare(left.lastTouchTimestamp, right.lastTouchTimestamp)
        if (byTouch != 0) byTouch else left.compareTo(right)
    }
    private var currentSize = 0L

    @Synchronized
    fun setMaxBytes(cache: Cache, bytes: Long) {
        maxBytes = bytes.coerceAtLeast(0L)
        evictCache(cache, 0L)
    }

    override fun requiresCacheSpanTouches(): Boolean = true

    override fun onCacheInitialized() = Unit

    @Synchronized
    override fun onStartFile(cache: Cache, key: String, position: Long, maxLength: Long) {
        val required = if (maxLength == C.LENGTH_UNSET.toLong()) Long.MAX_VALUE else maxLength
        evictCache(cache, required)
    }

    @Synchronized
    override fun onSpanAdded(cache: Cache, span: CacheSpan) {
        currentSize += span.length
        leastRecentlyUsed.add(span)
        evictCache(cache, 0L)
    }

    @Synchronized
    override fun onSpanRemoved(cache: Cache, span: CacheSpan) {
        if (leastRecentlyUsed.remove(span)) currentSize -= span.length
    }

    @Synchronized
    override fun onSpanTouched(cache: Cache, oldSpan: CacheSpan, newSpan: CacheSpan) {
        if (leastRecentlyUsed.remove(oldSpan)) currentSize -= oldSpan.length
        currentSize += newSpan.length
        leastRecentlyUsed.add(newSpan)
        evictCache(cache, 0L)
    }

    private fun evictCache(cache: Cache, requiredSpaceBytes: Long) {
        // 与 Media3 官方实现一致：反复取 first 让 removeSpan 的同步回调更新集合，
        // 不用 iterator，避免回调修改 TreeSet 触发 ConcurrentModificationException。
        while (leastRecentlyUsed.isNotEmpty() &&
            (requiredSpaceBytes > maxBytes || currentSize > maxBytes - requiredSpaceBytes)
        ) {
            cache.removeSpan(leastRecentlyUsed.first())
        }
    }
}

@androidx.annotation.OptIn(UnstableApi::class)
internal class AudioCacheManager(
    context: Context,
    upstream: androidx.media3.datasource.DataSource.Factory,
) {
    private val cacheDir = java.io.File(context.cacheDir, "fn-audio-cache")
    private val databaseProvider = StandaloneDatabaseProvider(context)
    private var songCount = DEFAULT_SONGS
    private val evictor = MutableLruCacheEvictor(bytesForSongs(DEFAULT_SONGS))
    private val cache: SimpleCache = SimpleCache(cacheDir, evictor, databaseProvider)
    val factory: CacheDataSource.Factory = CacheDataSource.Factory()
        .setCache(cache)
        .setUpstreamDataSourceFactory(upstream)
        .setCacheKeyFactory { dataSpec -> audioCacheKey(dataSpec.uri) }
        .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

    private val executor = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "fn-audio-prefetch").apply { isDaemon = true }
    }
    @Volatile private var generation = 0
    @Volatile private var cacheWriter: CacheWriter? = null

    fun configure(songCount: Int) {
        val coerced = songCount.coerceIn(0, MAX_SONGS)
        this.songCount = coerced
        // 设置变更同时调整 LRU 容量，避免选了 50 首却仍按 10 首容量淘汰。
        evictor.setMaxBytes(cache, bytesForSongs(coerced))
    }

    fun prefetch(uris: List<String>) {
        generation += 1
        val myGeneration = generation
        cacheWriter?.cancel()
        cacheWriter = null
        if (songCount <= 0 || uris.isEmpty()) return
        val targets = uris.take(songCount)
        executor.execute {
            for (uriString in targets) {
                if (myGeneration != generation) return@execute
                val uri = Uri.parse(uriString)
                val key = audioCacheKey(uri)
                val fullyCached = runCatching {
                    cache.getContentMetadata(key)
                        ?.let { androidx.media3.datasource.cache.ContentMetadata.getContentLength(it) }
                }.getOrNull()
                // 已完整缓存则跳过；-1 或 0 表示长度未知/未缓存
                if (fullyCached != null && fullyCached > 0 && cache.isCached(key, 0, fullyCached)) continue
                val dataSpec = DataSpec.Builder()
                    .setUri(uri)
                    .setKey(key)
                    .build()
                val writer = CacheWriter(
                    factory.createDataSourceForDownloading(),
                    dataSpec,
                    ByteArray(CacheWriter.DEFAULT_BUFFER_SIZE_BYTES),
                    null,
                )
                cacheWriter = writer
                try {
                    writer.cache()
                } catch (_: java.io.IOException) {
                    // 断网/不可用时忽略，下次切换曲目或重连会再试
                } finally {
                    cacheWriter = null
                }
            }
        }
    }

    fun release() {
        generation += 1
        cacheWriter?.cancel()
        executor.shutdownNow()
        cache.release()
    }

    companion object {
        const val DEFAULT_SONGS = 10
        const val MAX_SONGS = 50
        private const val ESTIMATED_BYTES_PER_SONG = 12L * 1024 * 1024
        fun bytesForSongs(count: Int): Long =
            (count.coerceAtLeast(1) * ESTIMATED_BYTES_PER_SONG).coerceAtLeast(64L * 1024 * 1024)
    }
}

internal fun playbackRequestHeaders(token: String, accessCode: String?, relayMode: Boolean): Map<String, String> =
    buildMap {
        put("Authorization", token)
        if (relayMode) put("Cookie", "music-token=$token; mode=relay")
        if (!accessCode.isNullOrBlank()) {
            put("x-access-code", accessCode)
            put("x-access-source", "app")
        }
    }

internal fun deleteLegacyAudioCache(cacheDirectory: File): Boolean = runCatching {
    val canonicalCacheDirectory = cacheDirectory.canonicalFile
    val legacyCache = File(canonicalCacheDirectory, LEGACY_AUDIO_CACHE_DIRECTORY)
    if (!legacyCache.exists()) {
        legacyCache.delete()
        return@runCatching true
    }
    if (legacyCache.canonicalFile != legacyCache.absoluteFile) {
        return@runCatching legacyCache.delete()
    }
    legacyCache.deleteRecursively()
}.getOrDefault(false)

@androidx.annotation.OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {
    private var player: ExoPlayer? = null
    private var mediaSession: MediaSession? = null
    private var audioCache: AudioCacheManager? = null

    override fun onCreate() {
        super.onCreate()
        if (!deleteLegacyAudioCache(cacheDir)) {
            Log.w(TAG, "Unable to delete legacy audio cache")
        }
        val audioAttributes = AudioAttributes.Builder()
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            .setUsage(C.USAGE_MEDIA)
            .build()
        val httpFactory = createPlaybackHttpDataSourceFactory()
        val cache = AudioCacheManager(this, httpFactory.resolving)
        audioCache = cache
        val exoPlayer = ExoPlayer.Builder(this, createPlaybackRenderersFactory(this))
            .setMediaSourceFactory(DefaultMediaSourceFactory(cache.factory))
            .setLoadControl(createPlaybackLoadControl())
            .build().apply {
            setAudioAttributes(audioAttributes, true)
            setHandleAudioBecomingNoisy(true)
        }
        player = exoPlayer
        mediaSession = MediaSession.Builder(this, RoutingPlayer(exoPlayer))
            .setCallback(object : MediaSession.Callback {
                override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
                    val available = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                        .add(PlaybackCommands.ConfigureAuthCommand)
                        .add(PlaybackCommands.ClearAuthCommand)
                        .add(PlaybackCommands.SetShuffleOrderCommand)
                        .add(PlaybackCommands.ConfigureCacheCommand)
                        .build()
                    return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                        .setAvailableSessionCommands(available)
                        .build()
                }

                override fun onCustomCommand(
                    session: MediaSession,
                    controller: MediaSession.ControllerInfo,
                    customCommand: SessionCommand,
                    args: android.os.Bundle,
                ): ListenableFuture<SessionResult> {
                    if (customCommand.customAction == PlaybackCommands.ClearAuth) {
                        httpFactory.setRequestProperties(emptyMap())
                        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                    }
                    if (customCommand.customAction == PlaybackCommands.ConfigureAuth) {
                        val token = args.getString(PlaybackCommands.Token)
                        val namespace = args.getString(PlaybackCommands.CacheNamespace)
                        if (token.isNullOrBlank() || namespace.isNullOrBlank()) {
                            return Futures.immediateFuture(SessionResult(SessionError.ERROR_BAD_VALUE))
                        }
                        val relayMode = args.getBoolean(PlaybackCommands.RelayMode, false)
                        val accessCode = args.getString(PlaybackCommands.AccessCode)
                        val headers = playbackRequestHeaders(token, accessCode, relayMode)
                        httpFactory.setRequestProperties(headers)
                        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                    }
                    if (customCommand.customAction == PlaybackCommands.ConfigureCache) {
                        val cache = audioCache ?: return Futures.immediateFuture(
                            SessionResult(SessionError.ERROR_NOT_SUPPORTED),
                        )
                        if (args.containsKey(PlaybackCommands.FutureCacheSongs)) {
                            cache.configure(args.getInt(PlaybackCommands.FutureCacheSongs, AudioCacheManager.DEFAULT_SONGS))
                        }
                        val uris = args.getStringArrayList(PlaybackCommands.PrefetchUris).orEmpty()
                        if (uris.isNotEmpty()) cache.prefetch(uris)
                        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                    }
                    if (customCommand.customAction == PlaybackCommands.SetShuffleOrder) {
                        val requested = args.getStringArrayList(PlaybackCommands.MediaIds).orEmpty()
                        val revision = args.getLong(PlaybackCommands.SnapshotRevision, -1L)
                        val canonical = List(exoPlayer.mediaItemCount) { index ->
                            exoPlayer.getMediaItemAt(index).mediaId
                        }
                        val order = validatedShuffleIndices(canonical, requested)
                        if (revision < 0L || order == null) {
                            return Futures.immediateFuture(SessionResult(SessionError.ERROR_BAD_VALUE))
                        }
                        exoPlayer.setShuffleOrder(DefaultShuffleOrder(order, revision))
                        val acknowledgement = android.os.Bundle().apply {
                            putLong(PlaybackCommands.SnapshotRevision, revision)
                            putStringArrayList(PlaybackCommands.MediaIds, ArrayList(requested))
                        }
                        return Futures.immediateFuture(
                            SessionResult(SessionResult.RESULT_SUCCESS, acknowledgement),
                        )
                    }
                    return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
                }
            })
            .build()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onDestroy() {
        mediaSession?.release()
        mediaSession = null
        player?.release()
        player = null
        audioCache?.release()
        audioCache = null
        super.onDestroy()
    }
}
