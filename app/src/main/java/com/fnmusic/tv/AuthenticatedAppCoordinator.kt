package com.fnmusic.tv

import android.app.Application
import android.content.Intent
import android.util.Log
import com.fnmusic.tv.core.data.preferences.AppPreferences
import com.fnmusic.tv.core.data.repository.MusicRepository
import com.fnmusic.tv.core.data.repository.SessionRepository
import com.fnmusic.tv.core.data.repository.SessionState
import com.fnmusic.tv.core.model.AppError
import com.fnmusic.tv.core.playback.PlaybackController
import com.fnmusic.tv.core.playback.PlaybackService
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal interface AuthenticatedAppActions {
    suspend fun verifyCurrentSession()
    suspend fun retrySessionRestore()
    suspend fun showLogin()
    suspend fun switchAccount()
    suspend fun clearAllEvictableCaches()
    suspend fun shutdownForExit()
    /** 网络切换后重新解析 FNID 端点（局域网/P2P/中继），成功则同步播放凭证。 */
    suspend fun reconnectForNetwork()
    /** 当前链路模式，供车机播放页右上角展示。 */
    val connectionMode: kotlinx.coroutines.flow.StateFlow<com.fnmusic.tv.core.model.ConnectionMode>
    /** 手动切换链路模式，成功返回 true。 */
    suspend fun switchConnectionMode(mode: com.fnmusic.tv.core.model.ConnectionMode): Boolean
}

