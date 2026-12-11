package cc.catsco.core

private const val LATEST_HISTORY_LIMIT = 50
private const val HISTORY_BACKFILL_LIMIT = 200

data class Attachment(val name: String, val url: String, val mime: String, val raw: String)

data class ChatMessage(
    val sequence: Long,
    val senderId: String,
    val senderName: String,
    val text: String,
    val kind: String = "text",
    val streamId: String = "",
    val streamEvent: String = "",
    val clientId: String = "",
    val attachments: List<Attachment> = emptyList(),
    val raw: String = "",
    val streaming: Boolean = false,
    val turnId: String = "",
    val revision: Long = 0,
    val blocks: List<String> = emptyList(),
    val afterSequence: Long = 0,
    val presentationRole: String = "",
    val runId: String = "",
) {
    val key: String get() = when { kind == "runtime_plan" -> "plan:$senderId"; kind == "stream_delta" -> "stream:$senderId:$streamId"; else -> "message:$sequence" }
}

/** The settled list is shared across stream frames until an HTTP or WebSocket record changes it. */
class LiveTimelineMessages internal constructor(
    val settled: List<ChatMessage>,
    val live: List<ChatMessage>,
) : AbstractList<ChatMessage>() {
    override val size get() = settled.size + live.size
    override fun get(index: Int): ChatMessage = if (index < settled.size) settled[index] else live[index - settled.size]

    override fun equals(other: Any?): Boolean =
        if (other is LiveTimelineMessages && settled === other.settled) live == other.live else super.equals(other)

    override fun hashCode(): Int = super.hashCode()
}

/** Merges HTTP history and socket echoes without replaying a finished stream. */
class MessageTimeline {
    private val records = mutableMapOf<Long, ChatMessage>()
    private var orderedRecords: List<ChatMessage>? = null
    private val streams = linkedMapOf<Pair<String, String>, ReplyStream>()
    private val finalized = mutableSetOf<Pair<String, String>>()
    private val plans = linkedMapOf<String, ChatMessage>()
    val messages: List<ChatMessage>
        get() {
            val retained = orderedRecords ?: records.values.sortedBy { it.sequence }.also { orderedRecords = it }
            if (streams.isEmpty() && plans.isEmpty()) return retained
            return LiveTimelineMessages(retained, buildList(streams.size + plans.size) {
                streams.values.forEach { add(it.snapshot()) }
                addAll(plans.values)
            })
        }
    var historySyncedThrough: Long = 0
        private set

    fun markHistorySyncedThrough(sequence: Long) {
        historySyncedThrough = maxOf(historySyncedThrough, sequence)
    }

    fun receive(message: ChatMessage) {
        if (message.streamEvent == "task_control") return
        if (message.kind == "runtime_plan") {
            val anchor = message.afterSequence.takeIf { it > 0 } ?: message.sequence.takeIf { it > 0 } ?: (records.keys.maxOrNull() ?: 0)
            val anchored = message.copy(afterSequence = anchor)
            val prior = plans[message.senderId]
            if (prior != null && prior.afterSequence > anchored.afterSequence) return
            if (prior != null && prior.turnId == message.turnId && prior.revision > message.revision) return
            plans[message.senderId] = anchored
            return
        }
        val stream = message.streamId
        val streamKey = message.senderId to stream
        if (message.kind == "stream_cancel" || message.streamEvent == "cancel") {
            if (stream.isNotEmpty()) { streams.remove(streamKey); finalized.add(streamKey) }
            return
        }
        if (message.kind == "stream_delta" || message.streamEvent == "delta") {
            if (stream.isBlank() || streamKey in finalized || message.text.isEmpty()) return
            val prior = streams[streamKey]
            if (prior == null) streams[streamKey] = ReplyStream(message)
            else prior.append(message)
            return
        }
        if (message.sequence <= 0) return
        if (stream.isNotEmpty() && message.kind in setOf("text", "assistant_text")) {
            finalized.add(streamKey)
            streams.remove(streamKey)
        }
        val stored = message.copy(streaming = false)
        if (records[message.sequence] != stored) {
            records[message.sequence] = stored
            orderedRecords = null
        }
    }

    fun merge(history: List<ChatMessage>) = history.sortedBy { it.sequence }.forEach(::receive)

    fun finishRunStreams(senderId: String, runId: String): Boolean {
        var changed = false
        for ((key, stream) in streams) {
            val frame = stream.frame
            if (frame.streaming && frame.senderId == senderId && frame.runId.ifBlank { frame.turnId } == runId) {
                stream.finish()
                finalized.add(key)
                changed = true
            }
        }
        return changed
    }

    /** Build the full string only when a frame is published to the UI. */
    private class ReplyStream(first: ChatMessage) {
        private val text = StringBuilder(first.text)
        private var dirty = false
        var frame = first.copy(streaming = true)
            private set

        fun append(next: ChatMessage) {
            text.append(next.text)
            frame = next.copy(
                streaming = true,
                senderName = next.senderName.ifBlank { frame.senderName },
                turnId = next.turnId.ifBlank { frame.turnId },
                presentationRole = next.presentationRole.ifBlank { frame.presentationRole },
                runId = next.runId.ifBlank { frame.runId },
            )
            dirty = true
        }

        fun snapshot(): ChatMessage {
            if (dirty) {
                frame = frame.copy(text = text.toString())
                dirty = false
            }
            return frame
        }

        fun finish() {
            frame = snapshot().copy(streaming = false)
        }
    }
}

data class MessageHistoryPage(val messages: List<ChatMessage>, val beforeId: Long, val hasMore: Boolean)

/** Reconnect the latest page to the last HTTP snapshot, even when live messages have arrived ahead of it. */
suspend fun loadLatestHistory(
    syncedThrough: Long,
    fetchPage: suspend (beforeId: Long, limit: Int) -> MessageHistoryPage,
): MessageHistoryPage {
    val latest = fetchPage(0, LATEST_HISTORY_LIMIT)
    if (syncedThrough <= 0 || !latest.hasMore || latest.beforeId <= syncedThrough) return latest

    val messages = latest.messages.toMutableList()
    var page = latest
    while (page.hasMore && page.beforeId > syncedThrough) {
        val older = fetchPage(page.beforeId, HISTORY_BACKFILL_LIMIT)
        check(!older.hasMore || older.beforeId in 1 until page.beforeId) { "消息同步暂未完成，请重试。" }
        messages.addAll(older.messages)
        page = older
    }
    return page.copy(messages = messages)
}

data class MessageQuote(val messageId: Long, val senderName: String, val text: String)

data class LocalAttachmentDraft(val id: String, val name: String, val mime: String)

data class ComposerDraft(
    val text: String = "",
    val attachments: List<Attachment> = emptyList(),
    val clientId: String = "",
    val fingerprint: String = "",
    val pendingTaskAgent: String = "",
    val quote: MessageQuote? = null,
    val taskTitle: String = "",
    val taskCreationId: String = "",
    val followup: Boolean = false,
    val pendingAttachments: List<LocalAttachmentDraft> = emptyList(),
)
