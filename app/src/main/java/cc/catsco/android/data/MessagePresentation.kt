package cc.catsco.android.data

import cc.catsco.core.Attachment
import cc.catsco.core.ChatMessage
import cc.catsco.core.LiveTimelineMessages
import cc.catsco.core.MessageQuote
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.IdentityHashMap

data class MessagePlanStep(val text: String, val status: String)

data class MessageWorkStep(
    val id: String,
    val kind: String,
    val name: String,
    val input: String = "",
    val summary: String = "",
    val result: String? = null,
    val error: Boolean = false,
    val status: String = "",
    val children: List<MessageWorkStep> = emptyList(),
    val description: String = "",
    val failureReason: String = "",
)

data class MessageTurn(
    val key: String,
    val senderId: String,
    val senderName: String,
    val assistant: Boolean,
    val steps: List<MessageWorkStep>,
    val plan: List<MessagePlanStep>,
    val progress: List<String>,
    val text: List<String>,
    val files: List<Attachment>,
    val executionState: String,
    val streaming: Boolean,
    val messageId: Long = 0,
    val quote: MessageQuote? = null,
    val sourceMessageIds: Set<Long> = emptySet(),
    val pendingDelivery: Boolean = false,
    val followup: Boolean = false,
) {
    val hasProcess get() = steps.isNotEmpty() || plan.isNotEmpty()
    val hasOutput get() = text.isNotEmpty() || files.isNotEmpty()
}

private val processTypes = setOf("thinking", "reasoning", "assistant_text", "tool_use", "tool_call", "tool_result", "runtime_plan", "process")
private val mediaTypes = setOf("image", "file", "attachment", "audio", "voice", "video")
private val assistantRoles = setOf("assistant", "agent")
private val replyStreamKinds = setOf("stream_delta", "text", "assistant_text")

internal fun decodedJson(value: Any?): Any? = if (value is String) {
    runCatching { JSONObject(value) }.getOrNull() ?: runCatching { JSONArray(value) }.getOrNull() ?: value
} else value

private fun jsonObject(value: Any?): JSONObject = decodedJson(value) as? JSONObject ?: JSONObject()

private fun displayValue(value: Any?): String = when (value) {
    null, JSONObject.NULL -> ""
    is JSONObject -> value.toString(2)
    is JSONArray -> value.toString(2)
    else -> value.toString()
}

internal class MessageFields(val raw: JSONObject) {
    val metadata = jsonObject(raw.opt("metadata"))
    val topic = raw.first("topic_id", "topic")
    val replyTo = raw.optLong("reply_to")
    val executionState = metadata.first("execution_state", "executionState")
        .ifBlank { raw.first("_execution_state", "execution_state") }
    val createdAt by lazy(LazyThreadSafetyMode.NONE) {
        raw.optString("created_at").takeIf(String::isNotBlank)?.let {
            runCatching { Instant.parse(it).epochSecond }.getOrNull()
        }
    }
}

private fun messageBlocks(message: ChatMessage, fields: MessageFields): List<JSONObject> {
    val raw = fields.raw
    val metadata = fields.metadata
    val stored = message.blocks.map(::jsonObject)
    val blocks = stored.ifEmpty {
        val content = jsonObject(raw.opt("content"))
        listOf(when {
            message.kind == "stream_delta" -> JSONObject().put("type", "text").put("text", message.text)
                .put("presentation_role", message.presentationRole)
            message.kind == "runtime_plan" -> JSONObject().put("type", "runtime_plan")
                .put("payload", content.optJSONObject("payload") ?: raw.optJSONObject("payload") ?: content)
            content.first("type").isNotBlank() -> content
            message.kind in setOf("tool_use", "tool_call") -> JSONObject().put("type", "tool_use")
                .put("id", metadata.first("id", "tool_call_id", "tool_use_id"))
                .put("name", message.text).put("input", decodedJson(metadata.opt("input")))
            message.kind == "tool_result" -> JSONObject().put("type", "tool_result")
                .put("tool_use_id", metadata.first("tool_use_id", "tool_call_id", "id"))
                .put("content", message.text).put("is_error", metadata.optBoolean("is_error"))
            message.kind in setOf("thinking", "reasoning") -> JSONObject().put("type", "thinking").put("thinking", message.text)
            message.kind in mediaTypes -> JSONObject().put("type", message.kind).put("payload", content.optJSONObject("payload") ?: raw.optJSONObject("payload") ?: content)
            else -> JSONObject().put("type", if (message.kind in processTypes) "assistant_text" else "text").put("text", message.text)
        })
    }
    return blocks.map { block ->
        val normalized = JSONObject(block.toString())
        if (normalized.isNull("metadata")) normalized.put("metadata", metadata)
        if (normalized.optString("type") == "tool_call") normalized.put("type", "tool_use")
        if (normalized.optString("type") == "text" && (normalized.optString("presentation_role") == "process" || metadata.optString("presentation_role") == "process" || normalized.optString("text").trimStart().startsWith("AI文本:"))) {
            normalized.put("type", "assistant_text").put("text", normalized.optString("text").trimStart().removePrefix("AI文本:").trimStart())
        }
        normalized
    }
}

