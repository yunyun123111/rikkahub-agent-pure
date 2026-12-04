package me.rerere.rikkahub.data.bot

import android.util.Log
import me.rerere.rikkahub.browser.BrowserScreenshotStreamer
import me.rerere.rikkahub.data.ai.tools.ToolInvocationContext
import me.rerere.rikkahub.data.ai.tools.local.InteractiveToolStreamer

private const val TAG = "CompositeStreamers"

/**
 * Fans headless browser screenshots out to all registered IM bot streamers (Telegram, QQ, ...).
 * Each delegate checks its own conversation mapping and stream toggle and silently no-ops
 * when the conversation belongs to another transport.
 */
class CompositeBrowserScreenshotStreamer(
    private val delegates: List<BrowserScreenshotStreamer>,
) : BrowserScreenshotStreamer {
    override suspend fun send(
        callerConvId: String,
        screenshotPath: String,
        actionLabel: String,
        currentUrl: String?,
    ) {
        for (delegate in delegates) {
            runCatching {
                delegate.send(callerConvId, screenshotPath, actionLabel, currentUrl)
            }.onFailure {
                Log.w(TAG, "BrowserScreenshotStreamer delegate ${delegate::class.simpleName} failed", it)
            }
        }
    }
}

/**
 * Fans headless device screenshots after interactive accessibility/app tools out to all
 * registered IM bot streamers (Telegram, QQ, ...).
 */
class CompositeInteractiveToolStreamer(
    private val delegates: List<InteractiveToolStreamer>,
) : InteractiveToolStreamer {
    override suspend fun streamIfHeadless(
        invocationContext: ToolInvocationContext?,
        actionLabel: String,
    ) {
        for (delegate in delegates) {
            runCatching {
                delegate.streamIfHeadless(invocationContext, actionLabel)
            }.onFailure {
                Log.w(TAG, "InteractiveToolStreamer delegate ${delegate::class.simpleName} failed", it)
            }
        }
    }
}
