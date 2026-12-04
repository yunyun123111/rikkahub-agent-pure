package me.rerere.rikkahub.service

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid

/**
 * Text-channel approval and `ask_user` clarification coordinator for IM bots that do not rely
 * on Telegram inline keyboards (such as QQ OneBot v11 and QQ Official Bot).
 *
 * Pure JVM state machine — unit tested without Android dependencies.
 */
internal class BotApprovalCoordinator {

    data class PendingApproval(
        val index: Int,
        val chatKey: String,
        val conversationId: Uuid,
        val toolCallId: String,
        val toolName: String,
    )

    sealed interface ApprovalCommand {
        data class Resolve(
            val entry: PendingApproval,
            val approved: Boolean,
            val chatScope: Boolean,
        ) : ApprovalCommand
    }

    data class ClarifyQuestion(
        val id: String,
        val text: String,
        val options: List<String>,
    )

    class PendingClarify(
        val chatKey: String,
        val conversationId: Uuid,
        val toolCallId: String,
        val questions: List<ClarifyQuestion>,
    ) {
        val answers: LinkedHashMap<String, String> = LinkedHashMap()
        var currentIdx: Int = 0
    }

    private val nextIndex = AtomicInteger(1)
    private val approvalsByChat = ConcurrentHashMap<String, MutableList<PendingApproval>>()
    private val clarifiesByChat = ConcurrentHashMap<String, PendingClarify>()

    fun registerApproval(
        chatKey: String,
        conversationId: Uuid,
        toolCallId: String,
        toolName: String,
    ): PendingApproval {
        val list = approvalsByChat.getOrPut(chatKey) { mutableListOf() }
        synchronized(list) {
            list.firstOrNull { it.toolCallId == toolCallId }?.let { return it }
            val entry = PendingApproval(
                index = nextIndex.getAndIncrement(),
                chatKey = chatKey,
                conversationId = conversationId,
                toolCallId = toolCallId,
                toolName = toolName,
            )
            list.add(entry)
            return entry
        }
    }

    fun hasPendingApprovals(chatKey: String): Boolean {
        val list = approvalsByChat[chatKey] ?: return false
        synchronized(list) { return list.isNotEmpty() }
    }

    fun snapshotApprovals(chatKey: String): List<PendingApproval> {
        val list = approvalsByChat[chatKey] ?: return emptyList()
        synchronized(list) { return list.toList() }
    }

    fun clearApprovalsForChat(chatKey: String): List<PendingApproval> {
        val list = approvalsByChat.remove(chatKey) ?: return emptyList()
        synchronized(list) {
            val copy = list.toList()
            list.clear()
            return copy
        }
    }

    /**
     * Parses a user reply into an [ApprovalCommand] when [chatKey] has pending approvals.
     *
     * Supported inputs:
     *  - Slash forms: `/allow [idx]`, `/approve [idx]`, `/allow_chat [idx]`, `/deny [idx]`, `/reject [idx]`
     *  - Shorthand (ONLY matched when the chat actually has pending approvals):
     *    `y`, `yes`, `ok`, `允许`, `同意`, `确认`, `本次允许` -> approve once
     *    `本对话允许`, `本次对话允许`, `chat` -> approve chat-scope
     *    `n`, `no`, `拒绝`, `取消`, `不同意` -> deny
     *    Optional trailing number (e.g. `允许 2`, `n 1`) targets a specific pending item; otherwise
     *    the oldest pending item is targeted.
     */
    fun tryConsumeApprovalReply(chatKey: String, rawText: String): ApprovalCommand? {
        val list = approvalsByChat[chatKey] ?: return null
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return null

        val parsed = parseApprovalAction(trimmed) ?: return null
        val (approved, chatScope, targetIndex) = parsed

        synchronized(list) {
            if (list.isEmpty()) return null
            val target = if (targetIndex != null) {
                list.firstOrNull { it.index == targetIndex }
            } else {
                list.firstOrNull()
            } ?: return null
            list.remove(target)
            return ApprovalCommand.Resolve(target, approved = approved, chatScope = chatScope)
        }
    }

    private fun parseApprovalAction(text: String): Triple<Boolean, Boolean, Int?>? {
        val tokens = text.split(Regex("\\s+"), limit = 2)
        val head = tokens[0].lowercase()
        val tailNum = tokens.getOrNull(1)?.trim()?.removePrefix("#")?.toIntOrNull()
        return when (head) {
            "/allow", "/approve", "/yes", "y", "yes", "ok", "允许", "同意", "确认", "本次允许" ->
                Triple(true, false, tailNum)
            "/allow_chat", "/approve_chat", "本对话允许", "本次对话允许", "对话允许" ->
                Triple(true, true, tailNum)
            "/deny", "/reject", "/no", "n", "no", "拒绝", "不同意" ->
                Triple(false, false, tailNum)
            else -> null
        }
    }

    fun startClarify(entry: PendingClarify) {
        clarifiesByChat[entry.chatKey] = entry
    }

    fun currentClarify(chatKey: String): PendingClarify? = clarifiesByChat[chatKey]

    fun clearClarify(chatKey: String) {
        clarifiesByChat.remove(chatKey)
    }

    data class ClarifyResolution(
        val entry: PendingClarify,
        val question: ClarifyQuestion,
        val chosenAnswer: String,
        val isComplete: Boolean,
    )

    /**
     * Resolves the current pending `ask_user` question for [chatKey] using [rawText].
     * If the question has options and the user replied with a 1-based index (e.g. `1`),
     * maps it to that option; otherwise uses the trimmed text verbatim.
     */
    fun tryConsumeClarifyReply(
        chatKey: String,
        rawText: String,
    ): ClarifyResolution? {
        val entry = clarifiesByChat[chatKey] ?: return null
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return null
        val q = entry.questions.getOrNull(entry.currentIdx) ?: return null

        val chosen = if (q.options.isNotEmpty()) {
            val idx = trimmed.toIntOrNull()
            if (idx != null && idx in 1..q.options.size) {
                q.options[idx - 1]
            } else {
                trimmed
            }
        } else {
            trimmed
        }

        entry.answers[q.id] = chosen
        entry.currentIdx++
        val done = entry.currentIdx >= entry.questions.size
        if (done) {
            clarifiesByChat.remove(chatKey)
        }
        return ClarifyResolution(entry, q, chosen, done)
    }
}
