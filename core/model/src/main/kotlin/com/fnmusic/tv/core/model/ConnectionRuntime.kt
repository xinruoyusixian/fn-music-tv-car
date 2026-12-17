package com.fnmusic.tv.core.model

/**
 * 进程内共享的"当前生效连接"快照。
 *
 * FNID 登录后真实地址可能因网络切换而变化（局域网 → P2P → 中继）。
 * 播放服务与主进程同进程，故用一个单例让播放层能读到最新端点与鉴权信息，
 * 在每个媒体请求发出前把固化在 URL 里的旧地址重写为当前地址，并补上鉴权头，
 * 从而让切网后正在播放的歌也能续播。
 */
object ConnectionRuntime {
    @Volatile
    var activeApiBase: String? = null
        private set

    @Volatile
    var activeRelayMode: Boolean = false
        private set

    @Volatile
    var activeToken: String? = null
        private set

    @Volatile
    var activeAccessCode: String? = null
        private set

    fun publish(
        apiBase: String,
        relayMode: Boolean,
        token: String? = null,
        accessCode: String? = null,
    ) {
        activeApiBase = apiBase
        activeRelayMode = relayMode
        if (!token.isNullOrBlank()) activeToken = token
        if (!accessCode.isNullOrBlank()) activeAccessCode = accessCode
    }

    /** 媒体请求鉴权头：与 TrimMusicApi / 播放凭证保持同一套规则。 */
    fun mediaHeaders(): Map<String, String> = buildMap {
        val token = activeToken
        if (!token.isNullOrBlank()) {
            put("Authorization", token)
            if (activeRelayMode) put("Cookie", "music-token=$token; mode=relay")
        }
        val accessCode = activeAccessCode
        if (!accessCode.isNullOrBlank()) {
            put("x-access-code", accessCode)
            put("x-access-source", "app")
        }
    }

    fun clear() {
        activeApiBase = null
        activeRelayMode = false
        activeToken = null
        activeAccessCode = null
    }
}