/** A conversation owns one cache. A revised message invalidates its decoded blocks and turn. */
internal class MessagePresentationCache {
    internal val records = IdentityHashMap<ChatMessage, Pair<MessageFields, List<JSONObject>>>()
    internal var groups = emptyMap<String, CachedMessageTurn>()
    internal var liveReply: LiveReplyProjection? = null
}

internal data class CachedMessageTurn(val messages: List<ChatMessage>, val assistant: Boolean,
    val quote: MessageQuote?, val followup: Boolean, val turn: MessageTurn)

internal class LiveReplyProjection(
    private val timeline: LiveTimelineMessages,
    private val source: ChatMessage,
    private val fields: MessageFields,
    private val turns: List<MessageTurn>,
    private val turnIndex: Int,
    private val currentUser: String,
    private val senderNames: Map<String, String>,
    private val agentIds: Set<String>,
    private val followups: Set<Long>,
) {
    fun update(messages: List<ChatMessage>, user: String, names: Map<String, String>, agents: Set<String>, followupIds: Set<Long>): List<MessageTurn>? {
        if (messages !is LiveTimelineMessages || timeline.settled !== messages.settled ||
            timeline.live.size != messages.live.size || currentUser != user || senderNames != names || agentIds != agents || followups != followupIds) return null
        if ((1 until timeline.live.size).any { timeline.live[it] !== messages.live[it] }) return null
        val next = messages.live.first()
        if (next.copy(text = source.text, raw = source.raw) != source) return null
        val nextFields = MessageFields(jsonObject(next.raw))
        if (fields.topic != nextFields.topic || fields.replyTo != nextFields.replyTo || fields.createdAt != nextFields.createdAt ||
            fields.executionState != nextFields.executionState || !next.isPlainStreamText(nextFields)) return null
        val turn = turns[turnIndex]
        val updated = turn.copy(text = turn.text.dropLast(1) + next.text)
        return object : AbstractList<MessageTurn>() {
            override val size = turns.size
            override fun get(index: Int) = if (index == turnIndex) updated else turns[index]
        }
    }
}

private fun ChatMessage.isPlainStreamText(fields: MessageFields): Boolean =
    kind == "stream_delta" && streaming && sequence == 0L && blocks.isEmpty() && attachments.isEmpty() && text.isNotBlank() &&
        presentationRole != "process" && fields.metadata.optString("presentation_role") != "process" &&
        !text.trimStart().startsWith("AI文本:") && fields.metadata.objects("attachments").isEmpty()

/** Display projection of the desktop message grouping. Raw history stays intact. */
fun presentMessages(messages: List<ChatMessage>, currentUser: String, agentIds: Set<String>,
    senderNames: Map<String, String> = emptyMap(), followupMessageIds: Set<Long> = emptySet()): List<MessageTurn> {
    return projectMessages(messages, currentUser, agentIds, senderNames, followupMessageIds, MessagePresentationCache())
}

