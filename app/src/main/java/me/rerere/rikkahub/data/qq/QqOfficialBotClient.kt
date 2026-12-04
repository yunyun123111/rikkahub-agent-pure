package me.rerere.rikkahub.data.qq

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import me.rerere.rikkahub.utils.NetworkChangeMonitor
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class QqOfficialApiException(
    val statusCode: Int,
    val apiCode: Int?,
    override val message: String,
) : RuntimeException("QQ Official API ($statusCode / code=$apiCode): $message")

/**
 * Tencent Official QQ Bot Open Platform v2 client (`bot.q.qq.com`).
 *
 * Handles OAuth2 AppAccessToken caching/refresh, Gateway WebSocket lifecycle (`Hello`,
 * `Identify`, `Resume`, `Heartbeat`, `Dispatch`), and C2C / Group / Guild outbound REST APIs.
 */
class QqOfficialBotClient(
    private val configProvider: () -> QqBotConfig,
) {
    private val tag = "QqOfficialBotClient"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()
        .also { NetworkChangeMonitor.register(it) }

    private val wsClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()
        .also { NetworkChangeMonitor.register(it) }

    private val tokenMutex = Mutex()
    @Volatile private var cachedToken: String? = null
    @Volatile private var tokenExpiresAtMs: Long = 0L
    @Volatile private var cachedAppId: String? = null

    private val msgSeqByMsgId = ConcurrentHashMap<String, AtomicInteger>()
    private val lastSeq = AtomicLong(-1L)
    @Volatile private var sessionId: String? = null
    @Volatile private var botSelfId: String? = null
    @Volatile private var botSelfName: String? = null

    @Volatile private var runnerJob: Job? = null
    @Volatile private var activeWs: WebSocket? = null

    fun start(
        cfg: QqBotConfig,
        scope: CoroutineScope,
        onStatus: (QqRuntimeStatus) -> Unit,
        onMessage: suspend (QqIncomingMessage) -> Unit,
    ) {
        stop()
        runnerJob = scope.launch {
            var attempt = 0
            while (isActive) {
                try {
                    onStatus(
                        QqRuntimeStatus(
                            state = if (attempt == 0) QqConnectionState.CONNECTING else QqConnectionState.RECONNECTING,
                            protocolMode = QqProtocolMode.OFFICIAL_BOT,
                            selfId = botSelfId,
                            selfName = botSelfName,
                            detail = "Fetching token & gateway URL…",
                            updatedAtMs = System.currentTimeMillis(),
                        )
                    )
                    val token = ensureAccessToken(cfg)
                    val gatewayObj = apiCall(cfg, "GET", "/gateway", null, token)
                    val wssUrl = gatewayObj["url"]?.jsonPrimitive?.contentOrNull
                        ?: error("Gateway URL missing in /gateway response")

                    val reason = runGatewaySession(cfg, wssUrl, scope, onStatus, onMessage)
                    attempt++
                    val backoff = computeBackoffMs(attempt)
                    onStatus(
                        QqRuntimeStatus(
                            state = QqConnectionState.RECONNECTING,
                            protocolMode = QqProtocolMode.OFFICIAL_BOT,
                            selfId = botSelfId,
                            selfName = botSelfName,
                            detail = "Gateway disconnected ($reason); reconnecting in ${backoff / 1000}s",
                            updatedAtMs = System.currentTimeMillis(),
                        )
                    )
                    delay(backoff)
                } catch (t: Throwable) {
                    if (!isActive) break
                    attempt++
                    val backoff = computeBackoffMs(attempt)
                    val msg = redactSecret(t.message ?: t::class.simpleName ?: "error", cfg)
                    Log.w(tag, "Gateway cycle failed: $msg")
                    onStatus(
                        QqRuntimeStatus(
                            state = QqConnectionState.ERROR,
                            protocolMode = QqProtocolMode.OFFICIAL_BOT,
                            selfId = botSelfId,
                            selfName = botSelfName,
                            detail = "$msg (retrying in ${backoff / 1000}s)",
                            updatedAtMs = System.currentTimeMillis(),
                        )
                    )
                    delay(backoff)
                }
            }
        }
    }

    fun stop() {
        runCatching { runnerJob?.cancel() }
        runnerJob = null
        runCatching { activeWs?.close(1000, "stopped") }
        activeWs = null
    }

    private suspend fun runGatewaySession(
        cfg: QqBotConfig,
        wssUrl: String,
        scope: CoroutineScope,
        onStatus: (QqRuntimeStatus) -> Unit,
        onMessage: suspend (QqIncomingMessage) -> Unit,
    ): String = suspendCancellableCoroutine { cont ->
        var heartbeatJob: Job? = null
        val req = Request.Builder().url(wssUrl).build()
        val ws = wsClient.newWebSocket(
            req,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    activeWs = webSocket
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val frame = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
                    val op = frame["op"]?.jsonPrimitive?.intOrNull ?: return
                    frame["s"]?.jsonPrimitive?.longOrNull?.let { seq ->
                        lastSeq.set(seq)
                    }
                    when (op) {
                        OP_HELLO -> {
                            val intervalMs = (frame["d"] as? JsonObject)
                                ?.get("heartbeat_interval")?.jsonPrimitive?.longOrNull
                                ?: 30_000L
                            heartbeatJob?.cancel()
                            heartbeatJob = scope.launch {
                                val tok = runCatching { ensureAccessToken(cfg) }.getOrNull()
                                if (tok != null) {
                                    val sid = sessionId
                                    val seq = lastSeq.get()
                                    val authPayload = if (!sid.isNullOrBlank() && seq >= 0L) {
                                        buildResumePayload(tok, sid, seq)
                                    } else {
                                        buildIdentifyPayload(tok, cfg.officialIntentsPreset.bitmask)
                                    }
                                    webSocket.send(authPayload)
                                }
                                while (isActive) {
                                    delay(intervalMs.coerceIn(5_000L, 60_000L))
                                    val seqNow = lastSeq.get()
                                    val hb = buildJsonObject {
                                        put("op", OP_HEARTBEAT)
                                        if (seqNow >= 0L) put("d", seqNow) else put("d", JsonNull)
                                    }.toString()
                                    if (!webSocket.send(hb)) break
                                }
                            }
                        }
                        OP_DISPATCH -> {
                            val eventType = frame["t"]?.jsonPrimitive?.contentOrNull.orEmpty()
                            val eventId = frame["id"]?.jsonPrimitive?.contentOrNull
                            val d = frame["d"] as? JsonObject ?: return
                            when (eventType) {
                                "READY" -> {
                                    sessionId = d["session_id"]?.jsonPrimitive?.contentOrNull
                                    val user = d["user"] as? JsonObject
                                    botSelfId = user?.get("id")?.jsonPrimitive?.contentOrNull
                                    botSelfName = user?.get("username")?.jsonPrimitive?.contentOrNull
                                    onStatus(
                                        QqRuntimeStatus(
                                            state = QqConnectionState.CONNECTED,
                                            protocolMode = QqProtocolMode.OFFICIAL_BOT,
                                            selfId = botSelfId,
                                            selfName = botSelfName,
                                            detail = "Official QQ Gateway ready (${botSelfName ?: cfg.officialAppId})",
                                            updatedAtMs = System.currentTimeMillis(),
                                        )
                                    )
                                }
                                "RESUMED" -> {
                                    onStatus(
                                        QqRuntimeStatus(
                                            state = QqConnectionState.CONNECTED,
                                            protocolMode = QqProtocolMode.OFFICIAL_BOT,
                                            selfId = botSelfId,
                                            selfName = botSelfName,
                                            detail = "Official QQ Gateway resumed",
                                            updatedAtMs = System.currentTimeMillis(),
                                        )
                                    )
                                }
                                else -> {
                                    val parsed = parseDispatchEvent(eventType, eventId, d)
                                    if (parsed != null) {
                                        scope.launch { onMessage(parsed) }
                                    }
                                }
                            }
                        }
                        OP_RECONNECT -> {
                            webSocket.close(4000, "server requested reconnect")
                        }
                        OP_INVALID_SESSION -> {
                            val resumable = frame["d"]?.jsonPrimitive?.booleanOrNull == true
                            if (!resumable) {
                                sessionId = null
                                lastSeq.set(-1L)
                            }
                            webSocket.close(4001, "invalid session")
                        }
                    }
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    heartbeatJob?.cancel()
                    activeWs = null
                    if (cont.isActive) cont.resume("closed $code $reason".trim())
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    heartbeatJob?.cancel()
                    activeWs = null
                    if (cont.isActive) cont.resume(t.message ?: t::class.simpleName ?: "ws failure")
                }
            }
        )
        cont.invokeOnCancellation {
            heartbeatJob?.cancel()
            runCatching { ws.cancel() }
        }
    }

    suspend fun sendText(
        target: QqChatTarget,
        text: String,
        replyToMessageId: String? = null,
    ): JsonObject {
        val cfg = configProvider()
        val token = ensureAccessToken(cfg)
        val seq = nextMsgSeq(replyToMessageId)
        return when (target) {
            is QqChatTarget.OfficialC2C -> {
                val body = buildJsonObject {
                    put("content", text)
                    put("msg_type", 0)
                    if (!replyToMessageId.isNullOrBlank()) {
                        put("msg_id", replyToMessageId)
                        put("msg_seq", seq)
                    }
                }
                apiCall(cfg, "POST", "/v2/users/${target.userOpenId}/messages", body, token)
            }
            is QqChatTarget.OfficialGroup -> {
                val body = buildJsonObject {
                    put("content", text)
                    put("msg_type", 0)
                    if (!replyToMessageId.isNullOrBlank()) {
                        put("msg_id", replyToMessageId)
                        put("msg_seq", seq)
                    }
                }
                apiCall(cfg, "POST", "/v2/groups/${target.groupOpenId}/messages", body, token)
            }
            is QqChatTarget.OfficialGuildChannel -> {
                val body = buildJsonObject {
                    put("content", text)
                    if (!replyToMessageId.isNullOrBlank()) put("msg_id", replyToMessageId)
                }
                apiCall(cfg, "POST", "/channels/${target.channelId}/messages", body, token)
            }
            is QqChatTarget.OfficialGuildDm -> {
                val body = buildJsonObject {
                    put("content", text)
                    if (!replyToMessageId.isNullOrBlank()) put("msg_id", replyToMessageId)
                }
                apiCall(cfg, "POST", "/dms/${target.guildId}/messages", body, token)
            }
            else -> error("Unsupported target for Official QQ Bot: ${target.chatKey}")
        }
    }

    suspend fun sendPhoto(
        target: QqChatTarget,
        file: File,
        caption: String? = null,
        replyToMessageId: String? = null,
    ): JsonObject {
        val cfg = configProvider()
        val token = ensureAccessToken(cfg)
        return when (target) {
            is QqChatTarget.OfficialC2C -> {
                val b64 = Base64.getEncoder().encodeToString(file.readBytes())
                val uploadRes = apiCall(
                    cfg,
                    "POST",
                    "/v2/users/${target.userOpenId}/files",
                    buildJsonObject {
                        put("file_type", 1)
                        put("file_data", b64)
                        put("srv_send_msg", false)
                    },
                    token,
                )
                val fileInfo = uploadRes["file_info"]?.jsonPrimitive?.contentOrNull
                    ?: error("Missing file_info from /v2/users/files")
                val seq = nextMsgSeq(replyToMessageId)
                apiCall(
                    cfg,
                    "POST",
                    "/v2/users/${target.userOpenId}/messages",
                    buildJsonObject {
                        put("msg_type", 7)
                        put("media", buildJsonObject { put("file_info", fileInfo) })
                        if (!caption.isNullOrBlank()) put("content", caption)
                        if (!replyToMessageId.isNullOrBlank()) {
                            put("msg_id", replyToMessageId)
                            put("msg_seq", seq)
                        }
                    },
                    token,
                )
            }
            is QqChatTarget.OfficialGroup -> {
                val b64 = Base64.getEncoder().encodeToString(file.readBytes())
                val uploadRes = apiCall(
                    cfg,
                    "POST",
                    "/v2/groups/${target.groupOpenId}/files",
                    buildJsonObject {
                        put("file_type", 1)
                        put("file_data", b64)
                        put("srv_send_msg", false)
                    },
                    token,
                )
                val fileInfo = uploadRes["file_info"]?.jsonPrimitive?.contentOrNull
                    ?: error("Missing file_info from /v2/groups/files")
                val seq = nextMsgSeq(replyToMessageId)
                apiCall(
                    cfg,
                    "POST",
                    "/v2/groups/${target.groupOpenId}/messages",
                    buildJsonObject {
                        put("msg_type", 7)
                        put("media", buildJsonObject { put("file_info", fileInfo) })
                        if (!caption.isNullOrBlank()) put("content", caption)
                        if (!replyToMessageId.isNullOrBlank()) {
                            put("msg_id", replyToMessageId)
                            put("msg_seq", seq)
                        }
                    },
                    token,
                )
            }
            is QqChatTarget.OfficialGuildChannel -> {
                sendGuildMultipartImage("/channels/${target.channelId}/messages", file, caption, replyToMessageId, cfg, token)
            }
            is QqChatTarget.OfficialGuildDm -> {
                sendGuildMultipartImage("/dms/${target.guildId}/messages", file, caption, replyToMessageId, cfg, token)
            }
            else -> error("Unsupported target for Official QQ Bot: ${target.chatKey}")
        }
    }

    private suspend fun sendGuildMultipartImage(
        path: String,
        file: File,
        caption: String?,
        replyToMessageId: String?,
        cfg: QqBotConfig,
        token: String,
    ): JsonObject = withContext(Dispatchers.IO) {
        val mp = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file_image", file.name, file.asRequestBody("image/png".toMediaType()))
        if (!caption.isNullOrBlank()) mp.addFormDataPart("content", caption)
        if (!replyToMessageId.isNullOrBlank()) mp.addFormDataPart("msg_id", replyToMessageId)
        val req = Request.Builder()
            .url("${apiBase(cfg)}$path")
            .header("Authorization", "QQBot $token")
            .post(mp.build())
            .build()
        executeRequest(req, cfg)
    }

    suspend fun verifyCredentials(): JsonObject {
        val cfg = configProvider()
        val token = ensureAccessToken(cfg, forceRefresh = true)
        return apiCall(cfg, "GET", "/users/@me", null, token)
    }

    private suspend fun ensureAccessToken(cfg: QqBotConfig, forceRefresh: Boolean = false): String {
        val now = System.currentTimeMillis()
        val existing = cachedToken
        if (!forceRefresh &&
            existing != null &&
            cachedAppId == cfg.officialAppId &&
            now + 60_000L < tokenExpiresAtMs
        ) {
            return existing
        }
        return tokenMutex.withLock {
            val nowLocked = System.currentTimeMillis()
            val cur = cachedToken
            if (!forceRefresh &&
                cur != null &&
                cachedAppId == cfg.officialAppId &&
                nowLocked + 60_000L < tokenExpiresAtMs
            ) {
                return@withLock cur
            }
            val body = buildJsonObject {
                put("appId", cfg.officialAppId.trim())
                put("clientSecret", cfg.officialAppSecret.trim())
            }.toString()
            val req = Request.Builder()
                .url("https://bots.qq.com/app/getAppAccessToken")
                .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            val resp = executeRequest(req, cfg)
            val tok = resp["access_token"]?.jsonPrimitive?.contentOrNull
                ?: error("getAppAccessToken response missing access_token")
            val expiresSec = resp["expires_in"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 7200L
            cachedToken = tok
            cachedAppId = cfg.officialAppId
            tokenExpiresAtMs = System.currentTimeMillis() + expiresSec * 1000L
            tok
        }
    }

    private suspend fun apiCall(
        cfg: QqBotConfig,
        method: String,
        path: String,
        body: JsonObject?,
        token: String,
    ): JsonObject = withContext(Dispatchers.IO) {
        val builder = Request.Builder()
            .url("${apiBase(cfg)}$path")
            .header("Authorization", "QQBot $token")
            .header("X-Union-Appid", cfg.officialAppId.trim())
        if (method == "GET") {
            builder.get()
        } else {
            val payload = (body ?: buildJsonObject {}).toString()
            builder.method(method, payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
        }
        executeRequest(builder.build(), cfg)
    }

    private suspend fun executeRequest(req: Request, cfg: QqBotConfig): JsonObject =
        suspendCancellableCoroutine { cont ->
            val call = httpClient.newCall(req)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) {
                        cont.resumeWithException(IOException(redactSecret(e.message, cfg), e.cause))
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    val raw = response.use { it.body?.string().orEmpty() }
                    val parsed = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
                    if (!response.isSuccessful) {
                        val apiCode = parsed?.get("code")?.jsonPrimitive?.intOrNull
                        val msg = redactSecret(
                            parsed?.get("message")?.jsonPrimitive?.contentOrNull ?: raw.ifBlank { response.message },
                            cfg,
                        )
                        if (cont.isActive) {
                            cont.resumeWithException(QqOfficialApiException(response.code, apiCode, msg))
                        }
                        return
                    }
                    if (cont.isActive) {
                        cont.resume(parsed ?: buildJsonObject {})
                    }
                }
            })
        }

    private fun apiBase(cfg: QqBotConfig): String =
        if (cfg.officialSandbox) "https://sandbox.api.sgroup.qq.com" else "https://api.sgroup.qq.com"

    private fun nextMsgSeq(msgId: String?): Int {
        if (msgId.isNullOrBlank()) return 1
        if (msgSeqByMsgId.size > 512) msgSeqByMsgId.clear()
        return msgSeqByMsgId.getOrPut(msgId) { AtomicInteger(0) }.incrementAndGet()
    }

    private fun redactSecret(s: String?, cfg: QqBotConfig): String {
        var out = s.orEmpty()
        if (cfg.officialAppSecret.isNotBlank()) out = out.replace(cfg.officialAppSecret, "***")
        val tok = cachedToken
        if (!tok.isNullOrBlank()) out = out.replace(tok, "***")
        return out
    }

    private fun computeBackoffMs(attempt: Int): Long {
        val shift = (attempt - 1).coerceIn(0, 6)
        return (5_000L shl shift).coerceAtMost(120_000L)
    }

    companion object {
        private const val OP_DISPATCH = 0
        private const val OP_HEARTBEAT = 1
        private const val OP_IDENTIFY = 2
        private const val OP_RESUME = 6
        private const val OP_RECONNECT = 7
        private const val OP_INVALID_SESSION = 9
        private const val OP_HELLO = 10

        internal fun buildIdentifyPayload(token: String, intents: Int): String = buildJsonObject {
            put("op", OP_IDENTIFY)
            put("d", buildJsonObject {
                put("token", "QQBot $token")
                put("intents", intents)
                put("shard", buildJsonArray {
                    add(kotlinx.serialization.json.JsonPrimitive(0))
                    add(kotlinx.serialization.json.JsonPrimitive(1))
                })
                put("properties", buildJsonObject {
                    put("\$os", "android")
                    put("\$browser", "rikkahub")
                    put("\$device", "rikkahub")
                })
            })
        }.toString()

        internal fun buildResumePayload(token: String, sessionId: String, seq: Long): String = buildJsonObject {
            put("op", OP_RESUME)
            put("d", buildJsonObject {
                put("token", "QQBot $token")
                put("session_id", sessionId)
                put("seq", seq)
            })
        }.toString()

        internal fun parseDispatchEvent(
            eventType: String,
            eventId: String?,
            d: JsonObject,
        ): QqIncomingMessage? {
            val msgId = d["id"]?.jsonPrimitive?.contentOrNull ?: return null
            val rawContent = d["content"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val cleanedText = stripMentionTags(rawContent)
            val attachments = parseAttachments(d["attachments"] as? kotlinx.serialization.json.JsonArray)
            val author = d["author"] as? JsonObject

            return when (eventType) {
                "C2C_MESSAGE_CREATE" -> {
                    val userOpenId = author?.get("user_openid")?.jsonPrimitive?.contentOrNull
                        ?: author?.get("id")?.jsonPrimitive?.contentOrNull
                        ?: return null
                    QqIncomingMessage(
                        messageId = msgId,
                        target = QqChatTarget.OfficialC2C(userOpenId),
                        senderId = userOpenId,
                        text = cleanedText,
                        isGroup = false,
                        mentionedBot = true,
                        attachments = attachments,
                        eventId = eventId ?: "qq:$msgId",
                    )
                }
                "GROUP_AT_MESSAGE_CREATE" -> {
                    val groupOpenId = d["group_openid"]?.jsonPrimitive?.contentOrNull ?: return null
                    val memberOpenId = author?.get("member_openid")?.jsonPrimitive?.contentOrNull
                        ?: author?.get("id")?.jsonPrimitive?.contentOrNull
                        ?: return null
                    QqIncomingMessage(
                        messageId = msgId,
                        target = QqChatTarget.OfficialGroup(groupOpenId),
                        senderId = memberOpenId,
                        text = cleanedText,
                        isGroup = true,
                        mentionedBot = true,
                        attachments = attachments,
                        eventId = eventId ?: "qq:$msgId",
                    )
                }
                "AT_MESSAGE_CREATE", "MESSAGE_CREATE" -> {
                    if (author?.get("bot")?.jsonPrimitive?.booleanOrNull == true) return null
                    val channelId = d["channel_id"]?.jsonPrimitive?.contentOrNull ?: return null
                    val senderId = author?.get("id")?.jsonPrimitive?.contentOrNull ?: return null
                    val senderName = author?.get("username")?.jsonPrimitive?.contentOrNull.orEmpty()
                    QqIncomingMessage(
                        messageId = msgId,
                        target = QqChatTarget.OfficialGuildChannel(channelId),
                        senderId = senderId,
                        senderName = senderName,
                        text = cleanedText,
                        isGroup = true,
                        mentionedBot = eventType == "AT_MESSAGE_CREATE",
                        attachments = attachments,
                        eventId = eventId ?: "qq:$msgId",
                    )
                }
                "DIRECT_MESSAGE_CREATE" -> {
                    if (author?.get("bot")?.jsonPrimitive?.booleanOrNull == true) return null
                    val guildId = d["guild_id"]?.jsonPrimitive?.contentOrNull ?: return null
                    val senderId = author?.get("id")?.jsonPrimitive?.contentOrNull ?: return null
                    val senderName = author?.get("username")?.jsonPrimitive?.contentOrNull.orEmpty()
                    QqIncomingMessage(
                        messageId = msgId,
                        target = QqChatTarget.OfficialGuildDm(guildId),
                        senderId = senderId,
                        senderName = senderName,
                        text = cleanedText,
                        isGroup = false,
                        mentionedBot = true,
                        attachments = attachments,
                        eventId = eventId ?: "qq:$msgId",
                    )
                }
                else -> null
            }
        }

        internal fun stripMentionTags(text: String): String =
            text.replace(Regex("""<@!?\w+>"""), "").trim()

        private fun parseAttachments(arr: kotlinx.serialization.json.JsonArray?): List<QqAttachment> {
            if (arr == null) return emptyList()
            return arr.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val rawUrl = obj["url"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                val url = if (rawUrl.startsWith("//")) "https:$rawUrl" else rawUrl
                val contentType = obj["content_type"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val fileName = obj["filename"]?.jsonPrimitive?.contentOrNull
                val kind = when {
                    contentType.startsWith("image/") -> QqAttachmentKind.IMAGE
                    contentType.startsWith("audio/") -> QqAttachmentKind.AUDIO
                    contentType.startsWith("video/") -> QqAttachmentKind.VIDEO
                    else -> QqAttachmentKind.FILE
                }
                QqAttachment(
                    kind = kind,
                    url = url,
                    fileName = fileName,
                    contentType = contentType.ifBlank { null },
                    sizeBytes = obj["size"]?.jsonPrimitive?.longOrNull,
                )
            }
        }
    }
}
