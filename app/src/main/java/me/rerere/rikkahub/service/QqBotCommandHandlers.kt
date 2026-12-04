package me.rerere.rikkahub.service

import android.util.Log
import kotlinx.coroutines.cancelAndJoin
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.ModelType
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.ConversationSystemAddendum
import me.rerere.rikkahub.data.ai.tools.ToolApprovalAllowList
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.qq.QqBotConfig
import me.rerere.rikkahub.data.qq.QqIncomingMessage
import me.rerere.rikkahub.ui.pages.setting.doctor.DoctorReport
import java.io.File
import kotlin.uuid.Uuid

internal suspend fun QqBotService.handleQqBuiltInCommand(
    cfg: QqBotConfig,
    m: QqIncomingMessage,
): Boolean {
    val raw = m.text.trim()
    if (!raw.startsWith("/")) return false
    val tokens = raw.split(Regex("\\s+"), limit = 2)
    val cmd = tokens[0].lowercase()
    val arg = tokens.getOrNull(1)?.trim().orEmpty()

    val handled = when (cmd) {
        "/start" -> { sendQqStart(m); true }
        "/help", "/?" -> { sendQqHelp(m); true }
        "/new", "/reset", "/clear" -> { handleQqResetCommand(m); true }
        "/stop", "/cancel" -> { handleQqStopCommand(m); true }
        "/status" -> { handleQqStatusCommand(cfg, m); true }
        "/model" -> { handleQqModelCommand(m, arg); true }
        "/ratelimit" -> { handleQqRateLimitCommand(m, arg); true }
        "/doctor" -> { handleQqDoctorCommand(m); true }
        "/stream" -> { handleQqStreamCommand(m, arg); true }
        else -> false
    }
    if (handled) {
        val display = if (arg.isBlank()) cmd else "$cmd $arg"
        QqBotService.SlashCommandLog.record(m.chatKey, display)
    }
    return handled
}

internal suspend fun QqBotService.sendQqStart(m: QqIncomingMessage) {
    val (modelName, providerName) = activeQqModelDisplay()
    val msg = """
        👋 RikkaHub Agent · QQ 机器人已就绪
        当前模型：$modelName ($providerName)

        直接发送消息即可对话，常用指令：
        🧠 /model — 查看或切换模型（支持序号或名称）
        🆕 /new — 开启新对话（清空上下文）
        🛑 /stop — 立即中止当前生成
        📊 /status — 查看连接与助手状态
        ⚡ /ratelimit — 设置单次最大输出 Token
        🖼️ /stream [on|off] — 开关自动截图推送
        🩺 /doctor — 运行应用环境自检
        ❓ /help — 查看完整指令列表
    """.trimIndent()
    sendPlainReply(m.chatKey, msg, m.messageId)
}

internal suspend fun QqBotService.sendQqHelp(m: QqIncomingMessage) {
    val msg = """
        📖 内置本地指令（不消耗模型 Token）：

        /start — 欢迎信息与快捷菜单
        /help — 完整指令列表
        /new (/reset) — 清空当前会话并开启新对话
        /stop (/cancel) — 立即中断当前生成与工具调用
        /status — 查看 QQ 通道、模型、助手及并发状态
        /model [序号|名称] — 查看模型列表或切换模型
        /ratelimit [数字|clear] — 查看或设置 maxTokens 上限
        /stream [on|off] — 开关浏览器/无障碍操作自动截图
        /doctor — 运行系统权限、服务与网络诊断

        审批快捷回复（有待确认工具时）：
        /allow [序号] 或 Y / 允许 — 本次允许
        /allow_chat [序号] 或 本对话允许 — 本对话允许
        /deny [序号] 或 N / 拒绝 — 拒绝调用
    """.trimIndent()
    sendPlainReply(m.chatKey, msg, m.messageId)
}