internal fun projectMessages(messages: List<ChatMessage>, currentUser: String, agentIds: Set<String>,
    senderNames: Map<String, String>, localFollowups: Set<Long>, cache: MessagePresentationCache): List<MessageTurn> {
    cache.liveReply?.update(messages, currentUser, senderNames, agentIds, localFollowups)?.let { return it }
    cache.liveReply = null
    val fields = IdentityHashMap<ChatMessage, MessageFields>(messages.size)
    val followupMessageIds = localFollowups.toMutableSet()
    val quotedMessages = HashMap<Long, ChatMessage>()
    val blocks = messages.associate { message ->
        val (decoded, parsed) = cache.records.getOrPut(message) {
            val record = MessageFields(jsonObject(message.raw))
            record to messageBlocks(message, record)
        }
        fields[message] = decoded
        if (message.sequence > 0L) {
            quotedMessages.putIfAbsent(message.sequence, message)
            if (message.senderId == currentUser && decoded.metadata.optBoolean("task_followup")) followupMessageIds.add(message.sequence)
        }
        message.key to parsed
    }
    cache.records.keys.retainAll(fields.keys)
    fun assistant(message: ChatMessage): Boolean {
        if (message.senderId == currentUser) return false
        val decoded = fields.getValue(message)
        return message.kind == "stream_delta" || message.senderId in agentIds || decoded.metadata.first("role", "sender_type") in assistantRoles ||
            decoded.raw.optString("role") == "assistant" || blocks[message.key].orEmpty().any { it.optString("type") in processTypes }
    }
    val groups = mutableListOf<MutableList<ChatMessage>>()
    messages.filter { it.kind != "runtime_plan" }.forEach { message ->
        val acrossFollowup = groups.lastOrNull()?.last()?.sequence in followupMessageIds
        val prior = if (acrossFollowup && message.turnId.isNotBlank()) {
            groups.asReversed().firstOrNull { it.last().sequence !in followupMessageIds }
        } else groups.lastOrNull()
        val previous = prior?.lastOrNull()
        val priorTurn = prior?.asReversed()?.firstOrNull { it.turnId.isNotBlank() }?.turnId.orEmpty()
        val sameTurn = priorTurn.isNotBlank() && priorTurn == message.turnId
        val turnConflict = priorTurn.isNotBlank() && message.turnId.isNotBlank() && priorTurn != message.turnId
        val priorFields = previous?.let(fields::getValue)
        val nextFields = fields.getValue(message)
        val priorTopic = priorFields?.topic.orEmpty()
        val nextTopic = nextFields.topic
        val topicConflict = priorTopic.isNotBlank() && nextTopic.isNotBlank() && priorTopic != nextTopic
        val hasProcess = prior.orEmpty().any { entry -> blocks[entry.key].orEmpty().any { it.optString("type") in processTypes } } || blocks[message.key].orEmpty().any { it.optString("type") in processTypes }
        val gap = if (acrossFollowup || sameTurn || hasProcess) null else {
            val earlier = priorFields?.createdAt
            val later = nextFields.createdAt
            if (earlier != null && later != null) later - earlier else null
        }
        val replyConflict = !hasProcess && (nextFields.replyTo > 0 || (priorFields?.replyTo ?: 0) > 0)
        val continuesReply = if (acrossFollowup) sameTurn else sameTurn || hasProcess || gap in 0L..90L
        if (previous != null && assistant(message) && assistant(previous) && previous.senderId == message.senderId && !turnConflict && !topicConflict && !replyConflict && continuesReply) {
            prior.add(message)
        } else groups.add(mutableListOf(message))
    }
    val humanBoundary = groups.indexOfLast { it.last().senderId == currentUser && it.last().sequence !in followupMessageIds }
    val humanSequence = groups.getOrNull(humanBoundary)?.last()?.sequence ?: 0
    messages.filter { it.kind == "runtime_plan" }.forEach { plan ->
        if (maxOf(plan.afterSequence, plan.sequence) < humanSequence) return@forEach
        val index = groups.indexOfLast { group ->
            val turn = group.asReversed().firstOrNull { it.turnId.isNotBlank() }?.turnId.orEmpty()
            group.last().senderId == plan.senderId && assistant(group.last()) && (turn.isBlank() || plan.turnId.isBlank() || turn == plan.turnId)
        }
        if (index > humanBoundary) groups[index].add(plan)
        else if (index < 0 && (groups.isEmpty() || groups.last().last().senderId == currentUser)) groups.add(mutableListOf(plan))
    }
    val previousGroups = cache.groups
    val nextGroups = HashMap<String, CachedMessageTurn>(groups.size)
    val usedStreamKeys = HashSet<String>()
    val turns = groups.map { group ->
        val first = group.first()
        val isAssistant = assistant(first)
        val streamKey = if (isAssistant && first.kind in replyStreamKinds && first.streamId.isNotBlank()) {
            "stream:${first.senderId}:${first.streamId}".takeIf(usedStreamKeys::add)
        } else null
        // Keep the same timeline item when the persisted reply replaces its partial.
        val displayKey = streamKey ?: first.key
        val last = group.last()
        val finalMessage = group.lastOrNull { entry ->
            entry.sequence > 0 && blocks[entry.key].orEmpty().any { it.optString("type") == "text" }
        } ?: last
        val replyId = fields.getValue(finalMessage).replyTo
        val quote = if (replyId > 0) {
            val quoted = quotedMessages[replyId]
            MessageQuote(replyId, quoted?.senderName.orEmpty().ifBlank { senderNames[quoted?.senderId].orEmpty() }, quoted?.text ?: "较早的消息")
        } else null
        val followup = !isAssistant && first.sequence in followupMessageIds
        val cached = previousGroups[first.key]
        if (cached != null && cached.turn.key == displayKey && cached.assistant == isAssistant && cached.quote == quote && cached.followup == followup &&
            cached.messages.size == group.size && group.indices.all { cached.messages[it] === group[it] }) {
            nextGroups[first.key] = cached
            return@map cached.turn
        }
        val working = mutableListOf<JSONObject>()
        val output = mutableListOf<JSONObject>()
        val firstTool = group.indexOfFirst { entry -> blocks[entry.key].orEmpty().any { it.optString("type") == "tool_use" && it.optString("name") != "update_plan" } }
        group.forEachIndexed { index, message ->
            val source = blocks[message.key].orEmpty()
            val hasMedia = source.any { it.optString("type") in mediaTypes }
            source.forEach { original ->
                val block = if (isAssistant && firstTool >= 0 && index < firstTool && !hasMedia && original.optString("type") == "text") {
                    JSONObject(original.toString()).put("type", "assistant_text")
                } else original
                if (block.optString("type") in processTypes) working.add(block) else output.add(block)
            }
            if (!hasMedia) {
                (message.attachments + fields.getValue(message).metadata.objects("attachments").map(::attachment)).forEach { file ->
                    output.add(JSONObject().put("type", "file").put("payload", jsonObject(file.raw)))
                }
            }
        }
        val trace = workingTrace(working)
        val state = group.asReversed().firstNotNullOfOrNull { message ->
            fields.getValue(message).executionState.takeIf(String::isNotBlank)
        }.orEmpty()
        MessageTurn(
            displayKey, last.senderId, group.lastOrNull { it.senderName.isNotBlank() }?.senderName.orEmpty(), isAssistant,
            trace.first, trace.second,
            working.filter { it.optString("type") == "assistant_text" }.map { it.first("text", "content") }.filter(String::isNotBlank),
            output.filter { it.optString("type") == "text" }.map { it.first("text", "content") }.filter(String::isNotBlank),
            output.filter { it.optString("type") in mediaTypes }
                .map { attachment(it.optJSONObject("payload") ?: it).withImageHint(it.optString("type")) }
                .filter { it.url.isNotBlank() }.distinctBy { it.url },
            state, group.any { it.streaming }, finalMessage.sequence, quote,
            sourceMessageIds = group.map { it.sequence }.filter { it > 0 }.toSet(), followup = followup,
        ).also { nextGroups[first.key] = CachedMessageTurn(group, isAssistant, quote, followup, it) }
    }
    cache.groups = nextGroups
    if (messages is LiveTimelineMessages) {
        val stream = messages.live.first()
        val streamFields = fields.getValue(stream)
        if (stream.isPlainStreamText(streamFields) && messages.live.drop(1).all { it.kind == "runtime_plan" }) {
            val index = groups.indexOfLast { group -> group.any { it === stream } }
            if (index >= 0 && turns[index].assistant && turns[index].text.lastOrNull() == stream.text &&
                groups[index].dropWhile { it !== stream }.drop(1).none { message ->
                    blocks[message.key].orEmpty().any { it.optString("type") == "text" }
                }) {
                cache.liveReply = LiveReplyProjection(messages, stream, streamFields, turns, index, currentUser, senderNames, agentIds, localFollowups)
            }
        }
    }
    return turns
}

