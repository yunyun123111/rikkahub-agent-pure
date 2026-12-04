package me.rerere.rikkahub.data.ai.tools.local

import android.content.Context
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.qq.QqBotGateway
import me.rerere.rikkahub.data.qq.QqBotPreferences
import me.rerere.rikkahub.service.QqBotHealthWorker
import me.rerere.rikkahub.service.QqBotService
import java.io.File

private fun qqTextPart(o: JsonObject) = listOf(UIMessagePart.Text(o.toString()))

private inline fun safeQqApi(block: () -> JsonObject): JsonObject = try {
    block()
} catch (e: Throwable) {
    buildJsonObject { put("error", e.message ?: e::class.simpleName ?: "unknown") }
}

fun qqStatusTool(
    prefs: QqBotPreferences,
    gateway: QqBotGateway,
): Tool = Tool(
    name = "qq_status",
    description = "Get current QQ bot configuration, protocol mode, connection state, and whether the foreground service is running.",
    parameters = { InputSchema.Obj(properties = buildJsonObject {}) },
    execute = {
        val cfg = prefs.current()
        val rt = gateway.status.value
        qqTextPart(buildJsonObject {
            put("enabled", cfg.enabled)
            put("service_running", QqBotService.isRunning)
            put("protocol_mode", cfg.protocolMode.name)
            put("connection_state", rt.state.name)
            put("connection_detail", rt.detail)
            rt.selfId?.let { put("self_id", it) }
            rt.selfName?.let { put("self_name", it) }
            cfg.defaultChatKey?.let { put("default_chat_key", it) }
            put("allow_all", cfg.allowAll)
            put("whitelist", buildJsonArray { cfg.whitelist.sorted().forEach { add(it) } })
            cfg.assistantId?.let { put("assistant_id", it) }
        })
    },
)

fun qqEnableTool(context: Context, prefs: QqBotPreferences): Tool = Tool(
    name = "qq_enable",
    description = "Enable and start the QQ bot foreground service using the configured OneBot v11 or Official QQ Bot credentials.",
    parameters = { InputSchema.Obj(properties = buildJsonObject {}) },
    execute = {
        val cfg = prefs.current()
        if (!cfg.hasValidEndpoint) {
            return@Tool qqTextPart(buildJsonObject {
                put("error", "qq bot endpoint/credentials not configured in Settings -> QQ bot")
            })
        }
        prefs.update { it.copy(enabled = true) }
        QqBotService.start(context)
        QqBotHealthWorker.schedule(context)
        qqTextPart(buildJsonObject { put("success", true) })
    },
)

fun qqDisableTool(context: Context, prefs: QqBotPreferences): Tool = Tool(
    name = "qq_disable",
    description = "Stop the QQ bot foreground service and clear the enabled flag.",
    parameters = { InputSchema.Obj(properties = buildJsonObject {}) },
    execute = {
        prefs.update { it.copy(enabled = false) }
        QqBotService.stop(context)
        QqBotHealthWorker.cancel(context)
        qqTextPart(buildJsonObject { put("success", true) })
    },
)

fun qqAddWhitelistTool(prefs: QqBotPreferences): Tool = Tool(
    name = "qq_add_whitelist",
    description = "Add a QQ user ID, openid, chatKey (e.g. ob:p:123456), or group:<id> entry to the QQ bot whitelist.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("entry", buildJsonObject { put("type", "string"); put("description", "QQ ID, openid, chatKey, or group:<id>") })
            },
            required = listOf("entry"),
        )
    },
    execute = { input ->
        val entry = input.jsonObject["entry"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: error("entry is required")
        prefs.update { it.copy(whitelist = it.whitelist + entry) }
        qqTextPart(buildJsonObject {
            put("success", true)
            put("whitelist", buildJsonArray { prefs.current().whitelist.sorted().forEach { add(it) } })
        })
    },
)

fun qqRemoveWhitelistTool(prefs: QqBotPreferences): Tool = Tool(
    name = "qq_remove_whitelist",
    description = "Remove an entry from the QQ bot whitelist.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("entry", buildJsonObject { put("type", "string"); put("description", "Entry to remove") })
            },
            required = listOf("entry"),
        )
    },
    execute = { input ->
        val entry = input.jsonObject["entry"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: error("entry is required")
        prefs.update { it.copy(whitelist = it.whitelist - entry) }
        qqTextPart(buildJsonObject {
            put("success", true)
            put("whitelist", buildJsonArray { prefs.current().whitelist.sorted().forEach { add(it) } })
        })
    },
)

fun qqSetDefaultChatTool(prefs: QqBotPreferences): Tool = Tool(
    name = "qq_set_default_chat",
    description = "Set the default QQ chat_key (e.g. ob:p:123456, ob:g:987654, qq:c2c:..., qq:group:...) used when chat_key is omitted.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("chat_key", buildJsonObject { put("type", "string"); put("description", "Target chat_key; empty string to clear") })
            },
            required = listOf("chat_key"),
        )
    },
    execute = { input ->
        val key = input.jsonObject["chat_key"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        prefs.update { it.copy(defaultChatKey = key.ifBlank { null }) }
        qqTextPart(buildJsonObject {
            put("success", true)
            put("default_chat_key", prefs.current().defaultChatKey ?: "")
        })
    },
)

