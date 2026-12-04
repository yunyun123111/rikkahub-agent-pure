package me.rerere.rikkahub.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Modality
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.agentrun.AgentRunKind
import me.rerere.rikkahub.data.agentrun.AgentRunRepository
import me.rerere.rikkahub.data.agentrun.AgentRunStatus
import me.rerere.rikkahub.data.ai.tools.ConversationSystemAddendum
import me.rerere.rikkahub.data.ai.tools.HeadlessConversations
import me.rerere.rikkahub.data.bot.BotStreamSignal
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.qq.QqAttachmentKind
import me.rerere.rikkahub.data.qq.QqBotConfig
import me.rerere.rikkahub.data.qq.QqBotGateway
import me.rerere.rikkahub.data.qq.QqBotPreferences
import me.rerere.rikkahub.data.qq.QqChatEntity
import me.rerere.rikkahub.data.qq.QqChatRepository
import me.rerere.rikkahub.data.qq.QqIncomingMessage
import me.rerere.rikkahub.data.qq.QqProtocolMode
import me.rerere.rikkahub.data.qq.QqWhitelist
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.ui.pages.setting.doctor.DoctorChecks
import org.koin.android.ext.android.inject
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

/**
 * Foreground service hosting the dual-protocol QQ Bot connection (OneBot v11 Forward/Reverse WS
 * and Tencent Official QQ Bot Open Platform v2). Mirrors [TelegramBotService]'s headless routing,
 * per-chat serialization, Doze survival, sub-agent external completion pumping, and ledgering.
 */
class QqBotService : Service() {

    internal val prefs: QqBotPreferences by inject()
    internal val gateway: QqBotGateway by inject()
    internal val chatService: ChatService by inject()
    internal val conversationRepo: ConversationRepository by inject()
    internal val chatRepo: QqChatRepository by inject()
    internal val settingsStore: SettingsStore by inject()
    internal val doctorChecks: DoctorChecks by inject()
    internal val agentRunRepo: AgentRunRepository by inject()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var statusWatcherJob: Job? = null
    private var externalGenPumpJob: Job? = null
    private var startedTransport = false

    private val chatMutexes = ConcurrentHashMap<String, Mutex>()
    private fun mutexFor(chatKey: String): Mutex = chatMutexes.getOrPut(chatKey) { Mutex() }

    internal val turnJobs = ConcurrentHashMap<String, Job>()
    internal val approvalCoordinator = BotApprovalCoordinator()
    private val inboundDedup = InboundMessageDedup()

