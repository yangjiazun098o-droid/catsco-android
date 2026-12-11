package cc.catsco.android.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Base64
import cc.catsco.core.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal data class VoiceDraftAudio(val pcm: ByteArray, val insertedText: String)
private val localAttachmentId = Regex("[0-9a-f-]{36}")

private const val HistoryCacheBytes = 4 * 1024 * 1024
private const val HistoryCacheTopics = 40

class AccountStorage(context: Context) {
    private val prefs = context.getSharedPreferences("encrypted_workspace", Context.MODE_PRIVATE)
    private val voiceDrafts = File(context.noBackupFilesDir, "voice-drafts")
    private val attachmentDrafts = File(context.noBackupFilesDir, "attachment-drafts")
    private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
    private fun prefix(session: Session): String = digest("${session.server.value}\n${session.userId}") + ":"

    private companion object {
        // The activity and scheduled checker share a single key even on first use.
        val key: SecretKey by lazy {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            (store.getKey("catsco.workspace.v1", null) as? SecretKey) ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder("catsco.workspace.v1", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            }.generateKey()
        }
    }

    private fun encrypt(value: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
        val bytes = cipher.doFinal(value.toByteArray())
        return Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" + Base64.encodeToString(bytes, Base64.NO_WRAP)
    }

    fun write(session: Session, name: String, value: String) {
        check(prefs.edit().putString(prefix(session) + name, encrypt(value)).commit()) { "无法保存本机草稿。" }
    }

    internal fun saveHistory(session: Session, topic: String, syncedThrough: Long, messages: List<ChatMessage>) {
        val payload = JSONObject().put("history_synced_through", syncedThrough)
            .put("messages", JSONArray(messages.map { message ->
                JSONObject(message.raw).apply { if (message.kind == "runtime_plan") put("_after_sequence", message.afterSequence) }
            })).toString()
        val prefix = prefix(session)
        val messagePrefix = prefix + "messages:"
        val orderKey = prefix + "message-cache-order"
        val existing = prefs.all.filterKeys { it.startsWith(messagePrefix) }
        // Old installations have history entries without an ordering index.
        val candidates = linkedSetOf(topic).apply {
            addAll(prefs.getString(orderKey, "").orEmpty().lineSequence().filter(String::isNotEmpty))
            addAll(existing.keys.map { it.removePrefix(messagePrefix) })
        }
        val encrypted = encrypt(payload)
        val editor = prefs.edit()
        var remaining = HistoryCacheBytes
        val kept = mutableListOf<String>()
        for (candidate in candidates) {
            val name = messagePrefix + candidate
            val value = (if (candidate == topic) encrypted else existing[name] as? String) ?: continue
            if (kept.size < HistoryCacheTopics && value.length <= remaining) {
                kept.add(candidate)
                remaining -= value.length
                if (candidate == topic) editor.putString(name, value)
            } else editor.remove(name)
        }
        check(editor.putString(orderKey, kept.joinToString("\n")).commit()) { "无法保存本机会话缓存。" }
    }