private fun planSteps(value: Any?): List<MessagePlanStep> {
    val objectValue = jsonObject(value)
    val candidates = listOf(objectValue.opt("steps"), objectValue.opt("plan"), objectValue.optJSONObject("payload")?.opt("steps"), objectValue.optJSONObject("payload")?.opt("plan"), objectValue.optJSONObject("plan")?.opt("steps"))
    val array = candidates.mapNotNull { decodedJson(it) as? JSONArray }.firstOrNull { it.length() > 0 } ?: return emptyList()
    return (0 until array.length()).mapNotNull { index ->
        val item = array.opt(index)
        val text = if (item is String) item else jsonObject(item).first("text", "step", "title", "name", "label", "description")
        if (text.isBlank()) null else MessagePlanStep(text, when (jsonObject(item).first("status", "state").lowercase()) {
            "completed", "complete", "done", "完成", "已完成" -> "completed"
            "in_progress", "in-progress", "running", "进行中" -> "in_progress"
            else -> "pending"
        })
    }
}

private fun resultPlan(value: Any?): List<MessagePlanStep> = displayValue(value).lineSequence().mapNotNull { line ->
    val match = Regex("^\\s*\\d+[.)、]?\\s*(已完成|完成|进行中|待处理|pending|in_progress|completed|done)\\s*[-:：]\\s*(.+)$", RegexOption.IGNORE_CASE).find(line) ?: return@mapNotNull null
    val item = JSONObject().put("steps", JSONArray().put(JSONObject().put("text", match.groupValues[2]).put("status", match.groupValues[1])))
    planSteps(item).singleOrNull()
}.toList()

