package cc.catsco.android

import cc.catsco.android.data.RealtimeChannel
import cc.catsco.android.data.StopDispatch
import cc.catsco.core.ServerAddress
import cc.catsco.core.Session
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RealtimeTaskControlTest {
    @Test fun stopWaitsForTheTargetAgentAndCorrelatesTheActiveRun() = runBlocking {
        val transport = SocketTransport()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val channel = RealtimeChannel(transport, scope, {}, {}, {})
        try {
            channel.connect(Session(ServerAddress.parse("https://example.invalid"), "test-token", "1", "User"))
            transport.open()
            assertEquals("Bearer test-token", transport.request().header("Authorization"))
            assertNull(transport.request().url.query)
            val stop = async(start = CoroutineStart.UNDISPATCHED) { channel.stop("grp_10", "9", "run-1") }
            val sent = transport.sent.last().getJSONObject("pub")
            val id = sent.getString("id")
            val metadata = sent.getJSONObject("metadata")
            val requestId = metadata.getString("stream_id")
            assertNotEquals(id, requestId)
            assertEquals("stream_delta", sent.getString("type"))
            assertEquals("", sent.getString("content"))
            assertEquals("stop_task", metadata.getString("control"))
            assertEquals("run-1", metadata.getString("run_id"))
            assertEquals(9L, metadata.getLong("target_bot_uid"))
            transport.receive("""{"ctrl":{"id":"$id","topic":"grp_10","code":202,"params":{"stream_id":"$requestId","task_control":"task-control.v1"}}}""")
            fun result(sender: String, run: String, request: String = requestId) = transport.receive("""{"data":{"topic":"grp_10","from":"$sender","type":"stream_delta","metadata":{"stream_id":"$request","run_id":"$run","stream_event":"task_control","control":"task_control_result","result":"accepted"}}}""")
            result("usr8", "run-1")
            result("usr9", "older-run")
            result("usr9", "run-1", id)
            assertFalse(stop.isCompleted)
            result("usr9", "run-1")
            assertEquals(StopDispatch.AgentAccepted, stop.await())
        } finally {
            channel.disconnect()
            scope.cancel()
        }
    }

    @Test fun oldAgentDispatchDoesNotWaitForAReceiptTheAgentCannotSend() = runBlocking {
        val transport = SocketTransport()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val channel = RealtimeChannel(transport, scope, {}, {}, {})
        try {
            channel.connect(Session(ServerAddress.parse("https://example.invalid"), "test-token", "1", "User"))
            transport.open()
            val stop = async(start = CoroutineStart.UNDISPATCHED) { channel.stop("grp_10", "9", "run-1") }
            val sent = transport.sent.last().getJSONObject("pub")
            val id = sent.getString("id")
            val requestId = sent.getJSONObject("metadata").getString("stream_id")
            transport.receive("""{"ctrl":{"id":"$id","topic":"grp_10","code":202,"params":{"stream_id":"$requestId","task_control":"task-control.v1","stop_transport":"stream_cancel"}}}""")
            assertEquals(StopDispatch.Forwarded, withTimeout(1_000) { stop.await() })
            assertEquals(1, transport.sent.count { it.has("pub") })
        } finally {
            channel.disconnect()
            scope.cancel()
        }
    }

    private class SocketTransport : WebSocket.Factory, WebSocket {
        private lateinit var handshake: Request
        private lateinit var listener: WebSocketListener
        val sent = mutableListOf<JSONObject>()
        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            handshake = request
            this.listener = listener
            return this
        }
        fun open() = listener.onOpen(this, Response.Builder().request(handshake)
            .protocol(Protocol.HTTP_1_1).code(101).message("Switching Protocols").build())
        fun receive(json: String) = listener.onMessage(this, json)
        override fun request() = handshake
        override fun queueSize() = 0L
        override fun send(text: String): Boolean = sent.add(JSONObject(text))
        override fun send(bytes: ByteString) = false
        override fun close(code: Int, reason: String?) = true
        override fun cancel() = Unit
    }
}