internal suspend fun QqBotService.handleQqResetCommand(m: QqIncomingMessage) {
    val chatKey = m.chatKey
    val existing = chatRepo.getByChatKey(chatKey)
    if (existing != null) {
        runCatching { Uuid.parse(existing.conversationId) }.getOrNull()?.let { convId ->
            runCatching { chatService.stopGeneration(convId) }
            ToolApprovalAllowList.clearChat(convId)
            ConversationSystemAddendum.clear(convId)
            chatService.dropSession(convId)
            runCatching {
                me.rerere.rikkahub.browser.BrowserController.unbindHeadless(convId.toString())
                me.rerere.rikkahub.browser.HeadlessBrowserSessionPool.release(convId.toString())
            }
        }
        chatRepo.deleteByChatKey(chatKey)
    }
    approvalCoordinator.clearApprovalsForChat(chatKey)
    approvalCoordinator.clearClarify(chatKey)
    turnJobs.remove(chatKey)?.let { runCatching { it.cancelAndJoin() } }
    sendPlainReply(chatKey, "🆕 已开启新对话，旧上下文与临时授权已清空。", m.messageId)
}

internal suspend fun QqBotService.handleQqStopCommand(m: QqIncomingMessage) {
    val chatKey = m.chatKey
    val existing = chatRepo.getByChatKey(chatKey)
    var stopped = false
    if (existing != null) {
        runCatching { Uuid.parse(existing.conversationId) }.getOrNull()?.let { convId ->
            runCatching { chatService.stopGeneration(convId) }
            stopped = true
        }
    }
    turnJobs.remove(chatKey)?.let {
        runCatching { it.cancelAndJoin() }
        stopped = true
    }
    approvalCoordinator.clearApprovalsForChat(chatKey)
    approvalCoordinator.clearClarify(chatKey)
    val notice = if (stopped) "🛑 已中止当前生成与等待中的任务。" else "ℹ️ 当前没有正在进行的生成任务。"
    sendPlainReply(chatKey, notice, m.messageId)
}

internal suspend fun QqBotService.handleQqStatusCommand(cfg: QqBotConfig, m: QqIncomingMessage) {
    val rt = gateway.status.value
    val s = settingsStore.settingsFlow.value
    val assistant = s.getCurrentAssistant()
    val (modelName, providerName) = activeQqModelDisplay()
    val mapping = chatRepo.getByChatKey(m.chatKey)
    val maxTokensText = assistant.maxTokens?.toString() ?: "无限制"

    val msg = """
        📊 RikkaHub QQ 机器人状态
        • 服务状态：${if (QqBotService.isRunning) "运行中" else "已停止"}
        • 协议模式：${cfg.protocolMode.name}
        • 连接状态：${rt.state.name}${if (rt.detail.isNotBlank()) " (${rt.detail})" else ""}
        • 机器人标识：${rt.selfName ?: "-"} (${rt.selfId ?: "-"})
        • 当前助手：${assistant.name}
        • 当前模型：$modelName ($providerName)
        • 输出上限：$maxTokensText
        • 自动截图：${if (cfg.streamScreenshots) "开启" else "关闭"}
        • 会话 ID：${mapping?.conversationId ?: "(尚未建立)"}
        • 当前 chatKey：${m.chatKey}
    """.trimIndent()
    sendPlainReply(m.chatKey, msg, m.messageId)
}

