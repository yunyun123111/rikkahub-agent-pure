package me.rerere.rikkahub.data.qq

/**
 * Transport mode for the QQ Bot integration.
 *
 *  - [ONEBOT_FORWARD_WS]: RikkaHub connects as a WebSocket client to an OneBot v11 server
 *    (NapCat, Lagrange.OneBot, LLOneBot, etc.) at [QqBotConfig.oneBotWsUrl].
 *  - [ONEBOT_REVERSE_WS]: RikkaHub starts an embedded RFC 6455 WebSocket server on
 *    [QqBotConfig.oneBotReversePort] and waits for NapCat/Lagrange to connect inbound.
 *  - [OFFICIAL_BOT]: Tencent Official QQ Bot Open Platform v2 API (`bot.q.qq.com`) using
 *    AppID + AppSecret OAuth2 tokens and the official Gateway WebSocket.
 */
enum class QqProtocolMode {
    ONEBOT_FORWARD_WS,
    ONEBOT_REVERSE_WS,
    OFFICIAL_BOT,
}

/**
 * Gateway intent presets for [QqProtocolMode.OFFICIAL_BOT].
 *
 *  - [GROUP_AND_C2C]: QQ Group @bot (`GROUP_AT_MESSAGE_CREATE`) + QQ C2C DM (`C2C_MESSAGE_CREATE`).
 *  - [GROUP_C2C_AND_GUILD]: Adds public guild `@bot` (`PUBLIC_GUILD_MESSAGES`) and guild DMs (`DIRECT_MESSAGE`).
 *  - [GUILD_ONLY]: Public guild `@bot` and guild DMs only (for bots without Group/C2C scope).
 */
enum class QqOfficialIntentsPreset(val bitmask: Int) {
    GROUP_AND_C2C(1 shl 25),
    GROUP_C2C_AND_GUILD((1 shl 25) or (1 shl 30) or (1 shl 12)),
    GUILD_ONLY((1 shl 30) or (1 shl 12)),
}

/** Persisted QQ Bot configuration. Lives in [QqBotPreferences] (DataStore). */
data class QqBotConfig(
    val enabled: Boolean = false,
    val protocolMode: QqProtocolMode = QqProtocolMode.ONEBOT_FORWARD_WS,
    // OneBot v11 Forward WS
    val oneBotWsUrl: String = "ws://127.0.0.1:3001",
    val oneBotAccessToken: String = "",
    // OneBot v11 Reverse WS
    val oneBotReversePort: Int = 8080,
    val oneBotReversePath: String = "/onebot/v11/ws",
    // OneBot v11 behaviour
    val oneBotGroupRequireAt: Boolean = true,
    // Official QQ Bot Open Platform v2
    val officialAppId: String = "",
    val officialAppSecret: String = "",
    val officialSandbox: Boolean = false,
    val officialIntentsPreset: QqOfficialIntentsPreset = QqOfficialIntentsPreset.GROUP_AND_C2C,
    // Shared routing & security
    /** Allowed sender IDs, openids, chatKeys, or `group:<id>` entries. Empty == nobody unless [allowAll]. */
    val whitelist: Set<String> = emptySet(),
    /** Explicitly bypass the whitelist (off by default for safety). */
    val allowAll: Boolean = false,
    /** Outbound default chatKey (e.g. `ob:p:123456`, `ob:g:987654`, `qq:c2c:...`). */
    val defaultChatKey: String? = null,
    /** Stringified UUID of the assistant handling inbound QQ messages. Null == active assistant. */
    val assistantId: String? = null,
    /** Auto-stream browser & interactive tool screenshots back to QQ. */
    val streamScreenshots: Boolean = true,
    /** Max characters per outbound QQ chunk before splitting. */
    val maxCharsPerMessage: Int = 2000,
) {
    val hasValidEndpoint: Boolean
        get() = when (protocolMode) {
            QqProtocolMode.ONEBOT_FORWARD_WS -> {
                val u = oneBotWsUrl.trim().lowercase()
                u.startsWith("ws://") || u.startsWith("wss://")
            }
            QqProtocolMode.ONEBOT_REVERSE_WS -> oneBotReversePort in 1024..65535
            QqProtocolMode.OFFICIAL_BOT -> officialAppId.isNotBlank() && officialAppSecret.isNotBlank()
        }

    val isUsable: Boolean get() = enabled && hasValidEndpoint
}
