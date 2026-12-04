package me.rerere.rikkahub.service

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.qq.QqAttachment
import me.rerere.rikkahub.data.qq.QqAttachmentKind
import me.rerere.rikkahub.data.qq.QqBotGateway
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

private const val TAG = "QqInboundAttachments"
private const val QQ_INBOUND_SIZE_CAP_BYTES = 20L * 1024 * 1024
private const val QQ_INBOUND_INBOX_CAP_BYTES = 500L * 1024 * 1024

internal data class QqDownloadedAttachment(
    val attachment: QqAttachment,
    val savedPath: String?,
    val skipReason: String?,
)

private val downloadClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(5, TimeUnit.MINUTES)
        .followRedirects(true)
        .build()
}

internal fun qqInboxDirFor(context: Context, chatKey: String): File {
    val safeKey = chatKey.replace(Regex("[^A-Za-z0-9._-]"), "_")
    val shared = File("/sdcard/Download/qq_inbox/$safeKey")
    if (runCatching { shared.mkdirs(); shared.canWrite() }.getOrDefault(false)) {
        return shared
    }
    return File(context.cacheDir, "qq_inbox/$safeKey").apply { mkdirs() }
}

internal fun pruneQqInbox(inboxDir: File) {
    val cutoff = System.currentTimeMillis() - 24L * 60 * 60 * 1000
    inboxDir.listFiles()?.forEach { f -> if (f.isFile && f.lastModified() < cutoff) f.delete() }
    val allFiles = inboxDir.listFiles()?.filter { it.isFile }?.sortedBy { it.lastModified() } ?: return
    var total = allFiles.sumOf { it.length() }
    for (f in allFiles) {
        if (total <= QQ_INBOUND_INBOX_CAP_BYTES) break
        total -= f.length()
        f.delete()
    }
}

internal suspend fun downloadQqInboundAttachments(
    context: Context,
    gateway: QqBotGateway,
    chatKey: String,
    attachments: List<QqAttachment>,
): Pair<List<UIMessagePart.Image>, List<QqDownloadedAttachment>> {
    if (attachments.isEmpty()) return emptyList<UIMessagePart.Image>() to emptyList()
    val inboxDir = qqInboxDirFor(context, chatKey)
    pruneQqInbox(inboxDir)

    val images = mutableListOf<UIMessagePart.Image>()
    val downloaded = mutableListOf<QqDownloadedAttachment>()

    for ((idx, att) in attachments.withIndex()) {
        if (att.sizeBytes != null && att.sizeBytes > QQ_INBOUND_SIZE_CAP_BYTES) {
            val mb = att.sizeBytes / (1024.0 * 1024.0)
            downloaded += QqDownloadedAttachment(
                att,
                savedPath = null,
                skipReason = "exceeds 20 MB cap (${String.format(java.util.Locale.US, "%.1f", mb)} MB)",
            )
            continue
        }
        try {
            var url = att.url
            if (url.isNullOrBlank() && !att.fileId.isNullOrBlank()) {
                url = gateway.resolveOneBotFileUrl(att.fileId)
            }
            if (url.isNullOrBlank()) {
                downloaded += QqDownloadedAttachment(att, null, "no downloadable URL")
                continue
            }
            val defaultExt = when (att.kind) {
                QqAttachmentKind.IMAGE -> "jpg"
                QqAttachmentKind.AUDIO -> "ogg"
                QqAttachmentKind.VIDEO -> "mp4"
                QqAttachmentKind.FILE -> "bin"
            }
            val rawName = att.fileName?.takeIf { it.isNotBlank() }
                ?: "qq_${System.currentTimeMillis()}_$idx.$defaultExt"
            val safeName = rawName.replace(Regex("[^A-Za-z0-9._\\-\\u4E00-\\u9FFF]"), "_")
            val dest = uniqueQqFile(inboxDir, safeName)

            val ok = if (url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)) {
                downloadHttpFile(url, dest)
            } else {
                val local = File(url.removePrefix("file://"))
                if (local.exists() && local.isFile) {
                    local.copyTo(dest, overwrite = true)
                    true
                } else false
            }

            if (ok && dest.exists()) {
                if (att.kind == QqAttachmentKind.IMAGE) {
                    images += UIMessagePart.Image(url = "file://${dest.absolutePath}")
                }
                downloaded += QqDownloadedAttachment(att, savedPath = dest.absolutePath, skipReason = null)
            } else {
                downloaded += QqDownloadedAttachment(att, savedPath = null, skipReason = "download failed")
            }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            Log.w(TAG, "Failed downloading QQ attachment $idx", t)
            downloaded += QqDownloadedAttachment(att, savedPath = null, skipReason = t.message ?: "error")
        }
    }
    return images to downloaded
}

private suspend fun downloadHttpFile(url: String, dest: File): Boolean = withContext(Dispatchers.IO) {
    val req = Request.Builder().url(url).get().build()
    downloadClient.newCall(req).execute().use { resp ->
        if (!resp.isSuccessful) return@withContext false
        val body = resp.body ?: return@withContext false
        val len = body.contentLength()
        if (len > QQ_INBOUND_SIZE_CAP_BYTES) return@withContext false
        FileOutputStream(dest).use { out ->
            body.byteStream().use { input ->
                val buf = ByteArray(16 * 1024)
                var total = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > QQ_INBOUND_SIZE_CAP_BYTES) {
                        dest.delete()
                        return@withContext false
                    }
                    out.write(buf, 0, n)
                }
            }
        }
        true
    }
}

private fun uniqueQqFile(dir: File, name: String): File {
    var candidate = File(dir, name)
    if (!candidate.exists()) return candidate
    val dot = name.lastIndexOf('.')
    val stem = if (dot > 0) name.substring(0, dot) else name
    val ext = if (dot > 0) name.substring(dot) else ""
    var n = 1
    while (candidate.exists()) {
        candidate = File(dir, "${stem}_$n$ext")
        n++
    }
    return candidate
}

internal fun buildQqAttachmentNote(downloaded: List<QqDownloadedAttachment>): String {
    if (downloaded.isEmpty()) return ""
    return buildString {
        appendLine("[QQ Attachments]")
        downloaded.forEach { d ->
            val label = d.attachment.fileName ?: d.attachment.kind.name.lowercase()
            if (d.savedPath != null) {
                appendLine("- ${d.attachment.kind.name.lowercase()}: $label -> saved at ${d.savedPath}")
            } else {
                appendLine("- ${d.attachment.kind.name.lowercase()}: $label (not downloaded: ${d.skipReason ?: "unavailable"})")
            }
        }
    }.trimEnd()
}