internal suspend fun QqBotService.handleQqModelCommand(m: QqIncomingMessage, arg: String) {
    val s = settingsStore.settingsFlow.value
    val assistant = s.getCurrentAssistant()
    val effectiveId = assistant.chatModelId ?: s.chatModelId
    val allChatModels = s.providers
        .filter { it.enabled }
        .flatMap { p ->
            p.models.filter { it.type == ModelType.CHAT }.map { p to it }
        }
    if (allChatModels.isEmpty()) {
        sendPlainReply(m.chatKey, "⚠️ 未找到已启用的聊天模型，请先在 App 中配置提供商。", m.messageId)
        return
    }

    if (arg.isBlank()) {
        val listing = buildString {
            appendLine("🧠 可用聊天模型（回复 /model 序号 或 /model 名称 切换）：")
            allChatModels.forEachIndexed { idx, (p, model) ->
                val mark = if (model.id == effectiveId) " ✅" else ""
                val name = model.displayName.ifBlank { model.modelId }
                appendLine("${idx + 1}. $name (${p.name})$mark")
            }
        }.trimEnd()
        sendPlainReply(m.chatKey, listing, m.messageId)
        return
    }

    val byIndex = arg.toIntOrNull()?.let { i -> allChatModels.getOrNull(i - 1) }
    val match = byIndex ?: allChatModels.firstOrNull { (_, model) ->
        model.displayName.contains(arg, ignoreCase = true) ||
            model.modelId.contains(arg, ignoreCase = true)
    }
    if (match == null) {
        sendPlainReply(m.chatKey, "❌ 未匹配到模型「$arg」，发送 /model 查看列表。", m.messageId)
        return
    }
    val (provider, model) = match
    settingsStore.update { settings ->
        settings.copy(
            assistants = settings.assistants.map {
                if (it.id == assistant.id) it.copy(chatModelId = model.id) else it
            }
        )
    }
    val name = model.displayName.ifBlank { model.modelId }
    sendPlainReply(m.chatKey, "✅ 已切换模型为：$name (${provider.name})", m.messageId)
}

internal suspend fun QqBotService.handleQqRateLimitCommand(m: QqIncomingMessage, arg: String) {
    val s = settingsStore.settingsFlow.value
    val assistant = s.getCurrentAssistant()
    if (arg.isBlank()) {
        val cur = assistant.maxTokens?.toString() ?: "无限制"
        sendPlainReply(m.chatKey, "⚡ 当前最大输出 Token：$cur\n用法：/ratelimit 4096 或 /ratelimit clear", m.messageId)
        return
    }
    val newMax: Int? = if (arg.equals("clear", ignoreCase = true) || arg == "0") {
        null
    } else {
        arg.toIntOrNull()?.takeIf { it > 0 } ?: run {
            sendPlainReply(m.chatKey, "❌ 请输入正整数或 clear。", m.messageId)
            return
        }
    }
    settingsStore.update { settings ->
        settings.copy(
            assistants = settings.assistants.map {
                if (it.id == assistant.id) it.copy(maxTokens = newMax) else it
            }
        )
    }
    sendPlainReply(
        m.chatKey,
        if (newMax == null) "⚡ 已清除最大输出 Token 限制。" else "⚡ 已设置最大输出 Token 为 $newMax。",
        m.messageId,
    )
}

internal suspend fun QqBotService.handleQqDoctorCommand(m: QqIncomingMessage) {
    sendPlainReply(m.chatKey, "🩺 正在运行诊断…", m.messageId)
    val checks = doctorChecks.runAll()
    val report = DoctorReport.formatMarkdown(checks)
    val plain = BotMarkdownCleaner.toPlainText(report)
    sendPlainReply(m.chatKey, plain, replyToMessageId = null)
}

internal suspend fun QqBotService.handleQqStreamCommand(m: QqIncomingMessage, arg: String) {
    val next = when (arg.lowercase()) {
        "on", "1", "true", "开" -> true
        "off", "0", "false", "关" -> false
        "" -> {
            val cur = prefs.current().streamScreenshots
            sendPlainReply(m.chatKey, "🖼️ 自动截图推送当前为：${if (cur) "开启" else "关闭"}（/stream on | off）", m.messageId)
            return
        }
        else -> {
            sendPlainReply(m.chatKey, "用法：/stream on 或 /stream off", m.messageId)
            return
        }
    }
    prefs.update { it.copy(streamScreenshots = next) }
    sendPlainReply(m.chatKey, if (next) "🖼️ 已开启自动截图推送。" else "🖼️ 已关闭自动截图推送。", m.messageId)
}

