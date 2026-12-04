package me.rerere.rikkahub.data.qq

/**
 * Parsed destination address for an outbound or inbound QQ chat.
 *
 * Canonical string keys:
 *  - `ob:p:<userId>` -> OneBot v11 private chat
 *  - `ob:g:<groupId>` -> OneBot v11 group chat
 *  - `qq:c2c:<userOpenId>` -> Official QQ Bot C2C private chat
 *  - `qq:group:<groupOpenId>` -> Official QQ Bot group chat
 *  - `qq:ch:<channelId>` -> Official QQ Bot guild text channel
 *  - `qq:dms:<guildId>` -> Official QQ Bot guild direct message
 */
sealed class QqChatTarget {
    abstract val chatKey: String
    abstract val isGroup: Boolean

    data class OneBotPrivate(val userId: Long) : QqChatTarget() {
        override val chatKey: String = "ob:p:$userId"
        override val isGroup: Boolean = false
    }

    data class OneBotGroup(val groupId: Long) : QqChatTarget() {
        override val chatKey: String = "ob:g:$groupId"
        override val isGroup: Boolean = true
    }

    data class OfficialC2C(val userOpenId: String) : QqChatTarget() {
        override val chatKey: String = "qq:c2c:$userOpenId"
        override val isGroup: Boolean = false
    }

    data class OfficialGroup(val groupOpenId: String) : QqChatTarget() {
        override val chatKey: String = "qq:group:$groupOpenId"
        override val isGroup: Boolean = true
    }

    data class OfficialGuildChannel(val channelId: String) : QqChatTarget() {
        override val chatKey: String = "qq:ch:$channelId"
        override val isGroup: Boolean = true
    }

    data class OfficialGuildDm(val guildId: String) : QqChatTarget() {
        override val chatKey: String = "qq:dms:$guildId"
        override val isGroup: Boolean = false
    }

    companion object {
        fun parse(raw: String, fallbackMode: QqProtocolMode? = null): QqChatTarget? {
            val s = raw.trim()
            if (s.isEmpty()) return null
            return when {
                s.startsWith("ob:p:") -> s.removePrefix("ob:p:").toLongOrNull()?.let(::OneBotPrivate)
                s.startsWith("ob:g:") -> s.removePrefix("ob:g:").toLongOrNull()?.let(::OneBotGroup)
                s.startsWith("group:") -> s.removePrefix("group:").toLongOrNull()?.let(::OneBotGroup)
                s.startsWith("qq:c2c:") -> s.removePrefix("qq:c2c:").takeIf { it.isNotBlank() }?.let(::OfficialC2C)
                s.startsWith("c2c:") -> s.removePrefix("c2c:").takeIf { it.isNotBlank() }?.let(::OfficialC2C)
                s.startsWith("qq:group:") -> s.removePrefix("qq:group:").takeIf { it.isNotBlank() }?.let(::OfficialGroup)
                s.startsWith("qqgroup:") -> s.removePrefix("qqgroup:").takeIf { it.isNotBlank() }?.let(::OfficialGroup)
                s.startsWith("qq:ch:") -> s.removePrefix("qq:ch:").takeIf { it.isNotBlank() }?.let(::OfficialGuildChannel)
                s.startsWith("qq:dms:") -> s.removePrefix("qq:dms:").takeIf { it.isNotBlank() }?.let(::OfficialGuildDm)
                else -> {
                    val asLong = s.toLongOrNull()
                    if (asLong != null && fallbackMode != QqProtocolMode.OFFICIAL_BOT) {
                        OneBotPrivate(asLong)
                    } else if (fallbackMode == QqProtocolMode.OFFICIAL_BOT) {
                        OfficialC2C(s)
                    } else null
                }
            }
        }
    }
}

enum class QqAttachmentKind {
    IMAGE,
    FILE,
    AUDIO,
    VIDEO,
}

data class QqAttachment(
    val kind: QqAttachmentKind,
    val url: String? = null,
    val fileId: String? = null,
    val fileName: String? = null,
    val contentType: String? = null,
    val sizeBytes: Long? = null,
)

data class QqIncomingMessage(
    val messageId: String,
    val target: QqChatTarget,
    val senderId: String,
    val senderName: String = "",
    val text: String,
    val isGroup: Boolean,
    val mentionedBot: Boolean,
    val replyToMessageId: String? = null,
    val attachments: List<QqAttachment> = emptyList(),
    val eventId: String? = null,
) {
    val chatKey: String get() = target.chatKey
}

object QqWhitelist {
    /**
     * Strict whitelist check. Empty whitelist rejects everyone unless [QqBotConfig.allowAll] is true.
     * Supports matching by exact `chatKey` (`ob:p:123`, `ob:g:456`, `qq:c2c:...`), raw `senderId`
     * (QQ number or openid), `group:<groupId>`, or `qqgroup:<groupOpenId>`.
     */
    fun isAllowed(cfg: QqBotConfig, msg: QqIncomingMessage): Boolean {
        if (cfg.allowAll) return true
        if (cfg.whitelist.isEmpty()) return false
        val candidates = buildList {
            add(msg.chatKey)
            add(msg.senderId)
            when (val t = msg.target) {
                is QqChatTarget.OneBotGroup -> {
                    add("group:${t.groupId}")
                    add(t.groupId.toString())
                }
                is QqChatTarget.OfficialGroup -> {
                    add("qqgroup:${t.groupOpenId}")
                    add(t.groupOpenId)
                }
                is QqChatTarget.OfficialGuildChannel -> {
                    add("channel:${t.channelId}")
                    add(t.channelId)
                }
                is QqChatTarget.OfficialGuildDm -> add(t.guildId)
                is QqChatTarget.OfficialC2C -> add("c2c:${t.userOpenId}")
                is QqChatTarget.OneBotPrivate -> Unit
            }
        }
        return candidates.any { it in cfg.whitelist }
    }
}

enum class QqConnectionState {
    STOPPED,
    CONNECTING,
    LISTENING,
    CONNECTED,
    RECONNECTING,
    ERROR,
}

data class QqRuntimeStatus(
    val state: QqConnectionState = QqConnectionState.STOPPED,
    val protocolMode: QqProtocolMode? = null,
    val selfId: String? = null,
    val selfName: String? = null,
    val detail: String = "",
    val updatedAtMs: Long = 0L,
)
