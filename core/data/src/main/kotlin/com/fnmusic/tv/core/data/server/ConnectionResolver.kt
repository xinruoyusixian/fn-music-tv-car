package com.fnmusic.tv.core.data.server

import android.util.Base64
import android.util.Log
import com.fnmusic.tv.core.model.AppError
import com.fnmusic.tv.core.model.AppException
import com.fnmusic.tv.core.model.ConnectionMode
import com.fnmusic.tv.core.model.detectConnectionMode
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

data class ConnectionTarget(
    val server: NormalizedServer,
    val relayMode: Boolean,
)

data class ConnectionAccess(
    val encodedAccessCode: String? = null,
    val relayMode: Boolean = false,
) {
    fun headers(token: String? = null): Map<String, String> = buildMap {
        if (token != null) put("Authorization", token)
        val cookies = buildList {
            if (token != null && relayMode) add("music-token=$token")
            if (relayMode) add("mode=relay")
        }
        if (cookies.isNotEmpty()) put("Cookie", cookies.joinToString("; "))
        if (encodedAccessCode != null) {
            put("x-access-code", encodedAccessCode)
            put("x-access-source", "app")
        }
    }

    companion object {
        fun from(accessCode: String, relayMode: Boolean): ConnectionAccess {
            val encoded = accessCode.takeIf(String::isNotBlank)?.let {
                Base64.encodeToString(it.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            }
            return ConnectionAccess(encoded, relayMode)
        }
    }
}

class ConnectionResolver internal constructor(
    private val client: OkHttpClient,
    private val fnLookupUrl: String,
    private val fnConnectSigner: FnConnectSigner,
) {
    constructor(
        client: OkHttpClient,
        fnLookupUrl: String = FN_LOOKUP_URL,
    ) : this(client, fnLookupUrl, FnConnectSigner())

    suspend fun resolve(input: String, useHttps: Boolean): ConnectionTarget {
        val trimmed = input.trim()
        Log.d("FNDEBUG", "resolve: input='$trimmed' useHttps=$useHttps isFnId=${isFnId(trimmed)}")
        if (!isFnId(trimmed)) {
            val normalized = (ServerUrlNormalizer.normalize(trimmed, useHttps) as? ServerUrlResult.Valid)?.server
                ?: throw AppException(AppError.Unknown("invalid_server"))
            Log.d("FNDEBUG", "resolve: direct server=${normalized.apiBase} relay=false")
            return ConnectionTarget(normalized, relayMode = false)
        }
        return resolveFnId(trimmed)
    }

    /**
     * 网络切换后重新解析 FNID：复用与登录时完全相同的候选探测与优先级
     * （局域网 → P2P 公网 → 中继），返回当前网络下第一个可达的地址。
     * 这样无需重新登录即可在 Wi-Fi（内网直连）与数据网络（P2P/中继）之间自动切换。
     */
    suspend fun reResolveFnId(fnId: String): ConnectionTarget {
        Log.d("FNDEBUG", "reResolveFnId: '$fnId'")
        return resolveFnId(fnId)
    }

    suspend fun verifyAccessCode(target: ConnectionTarget, accessCode: String): ConnectionAccess {
        val access = ConnectionAccess.from(accessCode, target.relayMode)
        val request = Request.Builder()
            .url(target.server.origin.resolve(ACCESS_CODE_PATH) ?: error("Invalid access-code path"))
            .apply {
                for ((name, value) in access.headers()) {
                    header(name, value)
                }
            }
            .get()
            .build()
        val response = client.newCall(request).await()
        response.use {
            Log.d("FNDEBUG", "verifyAccessCode: url=${request.url} code=${it.code} relay=${target.relayMode}")
            return when {
                it.isSuccessful -> access
                accessCode.isBlank() && it.code in ACCESS_CODE_REJECTION_CODES ->
                    throw AppException(AppError.AccessCodeRequired)
                it.code in ACCESS_CODE_REJECTION_CODES -> throw AppException(AppError.InvalidAccessCode)
                else -> access
            }
        }
    }

    private suspend fun resolveFnId(fnId: String, requiredMode: ConnectionMode? = null): ConnectionTarget {
        val params = try {
            lookup(fnId)
        } catch (e: Exception) {
            Log.e("FNDEBUG", "resolveFnId: lookup FAILED: ${e.javaClass.simpleName} ${e.message}", e)
            throw e
        }
        Log.d("FNDEBUG", "resolveFnId: lookup OK ipv4=${params.internalIpv4} pub=${params.publicIpv4} fn=${params.relayAddresses} ports=${params.httpPort}/${params.httpsPort}")
        val allCandidates = buildCandidates(fnId, params)
        val candidates = if (requiredMode == null) allCandidates else allCandidates.filter { it.mode == requiredMode }
        if (candidates.isEmpty()) throw AppException(AppError.FnIdUnavailable)
        Log.d("FNDEBUG", "resolveFnId: candidates=${candidates.map { it.url.toString() + "[${it.mode.label}]" }}")
        val probeClient = client.newBuilder()
            .connectTimeout(1, TimeUnit.SECONDS)
            .readTimeout(1, TimeUnit.SECONDS)
            .writeTimeout(1, TimeUnit.SECONDS)
            .build()
        // [FNDEBUG FIX] 探测涉及socket读, 必须在IO线程, 否则Android9+ StrictMode抛NetworkOnMainThreadException
        val results = withContext(Dispatchers.IO) {
            candidates.map { candidate -> async { candidate to isReachable(probeClient, candidate) } }.awaitAll()
        }
        Log.d("FNDEBUG", "resolveFnId: probe results=${results.map { (it.first.url.toString()) + "=" + it.second }}")
        val selected = results.firstOrNull { it.second }?.first
            ?: throw AppException(AppError.FnIdUnavailable)
        Log.d("FNDEBUG", "resolveFnId: SELECTED=${selected.url} relay=${selected.relayMode} mode=${selected.mode}")
        val normalized = (ServerUrlNormalizer.normalize(selected.url.toString(), selected.url.isHttps) as ServerUrlResult.Valid).server
        return ConnectionTarget(normalized, selected.relayMode)
    }

    private suspend fun lookup(fnId: String): FnConnectionParams {
        val body = "{\"fnId\":${Json.encodeToString(fnId)}}"
        val request = Request.Builder()
            .url(fnLookupUrl)
            .header(
                "authx",
                fnConnectSigner.authx(FN_LOOKUP_PATH, body)
                    ?: throw AppException(AppError.FnIdUnavailable),
            )
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val response = client.newCall(request).await()
        response.use {
            if (!it.isSuccessful) throw AppException(AppError.FnIdUnavailable)
            val root = runCatching { Json.parseToJsonElement(it.body.string()).jsonObject }.getOrNull()
                ?: throw AppException(AppError.FnIdUnavailable)
            if (root.int("code") != 0) throw AppException(AppError.FnIdUnavailable)
            val data = root["data"] as? JsonObject ?: throw AppException(AppError.FnIdUnavailable)
            val ports = data["port"] as? JsonObject
            return FnConnectionParams(
                internalIpv4 = data.strings("ipv4"),
                publicIpv4 = data.strings("publicIpv4"),
                publicIpv6 = data.strings("publicIpv6"),
                relayAddresses = data.strings("fn"),
                httpPort = ports?.int("httpPort") ?: DEFAULT_HTTP_PORT,
                httpsPort = ports?.int("httpsPort") ?: DEFAULT_HTTPS_PORT,
            )
        }
    }

    private suspend fun isReachable(probeClient: OkHttpClient, candidate: ProbeCandidate): Boolean {
        val request = Request.Builder().url(candidate.url)
            .apply { if (candidate.relayMode) header("Cookie", "mode=relay") }
            .get()
            .build()
        return try {
            probeClient.newCall(request).await().use { resp ->
                Log.d("FNDEBUG", "probe ${candidate.url} -> HTTP ${resp.code}")
                // [FNDEBUG FIX] 取消响应体, 避免关闭chunked流时在主线程读socket
                resp.body.close()
                true
            }
        } catch (e: IOException) {
            Log.d("FNDEBUG", "probe ${candidate.url} -> EX ${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    internal fun buildCandidates(fnId: String, params: FnConnectionParams): List<ProbeCandidate> = buildList {
        fun addIp(host: String, ipv6: Boolean = false) {
            val serialized = if (ipv6) "[$host]" else host
            addCandidate("http://$serialized:${params.httpPort}", relayMode = false)
            addCandidate("https://$serialized:${params.httpsPort}", relayMode = false)
        }
        params.internalIpv4.forEach { addIp(it) }
        params.publicIpv6.forEach { addIp(it, ipv6 = true) }
        params.publicIpv4.forEach { addIp(it) }
        val relays = params.relayAddresses.ifEmpty { listOf("$fnId.5ddd.com") }
        relays.forEach { relay ->
            val host = relay.substringBeforeLast(':').takeIf { relay.substringAfterLast(':').toIntOrNull() != null } ?: relay
            addCandidate("https://$host", relayMode = true)
        }
    }

    private fun MutableList<ProbeCandidate>.addCandidate(value: String, relayMode: Boolean) {
        val url = value.toHttpUrlOrNull() ?: return
        val mode = detectConnectionMode(value, relayMode)
        add(ProbeCandidate(url, relayMode, mode))
    }

    /**
     * 手动切换链路模式：探测候选后只返回指定模式下第一个可达的地址。
     * 优先级仍与自动探测一致，但仅接受 [mode] 类型的端点。
     */
    suspend fun reResolveFnIdAs(fnId: String, mode: ConnectionMode): ConnectionTarget {
        Log.d("FNDEBUG", "reResolveFnIdAs: '$fnId' mode=$mode")
        return resolveFnId(fnId, requiredMode = mode)
    }

    companion object {
        fun isFnId(value: String): Boolean = FN_ID.matches(value.trim())

        private val FN_ID = Regex("^[A-Za-z0-9][A-Za-z0-9_-]{5,}$")
        private const val ACCESS_CODE_PATH = "access_code_verify"
        private val ACCESS_CODE_REJECTION_CODES = setOf(401, 403, 429)
        private const val FN_LOOKUP_PATH = "/api/v1/fn/con"
        private const val FN_LOOKUP_URL = "https://5ddd.com$FN_LOOKUP_PATH"
        private const val DEFAULT_HTTP_PORT = 5666
        private const val DEFAULT_HTTPS_PORT = 5667
        private val JSON_MEDIA_TYPE = "application/json".toMediaType()
    }
}

internal data class FnConnectionParams(
    val internalIpv4: List<String>,
    val publicIpv4: List<String>,
    val publicIpv6: List<String>,
    val relayAddresses: List<String>,
    val httpPort: Int,
    val httpsPort: Int,
)

internal data class ProbeCandidate(val url: HttpUrl, val relayMode: Boolean, val mode: ConnectionMode = ConnectionMode.LAN)

private fun JsonObject.int(name: String): Int? = this[name]?.jsonPrimitive?.intOrNull

private fun JsonObject.strings(name: String): List<String> =
    (this[name] as? JsonArray)?.mapNotNull { runCatching { it.jsonPrimitive.content }.getOrNull() }.orEmpty()

private suspend fun Call.await(): Response = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (continuation.isActive) continuation.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            if (continuation.isActive) continuation.resume(response) else response.close()
        }
    })
}
