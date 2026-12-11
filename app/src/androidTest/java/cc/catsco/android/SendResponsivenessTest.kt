package cc.catsco.android

import android.app.Application
import android.content.ClipboardManager
import android.content.ClipData
import android.content.Intent
import android.content.Context
import android.content.SharedPreferences
import android.os.Looper
import android.widget.TextView
import androidx.activity.compose.setContent
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityOptionsCompat
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.unit.dp
import androidx.core.view.allViews
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModel
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import cc.catsco.android.data.AccountStorage
import cc.catsco.android.data.ApiFailure
import cc.catsco.android.data.HttpWorkspaceRepository
import cc.catsco.android.data.VoiceCapture
import cc.catsco.android.data.VoiceDestination
import cc.catsco.android.data.saveBackgroundNotices
import cc.catsco.android.ui.CatsCoApp
import cc.catsco.android.ui.CatsCoTheme
import cc.catsco.android.ui.Composer
import cc.catsco.android.ui.ComposerSendButton
import cc.catsco.android.ui.ConversationScreen
import cc.catsco.android.ui.MessageTextView
import cc.catsco.android.ui.rememberMediaActions
import cc.catsco.android.ui.WorkspaceNotification
import cc.catsco.android.ui.WorkspaceNotificationKind
import cc.catsco.core.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.decodeCertificatePem
import okhttp3.tls.HeldCertificate
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.FileInputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Uses separate preferences and local fixtures. */
class SendResponsivenessTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val application = DraftApplication(instrumentation.targetContext)
    private var session = Session(ServerAddress.parse("https://example.invalid"), "", "send-test", "Test")
    private val storage = AccountStorage(application)
    private val store = ViewModelStore()
    private lateinit var model: WorkspaceViewModel
    private val requests = CopyOnWriteArrayList<JSONObject>()
    private val storedFollowups = CopyOnWriteArrayList<JSONObject>()
    private var response: suspend (String, JSONObject) -> String = { _, _ -> throw IOException("Local test failure") }
    private var historyResponse: (suspend (Map<String, String>) -> String)? = null
    private var conversationResponse: (suspend () -> List<Conversation>)? = null
    private var uploadResponse: (suspend (String) -> String)? = null

    private fun show(home: Boolean = false, renderWorkspace: Boolean = false, runningConversation: Boolean = false,
        connected: Boolean = false, liveRepository: HttpWorkspaceRepository? = null,
        resultRegistry: ActivityResultRegistry? = null, reopenHomeDraft: Boolean = false) {
        instrumentation.uiAutomation.executeShellCommand(
            "am start -W -n ${instrumentation.targetContext.packageName}/cc.catsco.android.MessageReviewActivity",
        ).use { descriptor -> FileInputStream(descriptor.fileDescriptor).use { it.readBytes() } }
        instrumentation.waitForIdleSync()
        instrumentation.runOnMainSync {
            val factory = if (liveRepository == null) ViewModelProvider.AndroidViewModelFactory(application)
            else object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = WorkspaceViewModel(application, liveRepository) as T
            }
            model = ViewModelProvider(store, factory)[WorkspaceViewModel::class.java]
            model.foreground(false)
            val repository = object : WorkspaceRepository {
                override suspend fun login(server: ServerAddress, account: String, password: String) = session
                override suspend fun restore(session: Session) = session
                override suspend fun workspace(session: Session): Workspace = throw IOException("Local test refresh")
                override suspend fun conversations(session: Session): List<Conversation> =
                    conversationResponse?.invoke() ?: workspace(session).conversations
                override suspend fun renameConversation(session: Session, topicId: String, name: String) = Unit
                override suspend fun upload(session: Session, file: File, name: String, mime: String, type: String): String =
                    checkNotNull(uploadResponse)(name)
                override suspend fun resource(session: Session, path: String, query: Map<String, String>, method: String, body: String?): String {
                    if (path == "/api/messages") historyResponse?.let { return it(query) }
                    if (path == "/api/messages") return if (runningConversation) {
                        val history = JSONArray("""[{"seq_id":1,"from_uid":"send-test","content":"先整理讨论"},{"seq_id":2,"from_uid":"9","content":"正在核对记录","metadata":{"turn_id":"current-run","execution_state":"running"}}]""")
                        storedFollowups.forEach { history.put(it) }
                        JSONObject().put("messages", history).toString()
                    } else "{\"messages\":[]}"
                    val payload = JSONObject(body ?: "{}")
                    if (path == "/api/messages/send") {
                        val saved = storage.draft(session, "send-attempt:${payload.getString("topic_id")}")
                        assertEquals(payload.getString("client_msg_id"), saved.clientId)
                        assertEquals(payload.getString("content"), saved.text)
                        requests.add(payload)
                    }
                    if (path == "/api/messages/stop") {
                        requests.add(payload)
                    }
                    return response(path, payload)
                }
            }
            WorkspaceViewModel::class.java.getDeclaredField("repository").apply { isAccessible = true }.set(model, repository)
            @Suppress("UNCHECKED_CAST")
            val state = WorkspaceViewModel::class.java.getDeclaredField("mutable").apply { isAccessible = true }
                .get(model) as MutableStateFlow<WorkspaceState>
            state.value = WorkspaceState(session = session, workspace = Workspace(employees = listOf(
                Employee("9", "Agent", owner = true), Employee("10", "Alternate"),
            ), conversations = if (runningConversation) listOf(Conversation("grp_700", "Task", agentId = "9", active = true)) else emptyList()),
                employeeId = "9", page = when {
                    reopenHomeDraft -> "settings"
                    home || runningConversation -> "home"
                    else -> "chat/grp_700"
                },
                connection = if (connected) "已连接" else "未连接")
            if (runningConversation) model.openConversation("grp_700", "Task")
            if (reopenHomeDraft) model.navigate("home")
            val host = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<MessageReviewActivity>().single()
            host.setContent {
                val current by model.state.collectAsState()
                CatsCoTheme {
                    Surface(Modifier.fillMaxSize()) {
                        if (renderWorkspace) CatsCoApp(current.copy(preview = true), model)
                        else Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Bottom) {
                            if (runningConversation) ConversationScreen(current, model, Modifier.weight(1f))
                            if (resultRegistry == null) Composer(current, model, {}, {}, { model.send() })
                            else CompositionLocalProvider(LocalActivityResultRegistryOwner provides
                                remember(resultRegistry) {
                                    object : androidx.activity.result.ActivityResultRegistryOwner {
                                        override val activityResultRegistry = requireNotNull(resultRegistry)
                                    }
                                }) {
                                val media = rememberMediaActions(current, model)
                                Composer(current, model, { if (it == "照片") media.photo() }, {}, { model.send() })
                            }
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    @After fun close() {
        application.commitGate?.countDown()
        instrumentation.runOnMainSync { store.clear() }
    }

    @Test fun candidateGatewayDeliversRuntimeReplyBeforeCompletion() {
        val args = InstrumentationRegistry.getArguments()
        val port = args.getString("streamQaPort")
        org.junit.Assume.assumeTrue("Requires a loopback CatsCo gateway and runtime", !port.isNullOrBlank())
        val origin = "https://127.0.0.1:$port"
        val certificate = ("-----BEGIN CERTIFICATE-----\n${args.getString("streamQaCertificate")}\n" +
            "-----END CERTIFICATE-----").decodeCertificatePem()
        val tls = HandshakeCertificates.Builder().addTrustedCertificate(certificate).build()
        val client = OkHttpClient.Builder().sslSocketFactory(tls.sslSocketFactory(), tls.trustManager).build()
        val opening = "小猫推开了书店的门。"
        val middle = "窗边的读者听见了铃声。".repeat(20)
        val paragraphs = (1..48).map { "第${it}段：" + "小猫在最旧的一页上睡着了。".repeat(4) }
        fun signal(step: Int) {
            client.newCall(okhttp3.Request.Builder().url("$origin/qa/stage?step=$step").build()).execute().use {
                assertTrue("Gateway checkpoint $step returned ${it.code}", it.isSuccessful)
            }
        }
        fun visibleBody(text: String) = compose.waitUntil(20_000) {
            compose.runOnIdle {
                val activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<MessageReviewActivity>().singleOrNull() ?: return@runOnIdle false
                activity.window.decorView.allViews.filterIsInstance<TextView>()
                    .count { it.isShown && it.text.toString() == text } == 1
            }
        }
        session = Session(ServerAddress.parse(origin), args.getString("streamQaToken").orEmpty(), "7", "QA")
        show(runningConversation = true, liveRepository = HttpWorkspaceRepository(client))
        val frameThread = android.os.HandlerThread("stream-qa-frames").apply { start() }
        val frames = CopyOnWriteArrayList<Pair<Long, Long>>()
        val listener = android.view.Window.OnFrameMetricsAvailableListener { _, frame, _ ->
            val budget = if (android.os.Build.VERSION.SDK_INT >= 31) frame.getMetric(android.view.FrameMetrics.DEADLINE) else 0L
            frames.add(frame.getMetric(android.view.FrameMetrics.TOTAL_DURATION) to budget)
        }
        val window = compose.runOnIdle {
            ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<MessageReviewActivity>().single().window.also {
                    it.addOnFrameMetricsAvailableListener(listener, android.os.Handler(frameThread.looper))
                }
        }
        compose.runOnIdle { model.foreground(true) }
        val firstModelNanos = java.util.concurrent.atomic.AtomicLong()
        val observation = CoroutineScope(Dispatchers.Main.immediate).launch {
            model.state.first { state -> state.messages.any { it.streaming && it.text == opening } }
            firstModelNanos.set(android.os.SystemClock.elapsedRealtimeNanos())
        }
        try {
            compose.waitUntil(15_000) { model.state.value.connection == "已连接" }
            val requestedNanos = android.os.SystemClock.elapsedRealtimeNanos()
            signal(1)
            visibleBody(opening)
            val visibleNanos = android.os.SystemClock.elapsedRealtimeNanos()
            val modelNanos = firstModelNanos.get()
            assertTrue("Expected a separately observable first reply update", modelNanos in requestedNanos..visibleNanos)
            android.util.Log.i("CatsCoStreamQA", "port=$port firstReply: triggerToModelMs=${(modelNanos - requestedNanos) / 1_000_000.0} " +
                "modelToVisibleMs=${(visibleNanos - modelNanos) / 1_000_000.0}")
            compose.onNodeWithTag("agent-stream-indicator").assertIsDisplayed()
            signal(2)
            visibleBody(middle)
            compose.onNodeWithTag("agent-stream-indicator").assertIsDisplayed()
            frames.clear()
            signal(3)
            visibleBody(paragraphs.last())
            compose.onNodeWithTag("agent-stream-indicator").assertIsDisplayed()
            assertTrue(model.state.value.messages.any { it.streaming && it.text.endsWith(paragraphs.last()) })
            val sampled = frames.toList()
            val durations = sampled.map { it.first }.filter { it > 0 }.sorted()
            if (durations.isNotEmpty()) {
                val missed = sampled.count { (duration, budget) -> budget > 0 && duration > budget }
                val p95 = durations[(durations.size - 1) * 95 / 100] / 1_000_000.0
                val max = durations.last() / 1_000_000.0
                android.util.Log.i("CatsCoStreamQA", "port=$port frames=${durations.size} exceededDeadline=$missed p95Ms=$p95 maxMs=$max")
            }
            signal(4)
            visibleBody("故事讲完了。")
            compose.onNodeWithTag("agent-stream-indicator").assertDoesNotExist()
            assertFalse(model.state.value.messages.any { it.streaming })
            signal(5)
        } finally {
            observation.cancel()
            compose.runOnIdle {
                window.removeOnFrameMetricsAvailableListener(listener)
                model.foreground(false)
            }
            frameThread.quitSafely()
        }
    }

    @Test fun aLiveSocketShowsReplyFragmentsBeforeTheFinalMarkdownMessage() {
        val certificate = HeldCertificate.Builder().commonName("localhost")
            .addSubjectAlternativeName("localhost").addSubjectAlternativeName("127.0.0.1").build()
        val serverTls = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val clientTls = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        val socket = CompletableFuture<WebSocket>()
        val websocketRequest = CompletableFuture<RecordedRequest>()
        MockWebServer().use { server ->
            server.useHttps(serverTls.sslSocketFactory(), false)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.path != "/v0/channels") return MockResponse().setResponseCode(404)
                    websocketRequest.complete(request)
                    return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) { socket.complete(webSocket) }
                    })
                }
            }
            server.start()
            session = session.copy(server = ServerAddress.parse(server.url("/").toString()), token = "local-stream-test")
            val client = OkHttpClient.Builder().sslSocketFactory(clientTls.sslSocketFactory(), clientTls.trustManager).build()
            show(runningConversation = true, liveRepository = HttpWorkspaceRepository(client))

            compose.runOnIdle { model.foreground(true) }
            try {
                val connected = socket.get(10, TimeUnit.SECONDS)
                val request = websocketRequest.get(10, TimeUnit.SECONDS)
                assertEquals("Bearer local-stream-test", request.getHeader("Authorization"))
                assertEquals("/v0/channels", request.path)
                fun send(text: String, sequence: Int = 0) {
                    val data = JSONObject().put("topic", "grp_700").put("from", "usr9")
                        .put("type", if (sequence == 0) "stream_delta" else "text").put("seq", sequence)
                        .put("role", "assistant").put("content", text)
                        .put("metadata", JSONObject().put("stream_id", "live-reply").put("run_id", "live-run"))
                    assertTrue(connected.send(JSONObject().put("data", data).toString()))
                }
                fun replyView(text: String) = compose.runOnIdle {
                    val activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                        .filterIsInstance<MessageReviewActivity>().single()
                    activity.window.decorView.allViews.filterIsInstance<MessageTextView>()
                        .singleOrNull { it.isShown && it.visibleReplyText.toString() == text }
                }
                fun waitForText(text: String) = compose.waitUntil(5_000) { replyView(text) != null }
                send(" ")
                send("第一段")
                waitForText("第一段")
                compose.onNodeWithTag("agent-stream-indicator").assertIsDisplayed()
                assertTrue(model.state.value.messages.any { it.streaming && it.streamId == "live-reply" })
                send("，第二段")
                waitForText("第一段，第二段")
                val firstParagraph = replyView("第一段，第二段")
                val longerParagraph = "继续补充一些细节。".repeat(160)
                send("\n\n$longerParagraph")
                waitForText(longerParagraph)
                org.junit.Assert.assertSame(firstParagraph, replyView("第一段，第二段"))
                assertTrue(model.state.value.messages.any { it.streaming && it.streamId == "live-reply" })
                send("**第一段，第二段。**\n\n$longerParagraph", sequence = 3)
                waitForText("第一段，第二段。")
                org.junit.Assert.assertSame(firstParagraph, replyView("第一段，第二段。"))
                compose.onNodeWithTag("agent-stream-indicator").assertDoesNotExist()
                assertFalse(model.state.value.messages.any { it.streaming })
            } finally {
                compose.runOnIdle { model.foreground(false) }
            }
        }
    }

    @Test fun stopUsesTheCurrentRunAndWaitsForAnAuthoritativeTerminalReceipt() {
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName("localhost").addSubjectAlternativeName("127.0.0.1").build()
        val serverTls = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val clientTls = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        val socket = CompletableFuture<WebSocket>()
        val command = CompletableFuture<JSONObject>()
        historyResponse = {
            """{"messages":[{"seq_id":1,"from_uid":"send-test","content":"先整理讨论"},{"seq_id":2,"from_uid":"10","content":"正在核对记录","metadata":{"run_id":"active-run"}}]}"""
        }
        val initial = Conversation("grp_700", "Task", agentId = "9", active = true)
        val liveRun = ConversationRunStatus("grp_700", "active-run", "running", "", "", "10", 1_767_225_600_000L)
        var reportedConversation = initial
        conversationResponse = { listOf(reportedConversation) }
        MockWebServer().use { server ->
            server.useHttps(serverTls.sslSocketFactory(), false)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.path != "/v0/channels") return MockResponse().setResponseCode(404)
                    return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) { socket.complete(webSocket) }
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            JSONObject(text).optJSONObject("pub")?.let(command::complete)
                        }
                    })
                }
            }
            server.start()
            session = session.copy(server = ServerAddress.parse(server.url("/").toString()), token = "local-stop-test")
            val client = OkHttpClient.Builder().sslSocketFactory(clientTls.sslSocketFactory(), clientTls.trustManager).build()
            show(runningConversation = true, liveRepository = HttpWorkspaceRepository(client))
            compose.runOnIdle { model.foreground(true) }
            try {
                val connected = socket.get(10, TimeUnit.SECONDS)
                compose.waitUntil(5_000) { model.state.value.connection == "已连接" && model.state.value.messages.size == 2 }
                assertNull(model.state.value.workspace.conversations.single().runStatus)
                compose.runOnIdle { reportedConversation = initial.copy(runStatus = liveRun) }
                compose.onNodeWithContentDescription("停止生成").performClick()
                val pub = command.get(5, TimeUnit.SECONDS)
                val id = pub.getString("id")
                val metadata = pub.getJSONObject("metadata")
                val requestId = metadata.getString("stream_id")
                assertEquals("stop_task", metadata.getString("control"))
                assertEquals("active-run", metadata.getString("run_id"))
                assertEquals(10, metadata.getInt("target_bot_uid"))
                connected.send("""{"ctrl":{"id":"$id","topic":"grp_700","code":202,"params":{"stream_id":"$requestId","task_control":"task-control.v1"}}}""")
                connected.send("""{"data":{"topic":"grp_700","from":"usr10","metadata":{"stream_id":"$requestId","run_id":"active-run","stream_event":"task_control","control":"task_control_result","result":"accepted"}}}""")
                compose.onNodeWithContentDescription("正在停止").assertIsNotEnabled()
                assertTrue(model.state.value.conversationRunning)
                assertNull(model.state.value.notice)
                connected.send("""{"ctrl":{"code":200,"params":{"task_status":{"topic_id":"grp_700","run_id":"active-run","source_uid":10,"state":"cancelled","updated_at":"2026-01-01T00:00:02Z"}}}}""")
                compose.waitUntil(5_000) { model.state.value.notice == "任务已停止。" && !model.state.value.conversationRunning }
                assertTrue(model.state.value.stoppingTopic.isEmpty())
                assertEquals(ConversationNotice("任务已停止。", 2), model.state.value.conversationNotice)
                compose.onNodeWithText("任务已停止。").assertIsDisplayed()
                compose.onNodeWithContentDescription("停止生成").assertDoesNotExist()
                assertTrue(requests.isEmpty())
            } finally {
                compose.runOnIdle { model.foreground(false) }
            }
        }
    }

    @Test fun newlyPolledReplyRevealsInPlaceAndHistoryOpensFullyShown() {
        val opening = "海边旧书店今天开门很早，店员正在整理橱窗里的几本旧书。"
        val item = "小猫挑中了最薄的一本。"
        val history = JSONArray()
            .put(JSONObject("""{"seq_id":1,"from_uid":"send-test","content":"先看看上一条"}"""))
            .put(JSONObject("""{"seq_id":2,"from_uid":"9","content":"这是已读的历史回复。"}"""))
        historyResponse = { JSONObject().put("messages", history).toString() }
        show(runningConversation = true)
        compose.waitUntil(5_000) { !model.state.value.loadingMessages && model.state.value.messages.size == 2 }
        fun visibleText(): List<String> = compose.runOnIdle {
            val activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<MessageReviewActivity>().single()
            activity.window.decorView.allViews.filterIsInstance<TextView>().filter { it.isShown }
                .map { ((it as? MessageTextView)?.visibleReplyText ?: it.text).toString() }.toList()
        }
        fun replyView(): MessageTextView = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
            .filterIsInstance<MessageReviewActivity>().single().window.decorView.allViews
            .filterIsInstance<MessageTextView>().first { it.isShown && it.text.toString() == opening }
        compose.waitUntil(5_000) { "这是已读的历史回复。" in visibleText() }
        assertNull(model.state.value.replyArrival)
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle {
                // Keep HTTP delivery foreground-equivalent without opening an unrelated test WebSocket.
                WorkspaceViewModel::class.java.getDeclaredField("active").apply { isAccessible = true }.setBoolean(model, true)
                history.put(JSONObject("""{"seq_id":3,"from_uid":"send-test","content":"请继续讲故事"}"""))
                history.put(JSONObject().put("seq_id", 4).put("from_uid", "9").put("content", "**$opening**\n\n- $item"))
                model.loadMessages(quiet = true)
            }
            compose.waitUntil(5_000) {
                val received = model.state.value.messages.any { it.sequence == 4L }
                if (!received) compose.runOnIdle { model.loadMessages(quiet = true) }
                received
            }
            assertEquals(4L, model.state.value.replyArrival?.messageId)
            compose.waitUntil(5_000) {
                compose.mainClock.advanceTimeBy(32)
                visibleText().any { it.length in 2 until opening.length && opening.startsWith(it) }
            }
            assertFalse(item in visibleText())
            assertFalse(model.state.value.messages.any { it.streaming })
            val (firstLayout, firstHeight, firstPrefix) = compose.runOnIdle {
                val view = replyView()
                Triple(view.layout, view.measuredHeight, view.visibleReplyText.toString())
            }
            compose.mainClock.advanceTimeBy(144)
            compose.runOnIdle {
                val view = replyView()
                assertSame(firstLayout, view.layout)
                assertEquals(firstHeight, view.measuredHeight)
                assertTrue(view.visibleReplyText.toString().startsWith(firstPrefix))
                assertTrue(view.visibleReplyText.length > firstPrefix.length)
            }
            compose.mainClock.advanceTimeBy(3_500)
            compose.waitUntil(5_000) { opening in visibleText() && item in visibleText() }
            assertNull(model.state.value.replyArrival)
            compose.runOnIdle { model.showLatestMessages() }
            compose.waitUntil(5_000) {
                compose.mainClock.advanceTimeBy(32)
                opening in visibleText() && item in visibleText()
            }
            assertNull(model.state.value.replyArrival)
        } finally {
            compose.mainClock.autoAdvance = true
            compose.runOnIdle { model.foreground(false) }
        }
    }

    @Test fun reconnectBackfillsTheDesktopReplyAndFollowupBetweenHistoryPages() {
        var reconnected = false
        val cursors = mutableListOf<String>()
        historyResponse = { query ->
            val before = query.getValue("before_id")
            cursors += before
            when {
                !reconnected -> """{"messages":[{"seq_id":10,"from_uid":"send-test","content":"发送任务"}],"next_before_id":10,"has_more":false}"""
                before == "0" -> """{"messages":[{"seq_id":90,"from_uid":"9","content":"正在处理后续任务"}],"next_before_id":90,"has_more":true}"""
                before == "90" -> """{"messages":[],"next_before_id":51,"has_more":true}"""
                before == "51" -> """{"messages":[{"seq_id":10,"from_uid":"send-test","content":"发送任务"},{"seq_id":11,"from_uid":"9","content":"电脑端的第一条回复"},{"seq_id":12,"from_uid":"send-test","content":"电脑端补充要求"}],"next_before_id":10,"has_more":false}"""
                else -> error("Unexpected history cursor: $before")
            }
        }
        show(runningConversation = true)
        compose.waitUntil(5_000) { !model.state.value.loadingMessages && model.state.value.messages.any { it.sequence == 10L } }
        compose.runOnIdle {
            reconnected = true
            model.loadMessages(quiet = true)
        }
        compose.waitUntil(5_000) { model.state.value.messages.any { it.sequence == 90L } }
        compose.onNodeWithTag("conversation_timeline").performScrollToIndex(1)
        compose.onNodeWithText("电脑端补充要求").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(listOf("0", "0", "90", "51"), cursors)
            assertEquals(listOf(10L, 11L, 12L, 90L), model.state.value.messages.map { it.sequence })
            val host = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<MessageReviewActivity>().single()
            assertTrue(host.window.decorView.allViews.filterIsInstance<TextView>()
                .any { it.isShown && it.text.toString() == "电脑端的第一条回复" })
        }
    }

    @Test fun pendingBackgroundSyncLetsOlderMessagesLoadWithoutAVisibleLoadingReset() {
        val latestStarted = CompletableDeferred<Unit>()
        val releaseLatest = CompletableDeferred<Unit>()
        val initial = JSONArray()
        for (id in 26..50) initial.put(JSONObject().put("seq", id).put("from", "send-test").put("content", "历史消息 $id"))
        var refresh = false
        historyResponse = { query ->
            if (query.getValue("before_id") == "50") {
                """{"messages":[{"seq":20,"from":"usr9","content":"更早的回复"}],"next_before_id":0,"has_more":false}"""
            } else if (refresh) {
                latestStarted.complete(Unit)
                releaseLatest.await()
                """{"messages":[{"seq":50,"from":"send-test","content":"历史消息 50"},{"seq":51,"from":"usr9","content":"最新回复"}],"next_before_id":50,"has_more":true}"""
            } else {
                JSONObject().put("messages", initial).put("next_before_id", 50).put("has_more", true).toString()
            }
        }
        show(runningConversation = true)
        try {
            compose.waitUntil(5_000) { model.state.value.hasMore && !model.state.value.loadingMessages }
            compose.runOnIdle { refresh = true; model.loadMessages(quiet = true) }
            compose.waitUntil(5_000) { latestStarted.isCompleted }
            assertFalse(model.state.value.loadingMessages)
            compose.runOnIdle { model.loadMessages(older = true) }
            compose.waitUntil(5_000) { model.state.value.messages.any { it.sequence == 20L } && !model.state.value.loadingOlderMessages }
            assertFalse(model.state.value.hasMore)
            releaseLatest.complete(Unit)
            compose.waitUntil(5_000) { model.state.value.messages.any { it.sequence == 51L } }
            assertEquals(listOf(20L) + (26L..51L), model.state.value.messages.map { it.sequence })
            assertFalse(model.state.value.hasMore)
        } finally {
            releaseLatest.complete(Unit)
        }
    }

    @Test fun movingAConversationKeepsAnInFlightManualRefreshAndItsLocalProject() {
        val started = CompletableDeferred<Unit>()
        val server = CompletableDeferred<List<Conversation>>()
        val moved = CompletableDeferred<Unit>()
        conversationResponse = { started.complete(Unit); server.await() }
        response = { path, _ -> if (path == "/api/projects/topic") "{}" else throw IOException("Unexpected request $path") }
        val stale = Conversation("grp_700", "更新后的名称", task = true, agentId = "9")
        show(runningConversation = true)
        try {
            compose.runOnIdle { model.refreshConversations(manual = true) }
            compose.waitUntil(5_000) { started.isCompleted }
            compose.runOnIdle { model.moveToProject("grp_700", "7") { moved.complete(Unit) } }
            compose.waitUntil(5_000) { moved.isCompleted }
            assertTrue(model.state.value.refreshingConversations)
            server.complete(listOf(stale))
            compose.waitUntil(5_000) { !model.state.value.refreshingConversations }
            val task = model.state.value.workspace.conversations.single()
            assertEquals("7", task.projectId)
            assertEquals(stale.name, task.name)
        } finally {
            server.complete(listOf(stale))
        }
    }

    @Test fun desktopConversationsSyncOnDrawerOpenAndFromBothManualGestures() {
        val desktopTask = Conversation("grp_701", "电脑端新建会话")
        var nextResponse = CompletableDeferred<List<Conversation>>()
        conversationResponse = { nextResponse.await() }
        show(home = true, renderWorkspace = true)

        compose.onNodeWithContentDescription("打开侧栏").performClick()
        compose.runOnIdle { nextResponse.complete(listOf(desktopTask)) }
        compose.waitUntil(5_000) { model.state.value.workspace.conversations == listOf(desktopTask) }
        compose.onNodeWithText(desktopTask.name).assertIsDisplayed()
        compose.onNodeWithContentDescription("刷新历史任务").assertDoesNotExist()
        compose.onNodeWithTag("sidebar-refresh-indicator").assertDoesNotExist()

        val history = compose.onNodeWithTag("sidebar-history")
        history.performTouchInput {
            down(center)
            moveTo(center + Offset(0f, height * .05f), delayMillis = 90)
            moveTo(center + Offset(0f, height * .10f), delayMillis = 90)
        }
        val sidebarIndicator = compose.onNodeWithTag("sidebar-refresh-indicator").assertIsDisplayed()
        compose.runOnIdle { assertFalse(model.state.value.refreshingConversations) }
        history.performTouchInput { up() }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("sidebar-refresh-indicator").fetchSemanticsNodes().isEmpty() }

        compose.runOnIdle { nextResponse = CompletableDeferred() }
        history.performTouchInput {
            swipeDown(startY = height * .45f, endY = height * .97f, durationMillis = 450)
        }
        sidebarIndicator.assertIsDisplayed()
        sidebarIndicator.assertWidthIsEqualTo(18.dp).assertHeightIsEqualTo(18.dp)
        assertTrue(sidebarIndicator.fetchSemanticsNode().boundsInRoot.top >
            compose.onNodeWithText("应用").fetchSemanticsNode().boundsInRoot.bottom)
        assertTrue(sidebarIndicator.fetchSemanticsNode().boundsInRoot.bottom <
            compose.onNodeWithText(desktopTask.name).fetchSemanticsNode().boundsInRoot.top)
        val secondTask = Conversation("grp_702", "下拉同步的会话")
        compose.runOnIdle { nextResponse.complete(listOf(secondTask, desktopTask)) }
        compose.waitUntil(5_000) { !model.state.value.refreshingConversations }
        compose.onNodeWithText(secondTask.name).assertIsDisplayed()

        compose.waitUntil(5_000) { compose.onAllNodesWithTag("sidebar-refresh-indicator").fetchSemanticsNodes().isEmpty() }

        compose.onNodeWithContentDescription("关闭侧栏").performClick()
        val home = compose.onNodeWithTag("home-refresh-surface")
        val homeIndicator = compose.onNodeWithTag("home-refresh-indicator")
        home.performTouchInput {
            val start = Offset(width * .2f, height * .25f)
            down(start)
            moveTo(start + Offset(0f, height * .05f), delayMillis = 90)
            moveTo(start + Offset(0f, height * .10f), delayMillis = 90)
        }
        homeIndicator.assertIsDisplayed()
        compose.runOnIdle { assertFalse(model.state.value.refreshingConversations) }
        home.performTouchInput { up() }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("home-refresh-indicator").fetchSemanticsNodes().isEmpty() }
        compose.runOnIdle { nextResponse = CompletableDeferred() }
        home.performTouchInput {
            swipeDown(startY = height * .12f, endY = height * .90f, durationMillis = 450)
        }
        homeIndicator.assertIsDisplayed().assertWidthIsEqualTo(18.dp).assertHeightIsEqualTo(18.dp)
        val thirdTask = Conversation("grp_703", "新任务页同步的会话")
        compose.runOnIdle { nextResponse.complete(listOf(thirdTask, secondTask, desktopTask)) }
        compose.waitUntil(5_000) {
            !model.state.value.refreshingConversations && model.state.value.workspace.conversations.firstOrNull() == thirdTask
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("home-refresh-indicator").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithContentDescription("打开侧栏").performClick()
        compose.onNodeWithText(thirdTask.name).assertIsDisplayed()
    }

    @Test fun tappingAnOwnedAgentCanOpenItsModelChooser() {
        response = { path, _ ->
            when (path) {
                "/api/agents/quota" -> "{}"
                "/api/bots/model-config" -> """{"config":{"management_enabled":true},"models":[{"id":"catalog","name":"测试模型"}]}"""
                else -> throw IOException("Unexpected test request")
            }
        }
        show(home = true, renderWorkspace = true)
        compose.onNodeWithTag("home-agent-card").performClick()
        compose.onNodeWithText("切换模型").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithText("选择模型").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("测试模型").assertIsDisplayed().performClick()
        compose.onNodeWithText("选择模型").assertDoesNotExist()
        compose.onNodeWithText("测试模型").assertIsDisplayed()
    }

    @Test fun closingTheLibraryReturnsToTheEntryPageAfterSwitchingTabs() {
        show(renderWorkspace = true)
        compose.runOnIdle {
            model.navigate("apps")
            model.selectLibraryTab(skills = true)
        }
        compose.onNodeWithContentDescription("关闭应用").assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals("chat/grp_700", model.state.value.page)
            model.navigate("home")
            model.navigate("apps")
            model.selectLibraryTab(skills = true)
            model.navigate("apps")
        }
        compose.onNodeWithContentDescription("关闭应用").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals("home", model.state.value.page) }
    }

    @Test fun revisitingLibraryTabsKeepsTheirLoadedContentWithoutAnotherRequest() {
        val loadedPaths = CopyOnWriteArrayList<String>()
        response = { path, _ ->
            when (path) {
                "/api/artifacts/apps", "/api/skillhub/skills" -> {
                    loadedPaths.add(path)
                    "{}"
                }
                "/api/bots/definition/skills" -> "{}"
                else -> throw IOException("Unexpected test request")
            }
        }
        show(home = true, renderWorkspace = true)
        compose.runOnIdle { model.navigate("apps") }
        compose.waitUntil(5000) { model.state.value.resource.loaded }
        compose.onNodeWithTag("library-tab-1").performClick()
        compose.waitUntil(5000) { model.state.value.page == "skills" && model.state.value.resource.loaded }
        val initial = loadedPaths.toList()
        compose.onNodeWithTag("library-tab-0").performClick()
        compose.onNodeWithTag("library-tab-1").performClick()
        compose.onNodeWithTag("library-tab-1").assertIsSelected()
        compose.runOnIdle {
            assertTrue(model.state.value.resource.loaded)
            assertEquals(initial, loadedPaths.toList())
            assertEquals(1, loadedPaths.count { it == "/api/skillhub/skills" })
        }
    }

    @Test fun aBlockedDiskWriteKeepsSendingResponsiveAndRetryReusesItsId() {
        show()
        application.commitGate = CountDownLatch(1)
        compose.runOnIdle { model.draft("首次发送"); model.send(); model.send() }
        assertTrue(application.commitStarted.await(5, TimeUnit.SECONDS))
        compose.onNodeWithContentDescription("正在发送").assertIsDisplayed().assertIsNotEnabled()
        assertTrue(model.state.value.sending)
        assertTrue(requests.isEmpty())
        application.commitGate!!.countDown()
        compose.waitUntil(5000) { requests.size == 1 && !model.state.value.sending }
        assertEquals("首次发送", model.state.value.draft)
        compose.runOnIdle { model.send() }
        compose.waitUntil(5000) { requests.size == 2 && !model.state.value.sending }
        assertEquals(requests[0].getString("client_msg_id"), requests[1].getString("client_msg_id"))
        assertFalse(application.mainThreadCommit)
    }

    @Test fun typingDuringDeliveryPreservesTheNextDraft() {
        show()
        val accepted = CompletableDeferred<Unit>()
        response = { _, payload ->
            accepted.await()
            JSONObject().put("message", JSONObject().put("id", 1).put("content", payload.getString("content"))).toString()
        }
        compose.runOnIdle { model.draft("发送这一条"); model.send() }
        compose.waitUntil(5000) { requests.size == 1 }
        compose.runOnIdle { model.draft("下一条草稿") }
        accepted.complete(Unit)
        compose.waitUntil(5000) { !model.state.value.sending }
        assertEquals("下一条草稿", model.state.value.draft)
        compose.waitUntil(5000) { storage.draft(session, "grp_700").text == "下一条草稿" }
        assertFalse(application.mainThreadCommit)
    }

    @Test fun aNewTaskPersistsThePendingMarkerAndTransfersItsDraftBeforeSending() {
        show(home = true)
        val accepted = CompletableDeferred<Unit>()
        response = { path, payload ->
            if (path == "/api/groups/create") {
                assertEquals("9", storage.draft(session, "new-task").pendingTaskAgent)
                "{\"group_id\":701}"
            } else {
                accepted.await()
                JSONObject().put("seq_id", 1).toString()
            }
        }
        compose.runOnIdle { model.draft("创建任务"); model.send() }
        compose.waitUntil(5000) { requests.size == 1 }
        assertEquals("home", model.state.value.page)
        assertEquals("9", storage.draft(session, "new-task").pendingTaskAgent)
        assertEquals("", storage.lastTaskEmployeeId(session))
        accepted.complete(Unit)
        compose.waitUntil(5000) { !model.state.value.sending }
        assertTrue(model.state.value.messages.any { it.text == "创建任务" })
        assertEquals("grp_701", requests.single().getString("topic_id"))
        assertEquals("chat/grp_701", model.state.value.page)
        assertEquals("", model.state.value.draft)
        assertEquals("9", AccountStorage(application).lastTaskEmployeeId(session))
        compose.waitUntil(5000) { storage.draft(session, "new-task") == ComposerDraft() && storage.draft(session, "grp_701") == ComposerDraft() }
        compose.runOnIdle {
            model.navigate("home")
            model.selectEmployee("10")
            assertEquals("10", model.state.value.employeeId)
            model.openConversation("grp_701", "创建任务")
            model.navigate("home")
            assertEquals("9", model.state.value.employeeId)
        }
        assertFalse(application.mainThreadCommit)
    }

    @Test fun sendingShowsProgressAndHandsOffToTheAgentReply() {
        show(home = true, renderWorkspace = true)
        val accepted = CompletableDeferred<Unit>()
        response = { path, _ ->
            when (path) {
                "/api/groups/create" -> """{"group_id":704}"""
                "/api/messages/send" -> {
                    accepted.await()
                    """{"seq_id":1}"""
                }
                else -> throw IOException("Unexpected test request")
            }
        }
        val welcome = compose.onNodeWithTag("home-agent-card")
        welcome.assertIsDisplayed()
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { model.draft("发送进度测试"); model.send() }
            compose.mainClock.advanceTimeBy(60)
            welcome.assertIsDisplayed()
            compose.onNodeWithTag("pending-outgoing-message").assertIsDisplayed()
            compose.mainClock.advanceTimeBy(180)
            welcome.assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.waitUntil(5000) { requests.size == 1 }
        compose.onNodeWithContentDescription("正在发送").assertIsDisplayed().assertIsNotEnabled()
        compose.onNode(
            SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsProperties.ProgressBarRangeInfo)
                and hasAnyAncestor(hasTestTag("composer-primary-action")),
            useUnmergedTree = true,
        ).assertIsDisplayed()
        compose.onNodeWithText("等待回复").assertDoesNotExist()
        val firstConversationFrame = CopyOnWriteArrayList<WorkspaceState>()
        val observer = CoroutineScope(Dispatchers.Unconfined).launch {
            firstConversationFrame.add(model.state.first { it.page == "chat/grp_704" })
        }
        try {
            accepted.complete(Unit)
            compose.waitUntil(5000) { firstConversationFrame.isNotEmpty() && !model.state.value.sending }
        } finally {
            observer.cancel()
        }
        val first = firstConversationFrame.single()
        welcome.assertDoesNotExist()
        compose.onNodeWithTag("pending-outgoing-message").assertDoesNotExist()
        assertTrue(first.messages.any { it.text == "发送进度测试" })
        assertEquals(1L, first.awaitingReplyAfter["grp_704"])
        assertFalse(first.loadingMessages)
        assertTrue(model.state.value.messages.any { it.text == "发送进度测试" })
        val waitingStatus = SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.StateDescription, "等待回复")
        compose.onNodeWithText("等待回复").assertDoesNotExist()
        compose.onNode(waitingStatus).assertIsDisplayed()
        compose.onNodeWithTag("agent-loading-bubble").assertIsDisplayed()
        val receive = WorkspaceViewModel::class.java.getDeclaredMethod("receive", JSONObject::class.java)
            .apply { isAccessible = true }
        fun delta(text: String) = JSONObject().put("data", JSONObject()
            .put("topic_id", "grp_704").put("from_uid", "9").put("type", "stream_delta")
            .put("_stream_id", "reply").put("content", text))
        compose.runOnIdle {
            receive.invoke(model, delta("首段"))
            assertEquals("首段", model.state.value.messages.last().text)
            repeat(40) { receive.invoke(model, delta("字")) }
            assertEquals("首段", model.state.value.messages.last().text)
        }
        compose.waitUntil(5000) { model.state.value.messages.last().text == "首段" + "字".repeat(40) }
        compose.onNodeWithText("正在生成").assertDoesNotExist()
        compose.onNode(SemanticsMatcher.expectValue(
            androidx.compose.ui.semantics.SemanticsProperties.StateDescription, "正在生成",
        )).assertIsDisplayed()
        compose.runOnIdle {
            receive.invoke(model, delta("尾"))
            val event = JSONObject("""{"data":{"topic_id":"grp_704","seq_id":2,"from_uid":"9","_stream_id":"reply","content":"实际回复"}}""")
            receive.invoke(model, event)
            assertFalse(model.state.value.messages.any { it.streaming })
        }
        assertTrue(model.state.value.messages.any { it.text == "实际回复" })
        compose.onNode(waitingStatus).assertDoesNotExist()
        assertFalse(model.state.value.awaitingReplyAfter.containsKey("grp_704"))
    }

    @Test fun aQuickReceiptKeepsTheWelcomeFadeOverTheFirstConversationFrame() {
        show(home = true, renderWorkspace = true, connected = true)
        response = { path, _ ->
            when (path) {
                "/api/groups/create" -> """{"group_id":705}"""
                "/api/messages/send" -> """{"seq_id":1}"""
                else -> throw IOException("Unexpected test request")
            }
        }
        val welcome = compose.onNodeWithTag("home-agent-card")
        welcome.assertIsDisplayed()
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { model.draft("快速回执测试"); model.send() }
            compose.waitUntil(5000) { model.state.value.page == "chat/grp_705" }
            compose.mainClock.advanceTimeBy(60)
            welcome.assertIsDisplayed()
            compose.onNodeWithTag("agent-loading-bubble").assertIsDisplayed()
            compose.onNodeWithTag("conversation-header-glass").assertDoesNotExist()
            compose.mainClock.advanceTimeBy(180)
            welcome.assertDoesNotExist()
            compose.onNodeWithTag("conversation-header-glass").assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test fun newConversationKeepsReplyFramesThatArriveBeforeTheSendReceipt() {
        val receipt = CompletableDeferred<Unit>()
        response = { path, _ -> when (path) {
            "/api/groups/create" -> """{"group_id":706}"""
            "/api/messages/send" -> { receipt.await(); """{"seq_id":1}""" }
            else -> throw IOException("Unexpected test request")
        } }
        show(home = true, renderWorkspace = true, connected = true)
        compose.runOnIdle { model.draft("测试流式回复"); model.send() }
        compose.waitUntil(5000) { requests.isNotEmpty() }
        val receive = WorkspaceViewModel::class.java.getDeclaredMethod("receive", JSONObject::class.java).apply { isAccessible = true }
        compose.runOnIdle {
            receive.invoke(model, JSONObject("""{"data":{"topic":"grp_706","from":"usr9","seq":0,"type":"stream_delta","role":"assistant","content":"首批片段","metadata":{"stream_id":"early"}}}"""))
            receipt.complete(Unit)
        }
        compose.waitUntil(5000) { model.state.value.page == "chat/grp_706" && model.state.value.messages.any { it.streaming } }
        compose.waitUntil(5000) {
            compose.runOnIdle {
                val host = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<MessageReviewActivity>().single()
                host.window.decorView.allViews.filterIsInstance<TextView>().any { it.isShown && it.text.toString() == "首批片段" }
            }
        }
    }

    @Test fun offlineRecordingRemainsInItsComposerAfterReturningToTheConversation() {
        application.offline = true
        instrumentation.uiAutomation.grantRuntimePermission(instrumentation.targetContext.packageName, android.Manifest.permission.RECORD_AUDIO)
        show(home = true)
        try {
            compose.runOnIdle {
                WorkspaceViewModel::class.java.getDeclaredField("active").apply { isAccessible = true }.setBoolean(model, true)
                assertTrue(model.startVoiceInput(""))
            }
            compose.waitUntil(5000) { model.state.value.voiceCapture == VoiceCapture.Recording && model.state.value.voiceWarning != null }
            Thread.sleep(350)
            compose.runOnIdle {
                model.preserveVoiceInput()
                model.completeVoiceInput(VoiceDestination.Cancel)
            }
            compose.waitUntil(5000) { model.state.value.voiceDraftAvailable }
            assertTrue(storage.loadVoiceDraft(session, "new-task")!!.pcm.isNotEmpty())
            assertNull(storage.loadVoiceDraft(session.copy(userId = "another-user"), "new-task"))
            assertNull(storage.loadVoiceDraft(session, "grp_706"))
            compose.onNodeWithText("重试转写").assertIsDisplayed().performClick()
            compose.waitUntil(5000) { model.state.value.notice?.contains("仍保存在草稿") == true }
            compose.runOnIdle { model.navigate("settings"); model.navigate("home") }
            compose.waitUntil(5000) { model.state.value.voiceDraftAvailable }
            compose.onNodeWithContentDescription("移除本机录音").performClick()
            compose.waitUntil(5000) { !model.state.value.voiceDraftAvailable }
            assertFalse(storage.hasVoiceDraft(session, "new-task"))
        } finally {
            storage.removeVoiceDraft(session, "new-task")
        }
    }

    @Test fun foregroundCatchupRunsAfterAnOlderHistoryAndConversationRequest() {
        val staleHistory = CompletableDeferred<Unit>()
        val staleRoster = CompletableDeferred<Unit>()
        val initial = Conversation("grp_700", "Task", agentId = "9", active = true)
        val desktop = Conversation("grp_701", "电脑新建任务", agentId = "9")
        var rosterRequests = 0
        var historyRequests = 0
        conversationResponse = {
            if (++rosterRequests == 1) { staleRoster.await(); listOf(initial) } else listOf(initial.copy(active = false), desktop)
        }
        historyResponse = {
            if (++historyRequests == 1) {
                staleHistory.await()
                """{"messages":[{"seq_id":1,"from_uid":"send-test","content":"之前的任务"}]}"""
            } else {
                """{"messages":[{"seq_id":1,"from_uid":"send-test","content":"之前的任务"},{"seq_id":2,"from_uid":"9","content":"电脑端完成了回复"}]}"""
            }
        }
        show(runningConversation = true)
        compose.runOnIdle {
            model.refreshConversations()
            model.foreground(true)
            assertEquals(1, historyRequests)
            assertEquals(1, rosterRequests)
            staleHistory.complete(Unit)
            staleRoster.complete(Unit)
        }
        compose.waitUntil(5_000) { model.state.value.messages.any { it.sequence == 2L } &&
            model.state.value.workspace.conversations.any { it.id == desktop.id } && !model.state.value.conversationRunning }
    }

    @Test fun aTaskNotificationLocatesThatRunAcrossHistoryPages() {
        historyResponse = { query ->
            when {
                query["around_id"] == "31" -> """{"messages":[{"seq_id":31,"from_uid":"9","content":"通知对应的回复","metadata":{"run_id":"earlier"}}]}"""
                query["before_id"] == "55" -> """{"messages":[{"seq_id":31,"from_uid":"9","content":"通知对应的回复","metadata":{"run_id":"earlier"}}]}"""
                else -> """{"messages":[{"seq_id":55,"from_uid":"9","content":"另一个任务","metadata":{"run_id":"later"}}],"next_before_id":55,"has_more":true}"""
            }
        }
        show(runningConversation = true)
        compose.waitUntil(5_000) { model.state.value.messages.any { it.sequence == 55L } && !model.state.value.loadingMessages }
        val item = WorkspaceNotification("grp_700", WorkspaceNotificationKind.Completed, "Task", "", "", "",
            key = "earlier", sourceId = "9", finishedAt = System.currentTimeMillis(), runId = "earlier")
        storage.saveBackgroundNotices(session, listOf(item))
        val opened = CompletableDeferred<Boolean>()
        compose.runOnIdle { CoroutineScope(Dispatchers.Main).launch { opened.complete(model.openSystemTaskNotice(item.key)) } }
        compose.waitUntil(5_000) { opened.isCompleted }
        compose.waitUntil(5_000) { model.state.value.messageTarget == 31L && model.state.value.messages.any { it.sequence == 31L } }
        compose.onNodeWithText("任务结果").assertIsDisplayed()
        compose.onNodeWithText("回到最新").performClick()
        compose.waitUntil(5_000) { model.state.value.messageTarget == 0L && model.state.value.messages.any { it.sequence == 55L } }
    }

    @OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
    @Test fun selectingAndPastingImagesKeepsSuccessfulUploadsAndRetriesOnlyTheFailure() {
        val uploads = CopyOnWriteArrayList<String>()
        uploadResponse = { name ->
            uploads += name
            if (name == "retry.png" && uploads.count { it == name } == 1) throw IOException("fixture disconnected")
            JSONObject().put("name", name).put("mime_type", "image/png")
                .put("url", "https://example.invalid/uploads/$name").toString()
        }
        val context = instrumentation.targetContext
        val directory = File(context.cacheDir, "camera/${UUID.randomUUID()}").apply { mkdirs() }
        fun image(name: String): android.net.Uri {
            val file = File(directory, name)
            val bitmap = android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888)
            file.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
            return FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        }
        try {
            val first = image("first.png")
            val retry = image("retry.png")
            val clipboard = image("pasted.png")
            var requestCode = 0
            val picker = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(code: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                    assertTrue(contract is ActivityResultContracts.PickMultipleVisualMedia)
                    assertEquals(ActivityResultContracts.PickVisualMedia.ImageOnly, (input as PickVisualMediaRequest).mediaType)
                    requestCode = code
                }
            }
            show(home = true, resultRegistry = picker)
            compose.onNodeWithContentDescription("添加附件").performClick()
            compose.onNodeWithText("照片").performClick()
            compose.runOnIdle {
                assertTrue(requestCode > 0)
                val selection = ClipData.newUri(context.contentResolver, "测试图片", first)
                selection.addItem(ClipData.Item(retry))
                picker.dispatchResult(requestCode, android.app.Activity.RESULT_OK, Intent().apply { clipData = selection })
            }
            compose.waitUntil(5_000) { !model.state.value.uploading && model.state.value.failedAttachmentCount == 1 }
            assertEquals(listOf("first.png"), model.state.value.attachments.map { it.name })
            assertEquals("retry.png", storage.draft(session, "new-task").pendingAttachments.single().name)
            assertTrue(File(directory, "retry.png").delete())
            compose.runOnIdle { store.clear() }
            show(home = true, reopenHomeDraft = true)
            compose.onNodeWithText("retry.png").assertIsDisplayed()
            compose.onNodeWithText("重试上传").performClick()
            compose.waitUntil(5_000) { !model.state.value.uploading && model.state.value.attachments.size == 2 }
            compose.onNode(hasSetTextAction()).performClick()
            compose.runOnIdle {
                context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newUri(context.contentResolver, "测试图片", clipboard))
            }
            compose.onNode(hasSetTextAction()).performKeyInput {
                keyDown(Key.CtrlLeft)
                pressKey(Key.V)
                keyUp(Key.CtrlLeft)
            }
            compose.waitUntil(5_000) { !model.state.value.uploading && model.state.value.attachments.size == 3 }
            assertEquals(listOf("first.png", "retry.png", "retry.png", "pasted.png"), uploads)
            assertEquals(listOf("first.png", "retry.png", "pasted.png"), model.state.value.attachments.map { it.name })
        } finally {
            directory.listFiles()?.forEach { it.delete() }
            directory.delete()
        }
    }

    @Test fun failedSendCanRetryItsOriginalIdAfterReopeningWithoutReplacingTheNextDraft() {
        val firstDelivery = CompletableDeferred<Unit>()
        response = { path, payload ->
            check(path == "/api/messages/send")
            if (requests.size == 1) {
                firstDelivery.await()
                throw IOException("fixture disconnected after sending")
            }
            """{"message":{"seq_id":12,"client_msg_id":"${payload.getString("client_msg_id")}"}}"""
        }
        show(runningConversation = true)
        compose.runOnIdle { model.draft("第一条需要重试"); model.send() }
        compose.waitUntil(5_000) { requests.size == 1 }
        compose.runOnIdle { model.draft("第二条留在输入框"); firstDelivery.complete(Unit) }
        compose.waitUntil(5_000) { !model.state.value.sending && model.state.value.unconfirmedSend != null &&
            storage.draft(session, "grp_700").text == "第二条留在输入框" }
        val clientId = requests.first().getString("client_msg_id")
        compose.runOnIdle { store.clear() }
        show(runningConversation = true)
        assertEquals("第二条留在输入框", model.state.value.draft)
        compose.onNodeWithText("第一条需要重试").assertIsDisplayed()
        compose.onNodeWithText("重试发送").performClick()
        compose.waitUntil(5_000) { requests.size == 2 && !model.state.value.sending }
        assertEquals(clientId, requests.last().getString("client_msg_id"))
        assertEquals("第一条需要重试", requests.last().getString("content"))
        assertEquals("第二条留在输入框", model.state.value.draft)
        assertNull(model.state.value.unconfirmedSend)
    }

    @Test fun systemShareCollectsDistinctContentUrisFromBothAndroidPayloads() {
        val first = android.net.Uri.parse("content://album/first")
        val second = android.net.Uri.parse("content://album/second")
        val third = android.net.Uri.parse("content://album/third")
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "image/*"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(first, second, android.net.Uri.parse("file:///sdcard/other.jpg")))
            clipData = ClipData.newRawUri("图片", second).apply { addItem(ClipData.Item(third)) }
        }
        assertEquals(listOf(first, second, third), sharedAttachmentUris(intent))
        assertEquals(listOf(first), sharedAttachmentUris(Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, first)))
        assertTrue(sharedAttachmentUris(Intent(Intent.ACTION_VIEW).putExtra(Intent.EXTRA_STREAM, first)).isEmpty())
    }

    @Test fun reconnectClearsAnUnconfirmedSendWhenHistoryAlreadyHasItsReceipt() {
        show(runningConversation = true)
        compose.runOnIdle { model.draft("已送达但断网"); model.send() }
        compose.waitUntil(5_000) { !model.state.value.sending && model.state.value.unconfirmedSend != null }
        val clientId = requests.single().getString("client_msg_id")
        compose.runOnIdle {
            historyResponse = {
                """{"messages":[{"seq_id":13,"from_uid":"send-test","client_msg_id":"$clientId","content":"已送达但断网"}]}"""
            }
            model.loadMessages(quiet = true)
        }
        compose.waitUntil(5_000) { model.state.value.unconfirmedSend == null && model.state.value.draft.isEmpty() }
        assertEquals(1, requests.size)
        compose.onNodeWithText("重试发送").assertDoesNotExist()
    }

    @Test fun projectTaskUsesItsOwnDraftAndIsAssignedBeforeSending() {
        val operations = CopyOnWriteArrayList<String>()
        response = { path, payload ->
            operations.add(path)
            when (path) {
                "/api/groups/create" -> {
                    assertEquals("项目任务", payload.getString("name"))
                    """{"group_id":703}"""
                }
                "/api/projects/topic" -> {
                    assertEquals("grp_703", payload.getString("topic_id"))
                    assertEquals(42L, payload.getLong("project_id"))
                    "{}"
                }
                "/api/messages/send" -> """{"seq_id":1}"""
                else -> throw IOException("Unexpected test request")
            }
        }
        show(home = true)
        compose.runOnIdle {
            model.renameNewTask("普通任务")
            model.draft("普通草稿")
            model.startProjectTask("42")
            assertEquals("", model.state.value.newTaskTitle)
            assertEquals("", model.state.value.draft)
            model.renameNewTask("项目任务")
            model.draft("项目草稿")
            model.startProjectTask("43")
            assertEquals("", model.state.value.newTaskTitle)
            model.startProjectTask("42")
            assertEquals("项目任务", model.state.value.newTaskTitle)
            assertEquals("项目草稿", model.state.value.draft)
            model.send()
        }
        compose.waitUntil(5000) { !model.state.value.sending }
        assertEquals(listOf("/api/groups/create", "/api/projects/topic", "/api/messages/send"), operations.toList())
        assertEquals("项目草稿", requests.single().getString("content"))
        assertEquals("42", model.state.value.workspace.conversations.single { it.id == "grp_703" }.projectId)
        assertEquals("chat/grp_703", model.state.value.page)
        compose.runOnIdle {
            model.startProjectTask("42")
            assertEquals("", model.state.value.newTaskTitle)
            assertEquals("", model.state.value.draft)
            model.startProjectTask()
            assertEquals("普通任务", model.state.value.newTaskTitle)
            assertEquals("普通草稿", model.state.value.draft)
        }
    }

    @Test fun aCreatedTaskWithFailedDeliveryOpensItsDraftAndRetriesWithoutCreatingAnotherTask() {
        show(home = true)
        storage.saveLastTaskEmployeeId(session, "8")
        var creations = 0
        response = { path, _ ->
            if (path == "/api/groups/create") {
                creations++
                "{\"group_id\":702}"
            } else throw IOException("Local delivery failure")
        }
        compose.runOnIdle { model.draft("保留失败任务"); model.send() }
        compose.waitUntil(5000) { requests.size == 1 && !model.state.value.sending }
        assertEquals("chat/grp_702", model.state.value.page)
        assertEquals("保留失败任务", model.state.value.draft)
        assertEquals("8", storage.lastTaskEmployeeId(session))
        compose.runOnIdle { model.send() }
        compose.waitUntil(5000) { requests.size == 2 && !model.state.value.sending }
        assertEquals(1, creations)
        assertEquals(requests[0].getString("client_msg_id"), requests[1].getString("client_msg_id"))
        compose.waitUntil(5000) { storage.draft(session, "new-task") == ComposerDraft() }
    }

    @Test fun aNextTaskDraftSurvivesTheConfirmedTaskHandoff() {
        show(home = true)
        val accepted = CompletableDeferred<Unit>()
        response = { path, payload ->
            if (path == "/api/groups/create") "{\"group_id\":703}"
            else {
                accepted.await()
                JSONObject().put("message", JSONObject().put("id", 1).put("from_uid", session.userId).put("content", payload.getString("content"))).toString()
            }
        }
        compose.runOnIdle { model.draft("本次任务"); model.send() }
        compose.waitUntil(5000) { requests.size == 1 }
        compose.runOnIdle { model.draft("下次任务草稿") }
        accepted.complete(Unit)
        compose.waitUntil(5000) { !model.state.value.sending }
        assertEquals("chat/grp_703", model.state.value.page)
        compose.runOnIdle { model.navigate("home") }
        assertEquals("下次任务草稿", model.state.value.draft)
        assertFalse(model.state.value.taskCreationUncertain)
    }

    @Test fun retryAfterLostTaskReceiptReusesPersistedCreationId() {
        show(home = true)
        val creationIds = CopyOnWriteArrayList<String>()
        response = { path, payload ->
            if (path == "/api/groups/create") {
                val id = payload.getString("client_task_id")
                assertEquals(id, storage.draft(session, "new-task").taskCreationId)
                creationIds.add(id)
                if (creationIds.size == 1) throw IOException("lost task receipt")
                """{"group_id":706}"""
            } else """{"message":{"seq_id":1,"content":"继续"}}"""
        }
        compose.runOnIdle { model.draft("继续"); model.send() }
        compose.waitUntil(5000) { model.state.value.taskCreationUncertain && !model.state.value.sending }
        compose.runOnIdle { model.acknowledgeTaskCreation(); model.send() }
        compose.waitUntil(5000) { requests.size == 1 && !model.state.value.sending }
        assertEquals(2, creationIds.size)
        assertEquals(creationIds[0], creationIds[1])
        assertEquals(creationIds[0], requests.single().getString("client_msg_id"))
    }

    @Test fun runningComposerRestoresStopInThePrimarySlotWhenTheDraftClears() {
        show()
        var voiceMode by mutableStateOf(true)
        var running by mutableStateOf(false)
        var stopping by mutableStateOf(false)
        var sending by mutableStateOf(false)
        var sendEnabled by mutableStateOf(true)
        var voices = 0
        var sends = 0
        var stops = 0
        instrumentation.runOnMainSync {
            val activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<MessageReviewActivity>().single()
            activity.setContent { CatsCoTheme {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopEnd) {
                    ComposerSendButton(running, stopping, sendEnabled, { sends++ }, { stops++ },
                        hasDraft = !voiceMode, sending = sending, voiceMode = voiceMode, onVoice = { voices++ })
                }
            } }
        }
        val bounds = compose.onNodeWithTag("composer-primary-action").fetchSemanticsNode().boundsInRoot
        compose.onNodeWithContentDescription("语音输入").assertIsEnabled().performClick()
        compose.runOnIdle { voiceMode = false }
        compose.onNodeWithContentDescription("发送任务").performClick()
        assertEquals(bounds, compose.onNodeWithTag("composer-primary-action").fetchSemanticsNode().boundsInRoot)
        compose.runOnIdle { voiceMode = true; running = true; sendEnabled = false }
        compose.onNode(hasTestTag("composer-primary-action") and hasContentDescription("停止生成")).assertIsEnabled().performClick()
        compose.onNodeWithTag("composer-stop-action").assertDoesNotExist()
        compose.runOnIdle { voiceMode = false; sendEnabled = true }
        compose.onNodeWithContentDescription("发送补充消息").assertIsEnabled().performClick()
        assertEquals(bounds, compose.onNodeWithTag("composer-primary-action").fetchSemanticsNode().boundsInRoot)
        val stopBounds = compose.onNodeWithTag("composer-stop-action").fetchSemanticsNode().boundsInRoot
        compose.runOnIdle { sending = true }
        compose.onNodeWithContentDescription("正在发送").assertIsNotEnabled()
        assertEquals(stopBounds, compose.onNodeWithTag("composer-stop-action").fetchSemanticsNode().boundsInRoot)
        compose.runOnIdle { sending = false; voiceMode = true; sendEnabled = false }
        compose.onNode(hasTestTag("composer-primary-action") and hasContentDescription("停止生成")).assertIsEnabled()
        compose.onNodeWithTag("composer-stop-action").assertDoesNotExist()
        assertEquals(bounds, compose.onNodeWithTag("composer-primary-action").fetchSemanticsNode().boundsInRoot)
        compose.runOnIdle { voiceMode = false; sendEnabled = true }
        compose.onNode(hasTestTag("composer-stop-action") and hasContentDescription("停止生成")).performClick()
        compose.onNodeWithContentDescription("语音输入").assertDoesNotExist()
        compose.runOnIdle { stopping = true }
        compose.onNodeWithContentDescription("正在停止").assertIsNotEnabled()
        compose.runOnIdle { running = false; stopping = false; sending = true }
        compose.onNodeWithContentDescription("正在发送").assertIsNotEnabled()
        assertEquals(1, voices)
        assertEquals(2, sends)
        assertEquals(2, stops)
    }

    @Test fun activeTaskAcceptsRepeatedFollowupsAndStoppingKeepsTheDraft() {
        response = reply@{ path, payload ->
            if (path == "/api/messages/stop") return@reply payload.toString()
            if (requests.size == 1) throw IOException("Local test send failure")
            val receipt = JSONObject().put("seq_id", requests.size + 2).put("content", payload.optString("content"))
            assertTrue(payload.getJSONObject("metadata").getBoolean("task_followup"))
            storedFollowups.add(JSONObject(receipt.toString()).put("from_uid", session.userId))
            receipt.toString()
        }
        show(runningConversation = true)
        compose.waitUntil(5000) { model.state.value.messages.size == 2 }
        val input = compose.onNode(hasSetTextAction())
        input.performClick().performTextInput("补充一")
        input.performImeAction()
        compose.waitUntil(5000) { requests.size == 1 && !model.state.value.sending }
        assertEquals("补充一", model.state.value.draft)
        input.assertIsFocused().performImeAction()
        compose.waitUntil(5000) { requests.size == 2 && !model.state.value.sending }
        assertEquals(requests[0].getString("client_msg_id"), requests[1].getString("client_msg_id"))
        compose.waitUntil(5000) { model.state.value.messages.any { it.text == "补充一" && it.clientId.isBlank() } }
        assertTrue(model.state.value.awaitingReplyAfter.isEmpty())
        compose.onNodeWithText("已发送").assertExists()
        compose.onNodeWithTag("agent-loading-bubble").assertDoesNotExist()
        compose.onNode(hasTestTag("composer-primary-action") and hasContentDescription("停止生成")).assertIsEnabled()

        input.performTextInput("补充二")
        compose.onNodeWithContentDescription("发送补充消息").performClick()
        compose.waitUntil(5000) { requests.size == 3 && !model.state.value.sending }
        assertEquals(listOf("grp_700"), requests.map { it.getString("topic_id") }.distinct())
        assertEquals(listOf("补充一", "补充二"), model.state.value.messages.filter { it.sequence > 2 }.map { it.text })
        compose.onNode(hasTestTag("composer-primary-action") and hasContentDescription("停止生成")).assertIsEnabled()

        input.performTextInput("留下的草稿")
        compose.onNodeWithContentDescription("停止生成").performClick()
        compose.waitUntil(5000) { requests.size == 4 }
        compose.onNodeWithContentDescription("正在停止").assertIsNotEnabled()
        assertTrue(requests.last().getString("control_id").isNotBlank())
        assertFalse(requests.last().has("content"))
        assertEquals("留下的草稿", model.state.value.draft)
    }

    @Test fun legacyServerWithoutStopControlKeepsTaskActiveAndExplainsTheFailure() {
        response = { path, _ ->
            assertEquals("/api/messages/stop", path)
            throw ApiFailure(404)
        }
        show(runningConversation = true)
        compose.waitUntil(5000) { model.state.value.messages.size == 2 }
        compose.runOnIdle { model.stop() }
        compose.waitUntil(5000) { model.state.value.error?.contains("实时连接") == true }
        assertTrue(model.state.value.conversationRunning)
        assertEquals("", model.state.value.stoppingTopic)
        assertTrue(requests.single().has("control_id"))
        assertFalse(requests.single().has("content"))
    }

    private class DraftApplication(private val context: Context) : Application() {
        private val prefix = "send-test-${UUID.randomUUID()}"
        val commitStarted = CountDownLatch(1)
        @Volatile var commitGate: CountDownLatch? = null
        @Volatile var mainThreadCommit = false
        @Volatile var offline = false

        init { attachBaseContext(context) }

        override fun getSystemService(name: String): Any? =
            if (offline && name == Context.CONNECTIVITY_SERVICE) null else super.getSystemService(name)

        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val prefs = context.getSharedPreferences("$prefix.$name", mode)
            if (name != "encrypted_workspace") return prefs
            return object : SharedPreferences by prefs {
                override fun edit(): SharedPreferences.Editor {
                    val editor = prefs.edit()
                    return object : SharedPreferences.Editor by editor {
                        override fun putString(key: String?, value: String?): SharedPreferences.Editor {
                            editor.putString(key, value)
                            return this
                        }
                        override fun commit(): Boolean {
                            if (Looper.myLooper() == Looper.getMainLooper()) mainThreadCommit = true
                            commitStarted.countDown()
                            check(commitGate?.await(10, TimeUnit.SECONDS) != false) { "Test disk gate timed out" }
                            return editor.commit()
                        }
                    }
                }
            }
        }
    }
}
