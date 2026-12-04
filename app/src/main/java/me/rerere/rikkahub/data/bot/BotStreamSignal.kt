package me.rerere.rikkahub.data.bot

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Shared per-conversation counter of screenshots auto-streamed during the current bot turn.
 *
 * Used by Telegram and QQ bot services at turn finalization: when > 0, the final assistant
 * reply is posted as a fresh message at the bottom below streamed screenshots so the user does
 * not have to scroll up past photos to read the answer.
 */
object BotStreamSignal {
    private val counts = ConcurrentHashMap<String, AtomicInteger>()

    fun noteScreenshot(conversationId: String) {
        counts.getOrPut(conversationId) { AtomicInteger(0) }.incrementAndGet()
    }

    fun count(conversationId: String): Int = counts[conversationId]?.get() ?: 0

    fun reset(conversationId: String) {
        counts.remove(conversationId)
    }
}
