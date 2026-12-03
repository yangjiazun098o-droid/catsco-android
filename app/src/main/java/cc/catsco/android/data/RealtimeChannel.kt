package cc.catsco.android.data

import cc.catsco.core.Session
import kotlinx.coroutines.*
import okhttp3.*
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal enum class StopDispatch { Unavailable, Forwarded, AgentAccepted }

class RealtimeChannel(
    private val client: WebSocket.Factory,
    private val scope: CoroutineScope,
    private val onState: (String) -> Unit,
    private val onEvent: (JSONObject) -> Unit,
    private val onUnauthorized: () -> Unit,
) {
    @Volatile private var generation = 0
    @Volatile private var socket: WebSocket? = null
    private var retry: Job? = null
    @Volatile private var activeTopic = ""
    @Volatile private var connected = false
    internal val canSendControl get() = connected
    @Volatile private var runScopedStop = false
    private val pending = ConcurrentHashMap<String, CompletableDeferred<JSONObject>>()
    private val taskStops = ConcurrentHashMap<String, TaskStopReceipt>()

    private class TaskStopReceipt(val topic: String, val agentId: String, val runId: String) {
        val result = CompletableDeferred<String>()

        fun receive(data: JSONObject, metadata: JSONObject) {
            if (data.optString("topic") == topic && data.first("from_uid", "from").removePrefix("usr") == agentId &&
                metadata.optString("run_id") == runId && metadata.optString("control") == "task_control_result") {
                result.complete(metadata.optString("result"))
            }
        }
    }

    fun connect(session: Session) {
        disconnect()
        val epoch = generation
        fun deliver(block: () -> Unit) {
            scope.launch { if (epoch == generation) block() }
        }
        fun open(attempt: Int) {
            if (epoch != generation) return
            val handshakeId = UUID.randomUUID().toString()
            runScopedStop = false
            onState(if (attempt == 0) "连接中" else "正在重连")
            val request = Request.Builder().url(session.server.value + "/v0/channels")
                .header("Authorization", "Bearer ${session.token}").build()
            socket = client.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (epoch != generation) { webSocket.cancel(); return }
                    deliver {
                        connected = true
                        webSocket.send(JSONObject().put("hi", JSONObject().put("id", handshakeId).put("ver", "0.1.0")
                            .put("visibility", "visible").put("focused", true).put("active_topic", activeTopic)).toString())
                        onState("已连接")
                        onEvent(JSONObject().put("_type", "ws_open"))
                    }
                }
                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (epoch != generation || text.length > 8 * 1024 * 1024) return
                    val event = runCatching { JSONObject(text) }.getOrNull() ?: return
                    deliver {
                        val control = event.optJSONObject("ctrl")
                        if (control?.optInt("code") == 401) {
                            disconnect(); onUnauthorized()
                        } else {
                            control?.let {
                                if (it.optString("id") == handshakeId && it.optInt("code") in 200..299) {
                                    val features = it.optJSONObject("params")?.optJSONArray("features")
                                    runScopedStop = features != null && (0 until features.length()).any { index ->
                                        features.optString(index) == "run_scoped_stop.v1"
                                    }
                                }
                                pending.remove(it.optString("id"))?.let { waiter ->
                                    if (it.optInt("code") >= 400) waiter.completeExceptionally(ApiFailure(it.optInt("code"))) else waiter.complete(it)
                                }
                            }
                            val data = event.optJSONObject("data")
                            val metadata = data?.optJSONObject("metadata")
                            if (data != null && metadata?.optString("stream_event") == "task_control") {
                                taskStops[metadata.optString("stream_id")]?.receive(data, metadata)
                            }
                            onEvent(event)
                        }
                    }
                }
                private fun reconnect(webSocket: WebSocket) {
                    deliver {
                        if (socket === webSocket) {
                            val retryAttempt = if (connected) 0 else attempt
                            connected = false
                            pending.values.forEach { it.completeExceptionally(IllegalStateException("实时连接已断开，请刷新任务状态。")) }
                            pending.clear()
                            failTaskStops()
                            onState("正在重连")
                            retry?.cancel()
                            retry = scope.launch { delay((1L shl retryAttempt.coerceAtMost(5)) * 1000); open(retryAttempt + 1) }
                        }
                    }
                }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (response?.code == 401) deliver { disconnect(); onUnauthorized() } else reconnect(webSocket)
                }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = reconnect(webSocket)
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(if (code == 1005) 1000 else code, null)
                }
            })
        }
        open(0)
    }

    fun attention(topic: String) {
        activeTopic = topic
        socket?.send(JSONObject().put("note", JSONObject().put("what", "attention").put("visibility", "visible").put("focused", true).put("active_topic", topic)).toString())
    }

    fun read(topic: String, sequence: Long) {
        if (sequence > 0) socket?.send(JSONObject().put("note", JSONObject().put("topic", topic).put("what", "read").put("seq", sequence)).toString())
    }

    internal suspend fun stop(topic: String, agentId: String, expectedRunId: String): StopDispatch {
        val target = agentId.toLongOrNull()?.takeIf { it > 0 }
        if (!connected || target == null || expectedRunId.isEmpty()) return StopDispatch.Unavailable
        val dispatch = stopTask(topic, target, expectedRunId)
        if (dispatch != StopDispatch.Unavailable || !runScopedStop) return dispatch
        val id = UUID.randomUUID().toString()
        val waiter = CompletableDeferred<JSONObject>()
        pending[id] = waiter
        val metadata = JSONObject().put("stream_id", "cancel-$id").put("stream_event", "cancel").put("control", "interrupt")
        metadata.put("target_bot_uid", target).put("expected_run_id", expectedRunId)
        val message = JSONObject().put("pub", JSONObject().put("id", id).put("topic", topic).put("type", "stream_cancel")
            .put("msg_type", "stream_cancel").put("content", "").put("metadata", metadata))
        try {
            check(socket?.send(message.toString()) == true) { "停止请求未发送，请检查连接。" }
            val receipt = withTimeoutOrNull(10_000) { waiter.await() }
            val params = receipt?.optJSONObject("params")
            check(receipt?.optString("topic") == topic && params?.optString("stream_id") == "cancel-$id" &&
                (expectedRunId.isEmpty() || params.optString("expected_run_id") == expectedRunId)) {
                "停止请求尚未确认，请检查任务状态。"
            }
        } finally { pending.remove(id) }
        return StopDispatch.Forwarded
    }

    private suspend fun stopTask(topic: String, agentId: Long, runId: String): StopDispatch {
        val id = UUID.randomUUID().toString()
        val requestId = "task-${UUID.randomUUID()}"
        val waiter = CompletableDeferred<JSONObject>()
        val receipt = TaskStopReceipt(topic, agentId.toString(), runId)
        val metadata = JSONObject().put("stream_id", requestId).put("run_id", runId)
            .put("target_bot_uid", agentId).put("control", "stop_task")
        val packet = JSONObject().put("pub", JSONObject().put("id", id).put("topic", topic)
            .put("type", "stream_delta").put("content", "").put("metadata", metadata))
        pending[id] = waiter
        taskStops[requestId] = receipt
        try {
            if (socket?.send(packet.toString()) != true) return StopDispatch.Unavailable
            val ack = try { withTimeoutOrNull(10_000) { waiter.await() } }
            catch (error: ApiFailure) {
                if (error.status in setOf(404, 405)) return StopDispatch.Unavailable
                if (error.status == 501 && runScopedStop) return StopDispatch.Unavailable
                if (error.status == 501) error("当前 Agent 版本暂不支持停止任务。")
                if (error.status == 503) error("Agent 的实时连接暂不可用，请稍后重试。")
                throw error
            }
            val params = ack?.optJSONObject("params")
            if (ack?.optInt("code") == 200 && ack.optString("topic") == topic && params?.optString("stream_id") == requestId) return StopDispatch.Unavailable
            check(ack?.optInt("code") == 202 && ack.optString("topic") == topic &&
                params?.optString("stream_id") == requestId && params.optString("task_control") == "task-control.v1") {
                "停止请求尚未确认，请检查任务状态。"
            }
            // Legacy Agents report their terminal run state without a task-control receipt.
            if (params.optString("stop_transport") == "stream_cancel") return StopDispatch.Forwarded
            when (withTimeoutOrNull(10_000) { receipt.result.await() }) {
                "accepted" -> return StopDispatch.AgentAccepted
                "rejected", "expired" -> error("Agent 未接受停止请求，请查看任务状态后重试。")
                else -> error("尚未收到 Agent 的停止确认，请查看任务状态。")
            }
        } finally {
            pending.remove(id)
            taskStops.remove(requestId)
        }
    }

    private fun failTaskStops() {
        taskStops.values.forEach { it.result.completeExceptionally(IllegalStateException("实时连接已断开，请刷新任务状态。")) }
        taskStops.clear()
    }

    fun disconnect() {
        generation++
        retry?.cancel(); retry = null
        socket?.cancel(); socket = null; connected = false
        pending.values.forEach { it.completeExceptionally(IllegalStateException("实时连接已断开，请检查任务状态。")) }; pending.clear()
        failTaskStops()
        onState("未连接")
    }
}
