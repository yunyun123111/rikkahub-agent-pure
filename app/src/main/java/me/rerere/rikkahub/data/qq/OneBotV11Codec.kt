package me.rerere.rikkahub.data.qq

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Pure Kotlin OneBot v11 JSON + CQ-code parser and action builder.
 * Handles both array-segment (`[{"type":"text","data":{...}}]`) and string CQ-code
 * (`[CQ:at,qq=123]`) event formats emitted by NapCat, Lagrange.OneBot, and LLOneBot.
 */
object OneBotV11Codec {

    private val CQ_SEGMENT_RE = Regex("""\[CQ:([a-zA-Z0-9_-]+)(?:,([^\]]*))?]""")

    data class ParsedSegments(
        val text: String,
        val mentionedBot: Boolean,
        val replyToMessageId: String?,
        val attachments: List<QqAttachment>,
    )

    fun unescapeCq(s: String): String = s
        .replace("&#91;", "[")
        .replace("&#93;", "]")
        .replace("&#44;", ",")
        .replace("&amp;", "&")

    fun parseMessageEvent(root: JsonObject): QqIncomingMessage? {
        val postType = root["post_type"]?.jsonPrimitive?.contentOrNull ?: return null
        if (postType != "message") return null

        val messageType = root["message_type"]?.jsonPrimitive?.contentOrNull ?: return null
        val selfId = root["self_id"]?.jsonPrimitive?.longOrNull
        val userId = root["user_id"]?.jsonPrimitive?.longOrNull ?: return null
        // Ignore self-echoed messages to prevent feedback loops.
        if (selfId != null && userId == selfId) return null

        val messageId = root["message_id"]?.jsonPrimitive?.contentOrNull
            ?: root["message_id"]?.jsonPrimitive?.longOrNull?.toString()
            ?: return null

        val target: QqChatTarget = when (messageType) {
            "private" -> QqChatTarget.OneBotPrivate(userId)
            "group" -> {
                val groupId = root["group_id"]?.jsonPrimitive?.longOrNull ?: return null
                QqChatTarget.OneBotGroup(groupId)
            }
            else -> return null
        }

        val senderObj = root["sender"] as? JsonObject
        val senderName = senderObj?.get("card")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: senderObj?.get("nickname")?.jsonPrimitive?.contentOrNull.orEmpty()

        val messageEl = root["message"]
        val parsed = when (messageEl) {
            is JsonArray -> parseArraySegments(messageEl, selfId)
            is JsonPrimitive -> parseCqString(messageEl.contentOrNull.orEmpty(), selfId)
            else -> {
                val raw = root["raw_message"]?.jsonPrimitive?.contentOrNull.orEmpty()
                parseCqString(raw, selfId)
            }
        }

        return QqIncomingMessage(
            messageId = messageId,
            target = target,
            senderId = userId.toString(),
            senderName = senderName,
            text = parsed.text.trim(),
            isGroup = target.isGroup,
            mentionedBot = parsed.mentionedBot,
            replyToMessageId = parsed.replyToMessageId,
            attachments = parsed.attachments,
            eventId = "ob:$messageId",
        )
    }

    internal fun parseArraySegments(arr: JsonArray, selfId: Long?): ParsedSegments {
        val textBuf = StringBuilder()
        val attachments = mutableListOf<QqAttachment>()
        var mentionedBot = false
        var replyId: String? = null

        for (el in arr) {
            val obj = el as? JsonObject ?: continue
            val type = obj["type"]?.jsonPrimitive?.contentOrNull ?: continue
            val data = obj["data"] as? JsonObject ?: JsonObject(emptyMap())
            handleSegment(type, data, selfId, textBuf, attachments, { mentionedBot = true }) {
                if (replyId == null) replyId = it
            }
        }

        return ParsedSegments(
            text = textBuf.toString().trim(),
            mentionedBot = mentionedBot,
            replyToMessageId = replyId,
            attachments = attachments,
        )
    }

    internal fun parseCqString(raw: String, selfId: Long?): ParsedSegments {
        val textBuf = StringBuilder()
        val attachments = mutableListOf<QqAttachment>()
        var mentionedBot = false
        var replyId: String? = null
        var lastIdx = 0

        for (match in CQ_SEGMENT_RE.findAll(raw)) {
            if (match.range.first > lastIdx) {
                textBuf.append(unescapeCq(raw.substring(lastIdx, match.range.first)))
            }
            val type = match.groupValues[1]
            val paramStr = match.groupValues[2]
            val data = buildJsonObject {
                if (paramStr.isNotEmpty()) {
                    for (pair in paramStr.split(',')) {
                        val eq = pair.indexOf('=')
                        if (eq > 0) {
                            val k = pair.substring(0, eq).trim()
                            val v = unescapeCq(pair.substring(eq + 1))
                            put(k, v)
                        }
                    }
                }
            }
            handleSegment(type, data, selfId, textBuf, attachments, { mentionedBot = true }) {
                if (replyId == null) replyId = it
            }
            lastIdx = match.range.last + 1
        }
        if (lastIdx < raw.length) {
            textBuf.append(unescapeCq(raw.substring(lastIdx)))
        }

        return ParsedSegments(
            text = textBuf.toString().trim(),
            mentionedBot = mentionedBot,
            replyToMessageId = replyId,
            attachments = attachments,
        )
    }