/** Only interpret execution metadata, never status-like text inside command output. */
internal fun toolResultFailed(block: JSONObject): Boolean {
    if (block.optBoolean("is_error") || jsonObject(block.opt("metadata")).optBoolean("is_error")) return true
    val value = block.opt("content") ?: block.opt("text")
    if (value is JSONObject) {
        return value.optBoolean("is_error") || value.optBoolean("timed_out") ||
            value.first("status").lowercase() in setOf("failed", "error", "timed_out", "timeout") ||
            value.opt("exit_code")?.toString()?.toIntOrNull()?.let { it != 0 } == true
    }
    val text = (value as? String)?.trimStart() ?: return false
    if (!text.startsWith("Command completed\n") && !text.startsWith("Command completed\r\n")) return false
    val header = text.lineSequence().drop(1).takeWhile {
        !it.trim().matches(Regex("(?:stdout|stderr|output):.*", RegexOption.IGNORE_CASE)) && it.isNotBlank()
    }.toList()
    return header.any { line ->
        val key = line.substringBefore(':').trim()
        val field = line.substringAfter(':', "").trim()
        key == "status" && field in setOf("failed", "error", "timed_out", "timeout") ||
            key == "exit_code" && field.toIntOrNull()?.let { it != 0 } == true
    }
}

private fun toolFailureReason(value: Any?): String {
    val decoded = decodedJson(value)
    if (decoded is JSONObject) {
        return decoded.first("message", "stderr", "error").ifBlank {
            decoded.opt("exit_code")?.toString()?.toIntOrNull()?.let { "退出码 $it" }.orEmpty()
        }.take(240)
    }
    val text = displayValue(value).trim()
    val stderr = Regex("(?m)^stderr:\\s*\\n?([\\s\\S]*)").find(text)?.groupValues?.get(1)?.trim()
    if (!stderr.isNullOrBlank() && stderr !in setOf("(empty)", "（空）")) return stderr.lineSequence().first().take(240)
    val exit = Regex("(?m)^exit_code:\\s*(-?\\d+)\\s*$").find(text)?.groupValues?.get(1)
    return if (exit != null) "退出码 $exit" else text.lineSequence().firstOrNull().orEmpty().take(240)
}