fun qqSetAssistantTool(prefs: QqBotPreferences): Tool = Tool(
    name = "qq_set_assistant",
    description = "Bind a specific assistant UUID to handle inbound QQ messages. Empty string uses the current active assistant.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("assistant_id", buildJsonObject { put("type", "string"); put("description", "Assistant UUID or empty") })
            },
            required = listOf("assistant_id"),
        )
    },
    execute = { input ->
        val id = input.jsonObject["assistant_id"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        prefs.update { it.copy(assistantId = id.ifBlank { null }) }
        qqTextPart(buildJsonObject {
            put("success", true)
            put("assistant_id", prefs.current().assistantId ?: "")
        })
    },
)

fun qqSendMessageTool(prefs: QqBotPreferences, gateway: QqBotGateway): Tool = Tool(
    name = "qq_send_message",
    description = "Send a text message to a QQ chat via the active QQ bot connection. Omit chat_key to use the default QQ chat.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("text", buildJsonObject { put("type", "string"); put("description", "Message text to send") })
                put("chat_key", buildJsonObject { put("type", "string"); put("description", "Optional target chat_key (e.g. ob:p:123456)") })
            },
            required = listOf("text"),
        )
    },
    execute = { input ->
        val p = input.jsonObject
        val text = p["text"]?.jsonPrimitive?.contentOrNull ?: error("text is required")
        val cfg = prefs.current()
        val chatKey = p["chat_key"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: cfg.defaultChatKey
            ?: return@Tool qqTextPart(buildJsonObject { put("error", "no chat_key and no default_chat_key set") })
        qqTextPart(safeQqApi {
            buildJsonObject {
                put("success", true)
                put("result", gateway.sendMessage(chatKey, text, fallbackMode = cfg.protocolMode))
            }
        })
    },
)

fun qqSendPhotoTool(prefs: QqBotPreferences, gateway: QqBotGateway): Tool = Tool(
    name = "qq_send_photo",
    description = "Send a local image file to a QQ chat via the active QQ bot connection.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("path", buildJsonObject { put("type", "string"); put("description", "Absolute local image file path") })
                put("chat_key", buildJsonObject { put("type", "string"); put("description", "Optional target chat_key") })
                put("caption", buildJsonObject { put("type", "string"); put("description", "Optional text caption") })
            },
            required = listOf("path"),
        )
    },
    execute = { input ->
        val p = input.jsonObject
        val path = p["path"]?.jsonPrimitive?.contentOrNull ?: error("path is required")
        val cfg = prefs.current()
        val chatKey = p["chat_key"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: cfg.defaultChatKey
            ?: return@Tool qqTextPart(buildJsonObject { put("error", "no chat_key and no default_chat_key set") })
        val caption = p["caption"]?.jsonPrimitive?.contentOrNull
        val file = File(path)
        if (!file.exists() || !file.isFile) {
            return@Tool qqTextPart(buildJsonObject { put("error", "file not found: $path") })
        }
        qqTextPart(safeQqApi {
            buildJsonObject {
                put("success", true)
                put("result", gateway.sendPhoto(chatKey, file, caption = caption, fallbackMode = cfg.protocolMode))
            }
        })
    },
)

fun qqSendDocumentTool(prefs: QqBotPreferences, gateway: QqBotGateway): Tool = Tool(
    name = "qq_send_document",
    description = "Send a local file/document to a QQ chat via the active QQ bot connection.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("path", buildJsonObject { put("type", "string"); put("description", "Absolute local file path") })
                put("chat_key", buildJsonObject { put("type", "string"); put("description", "Optional target chat_key") })
                put("caption", buildJsonObject { put("type", "string"); put("description", "Optional caption") })
            },
            required = listOf("path"),
        )
    },
    execute = { input ->
        val p = input.jsonObject
        val path = p["path"]?.jsonPrimitive?.contentOrNull ?: error("path is required")
        val cfg = prefs.current()
        val chatKey = p["chat_key"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: cfg.defaultChatKey
            ?: return@Tool qqTextPart(buildJsonObject { put("error", "no chat_key and no default_chat_key set") })
        val caption = p["caption"]?.jsonPrimitive?.contentOrNull
        val file = File(path)
        if (!file.exists() || !file.isFile) {
            return@Tool qqTextPart(buildJsonObject { put("error", "file not found: $path") })
        }
        qqTextPart(safeQqApi {
            buildJsonObject {
                put("success", true)
                put("result", gateway.sendDocument(chatKey, file, caption = caption, fallbackMode = cfg.protocolMode))
            }
        })
    },
)
