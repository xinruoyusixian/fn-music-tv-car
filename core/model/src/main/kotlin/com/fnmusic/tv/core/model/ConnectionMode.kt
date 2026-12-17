package com.fnmusic.tv.core.model

/**
 * 飞牛连接的三种链路模式（按优先级：局域网 → P2P → 中继）。
 * - [LAN]：内网直连（192.168/10/172.16-31 等私网地址）
 * - [P2P]：公网直连（公网 IPv4/IPv6）
 * - [RELAY]：FN 中继转发
 */
enum class ConnectionMode(val label: String) {
    LAN("局域网"),
    P2P("P2P"),
    RELAY("中继"),
}

/**
 * 依据当前生效的 apiBase 与 relayMode 判定链路模式。
 * 纯字符串处理，便于在 model 层复用，不依赖 Android/网络库。
 */
fun detectConnectionMode(apiBase: String?, relayMode: Boolean): ConnectionMode {
    if (relayMode) return ConnectionMode.RELAY
    val host = runCatching {
        val afterScheme = apiBase?.substringAfter("://", "") ?: return ConnectionMode.LAN
        val authority = afterScheme.substringBefore("/").substringBefore("?")
        val hostPart = authority.substringAfterLast("@")
        // IPv6 用 [ ] 包裹
        if (hostPart.startsWith("[")) hostPart.substringAfter('[').substringBefore(']') else hostPart.substringBefore(":")
    }.getOrNull() ?: return ConnectionMode.LAN
    return if (isPrivateAddress(host)) ConnectionMode.LAN else ConnectionMode.P2P
}

private fun isPrivateAddress(host: String): Boolean {
    if (host.equals("localhost", ignoreCase = true)) return true
    val parts = host.split('.')
    if (parts.size == 4) {
        val a = parts[0].toIntOrNull() ?: return false
        val b = parts[1].toIntOrNull() ?: return false
        if (a == 10) return true
        if (a == 172 && b in 16..31) return true
        if (a == 192 && b == 168) return true
    }
    // IPv6 私网/本地：fc00::/7、fe80::、::1、fdxx
    val lower = host.lowercase()
    if (lower == "::1") return true
    if (lower.startsWith("fc") || lower.startsWith("fd") || lower.startsWith("fe80")) return true
    return false
}