    private inline fun handleSegment(
        type: String,
        data: JsonObject,
        selfId: Long?,
        textBuf: StringBuilder,
        attachments: MutableList<QqAttachment>,
        onMentionBot: () -> Unit,
        onReplyId: (String) -> Unit,
    ) {
        when (type) {
            "text" -> {
                textBuf.append(data["text"]?.jsonPrimitive?.contentOrNull.orEmpty())
            }
            "at" -> {
                val qq = data["qq"]?.jsonPrimitive?.contentOrNull.orEmpty()
                if (selfId != null && qq == selfId.toString()) {
                    onMentionBot()
                } else if (qq.isNotEmpty()) {
                    textBuf.append("@").append(qq).append(' ')
                }
            }
            "reply" -> {
                data["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let(onReplyId)
            }
            "image" -> {
                val url = data["url"]?.jsonPrimitive?.contentOrNull
                    ?: data["file"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http") }
                val fileId = data["file"]?.jsonPrimitive?.contentOrNull
                val name = data["filename"]?.jsonPrimitive?.contentOrNull
                attachments += QqAttachment(
                    kind = QqAttachmentKind.IMAGE,
                    url = url,
                    fileId = fileId,
                    fileName = name,
                )
            }
            "record" -> {
                val url = data["url"]?.jsonPrimitive?.contentOrNull
                    ?: data["file"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http") }
                attachments += QqAttachment(
                    kind = QqAttachmentKind.AUDIO,
                    url = url,
                    fileId = data["file"]?.jsonPrimitive?.contentOrNull,
                    fileName = data["name"]?.jsonPrimitive?.contentOrNull,
                )
            }
            "video" -> {
                val url = data["url"]?.jsonPrimitive?.contentOrNull
                    ?: data["file"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http") }
                attachments += QqAttachment(
                    kind = QqAttachmentKind.VIDEO,
                    url = url,
                    fileId = data["file"]?.jsonPrimitive?.contentOrNull,
                    fileName = data["name"]?.jsonPrimitive?.contentOrNull,
                )
            }
            "file" -> {
                val url = data["url"]?.jsonPrimitive?.contentOrNull
                    ?: data["file"]?.jsonPrimitive?.contentOrNull?.takeIf { it.startsWith("http") }
                attachments += QqAttachment(
                    kind = QqAttachmentKind.FILE,
                    url = url,
                    fileId = data["file_id"]?.jsonPrimitive?.contentOrNull
                        ?: data["file"]?.jsonPrimitive?.contentOrNull,
                    fileName = data["name"]?.jsonPrimitive?.contentOrNull
                        ?: data["file"]?.jsonPrimitive?.contentOrNull,
                    sizeBytes = data["file_size"]?.jsonPrimitive?.longOrNull
                        ?: data["size"]?.jsonPrimitive?.longOrNull,
                )
            }
        }
    }

    fun buildTextSegments(text: String, replyToMessageId: String? = null): JsonArray = buildJsonArray {
        val replyLong = replyToMessageId?.trim()?.takeIf { it.isNotEmpty() }
        if (replyLong != null) {
            addJsonObject {
                put("type", "reply")
                put("data", buildJsonObject { put("id", replyLong) })
            }
        }
        addJsonObject {
            put("type", "text")
            put("data", buildJsonObject { put("text", text) })
        }
    }

    fun buildImageSegments(
        base64Data: String,
        caption: String? = null,
        replyToMessageId: String? = null,
    ): JsonArray = buildJsonArray {
        val replyLong = replyToMessageId?.trim()?.takeIf { it.isNotEmpty() }
        if (replyLong != null) {
            addJsonObject {
                put("type", "reply")
                put("data", buildJsonObject { put("id", replyLong) })
            }
        }
        if (!caption.isNullOrBlank()) {
            addJsonObject {
                put("type", "text")
                put("data", buildJsonObject { put("text", "$caption\n") })
            }
        }
        addJsonObject {
            put("type", "image")
            put("data", buildJsonObject { put("file", "base64://$base64Data") })
        }
    }

    fun buildActionRequest(
        action: String,
        params: JsonObject,
        echo: String,
    ): String = buildJsonObject {
        put("action", action)
        put("params", params)
        put("echo", echo)
    }.toString()
}