internal fun QqBotService.activeQqModelDisplay(): Pair<String, String> {
    val s = settingsStore.settingsFlow.value
    val assistant = s.getCurrentAssistant()
    val effectiveId = assistant.chatModelId ?: s.chatModelId
    val provider = s.providers.firstOrNull { p -> p.models.any { it.id == effectiveId } }
    val model = provider?.models?.firstOrNull { it.id == effectiveId }
    val modelName = model?.displayName?.takeIf { it.isNotBlank() }
        ?: model?.modelId?.takeIf { it.isNotBlank() }
        ?: "(未设置)"
    return modelName to (provider?.name ?: "(未知)")
}

internal suspend fun QqBotService.autoCancelStuckQqTurn(chatKey: String) {
    val existing = chatRepo.getByChatKey(chatKey)
    if (existing != null) {
        runCatching { Uuid.parse(existing.conversationId) }.getOrNull()?.let { convId ->
            runCatching { chatService.stopGeneration(convId) }
        }
    }
    turnJobs.remove(chatKey)?.let { runCatching { it.cancelAndJoin() } }
    approvalCoordinator.clearApprovalsForChat(chatKey)
    approvalCoordinator.clearClarify(chatKey)
}

internal suspend fun QqBotService.hasInFlightApprovedQqTool(chatKey: String): Boolean {
    val mapping = chatRepo.getByChatKey(chatKey) ?: return false
    val convId = runCatching { Uuid.parse(mapping.conversationId) }.getOrNull() ?: return false
    val msgs = chatService.getConversationFlow(convId).value.currentMessages
    val lastAssistant = msgs.lastOrNull { it.role == MessageRole.ASSISTANT } ?: return false
    return lastAssistant.parts.filterIsInstance<UIMessagePart.Tool>()
        .any { !it.isPending && !it.isExecuted }
}

internal fun QqBotService.recentFailedQqToolRuns(
    convId: Uuid,
    toolName: String,
    baselineMessageCount: Int,
): Int {
    val msgs = chatService.getConversationFlow(convId).value.currentMessages.drop(baselineMessageCount)
    var count = 0
    for (msg in msgs) {
        if (msg.role != MessageRole.ASSISTANT) continue
        for (part in msg.parts.filterIsInstance<UIMessagePart.Tool>()) {
            if (part.toolName == toolName && part.isExecuted) {
                val out = part.output.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
                val hasErr = runCatching {
                    val obj = kotlinx.serialization.json.Json.parseToJsonElement(out) as? JsonObject
                    obj?.get("error") != null
                }.getOrDefault(false)
                if (hasErr) count++
            }
        }
    }
    return count
}

internal suspend fun QqBotService.tryRescueQqImageFromTurn(
    convId: Uuid,
    baselineMessageCount: Int,
    chatKey: String,
    replyToMessageId: String?,
): Boolean {
    val msgs = chatService.getConversationFlow(convId).value.currentMessages.drop(baselineMessageCount)
    val imagePaths = mutableListOf<String>()
    for (msg in msgs) {
        for (part in msg.parts.filterIsInstance<UIMessagePart.Tool>()) {
            if (part.toolName in setOf("take_screenshot", "take_photo") && part.isExecuted) {
                val out = part.output.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
                val path = runCatching {
                    kotlinx.serialization.json.Json.parseToJsonElement(out).jsonObject["path"]
                        ?.jsonPrimitive?.contentOrNull
                }.getOrNull()
                if (!path.isNullOrBlank()) imagePaths += path
            }
        }
    }
    val existing = imagePaths.map(::File).filter { it.exists() && it.isFile }
    if (existing.isEmpty()) return false
    var sentAny = false
    for (f in existing) {
        runCatching {
            gateway.sendPhoto(chatKey, f, caption = "📸 ${f.name}", replyToMessageId = replyToMessageId)
            sentAny = true
        }.onFailure {
            Log.w(QqBotService.TAG, "tryRescueQqImageFromTurn failed for ${f.name}", it)
        }
    }
    return sentAny
}