internal class AuthenticatedAppCoordinator(
    private val application: Application,
    private val sessionRepository: SessionRepository,
    private val musicRepository: MusicRepository,
    private val appPreferences: AppPreferences,
    private val playbackController: PlaybackController,
    private val artworkBitmapCache: ArtworkBitmapCache,
    private val nowPlayingPresenter: NowPlayingPresenter,
    private val applicationScope: CoroutineScope,
) : AuthenticatedAppActions {
    private val started = AtomicBoolean(false)
    private var restoreJob: Job? = null
    private var networkCallback: android.net.ConnectivityManager.NetworkCallback? = null

    fun start() {
        if (!started.compareAndSet(false, true)) return
        // 先同步设备级偏好，避免冷启动恢复队列时 collect 尚未读到设置导致自动播放失效。
        appPreferences.state.value.let { preferences ->
            playbackController.setAutoPlayOnRestore(preferences.autoPlayOnStart)
            playbackController.configureFutureCache(preferences.futureCacheSongs)
        }
        playbackController.connect()
        nowPlayingPresenter.start()
        registerNetworkObserver()
        applicationScope.launch {
            // 连接端点变化时（重新解析到新地址/relay 模式），重新下发播放凭证，
            // 让正在播放的歌用新的鉴权头与地址继续播放。
            var lastEpoch = 0
            sessionRepository.connectionEpoch.collect { epoch ->
                if (epoch > 0 && sessionRepository.state.value is SessionState.SignedIn) {
                    playbackController.configure(sessionRepository.playbackCredentials())
                    // 端点确实发生变化（非首次登录）：网络切换后重建当前队列，
                    // 让正在播放的曲目用新地址重新加载，避免卡在旧的 Source error。
                    if (lastEpoch > 0 && epoch > lastEpoch) {
                        playbackController.retryCurrentAfterNetworkChange()
                    }
                    lastEpoch = epoch
                }
            }
        }
        applicationScope.launch {
            // 打开应用自动播放 + 后续歌曲预缓存：偏好变化时同步给播放控制器。
            appPreferences.state.collect { preferences ->
                playbackController.setAutoPlayOnRestore(preferences.autoPlayOnStart)
                playbackController.configureFutureCache(preferences.futureCacheSongs)
            }
        }
        applicationScope.launch {
            var boundNamespace: String? = null
            sessionRepository.state.collectLatest { state ->
                when (state) {
                    is SessionState.SignedIn -> {
                        val namespace = sessionRepository.cacheNamespace()
                        if (boundNamespace != namespace) {
                            artworkBitmapCache.clear()
                            musicRepository.clearFavoriteState()
                            appPreferences.bindNamespace(namespace)
                            musicRepository.applyArtworkBudget()
                            boundNamespace = namespace
                        }
                        playbackController.configure(sessionRepository.playbackCredentials())
                    }

                    is SessionState.SignedOut -> {
                        val departingNamespace = boundNamespace
                        boundNamespace = null
                        artworkBitmapCache.clear()
                        musicRepository.clearFavoriteState()
                        if (state.error == AppError.Unauthenticated || state.error == AppError.AccountDisabled) {
                            clearInvalidatedPlaybackSession(
                                departingNamespace = departingNamespace,
                                clearPlaybackSession = playbackController::clearSessionDurably,
                                invalidateNamespace = { namespace ->
                                    musicRepository.invalidateNamespace(namespace, includeEssential = true)
                                },
                                clearArtwork = musicRepository::clearArtwork,
                            )
                        }
                    }

                    SessionState.Loading, is SessionState.Recovering -> Unit
                }
            }
        }
        launchSessionRestore()
    }

    override suspend fun verifyCurrentSession() {
        sessionRepository.verifyCurrentSession()
    }

    override suspend fun retrySessionRestore() {
        restoreJob?.cancelAndJoin()
        launchSessionRestore()
    }

    override suspend fun showLogin() {
        restoreJob?.cancelAndJoin()
        sessionRepository.showLogin()
    }

    override suspend fun switchAccount() {
        switchAuthenticatedAccount(
            clearPlaybackSession = playbackController::clearSessionDurably,
            clearArtwork = {
                artworkBitmapCache.clear()
                musicRepository.clearArtwork()
            },
            clearLocalNamespace = { musicRepository.clearLocalNamespace(includeEssential = false) },
            logout = sessionRepository::logout,
        )
    }

    override suspend fun clearAllEvictableCaches() {
        artworkBitmapCache.clear()
        musicRepository.clearAllEvictableCaches()
        nowPlayingPresenter.refreshCurrentPresentation()
    }

    override suspend fun shutdownForExit() = withContext(NonCancellable) {
        try {
            unregisterNetworkObserver()
        } finally {
            try {
                playbackController.stopForAppExit()
            } finally {
                application.stopService(Intent(application, PlaybackService::class.java))
            }
        }
    }

    override suspend fun reconnectForNetwork() {
        sessionRepository.reconnect()
    }

    override val connectionMode: kotlinx.coroutines.flow.StateFlow<com.fnmusic.tv.core.model.ConnectionMode>
        get() = sessionRepository.connectionMode

    override suspend fun switchConnectionMode(mode: com.fnmusic.tv.core.model.ConnectionMode): Boolean =
        sessionRepository.switchConnectionMode(mode)

    /**
     * 监听默认网络变化。Wi-Fi ↔ 数据切换后网络会短暂中断再恢复，
     * 恢复时重新解析 FNID 端点：优先局域网直连，否则 P2P/中继（探测优先级在
     * ConnectionResolver 内）。重新解析成功后通过 connectionEpoch 触发播放凭证刷新。
     */
    private fun registerNetworkObserver() {
        val manager = application.getSystemService(android.content.Context.CONNECTIVITY_SERVICE)
            as? android.net.ConnectivityManager ?: return
        val callback = object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) {
                applicationScope.launch {
                    // 等网络稳定后再解析，避免拿到切换过程中的中间态。
                    kotlinx.coroutines.delay(NETWORK_SETTLE_DELAY_MS)
                    sessionRepository.reconnect()
                }
            }
        }
        runCatching {
            manager.registerDefaultNetworkCallback(callback)
            networkCallback = callback
        }.onFailure { Log.w(TAG, "registerNetworkObserver failed: ${it.message}") }
    }

    private fun unregisterNetworkObserver() {
        val manager = application.getSystemService(android.content.Context.CONNECTIVITY_SERVICE)
            as? android.net.ConnectivityManager ?: return
        networkCallback?.let { runCatching { manager.unregisterNetworkCallback(it) } }
        networkCallback = null
    }

    private fun launchSessionRestore() {
        restoreJob = applicationScope.launch { sessionRepository.restore() }
    }

    private companion object {
        const val TAG = "AuthCoordinator"
        const val NETWORK_SETTLE_DELAY_MS = 1_500L
    }
}

internal suspend fun switchAuthenticatedAccount(
    clearPlaybackSession: suspend () -> Unit,
    clearArtwork: suspend () -> Unit,
    clearLocalNamespace: suspend () -> Unit,
    logout: suspend () -> Unit,
) {
    runCatching { clearPlaybackSession() }
    clearArtwork()
    clearLocalNamespace()
    logout()
}

internal suspend fun clearInvalidatedPlaybackSession(
    departingNamespace: String?,
    clearPlaybackSession: suspend () -> Unit,
    invalidateNamespace: suspend (String) -> Unit,
    clearArtwork: suspend () -> Unit,
) = withContext(NonCancellable) {
    clearPlaybackSession()
    if (departingNamespace == null) clearArtwork() else invalidateNamespace(departingNamespace)
}
