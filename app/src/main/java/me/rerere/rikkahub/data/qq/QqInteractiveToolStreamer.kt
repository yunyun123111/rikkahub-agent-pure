package me.rerere.rikkahub.data.qq

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import kotlinx.coroutines.delay
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.data.ai.tools.local.InteractiveToolStreamer
import me.rerere.rikkahub.data.bot.BotStreamSignal
import me.rerere.rikkahub.service.RikkaAccessibilityService
import java.io.File
import java.io.FileOutputStream

private const val TAG = "QqInteractiveStreamer"
private const val STREAM_DIR = "qq-interactive-stream"
private const val MAX_CACHED_FILES = 20
private const val SCREEN_SETTLE_MS = 900L

/**
 * [InteractiveToolStreamer] implementation for QQ-originated headless conversations.
 * Captures the device screen after UI automation / app-launch tools settle and pushes the
 * screenshot to the originating QQ chat.
 */
class QqInteractiveToolStreamer(
    private val context: Context,
    private val gateway: QqBotGateway,
    private val chatRepo: QqChatRepository,
    private val prefs: QqBotPreferences,
) : InteractiveToolStreamer {

    override suspend fun streamIfHeadless(
        invocationContext: ToolInvocationContext?,
        actionLabel: String,
    ) {
        if (invocationContext == null || !invocationContext.isHeadless) return
        val cfg = runCatching { prefs.current() }.getOrNull() ?: return
        if (!cfg.isUsable || !cfg.streamScreenshots) return

        val convId = invocationContext.callerConversationId ?: return
        val mapping = runCatching { chatRepo.getByConversationId(convId) }
            .onFailure { Log.w(TAG, "streamIfHeadless: chatRepo lookup failed for $convId", it) }
            .getOrNull() ?: return

        delay(SCREEN_SETTLE_MS)

        val bitmap = captureScreenOrNull() ?: return
        val file = writeToCacheOrNull(bitmap, actionLabel) ?: run {
            bitmap.recycle()
            return
        }
        bitmap.recycle()

        runCatching {
            gateway.sendPhoto(mapping.chatKey, file, caption = "📱 $actionLabel", fallbackMode = cfg.protocolMode)
            BotStreamSignal.noteScreenshot(convId)
        }.onFailure { Log.w(TAG, "streamIfHeadless: sendPhoto failed", it) }
    }

    private suspend fun captureScreenOrNull(): Bitmap? = runCatching {
        val svc = RikkaAccessibilityService.instance ?: return null
        when (val outcome = svc.captureScreenshot(displayId = 0)) {
            is RikkaAccessibilityService.ScreenshotOutcome.Success -> outcome.bitmap
            is RikkaAccessibilityService.ScreenshotOutcome.Failure -> null
        }
    }.getOrNull()

    private fun writeToCacheOrNull(bitmap: Bitmap, label: String): File? = runCatching {
        val dir = File(context.cacheDir, STREAM_DIR).apply { mkdirs() }
        val files = dir.listFiles()?.sortedBy { it.lastModified() }.orEmpty()
        if (files.size >= MAX_CACHED_FILES) {
            files.take(files.size - MAX_CACHED_FILES + 1).forEach { runCatching { it.delete() } }
        }
        val safe = label.take(30).replace(Regex("[^A-Za-z0-9_\\-]"), "_")
        val file = File(dir, "${System.currentTimeMillis()}_$safe.png")
        FileOutputStream(file).use { os ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 88, os)
        }
        file
    }.getOrNull()
}
