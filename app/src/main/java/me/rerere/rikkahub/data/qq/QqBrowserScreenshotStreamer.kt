package me.rerere.rikkahub.data.qq

import android.util.Log
import me.rerere.rikkahub.browser.BrowserScreenshotStreamer
import me.rerere.rikkahub.data.bot.BotStreamSignal
import java.io.File

private const val TAG = "QqBrowserStreamer"
private const val MAX_CAPTION_CHARS = 300

/**
 * Streams headless browser screenshots to the originating QQ chat when a conversation is
 * bound in [QqChatRepository] and [QqBotConfig.streamScreenshots] is enabled.
 */
class QqBrowserScreenshotStreamer(
    private val gateway: QqBotGateway,
    private val chatRepo: QqChatRepository,
    private val prefs: QqBotPreferences,
) : BrowserScreenshotStreamer {

    override suspend fun send(
        callerConvId: String,
        screenshotPath: String,
        actionLabel: String,
        currentUrl: String?,
    ) {
        val cfg = runCatching { prefs.current() }.getOrNull() ?: return
        if (!cfg.isUsable || !cfg.streamScreenshots) return

        val mapping = runCatching { chatRepo.getByConversationId(callerConvId) }
            .onFailure { Log.w(TAG, "send: chatRepo lookup failed for $callerConvId", it) }
            .getOrNull() ?: return

        val file = File(screenshotPath)
        if (!file.exists() || !file.isFile) return

        val caption = buildCaption(actionLabel, currentUrl)
        runCatching {
            gateway.sendPhoto(mapping.chatKey, file, caption = caption, fallbackMode = cfg.protocolMode)
            BotStreamSignal.noteScreenshot(callerConvId)
        }.onFailure { Log.w(TAG, "send: sendPhoto failed for ${mapping.chatKey}", it) }
    }

    private fun buildCaption(actionLabel: String, currentUrl: String?): String {
        val urlLine = currentUrl?.takeIf { it.isNotBlank() }?.let { "Now on: $it" }.orEmpty()
        val raw = if (urlLine.isEmpty()) actionLabel else "$actionLabel\n$urlLine"
        return if (raw.length <= MAX_CAPTION_CHARS) raw else raw.substring(0, MAX_CAPTION_CHARS - 1) + "…"
    }
}