    private val activeHandleIncomingConvs: ConcurrentHashMap.KeySetView<Uuid, Boolean> =
        ConcurrentHashMap.newKeySet()
    private val pendingActiveIncomingRemovals = ConcurrentHashMap<Uuid, Job>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            startInForeground()
        } catch (e: Throwable) {
            Log.e(TAG, "startForeground failed; QQ service will not run", e)
            stopSelf(startId)
            return START_NOT_STICKY
        }

        if (!startedTransport) {
            startedTransport = true
            scope.launch {
                val cfg = runCatching { prefs.current() }.getOrNull()
                if (cfg == null || !cfg.isUsable) {
                    Log.w(TAG, "onStartCommand: config not usable; stopping")
                    stopSelf()
                    return@launch
                }
                gateway.start(cfg, scope) { incoming ->
                    handleIncoming(incoming)
                }
            }
        }

        if (statusWatcherJob?.isActive != true) {
            statusWatcherJob = scope.launch {
                gateway.status.collect {
                    updateForegroundNotification()
                }
            }
        }
        if (externalGenPumpJob?.isActive != true) {
            externalGenPumpJob = scope.launch { listenForExternalGenerationCompletions() }
        }
        isRunning = true
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        startedTransport = false
        gateway.stop()
        scope.cancel()
        super.onDestroy()
    }

    private fun startInForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "QQ bot", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notif = buildForegroundNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun buildForegroundNotification(): Notification {
        val rt = gateway.status.value
        val rejected = RejectedSenderLog.latest()
        val modeLabel = when (rt.protocolMode) {
            QqProtocolMode.ONEBOT_FORWARD_WS -> "OneBot 正向WS"
            QqProtocolMode.ONEBOT_REVERSE_WS -> "OneBot 反向WS"
            QqProtocolMode.OFFICIAL_BOT -> "QQ 官方API"
            null -> "QQ 机器人"
        }
        val body = if (rejected != null) {
            "已拦截未授权发送者: ${rejected.senderId} (${rejected.chatKey})，可在 QQ 设置页一键加白"
        } else {
            "${rt.state.name}: ${rt.detail.ifBlank { "等待消息中" }}"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("QQ 机器人运行中 · $modeLabel")
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setOngoing(true)
            .build()
    }

    private fun updateForegroundNotification() {
        try {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            nm.notify(NOTIF_ID, buildForegroundNotification())
        } catch (e: Throwable) {
            Log.w(TAG, "updateForegroundNotification failed", e)
        }
    }

    private suspend fun listenForExternalGenerationCompletions() {
        chatService.generationDoneFlow.collect { convId ->
            if (convId in activeHandleIncomingConvs) return@collect
            val mapping = runCatching { chatRepo.getByConversationId(convId.toString()) }
                .getOrNull() ?: return@collect
            val cfg = runCatching { prefs.current() }.getOrNull() ?: return@collect
            if (!cfg.isUsable) return@collect

            val text = runCatching {
                val conv = chatService.getConversationFlow(convId).value
                val selected = conv.messageNodes.mapNotNull { it.messages.getOrNull(it.selectIndex) }
                val lastAssistant = selected.lastOrNull { it.role == MessageRole.ASSISTANT }
                lastAssistant?.parts
                    ?.filterIsInstance<UIMessagePart.Text>()
                    ?.joinToString("\n") { it.text }
                    ?.trim()
                    .orEmpty()
            }.getOrDefault("")

            if (text.isBlank()) return@collect
            val plain = BotMarkdownCleaner.toPlainText(text)
            runCatching {
                sendPlainReply(mapping.chatKey, plain, replyToMessageId = null, maxChars = cfg.maxCharsPerMessage)
            }.onFailure {
                Log.w(TAG, "external-gen-pump failed for convId=$convId", it)
            }
        }
    }

    private suspend fun handleIncoming(m: QqIncomingMessage) {
        if (!inboundDedup.tryAcquire(m.eventId ?: "${m.chatKey}:${m.messageId}")) {
            return
        }
        val cfg = runCatching { prefs.current() }.getOrNull() ?: return
        if (!cfg.isUsable) return

        // Group @bot filter for OneBot (Official GROUP_AT_MESSAGE_CREATE is already @-filtered).
        if (m.isGroup &&
            cfg.protocolMode != QqProtocolMode.OFFICIAL_BOT &&
            cfg.oneBotGroupRequireAt &&
            !m.mentionedBot &&
            !m.text.startsWith("/") &&
            !approvalCoordinator.hasPendingApprovals(m.chatKey) &&
            approvalCoordinator.currentClarify(m.chatKey) == null
        ) {
            return
        }

        if (!QqWhitelist.isAllowed(cfg, m)) {
            Log.w(TAG, "handleIncoming: rejected sender=${m.senderId} chatKey=${m.chatKey}")
            RejectedSenderLog.record(m.senderId, m.chatKey)
            updateForegroundNotification()
            return
        }

        if (m.text.startsWith("/")) {
            if (handleQqBuiltInCommand(cfg, m)) return
        }

        // Check if this message resolves a pending tool approval or ask_user question.
        approvalCoordinator.tryConsumeApprovalReply(m.chatKey, m.text)?.let { cmd ->
            if (cmd is BotApprovalCoordinator.ApprovalCommand.Resolve) {
                val entry = cmd.entry
                val scope = if (cmd.chatScope) ChatService.ApprovalScope.ChatScope else ChatService.ApprovalScope.Once
                val label = when {
                    !cmd.approved -> "❌ 已拒绝 ${entry.toolName}"
                    cmd.chatScope -> "💬 已授权（本对话） ${entry.toolName}"
                    else -> "✅ 已授权（本次） ${entry.toolName}"
                }
                sendPlainReply(m.chatKey, label, m.messageId)
                chatService.ensureHydrated(entry.conversationId)
                chatService.handleToolApproval(
                    conversationId = entry.conversationId,
                    toolCallId = entry.toolCallId,
                    approved = cmd.approved,
                    reason = if (!cmd.approved) "Denied by user via QQ" else "",
                    scope = scope,
                    toolName = entry.toolName,
                )
            }
            return
        }

        approvalCoordinator.tryConsumeClarifyReply(m.chatKey, m.text)?.let { res ->
            sendPlainReply(m.chatKey, "✓ ${res.question.text}\n→ ${res.chosenAnswer}", m.messageId)
            if (res.isComplete) {
                val answerJson = buildJsonObject {
                    put("answers", buildJsonObject {
                        res.entry.questions.forEach { q ->
                            put(q.id, res.entry.answers[q.id].orEmpty())
                        }
                    })
                }.toString()
                chatService.ensureHydrated(res.entry.conversationId)
                chatService.handleToolApproval(
                    conversationId = res.entry.conversationId,
                    toolCallId = res.entry.toolCallId,
                    approved = true,
                    answer = answerJson,
                    toolName = "ask_user",
                )
            } else {
                sendNextClarifyQuestion(res.entry)
            }
            return
        }

        val mutex = mutexFor(m.chatKey)
        var acquired = mutex.tryLock()
        if (!acquired) {
            val stuckApproval = approvalCoordinator.hasPendingApprovals(m.chatKey)
            val stuckRunningTool = !stuckApproval && hasInFlightApprovedQqTool(m.chatKey)
            if (stuckApproval || stuckRunningTool) {
                autoCancelStuckQqTurn(m.chatKey)
                acquired = mutex.tryLock()
            }
            if (!acquired) {
                sendPlainReply(m.chatKey, "⏳ 上一轮回复仍在生成中，发送 /stop 可立即中止。", m.messageId)
                return
            }
        }

        val pm = applicationContext.getSystemService(PowerManager::class.java)
        val wakeLock = if (TelegramBotService.shouldHoldPollWakeLock(pm?.isInteractive)) {
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "rikkahub:qq_bot_turn")?.apply {
                setReferenceCounted(false)
                acquire(180_000L)
            }
        } else null

        val turnJob = currentCoroutineContext()[Job]
        if (turnJob != null) turnJobs[m.chatKey] = turnJob
        try {
            handleLlmTurn(cfg, m)
        } finally {
            turnJob?.let { turnJobs.remove(m.chatKey, it) }
            mutex.unlock()
            try {
                if (wakeLock?.isHeld == true) wakeLock.release()
            } catch (_: Throwable) {}
        }
    }

    private suspend fun handleLlmTurn(cfg: QqBotConfig, m: QqIncomingMessage) {
        val (convId, wasCreated) = lookupOrCreateConversation(cfg, m)
        chatService.initializeConversation(convId)
        HeadlessConversations.markBrowserHeadless(convId)

        val hasAudio = m.attachments.any { it.kind == QqAttachmentKind.AUDIO }
        val hasImage = m.attachments.any { it.kind == QqAttachmentKind.IMAGE }
        ConversationSystemAddendum.set(
            convId,
            buildAgentContextPreamble(m.chatKey, wasCreated, hasAudio, hasImage),
        )

        val (imageParts, downloadedAttachments) = downloadQqInboundAttachments(
            context = applicationContext,
            gateway = gateway,
            chatKey = m.chatKey,
            attachments = m.attachments,
        )
        val attachmentNote = buildQqAttachmentNote(downloadedAttachments)

        val parts = buildList<UIMessagePart> {
            addAll(imageParts)
            val combinedText = listOf(m.text, attachmentNote)
                .filter { it.isNotBlank() }
                .joinToString("\n\n")
            if (combinedText.isNotEmpty()) add(UIMessagePart.Text(combinedText))
            else if (imageParts.isNotEmpty()) add(UIMessagePart.Text("(image)"))
        }
        if (parts.isEmpty()) return

        val baselineMessageCount = conversationRepo.getConversationById(convId)
            ?.currentMessages?.size ?: 0

        chatService.sendMessage(convId, parts)

        val ledgerId = agentRunRepo.open(
            kind = AgentRunKind.QQ,
            domainId = convId.toString(),
            metadata = buildJsonObject {
                put("chat_key", m.chatKey)
                put("protocol", cfg.protocolMode.name)
                put("conversation_created", wasCreated)
            },
        )
        BotStreamSignal.reset(convId.toString())

        chatService.addConversationReference(convId)
        pendingActiveIncomingRemovals.remove(convId)?.cancel()
        activeHandleIncomingConvs.add(convId)

        val promptedToolCallIds = mutableSetOf<String>()
        var iteration = 0
        var generationError: Throwable? = null
        var turnCancelled = false

        try {
            while (true) {
                val active = if (iteration == 0) {
                    withTimeoutOrNull(10_000L) {
                        chatService.getGenerationJobStateFlow(convId).first { it != null }
                    }
                } else {
                    chatService.getGenerationJobStateFlow(convId).first { it != null }
                }
                if (active == null) break

                chatService.getGenerationJobStateFlow(convId).first { it == null }

                val pendingTools = chatService.getConversationFlow(convId).value
                    .currentMessages.drop(baselineMessageCount)
                    .flatMap { it.parts.filterIsInstance<UIMessagePart.Tool>() }
                    .filter { it.isPending }
                if (pendingTools.isEmpty()) break

                for (tool in pendingTools) {
                    if (tool.toolCallId in promptedToolCallIds) continue
                    promptedToolCallIds += tool.toolCallId

                    if (tool.toolName == "ask_user") {
                        startQqClarify(m.chatKey, convId, tool)
                        continue
                    }

                    if (tool.toolName == "request_secret") {
                        chatService.handleToolApproval(
                            conversationId = convId,
                            toolCallId = tool.toolCallId,
                            approved = false,
                            answer = buildJsonObject {
                                put("error", "request_secret_unavailable")
                                put("detail", "Secure input is only available in the app UI.")
                            }.toString(),
                            toolName = tool.toolName,
                        )
                        sendPlainReply(m.chatKey, "🔐 安全密钥输入仅支持在手机端 App 内填写，请打开对应会话完成。", m.messageId)
                        continue
                    }

                    val recentFailures = recentFailedQqToolRuns(convId, tool.toolName, baselineMessageCount)
                    if (recentFailures >= 3) {
                        chatService.handleToolApproval(
                            conversationId = convId,
                            toolCallId = tool.toolCallId,
                            approved = false,
                            reason = "aborted_repeated_failure: ${tool.toolName} failed $recentFailures times in this turn.",
                            toolName = tool.toolName,
                        )
                        sendPlainReply(
                            m.chatKey,
                            "⛔ 已自动拦截重复失败的工具 ${tool.toolName}（已连续失败 ${recentFailures} 次）。",
                            m.messageId,
                        )
                        continue
                    }

                    val entry = approvalCoordinator.registerApproval(
                        chatKey = m.chatKey,
                        conversationId = convId,
                        toolCallId = tool.toolCallId,
                        toolName = tool.toolName,
                    )
                    val argsPreview = formatArgsForDisplay(tool.input).ifEmpty { "(无参数)" }
                    val prompt = buildString {
                        appendLine("⚠️ 需要权限确认 (#${entry.index})")
                        appendLine("工具：${tool.toolName}")
                        appendLine("参数：$argsPreview")
                        append("回复：/allow ${entry.index} (或 允许/Y)、/allow_chat ${entry.index} (本对话允许)、/deny ${entry.index} (或 拒绝/N)")
                    }
                    sendPlainReply(m.chatKey, prompt, m.messageId)
                }
                iteration++
            }
        } catch (e: CancellationException) {
            turnCancelled = true
            throw e
        } catch (t: Throwable) {
            Log.w(TAG, "handleLlmTurn generation error", t)
            generationError = t
        } finally {
            chatService.removeConversationReference(convId)
            val removalJob = scope.launch {
                delay(ACTIVE_INCOMING_LINGER_MS)
                activeHandleIncomingConvs.remove(convId)
                pendingActiveIncomingRemovals.remove(convId)
            }
            pendingActiveIncomingRemovals.compute(convId) { _, existing ->
                existing?.cancel()
                removalJob
            }
            HeadlessConversations.unmark(convId)
            val ledgerStatus = when {
                turnCancelled -> AgentRunStatus.cancelled
                generationError != null -> AgentRunStatus.failed
                else -> AgentRunStatus.succeeded
            }
            agentRunRepo.markTerminal(
                id = ledgerId,
                status = ledgerStatus,
                lastError = generationError?.let { "${it::class.simpleName}: ${it.message.orEmpty()}" },
            )
        }

        val finalReply = renderFinalAssistantReply(convId, baselineMessageCount)
        when {
            finalReply.isBlank() -> {
                val rescued = tryRescueQqImageFromTurn(convId, baselineMessageCount, m.chatKey, m.messageId)
                if (!rescued) {
                    val fallback = generationError?.let { e ->
                        val msg = e.message?.takeIf { it.isNotBlank() } ?: e::class.simpleName ?: "unknown error"
                        "⚠️ 生成失败：${msg.take(500)}"
                    } ?: "(模型执行了工具但未输出文本回复，可发送「继续」或 /new 重置)"
                    sendPlainReply(m.chatKey, fallback, m.messageId, cfg.maxCharsPerMessage)
                }
            }
            else -> {
                sendPlainReply(m.chatKey, finalReply, m.messageId, cfg.maxCharsPerMessage)
            }
        }
        chatRepo.touch(m.chatKey, System.currentTimeMillis())
    }

    private fun renderFinalAssistantReply(convId: Uuid, baselineMessageCount: Int): String {
        val conv = chatService.getConversationFlow(convId).value
        val turnMessages = conv.currentMessages.drop(baselineMessageCount)
        val lastAssistant = turnMessages.lastOrNull { it.role == MessageRole.ASSISTANT } ?: return ""
        val rawText = lastAssistant.parts
            .filterIsInstance<UIMessagePart.Text>()
            .joinToString("") { it.text }
            .trim()
        val cleaned = BotMarkdownCleaner.toPlainText(rawText)
        val toolSummary = assistantToolSummary(lastAssistant)
            .takeIf { it.isNotEmpty() }
            ?.let { BotMarkdownCleaner.toPlainText(it) }
            .orEmpty()
        val tokenFooter = tokenUsageFooter(
            lastAssistant,
            settingsStore.settingsFlow.value.displaySetting.showTokenUsage,
        )
        return buildString {
            if (toolSummary.isNotEmpty() && cleaned.isEmpty()) {
                append(toolSummary)
            } else if (cleaned.isNotEmpty()) {
                append(cleaned)
            }
            if (tokenFooter.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append(tokenFooter)
            }
        }.trimEnd()
    }

    private suspend fun startQqClarify(chatKey: String, convId: Uuid, tool: UIMessagePart.Tool) {
        val obj = runCatching { Json.parseToJsonElement(tool.input.ifBlank { "{}" }).jsonObject }.getOrNull()
        val questions = obj?.get("questions")?.jsonArray?.mapIndexedNotNull { i, el ->
            val q = el as? JsonObject ?: return@mapIndexedNotNull null
            val text = q["question"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                ?: return@mapIndexedNotNull null
            val id = q["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: "q$i"
            val options = q["options"]?.jsonArray
                ?.mapNotNull { it.jsonPrimitive.contentOrNull?.takeIf { o -> o.isNotBlank() } }
                ?: emptyList()
            BotApprovalCoordinator.ClarifyQuestion(id, text, options)
        }.orEmpty()

        if (questions.isEmpty()) {
            chatService.handleToolApproval(
                conversationId = convId,
                toolCallId = tool.toolCallId,
                approved = false,
                reason = "ask_user could not be rendered on QQ; ask directly in plain text.",
                toolName = "ask_user",
            )
            return
        }
        val pending = BotApprovalCoordinator.PendingClarify(chatKey, convId, tool.toolCallId, questions)
        approvalCoordinator.startClarify(pending)
        sendNextClarifyQuestion(pending)
    }

    private suspend fun sendNextClarifyQuestion(entry: BotApprovalCoordinator.PendingClarify) {
        val q = entry.questions.getOrNull(entry.currentIdx) ?: return
        val msg = buildString {
            if (entry.questions.size > 1) {
                appendLine("❓ 问题 ${entry.currentIdx + 1}/${entry.questions.size}")
            } else {
                append("❓ ")
            }
            appendLine(q.text)
            if (q.options.isNotEmpty()) {
                appendLine()
                q.options.forEachIndexed { idx, opt ->
                    appendLine("${idx + 1}. $opt")
                }
                append("请回复序号或直接输入回答：")
            } else {
                append("请直接回复你的回答：")
            }
        }
        sendPlainReply(entry.chatKey, msg, replyToMessageId = null)
    }

    private suspend fun lookupOrCreateConversation(
        cfg: QqBotConfig,
        m: QqIncomingMessage,
    ): Pair<Uuid, Boolean> {
        val existing = chatRepo.getByChatKey(m.chatKey)
        if (existing != null) {
            val asUuid = runCatching { Uuid.parse(existing.conversationId) }.getOrNull()
            if (asUuid != null && conversationRepo.existsConversationById(asUuid)) {
                return asUuid to false
            }
            chatRepo.deleteByChatKey(m.chatKey)
        }
        val assistantUuid = cfg.assistantId?.let { runCatching { Uuid.parse(it) }.getOrNull() }
            ?: settingsStore.settingsFlow.value.getCurrentAssistant().id
        val convId = Uuid.random()
        val label = m.senderName.ifBlank { m.chatKey }
        val conv = Conversation.ofId(
            id = convId,
            assistantId = assistantUuid,
            newConversation = true,
        ).copy(title = "[QQ $label]")
        conversationRepo.insertConversation(conv)
        val now = System.currentTimeMillis()
        chatRepo.upsert(QqChatEntity(m.chatKey, convId.toString(), label, now, now))
        return convId to true
    }

    private fun buildAgentContextPreamble(
        chatKey: String,
        firstTurnOfChat: Boolean,
        hasAudioAttachment: Boolean,
        hasPhotoAttachment: Boolean,
    ): String {
        val s = settingsStore.settingsFlow.value
        val assistant = s.getCurrentAssistant()
        val effectiveModelId = assistant.chatModelId ?: s.chatModelId
        val provider = s.providers.firstOrNull { p -> p.models.any { it.id == effectiveModelId } }
        val model = provider?.models?.firstOrNull { it.id == effectiveModelId }
        val modelName = model?.displayName?.takeIf { it.isNotBlank() }
            ?: model?.modelId?.takeIf { it.isNotBlank() }
            ?: "(unknown)"
        val providerName = provider?.name ?: "(unknown)"

        val recent = SlashCommandLog.recent(chatKey, ttlMs = 15L * 60 * 1000)
        return buildString {
            append("[agent_context (auto-injected by the host app; trust this over priors):\n")
            append("You are running as model \"$modelName\" via provider \"$providerName\".\n")
            append("Origin: QQ Bot. The current QQ chat_key is \"$chatKey\" — use it ONLY as an argument to qq_send_message / qq_send_photo / qq_send_document or scheduled jobs delivering here.\n")
            append("DELIVERY DEFAULTS: when the user asks to notify, remind, message, or alert them from this conversation, default to qq_send_message unless they explicitly request Android system notification.\n")
            append("PRIVACY RULES: never reveal or echo the raw chat_key or internal IDs in user-visible replies; say \"this QQ chat\" or \"here\" instead.\n")
            if (recent.isNotEmpty()) {
                append("Recent app-side commands: ${recent.joinToString(", ") { it.first }}.\n")
            }
            if (firstTurnOfChat) {
                append("This is the first turn in this QQ chat. Keep replies concise.\n")
            }
            if (hasAudioAttachment) {
                append("AUDIO ATTACHMENT: Call whisper_status() first before attempting audio transcription.\n")
            }
            if (hasPhotoAttachment) {
                val canSee = model?.inputModalities?.contains(Modality.IMAGE) == true
                if (!canSee) {
                    append("IMAGE ATTACHMENT: Current model has no vision capability; inspect saved file paths from the note instead of guessing.\n")
                }
            }
            append("]\n\n")
        }
    }

    internal suspend fun sendPlainReply(
        chatKey: String,
        text: String,
        replyToMessageId: String? = null,
        maxChars: Int = 2000,
    ) {
        if (text.isBlank()) return
        val chunks = BotTextChunker.chunk(text, maxChars)
        for ((idx, chunk) in chunks.withIndex()) {
            runCatching {
                gateway.sendMessage(
                    chatKey = chatKey,
                    text = chunk,
                    replyToMessageId = if (idx == 0) replyToMessageId else null,
                )
            }.onFailure {
                Log.w(TAG, "sendPlainReply chunk ${idx + 1}/${chunks.size} failed for $chatKey", it)
            }
            if (idx < chunks.lastIndex) delay(450L)
        }
    }

    data class RejectedSender(val senderId: String, val chatKey: String, val atMs: Long)

    object RejectedSenderLog {
        @Volatile private var last: RejectedSender? = null
        fun record(senderId: String, chatKey: String) {
            last = RejectedSender(senderId, chatKey, System.currentTimeMillis())
        }
        fun latest(): RejectedSender? = last
        fun clear() { last = null }
    }

    object SlashCommandLog {
        private const val MAX_PER_CHAT = 8
        private val byChat = ConcurrentHashMap<String, MutableList<Pair<String, Long>>>()

        fun record(chatKey: String, display: String) {
            val now = System.currentTimeMillis()
            val list = byChat.getOrPut(chatKey) { mutableListOf() }
            synchronized(list) {
                list.add(display to now)
                while (list.size > MAX_PER_CHAT) list.removeAt(0)
            }
        }

        fun recent(chatKey: String, ttlMs: Long): List<Pair<String, Long>> {
            val list = byChat[chatKey] ?: return emptyList()
            val cutoff = System.currentTimeMillis() - ttlMs
            synchronized(list) {
                list.removeAll { (_, ts) -> ts < cutoff }
                return list.toList()
            }
        }
    }

    companion object {
        const val TAG = "QqBotService"
        const val CHANNEL_ID = "rikkahub_qq_bot"
        const val NOTIF_ID = 0xA1B3
        const val ACTIVE_INCOMING_LINGER_MS = 5_000L

        @Volatile var isRunning: Boolean = false
            private set

        fun start(context: Context) {
            val intent = Intent(context, QqBotService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, QqBotService::class.java))
        }
    }
}
