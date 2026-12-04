package me.rerere.rikkahub.data.qq

import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.rikkahub.utils.NetworkChangeMonitor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.File
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * OneBot v11 transport client supporting both Forward WebSocket (client -> NapCat/Lagrange)
 * and Reverse WebSocket (NapCat/Lagrange -> embedded [OneBotReverseWsServer]).
 */
class OneBotV11Client {
    private val tag = "OneBotV11Client"
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

    private val wsClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()
        .also { NetworkChangeMonitor.register(it) }

    private val pendingEchoes = ConcurrentHashMap<String, CompletableDeferred<JsonObject>>()

    @Volatile private var forwardWs: WebSocket? = null
    @Volatile private var reverseServer: OneBotReverseWsServer? = null
    @Volatile private var runnerJob: Job? = null
    @Volatile private var activeMode: QqProtocolMode? = null
    @Volatile private var selfId: Long? = null
    @Volatile private var selfNickname: String? = null

    fun start(
        cfg: QqBotConfig,
        scope: CoroutineScope,
        onStatus: (QqRuntimeStatus) -> Unit,
        onMessage: suspend (QqIncomingMessage) -> Unit,
    ) {
        stop()
        activeMode = cfg.protocolMode
        when (cfg.protocolMode) {
            QqProtocolMode.ONEBOT_FORWARD_WS -> startForward(cfg, scope, onStatus, onMessage)
            QqProtocolMode.ONEBOT_REVERSE_WS -> startReverse(cfg, scope, onStatus, onMessage)
            QqProtocolMode.OFFICIAL_BOT -> Unit
        }
    }

    fun stop() {
        runCatching { runnerJob?.cancel() }
        runnerJob = null
        runCatching { forwardWs?.close(1000, "stopped") }
        forwardWs = null
        runCatching { reverseServer?.stop() }
        reverseServer = null
        pendingEchoes.values.forEach { it.cancel() }
        pendingEchoes.clear()
        activeMode = null
    }

