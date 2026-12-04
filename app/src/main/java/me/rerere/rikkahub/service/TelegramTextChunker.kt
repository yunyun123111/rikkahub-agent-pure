package me.rerere.rikkahub.service

/**
 * Split [s] into pieces no longer than [n] code units, preferring natural break
 * points and never slicing through a UTF-16 surrogate pair.
 *
 * Cut preference (highest to lowest):
 *  1. Last "\n\n" paragraph break inside the trailing window of [n].
 *  2. Last single "\n" newline inside the trailing window.
 *  3. Hard `n`, walked back by 1 if it would land between a high surrogate at
 *     `n - 1` and its low surrogate at `n` — without this, multi-byte emoji get
 *     sliced (current chunk ends with an orphaned high surrogate, next chunk
 *     starts with a dangling low surrogate, both render as tofu boxes).
 *
 * Internal so the unit test in `:app`'s test source set can exercise it directly
 * — the production caller is `TelegramBotService.chunk`, which is a thin wrapper.
 */
internal fun chunkForTelegram(s: String, n: Int): List<String> = BotTextChunker.chunk(s, n)
