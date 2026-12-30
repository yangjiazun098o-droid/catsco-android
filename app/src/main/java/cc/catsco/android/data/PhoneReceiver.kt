package cc.catsco.android.data

import cc.catsco.core.PhoneFileTask
import cc.catsco.core.Session
import kotlinx.coroutines.*
import okhttp3.*
import org.json.JSONObject

/** A foreground-only, per-account connection. It owns no access to the file system. */
internal class PhoneReceiver(
    private val session: Session, private val device: String, private val client: WebSocket.Factory,
    private val scope: CoroutineScope, private val update: (String, PhoneFileTask?, Boolean) -> Unit,
) {
    private var socket: WebSocket? = null
    private var active = false
    private var pending: PhoneFileTask? = null
    private var receipt = ""
    private var timeout: Job? = null
    private val owner = "usr" + session.userId.removePrefix("usr")

    fun open() {
        if (socket != null) return
        val request = Request.Builder().url(session.server.value + "/v0/channels")
            .header("Authorization", "Bearer " + session.token).build()
        update("正在连接这台手机…", null, true)
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                scope.launch {
                    if (webSocket !== socket) return@launch
                    val info = JSONObject().put("device_id",device).put("installation_id",device)
                        .put("body_id",device).put("display_name","CatsCo · Android 手机")
                        .put("runtime_role","mobile").put("os","android").put("status","online")
                        .put("capabilities", org.json.JSONArray(listOf("read_file","write_file")))
                    webSocket.send(JSONObject().put("hi",JSONObject().put("id","phone").put("ver","0.1.0")
                        .put("device",info)).toString())
                }
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                // This connection can also receive ordinary chat events. Ignore them.
                if (text.length > 512 * 1024 || (!text.contains("\"ctrl\"") && !text.contains("\"device_rpc\""))) return
                val packet = runCatching { JSONObject(text) }.getOrNull() ?: return
                scope.launch {
                    if (webSocket === socket) receive(packet)
                }
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = disconnected(webSocket)
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = disconnected(webSocket)
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = disconnected(webSocket)
            private fun disconnected(ws: WebSocket) {
                scope.launch { if (socket === ws) stop("连接已断开，请重新连接。") }
            }
        })
        timeout = scope.launch { delay(15000); stop("连接超时，请检查网络后重试。") }
    }

    fun stop(message: String? = null) {
        timeout?.cancel()
        pending = null
        active = false
        receipt = ""
        val old = socket
        socket = null
        old?.close(1000, "closed")
        if (message != null) update(message, null, false)
    }

    private fun receive(packet: JSONObject) {
        val ctrl = packet.optJSONObject("ctrl")
        if (!active && ctrl?.optString("id") == "phone") {
            val bound = ctrl.optJSONObject("params")?.optJSONObject("device")
            if (ctrl.optInt("code") != 200 || bound?.optString("owner_user_id") != owner ||
                bound.optString("device_id") != device) {
                stop("当前账号未能连接这台手机，请重新登录。")
                return
            }
            timeout?.cancel()
            active = true
            update("已连接。保持此页打开，在电脑上刷新设备列表并选择这台手机。", null, true)
            return
        }
        if (receipt.isNotEmpty() && ctrl?.optString("id") == receipt) {
            receipt = ""
            timeout?.cancel()
            update(if (ctrl.optInt("code") == 200) "结果已回传，等待下一次请求。" else "结果未送达，请查看原对话。", null, true)
            return
        }
        val rpc = packet.optJSONObject("device_rpc") ?: return
        val id = rpc.optString("request_id")
        if (!active || rpc.optString("type") != "request" || id.isBlank() || pending?.id == id) return
        val payload = rpc.optJSONObject("payload")
        val task = PhoneFileTask.parse(owner, device,
            rpc.keys().asSequence().filter { it != "payload" }.associateWith { rpc.optString(it) },
            payload?.optString("path").orEmpty(), payload?.opt("content") as? String, System.currentTimeMillis())
        if (pending != null || receipt.isNotEmpty() || task == null) {
            sendResult(id,null)
            return
        }
        pending = task
        update("助手 " + task.agent + if (task.text == null) " 请求读取文本" else " 发来一份文本", task, true)
        timeout = scope.launch {
            delay((task.expires - System.currentTimeMillis()).coerceIn(0L, 60000L))
            if (pending === task) finish(task,null,"请求已过期，没有继续操作。")
        }
    }

    fun current(task: PhoneFileTask): Boolean = active && pending === task && task.expires > System.currentTimeMillis()

    fun finish(task: PhoneFileTask, result: JSONObject?, note: String = "已拒绝这次请求。") {
        if (pending !== task) return
        val accepted = result.takeIf { current(task) }
        pending = null
        timeout?.cancel()
        if (accepted != null) receipt = "reply-" + task.id
        if (!sendResult(task.id,accepted)) { stop("连接中断，未能回传。"); return }
        update(if (accepted != null) "正在回传结果…" else note, null, true)
        if (accepted != null) timeout = scope.launch { delay(12000); stop("没有收到回执，请查看原对话。") }
    }

    private fun sendResult(id: String, result: JSONObject?): Boolean {
        val rpc = JSONObject().put("type","result").put("request_id",id)
        if (result != null) rpc.put("id",receipt).put("result",result)
        else rpc.put("error", JSONObject().put("code","denied").put("message","手机没有授权这次操作。"))
        return socket?.send(JSONObject().put("device_rpc",rpc).toString()) == true
    }
}
