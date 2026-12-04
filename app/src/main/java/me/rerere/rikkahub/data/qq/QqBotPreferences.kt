package me.rerere.rikkahub.data.qq

import android.content.Context
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.qqDataStore by preferencesDataStore(name = "qq_bot")

private val K_ENABLED = booleanPreferencesKey("enabled")
private val K_PROTOCOL_MODE = stringPreferencesKey("protocol_mode")
private val K_OB_WS_URL = stringPreferencesKey("ob_ws_url")
private val K_OB_TOKEN = stringPreferencesKey("ob_access_token")
private val K_OB_REV_PORT = intPreferencesKey("ob_reverse_port")
private val K_OB_REV_PATH = stringPreferencesKey("ob_reverse_path")
private val K_OB_GROUP_AT = booleanPreferencesKey("ob_group_require_at")
private val K_OFF_APP_ID = stringPreferencesKey("official_app_id")
private val K_OFF_APP_SECRET = stringPreferencesKey("official_app_secret")
private val K_OFF_SANDBOX = booleanPreferencesKey("official_sandbox")
private val K_OFF_INTENTS = stringPreferencesKey("official_intents")
private val K_WHITELIST = stringPreferencesKey("whitelist")
private val K_ALLOW_ALL = booleanPreferencesKey("allow_all")
private val K_DEFAULT_CHAT = stringPreferencesKey("default_chat_key")
private val K_ASSISTANT_ID = stringPreferencesKey("assistant_id")
private val K_STREAM_SCREENSHOTS = booleanPreferencesKey("stream_screenshots")
private val K_MAX_CHARS = intPreferencesKey("max_chars_per_message")

internal fun parseQqWhitelist(raw: String): Set<String> =
    raw.split(',', ';', '\n', ' ')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .toSet()

internal fun readQqBotConfig(p: Preferences): QqBotConfig {
    val defaults = QqBotConfig()
    val mode = p[K_PROTOCOL_MODE]?.let { name ->
        QqProtocolMode.entries.firstOrNull { it.name == name }
    } ?: defaults.protocolMode
    val intents = p[K_OFF_INTENTS]?.let { name ->
        QqOfficialIntentsPreset.entries.firstOrNull { it.name == name }
    } ?: defaults.officialIntentsPreset
    return QqBotConfig(
        enabled = p[K_ENABLED] == true,
        protocolMode = mode,
        oneBotWsUrl = p[K_OB_WS_URL] ?: defaults.oneBotWsUrl,
        oneBotAccessToken = p[K_OB_TOKEN].orEmpty(),
        oneBotReversePort = p[K_OB_REV_PORT] ?: defaults.oneBotReversePort,
        oneBotReversePath = p[K_OB_REV_PATH] ?: defaults.oneBotReversePath,
        oneBotGroupRequireAt = p[K_OB_GROUP_AT] ?: defaults.oneBotGroupRequireAt,
        officialAppId = p[K_OFF_APP_ID].orEmpty(),
        officialAppSecret = p[K_OFF_APP_SECRET].orEmpty(),
        officialSandbox = p[K_OFF_SANDBOX] == true,
        officialIntentsPreset = intents,
        whitelist = parseQqWhitelist(p[K_WHITELIST].orEmpty()),
        allowAll = p[K_ALLOW_ALL] == true,
        defaultChatKey = p[K_DEFAULT_CHAT]?.takeIf { it.isNotBlank() },
        assistantId = p[K_ASSISTANT_ID]?.takeIf { it.isNotBlank() },
        streamScreenshots = p[K_STREAM_SCREENSHOTS] != false,
        maxCharsPerMessage = (p[K_MAX_CHARS] ?: defaults.maxCharsPerMessage).coerceIn(300, 4500),
    )
}

internal fun writeQqBotConfig(p: MutablePreferences, cfg: QqBotConfig) {
    p[K_ENABLED] = cfg.enabled
    p[K_PROTOCOL_MODE] = cfg.protocolMode.name
    p[K_OB_WS_URL] = cfg.oneBotWsUrl
    p[K_OB_TOKEN] = cfg.oneBotAccessToken
    p[K_OB_REV_PORT] = cfg.oneBotReversePort
    p[K_OB_REV_PATH] = cfg.oneBotReversePath
    p[K_OB_GROUP_AT] = cfg.oneBotGroupRequireAt
    p[K_OFF_APP_ID] = cfg.officialAppId
    p[K_OFF_APP_SECRET] = cfg.officialAppSecret
    p[K_OFF_SANDBOX] = cfg.officialSandbox
    p[K_OFF_INTENTS] = cfg.officialIntentsPreset.name
    p[K_WHITELIST] = cfg.whitelist.sorted().joinToString(",")
    p[K_ALLOW_ALL] = cfg.allowAll
    if (!cfg.defaultChatKey.isNullOrBlank()) p[K_DEFAULT_CHAT] = cfg.defaultChatKey
    else p.remove(K_DEFAULT_CHAT)
    if (!cfg.assistantId.isNullOrBlank()) p[K_ASSISTANT_ID] = cfg.assistantId
    else p.remove(K_ASSISTANT_ID)
    p[K_STREAM_SCREENSHOTS] = cfg.streamScreenshots
    p[K_MAX_CHARS] = cfg.maxCharsPerMessage.coerceIn(300, 4500)
}

class QqBotPreferences(context: Context) {
    private val store = context.qqDataStore

    val flow = store.data.map { p -> readQqBotConfig(p) }

    suspend fun current(): QqBotConfig = flow.first()

    suspend fun update(fn: (QqBotConfig) -> QqBotConfig) {
        store.edit { p ->
            val cur = readQqBotConfig(p)
            val next = fn(cur)
            writeQqBotConfig(p, next)
        }
    }
}
