package me.rerere.rikkahub.service

import java.util.concurrent.ConcurrentHashMap

/**
 * Shared pure-Kotlin text formatting, chunking, and deduplication helpers used across IM bot
 * transports (Telegram, QQ OneBot v11, QQ Official Bot).
 */
internal object BotTextChunker {

    /**
     * Split [s] into pieces no longer than [maxChars] code units, preferring paragraph (`\n\n`)
     * or line (`\n`) boundaries and never slicing through a UTF-16 surrogate pair.
     */
    fun chunk(s: String, maxChars: Int): List<String> {
        val n = maxChars.coerceAtLeast(16)
        if (s.length <= n) return listOf(s)
        val out = mutableListOf<String>()
        var rem = s
        while (rem.length > n) {
            val window = n / 2
            val paraCut = rem.lastIndexOf("\n\n", n).let { if (it > window) it + 2 else -1 }
            val nlCut = if (paraCut < 0) rem.lastIndexOf('\n', n).let { if (it > window) it else -1 } else -1
            var cut = when {
                paraCut > 0 -> paraCut
                nlCut > 0 -> nlCut
                else -> n
            }
            if (cut in 1 until rem.length &&
                rem[cut - 1].isHighSurrogate() &&
                rem[cut].isLowSurrogate()
            ) {
                cut -= 1
            }
            out.add(rem.substring(0, cut))
            rem = rem.substring(cut).trimStart('\n')
        }
        if (rem.isNotEmpty()) out.add(rem)
        return out
    }
}

/**
 * Converts Markdown-heavy LLM output into clean plain text suitable for IM transports without
 * rich Markdown/HTML rendering (such as OneBot v11 and QQ Official plain-text replies), while
 * preserving code blocks, inline code content, and link URLs.
 */
internal object BotMarkdownCleaner {

    private val FENCE_START_RE = Regex("""^```([A-Za-z0-9_+-]*)\s*$""")
    private val HEADING_RE = Regex("""^#{1,6}\s+""")
    private val LINK_RE = Regex("""\[([^\]]+)\]\(([^)]+)\)""")
    private val BOLD_ITALIC_RE = Regex("""(\*\*\*|___)(.+?)\1""")
    private val BOLD_RE = Regex("""(\*\*|__)(.+?)\1""")
    private val STRIKE_RE = Regex("""~~(.+?)~~""")
    private val INLINE_CODE_RE = Regex("""`([^`]+)`""")
    private val HR_RE = Regex("""^\s*([-*_])\1{2,}\s*$""")

    fun toPlainText(markdown: String): String {
        if (markdown.isBlank()) return ""
        val lines = markdown.replace("\r\n", "\n").split('\n')
        val out = StringBuilder(markdown.length)
        var inCodeFence = false

        for ((idx, rawLine) in lines.withIndex()) {
            val trimmed = rawLine.trim()
            if (trimmed.startsWith("```")) {
                if (!inCodeFence) {
                    val lang = FENCE_START_RE.find(trimmed)?.groupValues?.get(1).orEmpty()
                    out.append(if (lang.isNotBlank()) "[$lang]" else "---")
                } else {
                    out.append("---")
                }
                inCodeFence = !inCodeFence
            } else if (inCodeFence) {
                out.append(rawLine)
            } else if (HR_RE.matches(rawLine)) {
                out.append("────────")
            } else {
                var line = rawLine
                line = HEADING_RE.replaceFirst(line, "")
                if (line.startsWith("> ")) line = "│ " + line.removePrefix("> ")
                else if (line == ">") line = "│"
                line = LINK_RE.replace(line) { m ->
                    val label = m.groupValues[1]
                    val url = m.groupValues[2]
                    if (label == url) url else "$label ($url)"
                }
                line = BOLD_ITALIC_RE.replace(line) { it.groupValues[2] }
                line = BOLD_RE.replace(line) { it.groupValues[2] }
                line = STRIKE_RE.replace(line) { it.groupValues[1] }
                line = INLINE_CODE_RE.replace(line) { it.groupValues[1] }
                out.append(line)
            }
            if (idx < lines.lastIndex) out.append('\n')
        }
        return out.toString().trim()
    }
}

/**
 * Bounded thread-safe inbound event/message deduplication cache.
 * Prevents WebSocket reconnect replays (OneBot lifecycle reconnect or QQ Gateway RESUME)
 * from triggering duplicate LLM turns.
 */
internal class InboundMessageDedup(
    private val maxEntries: Int = 512,
    private val ttlMs: Long = 10L * 60_000L,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val seen = ConcurrentHashMap<String, Long>()
    private val order = ArrayDeque<String>()

    /**
     * Returns `true` if [id] is fresh (and records it), or `false` if [id] was already seen
     * within [ttlMs]. Blank IDs always return `true` (cannot deduplicate without an ID).
     */
    fun tryAcquire(id: String?): Boolean {
        if (id.isNullOrBlank()) return true
        val now = clock()
        synchronized(order) {
            val prev = seen[id]
            if (prev != null && now - prev < ttlMs) {
                return false
            }
            seen[id] = now
            if (prev == null) {
                order.addLast(id)
            }
            while (order.size > maxEntries) {
                val oldest = order.removeFirst()
                val ts = seen[oldest]
                if (ts != null && now - ts >= ttlMs || order.size >= maxEntries) {
                    seen.remove(oldest)
                }
            }
            return true
        }
    }

    fun clear() {
        synchronized(order) {
            seen.clear()
            order.clear()
        }
    }
}
