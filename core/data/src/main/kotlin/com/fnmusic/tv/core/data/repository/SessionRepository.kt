package com.fnmusic.tv.core.data.repository

import android.content.Context
import android.util.Log
import com.fnmusic.tv.core.data.api.PasswordHash
import com.fnmusic.tv.core.data.api.TrimMusicApi
import com.fnmusic.tv.core.data.api.isRetryableRequestFailure
import com.fnmusic.tv.core.data.security.SecureSessionPayload
import com.fnmusic.tv.core.data.security.SecureSessionRead
import com.fnmusic.tv.core.data.security.SecureTokenStore
import com.fnmusic.tv.core.data.security.StoredLoginProfile
import com.fnmusic.tv.core.data.security.TokenStore
import com.fnmusic.tv.core.data.server.ConnectionAccess
import com.fnmusic.tv.core.data.server.ConnectionResolver
import com.fnmusic.tv.core.data.server.ConnectionTarget
import com.fnmusic.tv.core.data.server.NormalizedServer
import com.fnmusic.tv.core.data.server.ServerUrlNormalizer
import com.fnmusic.tv.core.data.server.ServerUrlResult
import com.fnmusic.tv.core.model.AppError
import com.fnmusic.tv.core.model.ConnectionMode
import com.fnmusic.tv.core.model.ConnectionRuntime
import com.fnmusic.tv.core.model.detectConnectionMode
import com.fnmusic.tv.core.model.AppException
import com.fnmusic.tv.core.model.PlaybackCredentials
import com.fnmusic.tv.core.model.Playlist
import com.fnmusic.tv.core.model.ServerIdentity
import com.fnmusic.tv.core.model.User
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

data class LoginHistoryEntry(
    val id: String,
    val server: String,
    val username: String,
    val useHttps: Boolean,
)

data class LoginDraft(
    val profileId: String,
    val server: String,
    val username: String,
    val useHttps: Boolean,
    val accessCode: String,
    val hasSavedPassword: Boolean = true,
)

sealed interface SessionState {
    data object Loading : SessionState
    data class Recovering(
        val server: String,
        val username: String?,
        val attempt: Int,
        val error: AppError,
    ) : SessionState
    data class SignedOut(
        val savedServer: String = "",
        val recentServers: List<String> = emptyList(),
        val loginHistory: List<LoginHistoryEntry> = emptyList(),
        val selectedProfileId: String? = null,
        val error: AppError? = null,
    ) : SessionState
    data class SignedIn(val server: ServerIdentity, val user: User) : SessionState
}