    fun read(session: Session, name: String): String? {
        val raw = prefs.getString(prefix(session) + name, null) ?: return null
        return runCatching {
            val parts = raw.split(':', limit = 2)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)))
            String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)))
        }.getOrNull()
    }

    fun draft(session: Session, topic: String): ComposerDraft {
        val value = read(session, "draft:$topic")?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return ComposerDraft()
        val quote = value.optJSONObject("quote")?.takeIf { it.optLong("message_id") > 0 }?.let {
            MessageQuote(it.optLong("message_id"), it.optString("sender_name"), it.optString("text"))
        }
        return ComposerDraft(value.optString("text"), value.objects("files").map(::attachment), value.optString("client_id"), value.optString("fingerprint"), value.optString("pending_agent"), quote,
            taskTitle = value.optString("task_title"), taskCreationId = value.optString("task_creation_id"), followup = value.optBoolean("task_followup"),
            pendingAttachments = value.objects("pending_attachments").mapNotNull {
                val id = it.optString("id")
                if (localAttachmentId.matches(id)) LocalAttachmentDraft(id, it.optString("name"), it.optString("mime")) else null
            })
    }

    fun saveDraft(session: Session, topic: String, draft: ComposerDraft) = saveDrafts(session, mapOf(topic to draft))

    internal fun saveDrafts(session: Session, drafts: Map<String, ComposerDraft>) {
        val editor = prefs.edit()
        val prefix = prefix(session)
        drafts.forEach { (topic, draft) -> editor.putString("${prefix}draft:$topic", encrypt(encodeDraft(draft))) }
        check(editor.commit()) { "无法保存本机草稿。" }
    }

    private fun encodeDraft(draft: ComposerDraft) = JSONObject()
        .put("text", draft.text).put("files", JSONArray(draft.attachments.map { JSONObject(it.raw) }))
        .put("client_id", draft.clientId).put("fingerprint", draft.fingerprint).put("pending_agent", draft.pendingTaskAgent)
        .put("task_title", draft.taskTitle).put("task_creation_id", draft.taskCreationId).put("task_followup", draft.followup)
        .put("quote", draft.quote?.let { JSONObject().put("message_id", it.messageId).put("sender_name", it.senderName).put("text", it.text) })
        .put("pending_attachments", JSONArray(draft.pendingAttachments.map {
            JSONObject().put("id", it.id).put("name", it.name).put("mime", it.mime)
        })).toString()

    private fun attachmentDraftDir(session: Session) = File(attachmentDrafts, prefix(session).removeSuffix(":"))

    internal fun attachmentDraftFile(session: Session, draft: LocalAttachmentDraft): File {
        require(localAttachmentId.matches(draft.id))
        return File(attachmentDraftDir(session), draft.id)
    }

    internal fun stageAttachmentDraft(session: Session, draft: LocalAttachmentDraft, input: InputStream, limit: Long, checkActive: () -> Unit) {
        val file = AtomicFile(attachmentDraftFile(session, draft))
        val output = file.startWrite()
        try {
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var total = 0L
            while (true) {
                checkActive()
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                require(total <= limit) { "文件超过 ${limit / (1024 * 1024)} MB。" }
                output.write(buffer, 0, count)
            }
            file.finishWrite(output)
        } catch (failure: Exception) {
            file.failWrite(output)
            throw failure
        }
    }

    internal fun removeAttachmentDraft(session: Session, draft: LocalAttachmentDraft) =
        AtomicFile(attachmentDraftFile(session, draft)).delete()

    private fun voiceDraftDir(session: Session) = File(voiceDrafts, prefix(session).removeSuffix(":"))
    private fun voiceDraftFile(session: Session, topic: String) = AtomicFile(File(voiceDraftDir(session), digest(topic)))

    internal fun hasVoiceDraft(session: Session, topic: String): Boolean = voiceDraftFile(session, topic).baseFile.isFile

    internal fun saveVoiceDraft(session: Session, topic: String, draft: VoiceDraftAudio) {
        require(draft.pcm.size in 1..VoiceDraftMaxBytes)
        val transcript = draft.insertedText.toByteArray()
        val data = ByteBuffer.allocate(Int.SIZE_BYTES + transcript.size + draft.pcm.size)
            .putInt(transcript.size).put(transcript).put(draft.pcm).array()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, key)
            updateAAD((prefix(session) + topic).toByteArray())
        }
        val file = voiceDraftFile(session, topic)
        val output = file.startWrite()
        try {
            output.write(cipher.iv)
            output.write(cipher.doFinal(data))
            file.finishWrite(output)
        } catch (error: Exception) {
            file.failWrite(output)
            throw error
        }
    }

    internal fun loadVoiceDraft(session: Session, topic: String): VoiceDraftAudio? {
        if (!hasVoiceDraft(session, topic)) return null
        val encrypted = voiceDraftFile(session, topic).readFully()
        val ivSize = 12
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, encrypted, 0, ivSize))
            updateAAD((prefix(session) + topic).toByteArray())
        }
        val data = ByteBuffer.wrap(cipher.doFinal(encrypted, ivSize, encrypted.size - ivSize))
        val textSize = data.int
        check(textSize in 0 until data.remaining()) { "无法读取语音草稿。" }
        val text = ByteArray(textSize).also(data::get).toString(Charsets.UTF_8)
        return VoiceDraftAudio(ByteArray(data.remaining()).also(data::get), text)
    }

    internal fun removeVoiceDraft(session: Session, topic: String) {
        voiceDraftFile(session, topic).delete()
        check(!hasVoiceDraft(session, topic)) { "无法移除本机录音。" }
    }

    fun workspace(session: Session): Workspace = cachedWorkspace(session) ?: Workspace()

    fun lastTaskEmployeeId(session: Session): String = read(session, "new-task:last-employee").orEmpty()

    fun saveLastTaskEmployeeId(session: Session, id: String) = write(session, "new-task:last-employee", id)

    fun cachedWorkspace(session: Session): Workspace? {
        val value = read(session, "workspace")?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return null
        return Workspace(
            value.objects("employees").map {
                Employee(it.optString("id"), it.optString("name"), false, it.optBoolean("owner"), it.optString("description"),
                    if (it.has("cloud") && !it.isNull("cloud")) it.optBoolean("cloud") else null,
                    it.optLong("createdAt"), it.optLong("addedAt"), it.optString("avatarUrl"), it.optString("username"))
            }.prioritizedForTasks(),
            value.objects("conversations").map { Conversation(it.optString("id"), it.optString("name"), it.optString("preview"), false, it.optString("date"), it.optString("agentId"), it.optBoolean("task"), it.optString("projectId"), notificationsMuted = it.optBoolean("notifications_muted"),
                historyHidden = it.opt("history_hidden") as? Boolean) },
        )
    }

    fun saveWorkspace(session: Session, workspace: Workspace) = write(session, "workspace", JSONObject()
        .put("employees", JSONArray(workspace.employees.map {
            JSONObject().put("id", it.id).put("name", it.name).put("owner", it.owner).put("description", it.description)
                .put("cloud", it.cloud ?: JSONObject.NULL).put("createdAt", it.createdAt).put("addedAt", it.addedAt)
                .put("avatarUrl", it.avatarUrl).put("username", it.username)
        }))
        .put("conversations", JSONArray(workspace.conversations.map {
            JSONObject().put("id", it.id).put("name", it.name).put("preview", it.preview).put("date", it.date)
                .put("agentId", it.agentId).put("task", it.task).put("projectId", it.projectId)
                .put("notifications_muted", it.notificationsMuted)
                .put("history_hidden", it.historyHidden)
        })).toString())

    fun clear(session: Session) {
        val prefix = prefix(session)
        val editor = prefs.edit()
        prefs.all.keys.filter { it.startsWith(prefix) }.forEach(editor::remove)
        check(editor.commit()) { "无法清除本机资料。" }
        clearVoiceDrafts(session)
        clearAttachmentDrafts(session)
    }

    internal fun clearOfflineData(session: Session, includeDrafts: Boolean) {
        val prefix = prefix(session)
        val editor = prefs.edit()
        for (key in prefs.all.keys) {
            if (!key.startsWith(prefix)) continue
            val name = key.removePrefix(prefix)
            if (name == "workspace" || name == "message-cache-order" || name.startsWith("messages:") ||
                (includeDrafts && (name.startsWith("draft:") || name.startsWith("module-draft:")))) {
                editor.remove(key)
            }
        }
        check(editor.commit()) { "无法清除本机缓存。" }
        if (includeDrafts) {
            clearVoiceDrafts(session)
            clearAttachmentDrafts(session)
        }
    }

    private fun clearVoiceDrafts(session: Session) {
        voiceDraftDir(session).listFiles()?.forEach { check(it.delete() || !it.exists()) { "无法移除本机录音。" } }
    }

    private fun clearAttachmentDrafts(session: Session) {
        attachmentDraftDir(session).listFiles()?.forEach {
            check(it.delete() || !it.exists()) { "无法移除本机附件。" }
        }
    }

    internal fun removeHistory(session: Session, topic: String) {
        check(prefs.edit().remove(prefix(session) + "messages:$topic").commit()) { "无法清除本机会话缓存。" }
    }
}

