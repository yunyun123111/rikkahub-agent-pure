package me.rerere.rikkahub.data.qq

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonObject
import java.io.File

/**
 * Unified QQ Bot transport facade routing inbound/outbound calls to either [OneBotV11Client]
 * (Forward WS / Reverse WS) or [QqOfficialBotClient] (bot.q.qq.com Open Platform v2).
 */
class QqBotGateway(
    private val oneBotClient: OneBotV11Client,
    private val officialClient: QqOfficialBotClient,
) {
    private val _status = MutableStateFlow(QqRuntimeStatus())
    val status: StateFlow<QqRuntimeStatus> = _status.asStateFlow()

    @Volatile private var activeMode: QqProtocolMode? = null

    fun start(
        cfg: QqBotConfig,
        scope: CoroutineScope,
        onMessage: suspend (QqIncomingMessage) -> Unit,
    ) {
        stop()
        activeMode = cfg.protocolMode
        val updateStatus: (QqRuntimeStatus) -> Unit = { s -> _status.value = s }
        when (cfg.protocolMode) {
            QqProtocolMode.ONEBOT_FORWARD_WS,
            QqProtocolMode.ONEBOT_REVERSE_WS -> oneBotClient.start(cfg, scope, updateStatus, onMessage)
            QqProtocolMode.OFFICIAL_BOT -> officialClient.start(cfg, scope, updateStatus, onMessage)
        }
    }

    fun stop() {
        oneBotClient.stop()
        officialClient.stop()
        activeMode = null
        _status.value = QqRuntimeStatus(
            state = QqConnectionState.STOPPED,
            updatedAtMs = System.currentTimeMillis(),
        )
    }

    suspend fun sendMessage(
        chatKey: String,
        text: String,
        replyToMessageId: String? = null,
        fallbackMode: QqProtocolMode? = activeMode,
    ): JsonObject {
        val target = QqChatTarget.parse(chatKey, fallbackMode)
            ?: error("Invalid QQ chatKey: $chatKey")
        return when (target) {
            is QqChatTarget.OneBotPrivate,
            is QqChatTarget.OneBotGroup -> oneBotClient.sendText(target, text, replyToMessageId)
            is QqChatTarget.OfficialC2C,
            is QqChatTarget.OfficialGroup,
            is QqChatTarget.OfficialGuildChannel,
            is QqChatTarget.OfficialGuildDm -> officialClient.sendText(target, text, replyToMessageId)
        }
    }

    suspend fun sendPhoto(
        chatKey: String,
        file: File,
        caption: String? = null,
        replyToMessageId: String? = null,
        fallbackMode: QqProtocolMode? = activeMode,
    ): JsonObject {
        val target = QqChatTarget.parse(chatKey, fallbackMode)
            ?: error("Invalid QQ chatKey: $chatKey")
        return when (target) {
            is QqChatTarget.OneBotPrivate,
            is QqChatTarget.OneBotGroup -> oneBotClient.sendPhoto(target, file, caption, replyToMessageId)
            is QqChatTarget.OfficialC2C,
            is QqChatTarget.OfficialGroup,
            is QqChatTarget.OfficialGuildChannel,
            is QqChatTarget.OfficialGuildDm -> officialClient.sendPhoto(target, file, caption, replyToMessageId)
        }
    }

    suspend fun sendDocument(
        chatKey: String,
        file: File,
        caption: String? = null,
        fallbackMode: QqProtocolMode? = activeMode,
    ): JsonObject {
        val target = QqChatTarget.parse(chatKey, fallbackMode)
            ?: error("Invalid QQ chatKey: $chatKey")
        return when (target) {
            is QqChatTarget.OneBotPrivate,
            is QqChatTarget.OneBotGroup -> oneBotClient.sendDocument(target, file, file.name)
            is QqChatTarget.OfficialC2C,
            is QqChatTarget.OfficialGroup,
            is QqChatTarget.OfficialGuildChannel,
            is QqChatTarget.OfficialGuildDm -> {
                // Official Bot v2 file upload for arbitrary docs requires a public URL; fall back to a
                // clear summary notice when called for non-image files unless it's an image.
                val ext = file.extension.lowercase()
                if (ext in setOf("png", "jpg", "jpeg", "gif", "webp")) {
                    officialClient.sendPhoto(target, file, caption, null)
                } else {
                    val notice = buildString {
                        if (!caption.isNullOrBlank()) appendLine(caption)
                        append("📄 File ready on device: ${file.name} (${file.length()} bytes)")
                    }
                    officialClient.sendText(target, notice, null)
                }
            }
        }
    }

    suspend fun resolveOneBotFileUrl(fileId: String): String? =
        oneBotClient.resolveFileUrl(fileId)

    suspend fun verifyOfficialCredentials(): JsonObject =
        officialClient.verifyCredentials()
}