class SessionRepository internal constructor(
    context: Context,
    private val tokenStore: TokenStore,
    private val clientFactory: () -> OkHttpClient,
    private val clock: () -> Long = System::currentTimeMillis,
    private val retryDelaysMillis: LongArray = DEFAULT_RETRY_DELAYS,
) {
    constructor(context: Context) : this(context, SecureTokenStore(context), TrimMusicApi::client)

    private val preferences = context.getSharedPreferences("session", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow<SessionState>(SessionState.Loading)
    val state: StateFlow<SessionState> = _state.asStateFlow()
    private var memoryToken: String? = null
    private var memoryAccessCode: String? = null
    private var memoryProfileId: String? = null
    private var rememberedCredentialsLoaded = false
    private var secureSessionUnreadable = false
    @Volatile private var securePayload = SecureSessionPayload()
    private var connectionAccess = ConnectionAccess()
    private var api: TrimMusicApi? = null
    private val authVerification = Mutex()
    private val credentialsMutex = Mutex()
    private val reconnectMutex = Mutex()
    // 失败兜底重连用的内部作用域与限流。
    private val reconnectScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val applicationScopeForReconnect get() = reconnectScope
    private var lastFailureReconnectAt = 0L
    // 连接端点（地址/relay 模式）变化计数。Coordinator 据此重新下发播放凭证，
    // 让正在播放的歌在新地址上继续，不中断。
    private val _connectionEpoch = MutableStateFlow(0)
    val connectionEpoch: StateFlow<Int> = _connectionEpoch.asStateFlow()
    // 当前链路模式（局域网/P2P/中继），供车机播放页右上角展示与手动切换。
    private val _connectionMode = MutableStateFlow(ConnectionMode.LAN)
    val connectionMode: StateFlow<ConnectionMode> = _connectionMode.asStateFlow()
    // 手动指定模式的请求（0=自动）。切换后供自动重连参考，避免被自动探测覆盖回原模式。
    @Volatile private var preferredMode: Int = 0

    val savedServer: String get() = preferences.getString(SERVER, "").orEmpty()
    val recentServers: List<String>
        get() = (0 until MAX_LOGIN_HISTORY).mapNotNull { index ->
            preferences.getString("$RECENT_SERVER_PREFIX$index", null)
        }
    val deviceId: String by lazy {
        preferences.getString(DEVICE, null) ?: UUID.randomUUID().toString().also {
            preferences.edit().putString(DEVICE, it).apply()
        }
    }

    suspend fun restore() {
        loadRememberedCredentials()
        val profile = activeProfile()
        val targetServer = profile?.server ?: savedServer
        if (targetServer.isBlank() || (memoryToken == null && profile == null)) {
            _state.value = signedOut(
                error = AppError.Unknown("secure_session_unreadable").takeIf { secureSessionUnreadable },
            )
            return
        }

        var attempt = 1
        while (true) {
            try {
                restoreAttempt(targetServer, profile)
                return
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Exception) {
                api = null
                val error = (cause as? AppException)?.error ?: AppError.Unknown()
                if (!cause.isRetryableRestoreFailure()) {
                    if (error == AppError.Unauthenticated || error == AppError.AccountDisabled) {
                        clearCurrentToken()
                    }
                    _state.value = signedOut(error, profile?.id)
                    return
                }
                _state.value = SessionState.Recovering(
                    server = ServerUrlNormalizer.editableInput(targetServer, false).address,
                    username = profile?.username,
                    attempt = attempt,
                    error = error,
                )
                delay(retryDelaysMillis[(attempt - 1).coerceAtMost(retryDelaysMillis.lastIndex)])
                attempt += 1
            }
        }
    }

    suspend fun login(
        serverInput: String,
        useHttps: Boolean,
        username: String,
        password: CharArray,
        remember: Boolean,
        accessCode: CharArray = charArrayOf(),
    ) {
        Log.d("FNDEBUG", "SessionRepository.login: server='$serverInput' https=$useHttps user='$username' remember=$remember pwLen=${password.size}")
        try {
            loadRememberedCredentials()
            val passwordHash = PasswordHash.fromPlaintext(password)
            loginWithCredential(
                serverInput = serverInput,
                useHttps = useHttps,
                username = username,
                passwordHash = passwordHash,
                remember = remember,
                accessCode = accessCode.concatToString(),
            )
        } finally {
            password.fill('\u0000')
            accessCode.fill('\u0000')
        }
    }

    suspend fun loginWithHistory(
        profileId: String,
        accessCode: CharArray? = null,
        remember: Boolean = true,
    ) {
        try {
            loadRememberedCredentials()
            val profile = securePayload.profiles.firstOrNull { it.id == profileId }
                ?: throw AppException(AppError.Unauthenticated)
            val passwordHash = PasswordHash.parse(profile.passwordSha256)
                ?: throw AppException(AppError.Unknown("invalid_saved_password"))
            // FNID 历史登录也重新探测当前网络下的地址，不用固化的 relayMode 跳过解析。
            val resource = profile.resource.takeIf { it.isNotBlank() } ?: profile.server
            val isFn = ConnectionResolver.isFnId(resource)
            loginWithCredential(
                serverInput = if (isFn) resource else profile.server,
                useHttps = false,
                username = profile.username,
                passwordHash = passwordHash,
                remember = remember,
                accessCode = accessCode?.concatToString() ?: profile.accessCode.orEmpty(),
                restoredRelayMode = if (isFn) null else profile.relayMode,
                existingProfileId = profile.id,
            )
        } catch (cause: CancellationException) {
            throw cause
        } catch (cause: Exception) {
            val error = (cause as? AppException)?.error ?: AppError.Unknown()
            _state.value = signedOut(error, profileId)
            throw cause
        } finally {
            accessCode?.fill('\u0000')
        }
    }

    fun loginDraft(profileId: String): LoginDraft? {
        val profile = securePayload.profiles.firstOrNull { it.id == profileId } ?: return null
        val editable = ServerUrlNormalizer.editableInput(profile.server, false)
        return LoginDraft(
            profileId = profile.id,
            server = editable.address,
            username = profile.username,
            useHttps = editable.useHttps,
            accessCode = profile.accessCode.orEmpty(),
            hasSavedPassword = PasswordHash.parse(profile.passwordSha256) != null,
        )
    }

    suspend fun deleteLoginHistory(profileId: String) {
        val signedIn = _state.value is SessionState.SignedIn
        updateSecurePayload { payload ->
            val profiles = payload.profiles.filterNot { it.id == profileId }
            payload.copy(
                activeProfileId = payload.activeProfileId.takeUnless { it == profileId },
                profiles = profiles,
            )
        }
        if (memoryProfileId == profileId && !signedIn) {
            memoryProfileId = null
            memoryToken = null
            memoryAccessCode = null
        }
        if (!signedIn) _state.value = signedOut(selectedProfileId = securePayload.activeProfileId)
    }

    suspend fun clearLoginHistory() {
        val signedIn = _state.value is SessionState.SignedIn
        updateSecurePayload { SecureSessionPayload() }
        preferences.edit().apply {
            remove(SERVER)
            remove(RELAY_MODE)
            repeat(MAX_LOGIN_HISTORY) { remove("$RECENT_SERVER_PREFIX$it") }
        }.apply()
        if (!signedIn) {
            memoryProfileId = null
            memoryToken = null
            memoryAccessCode = null
        }
        if (!signedIn) _state.value = signedOut()
    }

    fun showLogin() {
        api = null
        ConnectionRuntime.clear()
        _state.value = signedOut(selectedProfileId = memoryProfileId)
    }

    suspend fun logout() {
        try {
            api?.logout()
        } finally {
            clearCurrentToken()
            api = null
            ConnectionRuntime.clear()
            _state.value = signedOut(selectedProfileId = memoryProfileId)
        }
    }

    suspend fun playlists(): List<Playlist> = authenticated { it.playlists().map { dto -> dto.toDomain() } }

    fun playbackCredentials(): PlaybackCredentials {
        val currentApi = api ?: throw AppException(AppError.Unauthenticated)
        val current = _state.value as? SessionState.SignedIn ?: throw AppException(AppError.Unauthenticated)
        return PlaybackCredentials(
            currentApi.apiBase(),
            memoryToken ?: throw AppException(AppError.Unauthenticated),
            "${current.server.guid.value}:${current.user.guid.value}",
            connectionAccess.encodedAccessCode,
            connectionAccess.relayMode,
        )
    }

    internal fun requireApi(): TrimMusicApi = api ?: throw AppException(AppError.Unauthenticated)

    fun cacheNamespace(): String {
        val current = _state.value as? SessionState.SignedIn ?: throw AppException(AppError.Unauthenticated)
        return "${current.server.guid.value}:${current.user.guid.value}"
    }

    internal suspend fun <T> authenticated(block: suspend (TrimMusicApi) -> T): T {
        val current = requireApi()
        return try {
            block(current)
        } catch (cause: AppException) {
            when (cause.error) {
                AppError.AccountDisabled -> invalidateSession(AppError.AccountDisabled)
                AppError.Unauthenticated -> verifyCurrentSession(current)
                AppError.NetworkUnavailable -> maybeReconnectAfterFailure()
                else -> Unit
            }
            throw cause
        }
    }

    /**
     * API 请求因网络不可达失败后，尝试重新解析端点作为兜底（网络回调未覆盖的场景，
     * 例如仍连着 Wi-Fi 但 NAS 换到了外网）。带时间限流，避免请求风暴。
     */
    private fun maybeReconnectAfterFailure() {
        val now = clock()
        if (now - lastFailureReconnectAt < FAILURE_RECONNECT_COOLDOWN_MS) return
        lastFailureReconnectAt = now
        applicationScopeForReconnect?.launch { reconnect() }
    }

    suspend fun verifyCurrentSession(): Boolean {
        val current = api ?: return false
        return verifyCurrentSession(current)
    }

    private suspend fun verifyCurrentSession(candidate: TrimMusicApi): Boolean = authVerification.withLock {
        if (api !== candidate) return@withLock api != null
        try {
            candidate.me()
            true
        } catch (cause: AppException) {
            if (cause.error == AppError.Unauthenticated || cause.error == AppError.AccountDisabled) {
                invalidateSession(cause.error)
                false
            } else {
                true
            }
        }
    }

    /**
     * 网络切换（Wi-Fi ↔ 数据）后重新解析连接端点。
     *
     * FNID 登录时真实地址随网络而变：局域网用内网直连、外网用 P2P 或中继。
     * 用保存的 FNID 原文重新探测（优先级：局域网 → P2P → 中继），若当前地址
     * 或 relay 模式变化就原地更新 API 并通知 Coordinator 重新下发播放凭证，
     * 使正在播放的歌曲切到新地址继续播放，无需用户重新登录。
     *
     * @return true 表示端点确实发生了变化。
     */
    suspend fun reconnect(): Boolean {
        val currentApi = api ?: return false
        val profile = activeProfile() ?: return false
        val resource = profile.resource.takeIf { it.isNotBlank() } ?: profile.server
        if (!ConnectionResolver.isFnId(resource)) {
            // 直连地址是固定的，不随网络切换，无需重解析。
            return false
        }
        return reconnectMutex.withLock {
            // 拿到锁后再核对一次，避免并发重连重复请求。
            if (api !== currentApi) return@withLock false
            try {
                val client = clientFactory()
                val resolver = ConnectionResolver(client)
                // 若用户手动指定过链路模式，自动重连保持该模式，避免刚切到中继又被自动探测覆盖回 P2P。
                val target = if (preferredMode > 0) {
                    ConnectionMode.entries.getOrNull(preferredMode - 1)
                        ?.let { resolver.reResolveFnIdAs(resource, it) }
                        ?: resolver.reResolveFnId(resource)
                } else {
                    resolver.reResolveFnId(resource)
                }
                val newBase = target.server.apiBase.toString()
                val changed = newBase != currentApi.apiBase() || target.relayMode != connectionAccess.relayMode
                if (!changed) {
                    Log.d("FNDEBUG", "reconnect: endpoint unchanged ($newBase relay=${target.relayMode})")
                    return@withLock false
                }
                // access code 不变，只需同步 relay 模式对应的请求头。
                val newAccess = connectionAccess.copy(relayMode = target.relayMode)
                currentApi.updateConnection(target.server, newAccess)
                connectionAccess = newAccess
                ConnectionRuntime.publish(newBase, target.relayMode, memoryToken, connectionAccess.encodedAccessCode)
                publishConnectionMode(newBase, target.relayMode)
                _connectionEpoch.value += 1
                Log.d("FNDEBUG", "reconnect: switched -> $newBase relay=${target.relayMode}")
                true
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Exception) {
                Log.w("FNDEBUG", "reconnect failed: ${cause.javaClass.simpleName} ${cause.message}")
                false
            }
        }
    }

    /**
     * 手动切换链路模式（局域网 / P2P / 中继）。
     * 用保存的 FNID 重新探测，但只接受目标模式的候选；成功后原地更新 API、鉴权与播放地址，
     * 并通过 connectionEpoch 通知 Coordinator 重新下发播放凭证。
     * @return 切换是否成功。
     */
    suspend fun switchConnectionMode(mode: ConnectionMode): Boolean {
        val currentApi = api ?: return false
        val profile = activeProfile() ?: return false
        val resource = profile.resource.takeIf { it.isNotBlank() } ?: profile.server
        if (!ConnectionResolver.isFnId(resource)) return false
        return reconnectMutex.withLock {
            try {
                val resolver = ConnectionResolver(clientFactory())
                val target = resolver.reResolveFnIdAs(resource, mode)
                val newBase = target.server.apiBase.toString()
                val newAccess = connectionAccess.copy(relayMode = target.relayMode)
                currentApi.updateConnection(target.server, newAccess)
                connectionAccess = newAccess
                ConnectionRuntime.publish(newBase, target.relayMode, memoryToken, newAccess.encodedAccessCode)
                publishConnectionMode(newBase, target.relayMode)
                preferredMode = mode.ordinal + 1
                _connectionEpoch.value += 1
                Log.d("FNDEBUG", "switchConnectionMode -> $mode $newBase relay=${target.relayMode}")
                true
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Exception) {
                Log.w("FNDEBUG", "switchConnectionMode failed: ${cause.javaClass.simpleName} ${cause.message}")
                false
            }
        }
    }

    private suspend fun restoreAttempt(targetServer: String, profile: StoredLoginProfile?) {
        val accessCode = profile?.accessCode.orEmpty().ifBlank { memoryAccessCode.orEmpty() }
        // FNID 用户冷启动也重新探测当前网络下的地址（局域网→P2P→中继），
        // 不沿用上次固化的具体 IP，否则换网络后恢复会连不上。
        val resource = profile?.resource?.takeIf { it.isNotBlank() } ?: targetServer
        if (ConnectionResolver.isFnId(resource)) {
            val connected = connect(resource, useHttps = false, accessCode)
            finishRestore(connected, profile, tokenPresent = memoryToken != null)
            return
        }
        val connected = connect(targetServer, useHttps = false, accessCode, profile?.relayMode ?: savedRelayMode)
        finishRestore(connected, profile, tokenPresent = memoryToken != null)
    }

    /** 恢复会话：优先用已保存 token 校验，失败则回退到保存的账号密码重新登录。 */
    private suspend fun finishRestore(connected: ConnectedServer, profile: StoredLoginProfile?, tokenPresent: Boolean) {
        if (tokenPresent) {
            try {
                val user = connected.api.me().toDomain()
                completeSignIn(connected, user)
                return
            } catch (cause: AppException) {
                if (cause.error != AppError.Unauthenticated || profile == null) throw cause
                clearCurrentToken()
            }
        }

        val savedProfile = profile ?: throw AppException(AppError.Unauthenticated)
        val passwordHash = PasswordHash.parse(savedProfile.passwordSha256)
            ?: throw AppException(AppError.Unknown("invalid_saved_password"))
        val result = connected.api.login(savedProfile.username, passwordHash, deviceId)
        memoryToken = result.userToken
        memoryAccessCode = savedProfile.accessCode
        memoryProfileId = savedProfile.id
        persistProfile(savedProfile.copy(userToken = result.userToken, lastUsedAt = clock()), makeActive = true)
        completeSignIn(connected, result.user.toDomain())
    }

    private suspend fun loginWithCredential(
        serverInput: String,
        useHttps: Boolean,
        username: String,
        passwordHash: PasswordHash,
        remember: Boolean,
        accessCode: String,
        restoredRelayMode: Boolean? = null,
        existingProfileId: String? = null,
    ) {
        val connected = connect(serverInput, useHttps, accessCode, restoredRelayMode)
        val result = connected.api.login(username, passwordHash, deviceId)
        memoryToken = result.userToken
        memoryAccessCode = accessCode.takeIf(String::isNotBlank)
        rememberedCredentialsLoaded = true
        val canonicalServer = connected.normalized.persistentApiBase()
        val matching = securePayload.profiles.firstOrNull {
            it.server == canonicalServer && it.username == username
        }
        if (remember) {
            val profile = StoredLoginProfile(
                id = existingProfileId ?: matching?.id ?: UUID.randomUUID().toString(),
                server = canonicalServer,
                relayMode = connected.access.relayMode,
                username = username,
                passwordSha256 = passwordHash.encoded,
                accessCode = accessCode.takeIf(String::isNotBlank),
                userToken = result.userToken,
                lastUsedAt = clock(),
                // 保存原始输入（FNID 或直连地址），供切网后重新解析使用。
                resource = serverInput.trim(),
            )
            memoryProfileId = profile.id
            persistProfile(profile, makeActive = true)
            clearLegacyCredentials()
        } else {
            memoryProfileId = null
            removeMatchingProfile(canonicalServer, username)
            clearLegacyCredentials()
        }
        recordServer(canonicalServer, connected.access.relayMode)
        completeSignIn(connected, result.user.toDomain())
    }

    private fun completeSignIn(connected: ConnectedServer, user: User) {
        api = connected.api
        connectionAccess = connected.access
        ConnectionRuntime.publish(
            connected.normalized.apiBase.toString(),
            connected.access.relayMode,
            memoryToken,
            connected.access.encodedAccessCode,
        )
        _connectionMode.value = detectConnectionMode(connected.normalized.apiBase.toString(), connected.access.relayMode)
        _connectionEpoch.value += 1
        _state.value = SessionState.SignedIn(connected.server, user)
    }

    private fun publishConnectionMode(apiBase: String, relayMode: Boolean) {
        _connectionMode.value = detectConnectionMode(apiBase, relayMode)
    }

    private suspend fun invalidateSession(error: AppError) {
        clearCurrentToken()
        api = null
        ConnectionRuntime.clear()
        _state.value = signedOut(error, memoryProfileId)
    }

    private suspend fun connect(
        input: String,
        useHttps: Boolean,
        accessCode: String,
        restoredRelayMode: Boolean? = null,
    ): ConnectedServer {
        try {
            val client = clientFactory()
            val resolver = ConnectionResolver(client)
            val target = if (restoredRelayMode == null) {
                resolver.resolve(input, useHttps)
            } else {
                val normalized = (ServerUrlNormalizer.normalize(input, useHttps) as? ServerUrlResult.Valid)?.server
                    ?: throw AppException(AppError.Unknown("invalid_server"))
                ConnectionTarget(normalized, restoredRelayMode)
            }
            Log.d("FNDEBUG", "connect: target.apiBase=${target.server.apiBase} relay=${target.relayMode}")
            val access = resolver.verifyAccessCode(target, accessCode)
            val candidate = TrimMusicApi(target.server, client, { memoryToken }, access)
            val sysCfg = candidate.systemConfig()
            Log.d("FNDEBUG", "connect: systemConfig OK serverName=${sysCfg.serverName}")
            return ConnectedServer(target.server, sysCfg.toDomain(), candidate, access)
        } catch (cause: IOException) {
            Log.e("FNDEBUG", "connect: IOException ${cause.message}", cause)
            throw AppException(AppError.NetworkUnavailable, cause)
        } catch (cause: Exception) {
            Log.e("FNDEBUG", "connect: Exception ${cause.javaClass.simpleName} ${cause.message}", cause)
            throw cause
        }
    }

    private suspend fun clearCurrentToken() {
        memoryToken = null
        connectionAccess = ConnectionAccess()
        val profileId = memoryProfileId
        if (profileId != null && securePayload.profiles.any { it.id == profileId }) {
            updateSecurePayload { payload ->
                payload.copy(profiles = payload.profiles.map { profile ->
                    if (profile.id == profileId) profile.copy(userToken = null) else profile
                })
            }
        } else {
            clearLegacyCredentials()
        }
    }

    private suspend fun persistProfile(profile: StoredLoginProfile, makeActive: Boolean) {
        updateSecurePayload { payload ->
            val profiles = (listOf(profile) + payload.profiles.filterNot { it.id == profile.id })
                .sortedByDescending(StoredLoginProfile::lastUsedAt)
                .take(MAX_LOGIN_HISTORY)
            payload.copy(
                activeProfileId = if (makeActive) profile.id else payload.activeProfileId,
                profiles = profiles,
            )
        }
    }

    private suspend fun removeMatchingProfile(server: String, username: String) {
        updateSecurePayload { payload ->
            val removedIds = payload.profiles.filter { it.server == server && it.username == username }.map { it.id }.toSet()
            payload.copy(
                activeProfileId = payload.activeProfileId.takeUnless(removedIds::contains),
                profiles = payload.profiles.filterNot { it.id in removedIds },
            )
        }
    }

    private suspend fun updateSecurePayload(
        transform: (SecureSessionPayload) -> SecureSessionPayload,
    ): SecureSessionPayload = credentialsMutex.withLock {
        val updated = transform(securePayload)
        withContext(Dispatchers.IO) {
            if (updated.profiles.isEmpty()) tokenStore.clearSession() else tokenStore.writeSession(updated)
        }
        securePayload = updated
        updated
    }

    private suspend fun clearLegacyCredentials() = withContext(Dispatchers.IO) {
        tokenStore.clear()
        tokenStore.clearAccessCode()
    }

    private fun recordServer(server: String, relayMode: Boolean) {
        val updated = (listOf(server) + recentServers).distinct().take(MAX_LOGIN_HISTORY)
        preferences.edit().apply {
            putString(SERVER, server)
            putBoolean(RELAY_MODE, relayMode)
            repeat(MAX_LOGIN_HISTORY) { remove("$RECENT_SERVER_PREFIX$it") }
            updated.forEachIndexed { index, value -> putString("$RECENT_SERVER_PREFIX$index", value) }
        }.apply()
    }

    private fun signedOut(
        error: AppError? = null,
        selectedProfileId: String? = securePayload.activeProfileId,
    ) = SessionState.SignedOut(
        savedServer = selectedProfileId?.let(::loginDraft)?.server ?: savedServer,
        recentServers = recentServers,
        loginHistory = securePayload.profiles.map { profile ->
            val editable = ServerUrlNormalizer.editableInput(profile.server, false)
            LoginHistoryEntry(profile.id, editable.address, profile.username, editable.useHttps)
        },
        selectedProfileId = selectedProfileId,
        error = error,
    )

    private suspend fun loadRememberedCredentials() = credentialsMutex.withLock {
        if (rememberedCredentialsLoaded) return@withLock
        val (session, legacyToken, legacyAccessCode) = withContext(Dispatchers.IO) {
            Triple(tokenStore.readSession(), tokenStore.read(), tokenStore.readAccessCode())
        }
        when (session) {
            SecureSessionRead.Missing -> Unit
            is SecureSessionRead.Ready -> securePayload = session.payload
            SecureSessionRead.Unreadable -> secureSessionUnreadable = true
        }
        val active = activeProfile()
        memoryProfileId = active?.id
        memoryToken = active?.userToken ?: legacyToken
        memoryAccessCode = active?.accessCode ?: legacyAccessCode
        rememberedCredentialsLoaded = true
    }

    private fun activeProfile(): StoredLoginProfile? = securePayload.activeProfileId?.let { activeId ->
        securePayload.profiles.firstOrNull { it.id == activeId }
    }

    private fun Throwable.isRetryableRestoreFailure(): Boolean {
        val exception = this as? AppException ?: return false
        if (exception.error != AppError.NetworkUnavailable) return false
        return exception.isRetryableRequestFailure || exception.cause is IOException
    }

    private data class ConnectedServer(
        val normalized: NormalizedServer,
        val server: ServerIdentity,
        val api: TrimMusicApi,
        val access: ConnectionAccess,
    )

    private companion object {
        const val SERVER = "server"
        const val DEVICE = "device_id"
        const val RELAY_MODE = "relay_mode"
        const val RECENT_SERVER_PREFIX = "recent_server_"
        const val MAX_LOGIN_HISTORY = 5
        const val FAILURE_RECONNECT_COOLDOWN_MS = 20_000L
        val DEFAULT_RETRY_DELAYS = longArrayOf(1_000, 2_000, 4_000, 8_000, 15_000, 30_000)
    }

    private val savedRelayMode: Boolean get() = preferences.getBoolean(RELAY_MODE, false)
}