fun attachment(json: JSONObject): Attachment = Attachment(
    json.first("name", "title", "filename").ifBlank { "附件" }, json.first("url", "download_url", "file_url"),
    json.first("mime_type", "mime").ifBlank { "application/octet-stream" }, json.toString(),
)

internal fun Attachment.withImageHint(type: String): Attachment =
    if (type == "image" && mime == "application/octet-stream") copy(mime = "image/*") else this

fun chatMessage(raw: JSONObject): ChatMessage {
    val metadata = raw.optJSONObject("metadata") ?: runCatching { JSONObject(raw.optString("metadata")) }.getOrDefault(JSONObject())
    val content = raw.opt("content")
    val transportKind = raw.first("type", "msg_type")
    val streamEvent = metadata.optString("stream_event")
    val streamId = metadata.first("stream_id").ifBlank { raw.optString("_stream_id") }.trim()
    val runId = raw.first("run_id", "runId").ifBlank { metadata.first("run_id", "runId") }
    val turnId = metadata.first("turn_id", "turnId", "response_id", "responseId").ifBlank { runId }
    if (transportKind == "stream_delta" || streamEvent == "delta") {
        val fragment = when (content) {
            is String -> content
            is JSONObject -> content.opt("text") as? String ?: ""
            else -> ""
        }
        return ChatMessage(0, raw.first("from_uid", "from").removePrefix("usr"),
            raw.first("from_name", "sender_name"), fragment, "stream_delta", streamId, streamEvent,
            raw = raw.toString(), turnId = turnId, presentationRole = metadata.optString("presentation_role"), runId = runId)
    }
    val decoded = when (content) {
        is JSONObject -> content
        is String -> runCatching { JSONObject(content) }.getOrNull()
        else -> null
    }
    fun decodedBlocks(value: Any?): List<JSONObject> = when (value) {
        is JSONArray -> value.objects()
        is String -> runCatching { JSONArray(value).objects() }.getOrDefault(emptyList())
        else -> emptyList()
    }
    val blocks = decodedBlocks(raw.opt("content_blocks")).ifEmpty {
        decodedBlocks(decoded?.opt("content_blocks")).ifEmpty {
            decodedBlocks(decoded?.opt("contentBlocks")).ifEmpty { decoded?.objects("blocks").orEmpty() }
        }
    }
    val files = blocks.filter { it.optString("type") in setOf("image", "file", "audio", "video") }
        .map { attachment(it.optJSONObject("payload") ?: it).withImageHint(it.optString("type")) }
        .filter { it.url.isNotBlank() }.toMutableList()
    val workingTypes = setOf("thinking", "tool_use", "tool_call", "tool_result", "assistant_text", "reasoning", "runtime_plan")
    val explicitKind = transportKind.ifBlank { decoded?.optString("type").orEmpty().ifBlank { "text" } }
    val planPayload = decoded?.optJSONObject("payload") ?: raw.optJSONObject("payload")
    val hasPlan = listOf(decoded?.opt("steps"), decoded?.opt("plan"), planPayload?.opt("steps"), planPayload?.opt("plan"), decoded?.optJSONObject("plan")?.opt("steps"))
        .any { (decodedJson(it) as? JSONArray)?.length()?.let { count -> count > 0 } == true }
    val kind = if (hasPlan) "runtime_plan" else if (blocks.isNotEmpty() && blocks.none { it.optString("type") == "text" }) {
        blocks.firstOrNull { it.optString("type") in workingTypes }?.optString("type") ?: explicitKind
    } else explicitKind
    if (kind in setOf("image", "file", "audio", "video")) {
        val file = attachment(decoded?.optJSONObject("payload") ?: raw.optJSONObject("payload") ?: decoded ?: raw)
            .withImageHint(kind)
        if (file.url.isNotBlank()) files.add(file)
    }
    val text = when {
        blocks.isNotEmpty() -> blocks.filter { it.optString("type") == "text" || it.optString("type") in workingTypes }
            .joinToString("\n\n") { block ->
                when (block.optString("type")) {
                    "thinking", "reasoning" -> block.first("thinking", "text", "content")
                    "tool_use", "tool_call" -> block.first("name", "text", "content")
                    else -> block.first("text", "content", "summary")
                }
            }
        decoded != null -> decoded.first("text", "content", "summary", "title").ifBlank { decoded.optJSONObject("payload")?.first("text", "summary").orEmpty() }
        content is String -> content
        else -> ""
    }
    return ChatMessage(
        listOf(raw.optLong("seq_id"), raw.optLong("id"), raw.optLong("seq")).firstOrNull { it > 0 } ?: 0,
        raw.first("from_uid", "from").removePrefix("usr"), raw.first("from_name", "sender_name"), text,
        kind, streamId, streamEvent,
        raw.optString("client_msg_id"), files, raw.toString(),
        turnId = turnId.ifBlank { streamId },
        revision = maxOf(decoded?.optLong("revision") ?: 0, planPayload?.optLong("revision") ?: 0),
        blocks = blocks.map(JSONObject::toString),
        afterSequence = raw.optLong("_after_sequence"),
        runId = runId,
    )
}