private fun workingTrace(blocks: List<JSONObject>): Pair<List<MessageWorkStep>, List<MessagePlanStep>> {
    val steps = mutableListOf<MessageWorkStep>()
    val pending = mutableMapOf<String, Int>()
    val hidden = mutableSetOf<String>()
    var hiddenWithoutId = false
    var plan = emptyList<MessagePlanStep>()
    blocks.forEachIndexed { offset, block ->
        val type = block.optString("type")
        val id = if (type == "tool_result") block.first("tool_use_id", "tool_call_id", "id") else block.first("id", "tool_use_id", "tool_call_id")
        val metadata = jsonObject(block.opt("metadata"))
        val input = decodedJson(block.opt("input"))
        val subagent = metadata.first("subagent_id").ifBlank { jsonObject(input).first("subagent_id") }.ifBlank { id.takeIf { it.startsWith("subagent:") }.orEmpty() }
        if (subagent.isNotBlank()) {
            val priorIndex = steps.indexOfFirst { it.kind == "subagent" && it.id == subagent }
            val prior = steps.getOrNull(priorIndex) ?: MessageWorkStep(subagent, "subagent", metadata.first("subagent_name", "display_name").ifBlank { jsonObject(input).first("subagent_name", "display_name").ifBlank { "子 Agent" } })
            val error = type == "tool_result" && toolResultFailed(block)
            val result = block.opt("content") ?: block.opt("text")
            val child = MessageWorkStep(
                id = "sub-$offset",
                kind = if (type == "tool_result") "result" else "thinking",
                name = if (type == "tool_result") "执行结果" else "任务",
                input = displayValue(input),
                result = displayValue(result).takeIf(String::isNotBlank),
                summary = block.first("thinking", "text", "content"),
                error = error,
                failureReason = if (error) toolFailureReason(result) else "",
            )
            val updated = prior.copy(children = prior.children + child, error = prior.error || error,
                status = metadata.first("subagent_status", "status").ifBlank { if (type == "tool_result") if (error) "failed" else "completed" else prior.status })
            if (priorIndex >= 0) steps[priorIndex] = updated else steps.add(updated)
            return@forEachIndexed
        }
        when (type) {
            "runtime_plan" -> planSteps(block.opt("payload")).takeIf { it.isNotEmpty() }?.let { plan = it }
            "thinking", "reasoning", "process" -> steps.add(MessageWorkStep("step-$offset", "thinking", "思考", summary = block.first("thinking", "text", "content")))
            "tool_use" -> {
                val name = block.optString("name").ifBlank { "工具调用" }
                if (name in setOf("send_text", "send_file")) {
                    if (id.isNotBlank()) hidden.add(id) else hiddenWithoutId = true
                    return@forEachIndexed
                }
                if (id.isNotBlank()) pending[id] = steps.size
                val inputFields = input as? JSONObject
                val purpose = sequenceOf("description", "task", "task_description")
                    .mapNotNull { inputFields?.opt(it) as? String }
                    .firstOrNull { it.isNotBlank() }?.trim().orEmpty()
                val target = when (input) {
                    is String -> input
                    is JSONObject -> sequenceOf("command", "file_path", "pattern", "query", "path", "url", "content")
                        .mapNotNull { input.opt(it) as? String }
                        .firstOrNull { it.isNotBlank() }
                        ?: input.keys().asSequence().mapNotNull { input.opt(it) as? String }.firstOrNull { it.isNotBlank() }
                    else -> null
                }
                steps.add(MessageWorkStep(
                    id = "step-$offset", kind = "tool", name = name,
                    input = displayValue(input),
                    summary = target.orEmpty().trim().let { if (it.length > 160) it.take(160) + "…" else it },
                    description = purpose.ifBlank { metadata.first("description") },
                ))
            }
            "tool_result" -> {
                if (id in hidden || (id.isBlank() && hiddenWithoutId)) {
                    if (id.isBlank()) hiddenWithoutId = false
                    return@forEachIndexed
                }
                val index = pending.remove(id) ?: if (id.isBlank()) steps.indexOfFirst { it.kind == "tool" && it.result == null }.takeIf { it >= 0 } else null
                val value = block.opt("content") ?: block.opt("text")
                val error = toolResultFailed(block)
                val reason = if (error) toolFailureReason(value) else ""
                if (index != null) {
                    steps[index] = steps[index].copy(
                        result = displayValue(value), error = error,
                        status = if (error) "failed" else "completed", failureReason = reason,
                    )
                } else {
                    steps.add(MessageWorkStep(
                        id = "step-$offset", kind = "result", name = if (error) "工具错误" else "工具结果",
                        result = displayValue(value), error = error, failureReason = reason,
                    ))
                }
            }
        }
    }
    var toolPlan = emptyList<MessagePlanStep>()
    steps.filter { it.name == "update_plan" }.forEach { step ->
        val updated = planSteps(step.input).ifEmpty { resultPlan(step.result) }
        if (updated.isNotEmpty() && !step.error) toolPlan = updated
    }
    return steps.filterNot { it.name == "update_plan" && !it.error && (planSteps(it.input).isNotEmpty() || resultPlan(it.result).isNotEmpty()) } to plan.ifEmpty { toolPlan }
}

fun attachmentDescription(file: Attachment): String {
    val raw = jsonObject(file.raw)
    val extension = file.name.substringAfterLast('.', "").uppercase().take(12)
    val type = extension.ifBlank { file.mime.substringAfter('/').substringBefore(';').uppercase() }
    val bytes = listOf("size", "file_size", "size_bytes", "content_length").firstNotNullOfOrNull { key -> raw.opt(key)?.toString()?.toLongOrNull()?.takeIf { it >= 0 } }
    val size = when {
        bytes == null -> ""
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> String.format(java.util.Locale.ROOT, "%.1f KB", bytes / 1024.0)
        else -> String.format(java.util.Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024))
    }
    return listOf(type, size).filter(String::isNotBlank).joinToString(" · ")
}