    private fun startForward(
        cfg: QqBotConfig,
        scope: CoroutineScope,
        onStatus: (QqRuntimeStatus) -> Unit,
        onMessage: suspend (QqIncomingMessage) -> Unit,
    ) {
        runnerJob = scope.launch {
            var attempt = 0
            while (isActive) {
                val url = buildForwardUrl(cfg.oneBotWsUrl, cfg.oneBotAccessToken)
                onStatus(
                    QqRuntimeStatus(
                        state = if (attempt == 0) QqConnectionState.CONNECTING else QqConnectionState.RECONNECTING,
                        protocolMode = QqProtocolMode.ONEBOT_FORWARD_WS,
                        selfId = selfId?.toString(),
                        selfName = selfNickname,
                        detail = "Connecting to ${redactUrl(cfg.oneBotWsUrl)}",
                        updatedAtMs = System.currentTimeMillis(),
                    )
                )
                val closedSignal = kotlinx.coroutines.suspendCancellableCoroutine<String> { cont ->
                    val reqBuilder = Request.Builder().url(url)
                    if (cfg.oneBotAccessToken.isNotBlank()) {
                        reqBuilder.header("Authorization", "Bearer ${cfg.oneBotAccessToken}")
                    }
                    val ws = wsClient.newWebSocket(
                        reqBuilder.build(),
                        object : WebSocketListener() {
                            override fun onOpen(webSocket: WebSocket, response: Response) {
                                attempt = 0
                                forwardWs = webSocket
                                onStatus(
                                    QqRuntimeStatus(
                                        state = QqConnectionState.CONNECTED,
                                        protocolMode = QqProtocolMode.ONEBOT_FORWARD_WS,
                                        selfId = selfId?.toString(),
                                        selfName = selfNickname,
                                        detail = "OneBot Forward WS connected",
                                        updatedAtMs = System.currentTimeMillis(),
                                    )
                                )
                                scope.launch { refreshLoginInfo(onStatus) }
                            }

                            override fun onMessage(webSocket: WebSocket, text: String) {
                                scope.launch { handleRawFrame(text, onStatus, onMessage) }
                            }

                            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                                forwardWs = null
                                if (cont.isActive) cont.resume("closed ($code)")
                            }

                            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                                forwardWs = null
                                if (cont.isActive) cont.resume(t.message ?: t::class.simpleName ?: "failure")
                            }
                        }
                    )
                    cont.invokeOnCancellation { runCatching { ws.cancel() } }
                }
                if (!isActive) break
                attempt++
                val backoffMs = computeBackoffMs(attempt)
                onStatus(
                    QqRuntimeStatus(
                        state = QqConnectionState.RECONNECTING,
                        protocolMode = QqProtocolMode.ONEBOT_FORWARD_WS,
                        selfId = selfId?.toString(),
                        selfName = selfNickname,
                        detail = "Disconnected ($closedSignal); retrying in ${backoffMs / 1000}s",
                        updatedAtMs = System.currentTimeMillis(),
                    )
                )
                delay(backoffMs)
            }
        }
    }

    private fun startReverse(
        cfg: QqBotConfig,
        scope: CoroutineScope,
        onStatus: (QqRuntimeStatus) -> Unit,
        onMessage: suspend (QqIncomingMessage) -> Unit,
    ) {
        onStatus(
            QqRuntimeStatus(
                state = QqConnectionState.LISTENING,
                protocolMode = QqProtocolMode.ONEBOT_REVERSE_WS,
                detail = "Listening on ws://0.0.0.0:${cfg.oneBotReversePort}${cfg.oneBotReversePath}",
                updatedAtMs = System.currentTimeMillis(),
            )
        )
        val server = OneBotReverseWsServer(
            port = cfg.oneBotReversePort,
            expectedPath = cfg.oneBotReversePath,
            accessToken = cfg.oneBotAccessToken,
            scope = scope,
            onConnected = { remote ->
                onStatus(
                    QqRuntimeStatus(
                        state = QqConnectionState.CONNECTED,
                        protocolMode = QqProtocolMode.ONEBOT_REVERSE_WS,
                        selfId = selfId?.toString(),
                        selfName = selfNickname,
                        detail = "Client connected from $remote",
                        updatedAtMs = System.currentTimeMillis(),
                    )
                )
                scope.launch { refreshLoginInfo(onStatus) }
            },
            onDisconnected = { reason ->
                onStatus(
                    QqRuntimeStatus(
                        state = QqConnectionState.LISTENING,
                        protocolMode = QqProtocolMode.ONEBOT_REVERSE_WS,
                        selfId = selfId?.toString(),
                        selfName = selfNickname,
                        detail = "Client $reason; waiting on :${cfg.oneBotReversePort}${cfg.oneBotReversePath}",
                        updatedAtMs = System.currentTimeMillis(),
                    )
                )
            },
            onTextMessage = { frame ->
                handleRawFrame(frame, onStatus, onMessage)
            },
        )
        reverseServer = server
        try {
            server.start()
        } catch (t: Throwable) {
            onStatus(
                QqRuntimeStatus(
                    state = QqConnectionState.ERROR,
                    protocolMode = QqProtocolMode.ONEBOT_REVERSE_WS,
                    detail = "Reverse WS bind failed: ${t.message ?: t::class.simpleName}",
                    updatedAtMs = System.currentTimeMillis(),
                )
            )
        }
    }

    private suspend fun refreshLoginInfo(onStatus: (QqRuntimeStatus) -> Unit) {
        runCatching {
            val res = callAction("get_login_info", buildJsonObject {})
            val data = res["data"] as? JsonObject ?: return
            val id = data["user_id"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
            val nick = data["nickname"]?.jsonPrimitive?.contentOrNull
            if (id != null) selfId = id
            if (!nick.isNullOrBlank()) selfNickname = nick
            onStatus(
                QqRuntimeStatus(
                    state = QqConnectionState.CONNECTED,
                    protocolMode = activeMode,
                    selfId = selfId?.toString(),
                    selfName = selfNickname,
                    detail = "Logged in as ${selfNickname ?: "QQ"} (${selfId ?: "?"})",
                    updatedAtMs = System.currentTimeMillis(),
                )
            )
        }
    }

    private suspend fun handleRawFrame(
        raw: String,
        onStatus: (QqRuntimeStatus) -> Unit,
        onMessage: suspend (QqIncomingMessage) -> Unit,
    ) {
        val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return
        val echo = obj["echo"]?.jsonPrimitive?.contentOrNull
        if (!echo.isNullOrBlank()) {
            pendingEchoes.remove(echo)?.complete(obj)
            return
        }
        val frameSelfId = obj["self_id"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
        if (frameSelfId != null && selfId == null) {
            selfId = frameSelfId
            onStatus(
                QqRuntimeStatus(
                    state = QqConnectionState.CONNECTED,
                    protocolMode = activeMode,
                    selfId = frameSelfId.toString(),
                    selfName = selfNickname,
                    detail = "Connected (self_id=$frameSelfId)",
                    updatedAtMs = System.currentTimeMillis(),
                )
            )
        }
        val msg = OneBotV11Codec.parseMessageEvent(obj) ?: return
        onMessage(msg)
    }

    suspend fun sendText(target: QqChatTarget, text: String, replyToMessageId: String? = null): JsonObject {
        val segments = OneBotV11Codec.buildTextSegments(text, replyToMessageId)
        return when (target) {
            is QqChatTarget.OneBotPrivate -> callAction(
                "send_private_msg",
                buildJsonObject {
                    put("user_id", target.userId)
                    put("message", segments)
                },
            )
            is QqChatTarget.OneBotGroup -> callAction(
                "send_group_msg",
                buildJsonObject {
                    put("group_id", target.groupId)
                    put("message", segments)
                },
            )
            else -> error("Unsupported target for OneBot v11: ${target.chatKey}")
        }
    }

    suspend fun sendPhoto(
        target: QqChatTarget,
        file: File,
        caption: String? = null,
        replyToMessageId: String? = null,
    ): JsonObject {
        val b64 = Base64.getEncoder().encodeToString(file.readBytes())
        val segments = OneBotV11Codec.buildImageSegments(b64, caption, replyToMessageId)
        return when (target) {
            is QqChatTarget.OneBotPrivate -> callAction(
                "send_private_msg",
                buildJsonObject {
                    put("user_id", target.userId)
                    put("message", segments)
                },
            )
            is QqChatTarget.OneBotGroup -> callAction(
                "send_group_msg",
                buildJsonObject {
                    put("group_id", target.groupId)
                    put("message", segments)
                },
            )
            else -> error("Unsupported target for OneBot v11: ${target.chatKey}")
        }
    }

    suspend fun sendDocument(target: QqChatTarget, file: File, name: String = file.name): JsonObject {
        val uri = "file://${file.absolutePath}"
        return when (target) {
            is QqChatTarget.OneBotPrivate -> callAction(
                "upload_private_file",
                buildJsonObject {
                    put("user_id", target.userId)
                    put("file", uri)
                    put("name", name)
                },
            )
            is QqChatTarget.OneBotGroup -> callAction(
                "upload_group_file",
                buildJsonObject {
                    put("group_id", target.groupId)
                    put("file", uri)
                    put("name", name)
                },
            )
            else -> error("Unsupported target for OneBot v11: ${target.chatKey}")
        }
    }

    suspend fun resolveFileUrl(fileId: String): String? {
        val res = runCatching {
            callAction("get_file", buildJsonObject { put("file_id", fileId) }, timeoutMs = 15_000L)
        }.getOrNull() ?: return null
        val data = res["data"] as? JsonObject ?: return null
        return data["url"]?.jsonPrimitive?.contentOrNull
            ?: data["file"]?.jsonPrimitive?.contentOrNull
    }

    suspend fun callAction(
        action: String,
        params: JsonObject,
        timeoutMs: Long = 25_000L,
    ): JsonObject {
        val echo = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<JsonObject>()
        pendingEchoes[echo] = deferred
        val payload = OneBotV11Codec.buildActionRequest(action, params, echo)
        val sent = when (activeMode) {
            QqProtocolMode.ONEBOT_FORWARD_WS -> forwardWs?.send(payload) == true
            QqProtocolMode.ONEBOT_REVERSE_WS -> reverseServer?.sendText(payload) == true
            else -> false
        }
        if (!sent) {
            pendingEchoes.remove(echo)
            error("OneBot WebSocket is not connected")
        }
        return try {
            val resp = withTimeout(timeoutMs) { deferred.await() }
            val retcode = resp["retcode"]?.jsonPrimitive?.intOrNull ?: 0
            val status = resp["status"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (status == "failed" || retcode != 0) {
                val msg = resp["message"]?.jsonPrimitive?.contentOrNull
                    ?: resp["wording"]?.jsonPrimitive?.contentOrNull
                    ?: "retcode=$retcode"
                error("OneBot action $action failed: $msg")
            }
            resp
        } catch (t: Throwable) {
            pendingEchoes.remove(echo)
            throw t
        }
    }

    private fun buildForwardUrl(baseUrl: String, token: String): String {
        val trimmed = baseUrl.trim()
        if (token.isBlank() || trimmed.contains("access_token=")) return trimmed
        val sep = if ('?' in trimmed) '&' else '?'
        return "$trimmed${sep}access_token=${java.net.URLEncoder.encode(token, "UTF-8")}"
    }

    private fun redactUrl(url: String): String =
        url.replace(Regex("access_token=[^&]+"), "access_token=***")

    private fun computeBackoffMs(attempt: Int): Long {
        val shift = (attempt - 1).coerceIn(0, 6)
        return (5_000L shl shift).coerceAtMost(120_000L)
    }
}
