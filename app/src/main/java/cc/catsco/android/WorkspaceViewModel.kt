package cc.catsco.android

import android.app.Application
import cc.catsco.core.MobileAppearance
import android.Manifest
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Uri
import android.os.SystemClock
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import cc.catsco.android.data.*
import cc.catsco.android.ui.WorkspaceNotification
import cc.catsco.android.ui.WorkspaceNotificationKind
import cc.catsco.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.UUID

data class ResourceState(
    val loading: Boolean = false,
    val value: JSONObject = JSONObject(),
    val error: String? = null,
    val loaded: Boolean = false,
    val errorStatus: Int? = null,
    val query: String = "",
    val loadingMore: Boolean = false,
    val moreError: String? = null,
)
data class OpenLocalFile(val uri: Uri, val mime: String, val name: String = "附件")
data class ConversationReadingPosition(val topic: String, val messageId: Long = 0, val offset: Int = 0)
data class ConversationNotice(val text: String, val messageId: Long)
internal const val ComposerPhotoLimit = 9
data class AgentSettingsState(val agentId: String, val loading: Boolean = true, val quota: JSONObject? = null, val error: String? = null)

internal fun taskOutputTopic(page: String): String? =
    page.substringAfterLast('/').takeIf { it.startsWith("grp_") || it.startsWith("p2p_") }

private fun cachesModuleResource(page: String): Boolean =
    page == "apps" || page == "skills" || page.startsWith("task-outputs/")
private val cachedAccountPages = setOf("commercial", "commercial-plans", "commercial-topup", "usage")
private const val AccountPageCacheMillis = 60_000L
private const val RecentHistoryLimit = 8
private const val RecentHistoryCharLimit = 256 * 1024
private data class RecentHistory(val messages: List<ChatMessage>, val syncedThrough: Long)
private class PendingHistoryWrite(val topic: String, var snapshot: RecentHistory)
private data class CachedAccountPage(val resource: ResourceState, val loadedAt: Long)
private data class TaskStop(val topic: String, val agentId: String, val runId: String)

private val ConversationRunStatus.canStopNow: Boolean
    get() = state in setOf("running", "waiting") && (sourceId.toLongOrNull() ?: 0) > 0 &&
        (expiresAt == 0L || expiresAt > System.currentTimeMillis())

private data class AccountCacheWrite(
    val session: Session,
    val write: AccountStorage.() -> Unit,
    val completion: CompletableDeferred<Unit>? = null,
    val history: PendingHistoryWrite? = null,
)

data class PendingSend(val page: String, val draft: ComposerDraft, val clientId: String = "")
data class ReplyArrival(val topic: String, val messageId: Long, val receivedAt: Long, val textParts: Int)

data class WorkspaceState(
    val session: Session? = null,
    val workspace: Workspace = Workspace(),
    val busy: Boolean = false,
    val error: String? = null,
    val notice: String? = null,
    val conversationNotice: ConversationNotice? = null,
    val preview: Boolean = false,
    val employeeId: String = "",
    val draft: String = "",
    val attachments: List<Attachment> = emptyList(),
    val page: String = "home",
    val messages: List<ChatMessage> = emptyList(),
    val loadingMessages: Boolean = false,
    val loadingOlderMessages: Boolean = false,
    val olderMessagesFailed: Boolean = false,
    val hasMore: Boolean = false,
    val beforeId: Long = 0,
    val sending: Boolean = false,
    val pendingSend: PendingSend? = null,
    val unconfirmedSend: ComposerDraft? = null,
    val uploading: Boolean = false,
    val pendingAttachments: List<LocalAttachmentDraft> = emptyList(),
    val connection: String = "未连接",
    val resource: ResourceState = ResourceState(),
    val appearance: String = "system",
    val openUrl: String? = null,
    val taskCreationUncertain: Boolean = false,
    val localFile: OpenLocalFile? = null,
    val attachmentFailure: Pair<String, String>? = null,
    val exportFile: OpenLocalFile? = null,
    val agentSettings: AgentSettingsState? = null,
    val modelPickerRequested: Boolean = false,
    val quote: MessageQuote? = null,
    val stoppingTopic: String = "",
    val localSendRevision: Long = 0,
    val lastSyncedAt: Long = 0,
    val refreshingConversations: Boolean = false,
    val messageTarget: Long = 0,
    val messageContextLabel: String = "搜索消息上下文",
    val readingPosition: ConversationReadingPosition? = null,
    val localDataEpoch: Int = 0,
    val skillTargetId: String = "",
    val voiceCapture: VoiceCapture? = null,
    val voiceDraftAvailable: Boolean = false,
    val voiceDraftProcessing: Boolean = false,
    val voicePreview: String = "",
    val voiceLevel: Float = 0f,
    val voiceStartedAt: Long? = null,
    val voiceStoppedAt: Long? = null,
    val voiceLimit: Int = VoiceCharacterLimit,
    val voiceWarning: String? = null,
    val projectsLoading: Boolean = false,
    val projectsLoaded: Boolean = false,
    val projectsError: String? = null,
    val newTaskProjectId: String = "",
    val newTaskTitle: String = "",
    val awaitingReplyAfter: Map<String, Long> = emptyMap(),
    val replyArrival: ReplyArrival? = null,
    val conversationFollowups: Map<String, ConversationFollowups> = emptyMap(),
    val restoringSession: Boolean = false,
    val savedAccounts: List<SavedAccount> = emptyList(),
) {
    val failedAttachmentCount: Int get() = pendingAttachments.size
}

data class ConversationFollowups(
    val pendingClientIds: Set<String> = emptySet(),
    val sentMessageIds: Set<Long> = emptySet(),
    val lastSentMessageId: Long = 0,
)

internal val WorkspaceState.conversationRunning: Boolean
    get() = page.startsWith("chat/") && (
        workspace.conversations.any { "chat/${it.id}" == page && it.active } ||
            messages.any { it.streaming } || stoppingTopic == page.removePrefix("chat/")
        )

internal val WorkspaceState.canSendVoice: Boolean
    get() = draft.isBlank() && attachments.isEmpty() && !sending && !uploading && !busy &&
        pendingAttachments.isEmpty() && unconfirmedSend == null && !conversationRunning && !taskCreationUncertain &&
        (page != "home" || employeeId.isNotBlank())

internal val WorkspaceState.canChangeAccount: Boolean
    get() = session != null && !preview && !busy && !sending && !uploading &&
        voiceCapture == null && localFile == null && exportFile == null

private val localAccountPages = setOf("accounts", "add-account")

class WorkspaceViewModel internal constructor(application: Application, private val live: HttpWorkspaceRepository) : AndroidViewModel(application) {
    constructor(application: Application) : this(application, HttpWorkspaceRepository())

    private data class VoiceInputTarget(val generation: Int, val page: String, val employeeId: String)

    private val vault = KeystoreSessionStore(application)
    private val storage = AccountStorage(application)
    private val preferences = application.getSharedPreferences("appearance", 0)
    private val attachmentFiles = AttachmentFiles(java.io.File(application.cacheDir, "shared-attachments"), live.client)
    internal val phoneTransport: okhttp3.WebSocket.Factory get() = live.client
    val accountImages = coil.ImageLoader.Builder(application)
        .okHttpClient(live.client)
        .components { add(coil.decode.SvgDecoder.Factory()) }
        .build()
    private var repository: WorkspaceRepository = live
    // Choose the default once, before sign-in. A new user's second launch
    // must not fall back to system mode just because an account now exists.
    private fun initialAppearance(): String {
        val stored = preferences.getString("mode", null)
        val mode = MobileAppearance.restore(stored, existingAccount = vault.hasSavedAccounts())
        if (stored != mode) preferences.edit().putString("mode", mode).apply()
        return mode
    }

    private val mutable = MutableStateFlow(WorkspaceState(restoringSession = true, appearance = initialAppearance()))
    val state = mutable.asStateFlow()
    private val notificationInbox = MutableStateFlow(WorkspaceNotificationInbox())
    internal val notifications = notificationInbox.asStateFlow()
    private var outcomeSyncJob: Job? = null
    private var lastOutcomeAttempt = -1L
    private var outcomeHistoryUnavailable = false
    private val observedRunStarts = linkedMapOf<Triple<String, String, String>, Long>()
    private var generation = 0
    private var voiceInputTarget: VoiceInputTarget? = null
    private var voiceJob: Job? = null
    private var voiceStop: CompletableDeferred<Unit>? = null
    private var voiceDestination: VoiceDestination? = null
    private var voicePendingAudio: ByteArray? = null
    private var voiceDraftWorkTopic: String? = null
    private var voiceDraftCheck: Job? = null
    private var voiceDraftRetry: Job? = null
    private var voiceTaskTitle = ""
    private var employeeSelectionExplicit = false
    private var restoreTaskEmployeeAfterConversation = false
    private var lastTaskEmployeeId = ""
    private var authJob: Job? = null
    private var restoringSavedAccount = false
    private var screenJob: Job? = null
    private var historyJob: Job? = null
    private var olderHistoryJob: Job? = null
    private var refreshJob: Job? = null
    private var refreshingConversationsOnly = false
    private var projectsJob: Job? = null
    private var sendJob: Job? = null
    private var uploadJob: Job? = null
    private var metadataJob: Job? = null
    private var streamingPublishJob: Job? = null
    private var agentSettingsJob: Job? = null
    private var draftSaveJob: Job? = null
    private var pollingJob: Job? = null
    private var liveResyncJob: Job? = null
    private var notificationNavigationJob: Job? = null
    private var lastReadingPosition: ConversationReadingPosition? = null
    private var realtimeFallback = false
    private val actions = mutableSetOf<Job>()
    private val composerDrafts = mutableMapOf<String, ComposerDraft>()
    private val moduleDrafts = mutableMapOf<String, Map<String, String>>()
    private val moduleQueries = mutableMapOf<String, String>()
    private val libraryResources = mutableMapOf<String, ResourceState>()
    private val accountPages = mutableMapOf<String, CachedAccountPage>()
    private val recentHistory = LinkedHashMap<String, RecentHistory>(RecentHistoryLimit, .75f, true)
    private val pendingHistoryWrites = mutableMapOf<String, PendingHistoryWrite>()
    private var commercialBeforeRedeem: ResourceState? = null
    private val accountCacheWrites = Channel<AccountCacheWrite>(Channel.UNLIMITED)
    private var active = true
    private val pages = mutableListOf<String>()
    val backDestination: String
        get() = pages.lastOrNull()?.takeUnless { it.startsWith("agent-settings/") } ?: "home"
    internal val inSettingsFlow: Boolean
        get() = mutable.value.page == "settings" || "settings" in pages
    private var timeline = MessageTimeline()
    private var stagedTask: Pair<String, MessageTimeline>? = null
    private var pendingTaskStop: TaskStop? = null
    private var stopJob: Job? = null
    private var timelineTopic = ""
    private val channel = RealtimeChannel(live.client, viewModelScope,
        onState = { status -> viewModelScope.launch { mutable.update { it.copy(connection = status) } } },
        onEvent = { event -> viewModelScope.launch { receive(event) } },
        onUnauthorized = { viewModelScope.launch { verifyRealtimeSession() } },
    )

    init {
        viewModelScope.launch {
            for ((session, write, completion, history) in accountCacheWrites) {
                val snapshot = history?.snapshot
                if (history != null) pendingHistoryWrites.remove(history.topic, history)
                try {
                    withContext(Dispatchers.IO) {
                        if (history != null && snapshot != null) {
                            storage.saveHistory(session, history.topic, snapshot.syncedThrough, snapshot.messages)
                        } else storage.write()
                    }
                    completion?.complete(Unit)
                } catch (canceled: CancellationException) {
                    throw canceled
                } catch (failure: Exception) {
                    completion?.completeExceptionally(failure)
                    if (completion == null && mutable.value.session?.userId == session.userId && mutable.value.session?.server == session.server) {
                        notice("本机缓存暂时写入失败，当前页面内容已保留。")
                    }
                }
            }
        }
        authenticate(restoring = true) {
            val accounts = withContext(Dispatchers.IO) { vault.readAccounts() }
            val saved = accounts.firstOrNull() ?: return@authenticate
            activateCachedAccount(saved, accounts, readCachedAccount(saved), coldStart = true)
            try {
                establish(saved, resuming = true)
            } catch (error: Exception) {
                if (active && error !is CancellationException && (error as? ApiFailure)?.status != 401) {
                    channel.connect(saved)
                    startPolling()
                }
                throw error
            }
        }
    }

    private fun authenticate(
        onFailure: ((Exception) -> Unit)? = null,
        restoring: Boolean = false,
        replaceRestore: Boolean = false,
        block: suspend () -> Unit,
    ) {
        authJob?.takeIf { it.isActive }?.let { previous ->
            if (!replaceRestore || !restoringSavedAccount) return
            authJob = null
            previous.cancel()
            mutable.value.session?.let(::synchronizeAccount)
        }
        restoringSavedAccount = restoring
        mutable.update { it.copy(busy = true, error = null, notice = null) }
        authJob = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val owner = coroutineContext[Job]
            try { block() }
            catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (authJob === owner) {
                    if (onFailure == null) report(error) else onFailure(error)
                }
            } finally {
                if (authJob === owner) {
                    authJob = null
                    restoringSavedAccount = false
                    mutable.update { it.copy(busy = actions.any { action -> action.isActive }, restoringSession = false) }
                }
            }
        }
        authJob?.start()
    }

    private suspend fun readCachedAccount(session: Session) = withContext(Dispatchers.IO) {
        val position = storage.read(session, "last-conversation")?.let { raw ->
            runCatching { JSONObject(raw) }.getOrNull()?.let {
                ConversationReadingPosition(it.optString("topic"), it.optLong("message"), it.optInt("offset").coerceAtLeast(0))
            }
        }?.takeIf { it.topic.isNotBlank() }
        CachedAccount(storage.cachedWorkspace(session), storage.lastTaskEmployeeId(session),
            storage.loadNotificationInbox(session, System.currentTimeMillis()), storage.draft(session, "new-task"), position)
    }

    private fun activateCachedAccount(session: Session, accounts: List<Session>, cached: CachedAccount, coldStart: Boolean = false) {
        lastTaskEmployeeId = cached.employeeId
        notificationInbox.value = cached.inbox
        composerDrafts[moduleDraftKey(session, "composer:new-task")] = cached.draft
        val workspace = cached.workspace ?: Workspace()
        mutable.value = WorkspaceState(session = session, workspace = workspace, appearance = mutable.value.appearance,
            savedAccounts = accounts.map(Session::accountSummary),
            employeeId = workspace.employees.defaultTaskEmployeeId(lastTaskEmployeeId),
            busy = coldStart && cached.workspace == null, restoringSession = coldStart && cached.workspace == null)
        restoreComposer("new-task")
        lastReadingPosition = cached.position
        if (coldStart) cached.position?.takeIf { position ->
            workspace.conversations.any { it.id == position.topic }
        }?.let { position ->
            openPage("chat/${position.topic}", readingPosition = position)
        }
    }

    private data class CachedAccount(val workspace: Workspace?, val employeeId: String,
        val inbox: WorkspaceNotificationInbox, val draft: ComposerDraft, val position: ConversationReadingPosition?)

    private suspend fun establish(candidate: Session, resuming: Boolean = false) {
        val session = live.restore(candidate)
        currentCoroutineContext().ensureActive()
        if (!resuming) {
            activateAccount(session)
            return
        }
        val accounts = vault.updateActive(session)
        mutable.update { it.copy(session = session, savedAccounts = accounts.map(Session::accountSummary), restoringSession = false) }
        synchronizeAccount(session)
    }

    private fun synchronizeAccount(session: Session) {
        refresh()
        if (active) {
            channel.connect(session)
            startPolling()
        }
    }

    private suspend fun activateAccount(session: Session) {
        persistComposer()
        val flushed = CompletableDeferred<Unit>()
        accountCacheWrites.send(AccountCacheWrite(session, {}, flushed))
        flushed.await()
        val cached = readCachedAccount(session)
        currentCoroutineContext().ensureActive()
        val accounts = vault.activate(session)
        resetWorkspace(keepAuthentication = true)
        activateCachedAccount(session, accounts, cached)
        synchronizeAccount(session)
    }

    private fun accountChangeError(error: Exception) {
        mutable.update { it.copy(error = operationErrorMessage(error)) }
    }

    fun login(server: String, account: String, password: String) {
        val initial = mutable.value
        val adding = initial.page == "add-account"
        if (initial.session != null && (!adding || !initial.canChangeAccount || initial.savedAccounts.size >= SavedAccountLimit)) return
        authenticate(onFailure = if (adding) ::accountChangeError else null, replaceRestore = adding) {
            require(account.isNotBlank() && password.isNotBlank()) { "请填写账号和密码。" }
            val candidate = live.login(ServerAddress.parse(server), account, password)
            require(!adding || !candidate.accountSummary().matches(initial.session)) { "这是当前账号，请填写另一个账号。" }
            establish(candidate)
        }
    }

    fun switchAccount(account: SavedAccount) {
        val state = mutable.value
        if (!state.canChangeAccount || account.matches(state.session)) return
        authenticate(onFailure = ::accountChangeError, replaceRestore = true) {
            val target = withContext(Dispatchers.IO) { vault.readAccounts().firstOrNull(account::matches) }
                ?: error("这个账号需要重新登录。")
            activateAccount(target)
        }
    }

    fun sendCode(server: String, email: String, reset: Boolean, onSent: () -> Unit = {}) = authenticate {
        require(email.contains('@')) { "请填写有效的邮箱。" }
        live.api(ServerAddress.parse(server), if (reset) "/api/auth/reset-password/send-code" else "/api/auth/send-code", method = "POST", body = JSONObject().put("email", email.trim()))
        mutable.update { it.copy(notice = "验证码已发送，请检查邮箱。") }
        onSent()
    }

    fun register(server: String, email: String, password: String, code: String, invite: String, onCreated: () -> Unit = {}) = authenticate {
        require(email.contains('@') && password.length >= 6 && code.isNotBlank()) { "请填写邮箱、验证码和至少 6 位密码。" }
        val address = ServerAddress.parse(server)
        val result = live.api(address, "/api/auth/register", method = "POST", body = JSONObject()
            .put("email", email.trim()).put("password", password).put("code", code.trim()).put("bot_invite_code", invite.trim()))
        onCreated()
        val session = if (result.optString("token").isNotBlank()) live.session(address, result, email)
            else live.login(address, email, password)
        establish(session)
    }

    fun resetPassword(server: String, email: String, password: String, code: String, onSuccess: () -> Unit = {}) = authenticate {
        require(password.length >= 6 && code.isNotBlank()) { "请填写验证码和至少 6 位新密码。" }
        live.api(ServerAddress.parse(server), "/api/auth/reset-password", method = "POST", body = JSONObject().put("email", email.trim()).put("code", code.trim()).put("password", password))
        mutable.update { it.copy(notice = "密码已重置，可以使用新密码登录。") }
        onSuccess()
    }

    fun enterPreview() {
        val preview = DebugEntry.repository() ?: return
        resetWorkspace()
        repository = preview
        authenticate {
            val session = preview.login(ServerAddress.parse("https://app.catsco.cc"), "", "")
            val workspace = preview.workspace(session)
            mutable.update { it.copy(session = session, workspace = workspace, preview = true, employeeId = workspace.employees.firstOrNull()?.id.orEmpty()) }
        }
    }

    fun logout(message: String? = null, keepAccountData: Boolean = false) {
        val state = mutable.value
        val current = state.session
        val otherAccounts = try {
            if (current != null && !state.preview) vault.remove(current) else vault.readAccounts()
        } catch (error: Exception) {
            accountChangeError(error)
            return
        }
        persistComposer()
        resetWorkspace()
        current?.takeUnless { keepAccountData || state.preview }?.let { session ->
            viewModelScope.launch { attachmentFiles.clear(session) }
            accountCacheWrites.trySend(AccountCacheWrite(session, { clear(session) }))
        }
        val next = otherAccounts.firstOrNull()
        mutable.value = WorkspaceState(error = message, appearance = state.appearance, restoringSession = next != null)
        if (next != null) authenticate {
            activateCachedAccount(next, otherAccounts, readCachedAccount(next))
            if (message != null) notice("原账号登录已过期，已切换到${next.name}。")
            synchronizeAccount(next)
        }
    }

    private fun resetWorkspace(keepAuthentication: Boolean = false) {
        TaskOutcomeReminders.cancel(getApplication())
        discardVoiceInput()
        voiceDraftRetry?.cancel()
        voiceDraftCheck?.cancel()
        voiceDraftWorkTopic = null
        generation++
        notificationInbox.value = WorkspaceNotificationInbox()
        observedRunStarts.clear()
        outcomeSyncJob?.cancel()
        lastOutcomeAttempt = -1
        outcomeHistoryUnavailable = false
        libraryResources.clear()
        accountPages.clear()
        recentHistory.clear()
        pendingHistoryWrites.clear()
        commercialBeforeRedeem = null
        employeeSelectionExplicit = false
        restoreTaskEmployeeAfterConversation = false
        lastTaskEmployeeId = ""
        listOf(screenJob, historyJob, olderHistoryJob, refreshJob, projectsJob, sendJob, uploadJob, metadataJob,
            agentSettingsJob, draftSaveJob, pollingJob, liveResyncJob, notificationNavigationJob).forEach { it?.cancel() }
        lastReadingPosition = null
        if (!keepAuthentication) {
            val previous = authJob
            authJob = null
            restoringSavedAccount = false
            previous?.cancel()
        }
        streamingPublishJob?.cancel()
        stopJob?.cancel()
        pendingTaskStop = null
        stagedTask = null
        realtimeFallback = false
        refreshingConversationsOnly = false
        actions.toList().forEach { it.cancel() }
        channel.attention("")
        channel.disconnect()
        composerDrafts.clear()
        moduleDrafts.clear()
        moduleQueries.clear()
        TaskWidgetProvider.clear(getApplication())
        pages.clear(); timeline = MessageTimeline(); timelineTopic = ""; repository = live
    }

    fun foreground(visible: Boolean) {
        if (visible) TaskOutcomeReminders.cancel(getApplication())
        if (active == visible) return
        active = visible
        if (visible) {
            mutable.value.session?.takeUnless { mutable.value.preview }?.let { session ->
                val epoch = generation
                viewModelScope.launch {
                    val notices = withContext(Dispatchers.IO) { storage.backgroundNotices(session) }
                    if (epoch == generation) mergeNotifications(notices, announce = false)
                }
            }
            mutable.value.session?.takeUnless { mutable.value.preview }?.let(channel::connect)
            synchronizeLiveWorkspace()
            startPolling()
            if (!mutable.value.page.startsWith("chat/") && mutable.value.page !in setOf("home", "settings") &&
                mutable.value.page !in localAccountPages) loadResource()
        } else {
            mutable.value.session?.takeUnless { mutable.value.preview }?.let { session ->
                val inbox = notificationInbox.value
                if (inbox.since > 0) TaskOutcomeReminders.schedule(getApplication(), session, inbox.cursor.micros)
            }
            preserveVoiceInput()
            pollingJob?.cancel()
            liveResyncJob?.cancel()
            persistComposer(); channel.disconnect()
        }
    }

    private fun composerDraft(session: Session, topic: String): ComposerDraft =
        composerDrafts.getOrPut(moduleDraftKey(session, "composer:$topic")) { storage.draft(session, topic) }

    private fun saveComposerDraft(session: Session, topic: String, draft: ComposerDraft, completion: CompletableDeferred<Unit>? = null) {
        saveComposerDrafts(session, mapOf(topic to draft), completion)
    }

    private fun saveComposerDrafts(session: Session, drafts: Map<String, ComposerDraft>, completion: CompletableDeferred<Unit>? = null) {
        drafts.forEach { (topic, draft) -> composerDrafts[moduleDraftKey(session, "composer:$topic")] = draft }
        accountCacheWrites.trySend(AccountCacheWrite(session, { saveDrafts(session, drafts) }, completion)).getOrThrow()
    }

    private suspend fun persistDeliveryDraft(session: Session, topic: String, draft: ComposerDraft) {
        val saved = CompletableDeferred<Unit>()
        saveComposerDraft(session, topic, draft, saved)
        saved.await()
    }

    private fun sendAttemptTopic(topic: String) = "send-attempt:$topic"

    private fun ComposerDraft.deliveryFingerprint() = text + "\n" + attachments.joinToString("\n") { it.raw } +
        quote?.let { "\nreply:${it.messageId}" }.orEmpty()

    private fun reconcileConfirmedDelivery(topic: String, messages: List<ChatMessage>) {
        val state = mutable.value
        val session = state.session ?: return
        val attempt = state.unconfirmedSend ?: return
        if (state.sending || state.page != "chat/$topic" ||
            messages.none { it.senderId == session.userId && it.clientId == attempt.clientId && it.sequence > 0 }) return
        persistComposer()
        val current = composerDraft(session, topic)
        val sameDraft = current.deliveryFingerprint() == attempt.fingerprint
        val updated = if (sameDraft) ComposerDraft(pendingAttachments = current.pendingAttachments)
            else current.copy(clientId = "", fingerprint = "", followup = false)
        saveComposerDrafts(session, mapOf(topic to updated, sendAttemptTopic(topic) to ComposerDraft()))
        mutable.update { it.copy(unconfirmedSend = null, draft = updated.text, attachments = updated.attachments, quote = updated.quote) }
    }

    private fun currentDraftTopic(): String {
        val state = mutable.value
        if (state.page.startsWith("chat/")) return state.page.removePrefix("chat/")
        val projectId = state.newTaskProjectId
        return if (projectId.isBlank()) "new-task" else "new-task:$projectId"
    }
    private fun persistComposer() {
        val state = mutable.value
        if (state.page != "home" && !state.page.startsWith("chat/")) return
        val session = state.session ?: return
        val topic = currentDraftTopic()
        val prior = composerDraft(session, topic)
        val updated = prior.copy(
            text = state.draft, attachments = state.attachments, quote = state.quote,
            taskTitle = if (state.page == "home") state.newTaskTitle else "",
        )
        if (updated != prior) saveComposerDraft(session, topic, updated)
    }
    private fun restoreComposer(topic: String) {
        val session = mutable.value.session ?: return
        val saved = composerDraft(session, topic)
        mutable.update { it.copy(draft = saved.text, attachments = saved.attachments, quote = saved.quote,
            pendingAttachments = saved.pendingAttachments,
            unconfirmedSend = composerDraft(session, sendAttemptTopic(topic)).takeIf { it.clientId.isNotBlank() },
            newTaskTitle = if (it.page == "home") saved.taskTitle else "",
            taskCreationUncertain = it.page == "home" && saved.pendingTaskAgent.isNotEmpty(),
            voiceDraftAvailable = false, voiceDraftProcessing = voiceDraftWorkTopic == topic) }
        checkVoiceDraft(session, topic)
    }

    private fun checkVoiceDraft(session: Session, topic: String) {
        voiceDraftCheck?.cancel()
        val target = currentVoiceInputTarget()
        voiceDraftCheck = viewModelScope.launch {
            val available = withContext(Dispatchers.IO) { storage.hasVoiceDraft(session, topic) }
            if (target == currentVoiceInputTarget() && topic == currentDraftTopic()) {
                mutable.update { it.copy(voiceDraftAvailable = available, voiceDraftProcessing = voiceDraftWorkTopic == topic) }
            }
        }
    }

    fun navigate(page: String) {
        notificationNavigationJob?.cancel()
        dismissAgentSettings()
        val current = mutable.value
        val conversationPage = current.page.takeIf { it.startsWith("chat/") }
            ?: pages.lastOrNull { it.startsWith("chat/") }
        val fileAgent = conversationPage?.let { agentFor(it.removePrefix("chat/")) }
            ?.takeIf { id -> current.workspace.employees.any { it.id == id } }
            ?: current.employeeId.takeIf { id -> current.workspace.employees.any { it.id == id } }
            ?: current.workspace.employees.firstOrNull()?.id
        val destination = if (page == "files" && fileAgent != null) "files/$fileAgent" else page
        if (destination == current.page) {
            if (current.messageTarget > 0 && destination.startsWith("chat/")) showLatestMessages() else retryCurrent()
            return
        }
        if ((current.page == "apps" || current.page == "skills") && (destination == "apps" || destination == "skills")) {
            selectLibraryTab(skills = destination == "skills")
            return
        }
        persistComposer()
        if (current.page == "commercial" && destination == "redeem") {
            commercialBeforeRedeem = current.resource.takeIf { it.loaded }?.copy(loading = false)
        }
        if (destination == "home") pages.clear() else pages.add(current.page)
        openPage(destination)
    }

    fun selectLibraryTab(skills: Boolean) {
        val destination = if (skills) "skills" else "apps"
        if (destination != mutable.value.page) openPage(destination, reuseLibraryResource = true)
    }

    fun selectFileAgent(id: String) {
        if (!mutable.value.page.startsWith("files/") || mutable.value.workspace.employees.none { it.id == id }) return
        openPage("files/$id")
    }

    fun openTaskOutputs() {
        val state = mutable.value
        val scope = if (state.page.startsWith("chat/")) state.page.removePrefix("chat/")
        else state.workspace.employees.firstOrNull { it.id == state.employeeId }?.id
            ?: state.workspace.employees.firstOrNull()?.id.orEmpty()
        navigate("task-outputs/files/$scope")
    }

    fun selectTaskOutputTab(apps: Boolean) {
        val page = mutable.value.page
        if (!page.startsWith("task-outputs/")) return
        val tab = if (apps) "apps" else "files"
        val destination = "task-outputs/$tab/${page.substringAfterLast('/')}"
        if (page != destination) openPage(destination, reuseLibraryResource = true)
    }

    fun selectTaskOutputAgent(id: String) {
        val state = mutable.value
        val page = state.page
        if (!page.startsWith("task-outputs/") || taskOutputTopic(page) != null ||
            state.workspace.employees.none { it.id == id }) return
        val destination = page.substringBeforeLast('/') + "/$id"
        if (page != destination) openPage(destination, reuseLibraryResource = true)
    }

    fun selectSkillTarget(id: String) {
        if (mutable.value.workspace.employees.any { it.id == id && it.owner }) mutable.update { it.copy(skillTargetId = id) }
    }

    private fun moduleDraftKey(session: Session, page: String) = "${session.server.value}\n${session.userId}\n$page"

    fun moduleDraft(page: String): Map<String, String> {
        val session = mutable.value.session ?: return emptyMap()
        return moduleDrafts.getOrPut(moduleDraftKey(session, page)) {
            val stored = storage.read(session, "module-draft:$page")
                ?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()
            stored.keys().asSequence().associateWith { stored.optString(it) }
        }
    }

    fun saveModuleDraft(page: String, values: Map<String, String>) {
        val session = mutable.value.session ?: return
        moduleDrafts[moduleDraftKey(session, page)] = values.toMap()
        val snapshot = values.toMap()
        accountCacheWrites.trySend(AccountCacheWrite(session, { write(session, "module-draft:$page", JSONObject(snapshot).toString()) }))
    }

    fun moduleQuery(page: String, initial: String = ""): String {
        val session = mutable.value.session ?: return initial
        return moduleQueries[moduleDraftKey(session, page)] ?: initial
    }

    fun saveModuleQuery(page: String, query: String) {
        val session = mutable.value.session ?: return
        moduleQueries[moduleDraftKey(session, page)] = query
    }
    fun back() {
        if (mutable.value.page == "add-account" && mutable.value.busy && authJob?.isActive == true) return
        persistComposer()
        val destination = if (pages.isEmpty()) "home" else pages.removeAt(pages.lastIndex)
        if (destination.startsWith("agent-settings/")) {
            openPage("home")
            showAgentSettings(destination.removePrefix("agent-settings/"))
        } else if (mutable.value.page == "redeem" && destination == "commercial") {
            val restored = commercialBeforeRedeem
            commercialBeforeRedeem = null
            openPage(destination, restoredResource = restored)
        } else openPage(destination)
    }

    fun refreshEntitlementsAfterRedemption() {
        commercialBeforeRedeem = null
        accountPages.clear()
        if (mutable.value.page == "commercial") loadResource()
    }

    fun showAgentSettings(id: String) {
        val session = mutable.value.session ?: return
        if (mutable.value.workspace.employees.none { it.id == id }) return
        agentSettingsJob?.cancel()
        val epoch = generation
        mutable.update { it.copy(agentSettings = AgentSettingsState(id)) }
        agentSettingsJob = viewModelScope.launch {
            try {
                val quota = request(session, "/api/agents/quota", mapOf("uid" to id))
                ensureActive()
                if (generation == epoch) mutable.update {
                    if (it.agentSettings?.agentId == id) it.copy(agentSettings = AgentSettingsState(id, false, quota)) else it
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (generation == epoch) {
                    if (error is ApiFailure && error.status == 401) report(error)
                    else mutable.update {
                        if (it.agentSettings?.agentId == id) it.copy(agentSettings = AgentSettingsState(id, false, error = error.message ?: "读取失败，请重试。")) else it
                    }
                }
            }
        }
    }

    fun dismissAgentSettings() {
        agentSettingsJob?.cancel()
        mutable.update { if (it.agentSettings == null) it else it.copy(agentSettings = null) }
    }

    fun openAgentSettingsPage(page: String) {
        val id = mutable.value.agentSettings?.agentId ?: return
        val chooseModel = page == "model/$id"
        if (chooseModel && mutable.value.workspace.employees.none { it.id == id && it.owner }) return
        persistComposer()
        dismissAgentSettings()
        pages.add("agent-settings/$id")
        openPage(page, modelPickerRequested = chooseModel)
    }

    fun consumeModelPickerRequest() = mutable.update { it.copy(modelPickerRequested = false) }

    private fun openPage(page: String, modelPickerRequested: Boolean = false, reuseLibraryResource: Boolean = false,
        confirmedMessage: ChatMessage? = null, restoredResource: ResourceState? = null,
        readingPosition: ConversationReadingPosition? = null) {
        notificationNavigationJob?.cancel()
        screenJob?.cancel(); historyJob?.cancel(); olderHistoryJob?.cancel()
        if (mutable.value.page != page) discardVoiceInput()
        if (page.startsWith("chat/")) restoreTaskEmployeeAfterConversation = true
        val restoreTaskEmployee = page == "home" && restoreTaskEmployeeAfterConversation
        if (restoreTaskEmployee) {
            restoreTaskEmployeeAfterConversation = false
            employeeSelectionExplicit = false
        }
        val libraryPage = cachesModuleResource(page)
        if (!libraryPage && cachesModuleResource(mutable.value.page)) libraryResources.clear()
        val query = if (page == "skills") moduleQuery("skills") else ""
        val cachedAccountPage = accountPages[page]
            ?.takeIf { SystemClock.elapsedRealtime() - it.loadedAt < AccountPageCacheMillis }?.resource
        val cachedResource = restoredResource
            ?: libraryResources[page]?.takeIf { reuseLibraryResource && it.query == query }
            ?: cachedAccountPage
        val confirmedTopic = page.removePrefix("chat/")
        if (confirmedMessage != null) {
            if (timelineTopic != confirmedTopic) {
                timeline = stagedTask?.takeIf { it.first == confirmedTopic }?.second ?: MessageTimeline()
                timelineTopic = confirmedTopic
            }
            timeline.receive(confirmedMessage)
        }
        mutable.update {
            val destination = it.copy(page = page,
                employeeId = if (restoreTaskEmployee) it.workspace.employees.defaultTaskEmployeeId(lastTaskEmployeeId) else it.employeeId,
                modelPickerRequested = modelPickerRequested,
                resource = cachedResource ?: ResourceState(loading = libraryPage, query = query), error = null, notice = null,
                conversationNotice = null, readingPosition = readingPosition?.takeIf { it.messageId > 0 },
                openUrl = null, messageTarget = 0, loadingMessages = false, loadingOlderMessages = false,
                olderMessagesFailed = false, replyArrival = null)
            if (confirmedMessage == null) destination else destination.withTimeline(
                confirmedTopic, timeline.messages, revealAfter = confirmedMessage.sequence,
            )
                .copy(loadingMessages = false, beforeId = 0, hasMore = false)
        }
        if (page == "home" || page.startsWith("chat/")) restoreComposer(currentDraftTopic())
        if (page.startsWith("chat/")) {
            val topic = page.removePrefix("chat/")
            if (lastReadingPosition?.topic != topic) saveReadingPosition(ConversationReadingPosition(topic))
            if (timelineTopic != topic) {
                timeline = stagedTask?.takeIf { it.first == topic }?.second ?: MessageTimeline()
                timelineTopic = topic
                mutable.update { it.withTimeline(topic, timeline.messages).copy(beforeId = 0, hasMore = false) }
            }
            channel.attention(topic)
            if (confirmedMessage == null) loadMessages(restoreCache = timeline.messages.isEmpty())
        } else {
            if (page == "home") saveReadingPosition(null)
            channel.attention("")
            if ((cachedResource == null || cachedAccountPage != null && restoredResource == null) &&
                page !in setOf("home", "settings", "files", "appearance", "wallpaper", "offline", "notifications", "surfaces", "feedback", "server", "redeem") &&
                page !in localAccountPages) {
                loadResource()
            }
        }
    }

    internal fun rememberReadingPosition(topic: String, messageId: Long, offset: Int) {
        if (mutable.value.page != "chat/$topic" || mutable.value.messageTarget > 0) return
        saveReadingPosition(ConversationReadingPosition(topic, messageId, offset))
        if (mutable.value.readingPosition != null) mutable.update { it.copy(readingPosition = null) }
    }

    private fun saveReadingPosition(position: ConversationReadingPosition?) {
        val state = mutable.value
        val session = state.session?.takeUnless { state.preview } ?: return
        if (lastReadingPosition == position) return
        lastReadingPosition = position
        val raw = JSONObject().put("topic", position?.topic.orEmpty()).put("message", position?.messageId ?: 0)
            .put("offset", position?.offset ?: 0).toString()
        accountCacheWrites.trySend(AccountCacheWrite(session, { write(session, "last-conversation", raw) }))
    }

    fun refresh() = refreshWorkspace(conversationsOnly = false)

    fun refreshConversations(manual: Boolean = false) {
        if (mutable.value.preview && !manual) return
        refreshWorkspace(conversationsOnly = true, manual = manual)
    }

    private fun refreshWorkspace(conversationsOnly: Boolean, manual: Boolean = false) {
        val session = mutable.value.session ?: return
        if (manual) mutable.update { it.copy(refreshingConversations = true) }
        val previousRefresh = refreshJob?.takeIf { it.isActive }
        if (previousRefresh != null && (conversationsOnly || !refreshingConversationsOnly)) return
        val epoch = generation
        refreshingConversationsOnly = conversationsOnly
        refreshJob = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                val conversationsAtRequest = mutable.value.workspace.conversations.associateBy { it.id }
                val receivedWorkspace = if (conversationsOnly) {
                    val conversations = repository.conversations(session)
                    mutable.value.workspace.copy(conversations = conversations)
                } else {
                    val received = repository.workspace(session)
                    val previous = withContext(Dispatchers.IO) { storage.cachedWorkspace(session)?.employees }
                    received.copy(employees = received.employees.withObservedAdditions(previous, System.currentTimeMillis()))
                }
                ensureActive()
                if (epoch != generation) return@launch
                val currentConversations = mutable.value.workspace.conversations.associateBy { it.id }
                val receivedIds = receivedWorkspace.conversations.mapTo(hashSetOf()) { it.id }
                val locallyAdded = currentConversations.values.filter { it.id !in conversationsAtRequest && it.id !in receivedIds }
                val workspace = receivedWorkspace.copy(conversations = locallyAdded + receivedWorkspace.conversations.map { incoming ->
                    val current = currentConversations[incoming.id] ?: return@map incoming
                    val before = conversationsAtRequest[incoming.id]
                    val run = current.runStatus
                    val older = incoming.runStatus?.let { run != null && run.updatedAt > it.updatedAt } ?: (run != before?.runStatus)
                    val project = if (before != null && current.projectId != before.projectId) current.projectId else incoming.projectId
                    if (run != null && older) incoming.copy(active = run.isRunning, runStatus = run, projectId = project)
                    else if (project != incoming.projectId) incoming.copy(projectId = project)
                    else incoming
                })
                val workspaceChanged = workspace.conversations != mutable.value.workspace.conversations ||
                    workspace.employees != mutable.value.workspace.employees
                if (mutable.value.workspace.employees.map { it.id }.toSet() != workspace.employees.map { it.id }.toSet()) {
                    libraryResources.remove("apps")
                }
                mutable.update {
                    val keepSelection = (employeeSelectionExplicit || it.sending || it.taskCreationUncertain || it.draft.isNotBlank() || it.attachments.isNotEmpty()) &&
                        workspace.employees.any { agent -> agent.id == it.employeeId }
                    it.copy(workspace = workspace.copy(projects = it.workspace.projects),
                        awaitingReplyAfter = it.awaitingReplyAfter - workspace.conversations.filter { chat -> chat.active }.map { chat -> chat.id }.toSet(),
                        employeeId = if (conversationsOnly || keepSelection) it.employeeId else workspace.employees.defaultTaskEmployeeId(lastTaskEmployeeId),
                        lastSyncedAt = System.currentTimeMillis())
                }
                if (!mutable.value.preview) {
                    workspace.conversations.mapNotNull { it.runStatus }.sortedBy { it.updatedAt }.forEach(::receiveRunStatus)
                    syncTaskOutcomes(session, manual || mutable.value.refreshingConversations)
                }
                if (!conversationsOnly || workspaceChanged) {
                    TaskWidgetProvider.update(getApplication(), workspace.conversations, syncedAt = mutable.value.lastSyncedAt)
                    val saved = CompletableDeferred<Unit>()
                    accountCacheWrites.send(AccountCacheWrite(session, { saveWorkspace(session, workspace) }, saved))
                    saved.await()
                }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (epoch == generation && (!conversationsOnly || mutable.value.refreshingConversations ||
                        (error is ApiFailure && error.status == 401))) report(error)
            } finally {
                if (epoch == generation && (refreshJob == null || refreshJob === coroutineContext[Job])) {
                    mutable.update { it.copy(refreshingConversations = false) }
                }
            }
        }
        previousRefresh?.cancel()
        refreshJob?.start()
    }

    fun selectEmployee(id: String) {
        if (mutable.value.workspace.employees.none { it.id == id }) return
        if (mutable.value.page == "home" && mutable.value.employeeId != id) discardVoiceInput()
        employeeSelectionExplicit = true
        mutable.update { it.copy(employeeId = id) }
        if (mutable.value.page != "home") navigate("home")
    }
    fun openConversation(topic: String, title: String) {
        if (!topic.matches(Regex("(?:grp_[0-9]+|p2p_[0-9]+_[0-9]+)"))) { notice("无法识别这个会话。"); return }
        if (mutable.value.workspace.conversations.none { it.id == topic }) {
            mutable.update { it.copy(workspace = it.workspace.copy(conversations = it.workspace.conversations + Conversation(topic, title))) }
        }
        navigate("chat/$topic")
    }

    fun openSearchResult(result: JSONObject) {
        val topic = result.optString("topic_id")
        val target = result.optLong("message_id")
        openConversation(topic, result.first("topic_name").ifBlank { "对话" })
        if (target <= 0 || mutable.value.page != "chat/$topic") return
        locateMessage(target, "搜索消息上下文")
    }

    private fun locateMessage(target: Long, label: String) {
        val alreadyLoaded = timeline.messages.any { it.sequence == target }
        mutable.update { it.copy(messageTarget = target, messageContextLabel = label,
            readingPosition = null, hasMore = false, beforeId = 0, replyArrival = null) }
        if (alreadyLoaded) {
            historyJob?.cancel()
            olderHistoryJob?.cancel()
            mutable.update { it.copy(loadingMessages = false, loadingOlderMessages = false) }
            return
        }
        historyJob?.cancel()
        olderHistoryJob?.cancel()
        timeline = MessageTimeline()
        mutable.update { it.copy(messages = emptyList()) }
        loadSearchContext()
    }

    private fun loadSearchContext() {
        val state = mutable.value
        val session = state.session ?: return
        val target = state.messageTarget
        val topic = state.page.removePrefix("chat/")
        val epoch = generation
        if (target <= 0 || state.preview) return
        historyJob?.cancel()
        mutable.update { it.copy(loadingMessages = true, loadingOlderMessages = false, olderMessagesFailed = false, error = null) }
        historyJob = viewModelScope.launch {
            try {
                val result = request(session, "/api/messages", mapOf("topic_id" to topic, "around_id" to target.toString(), "limit" to "50"))
                ensureActive()
                if (epoch != generation || mutable.value.page != "chat/$topic" || mutable.value.messageTarget != target) return@launch
                timeline = MessageTimeline().apply { merge(result.objects("messages").map(::chatMessage)) }
                mutable.update { it.copy(messages = timeline.messages) }
            } catch (canceled: CancellationException) {
                throw canceled
            } catch (failure: Exception) {
                if (epoch == generation && mutable.value.page == "chat/$topic" && mutable.value.messageTarget == target) report(failure, "无法定位这条消息。")
            } finally {
                if (epoch == generation && mutable.value.page == "chat/$topic" && mutable.value.messageTarget == target) {
                    mutable.update { it.copy(loadingMessages = false) }
                }
            }
        }
    }

    fun showLatestMessages() {
        notificationNavigationJob?.cancel()
        historyJob?.cancel()
        olderHistoryJob?.cancel()
        timeline = MessageTimeline()
        mutable.update { it.copy(messageTarget = 0, readingPosition = null, messages = emptyList(), beforeId = 0, hasMore = false,
            loadingOlderMessages = false, olderMessagesFailed = false, error = null, replyArrival = null) }
        rememberReadingPosition(mutable.value.page.removePrefix("chat/"), 0, 0)
        loadMessages(restoreCache = true)
    }
    fun draft(text: String) {
        mutable.update { it.copy(draft = text) }
        draftSaveJob?.cancel()
        draftSaveJob = viewModelScope.launch { delay(350); persistComposer() }
    }
    private fun currentVoiceInputTarget(): VoiceInputTarget? {
        val state = mutable.value
        if (state.session == null || state.preview) return null
        return when {
            state.page == "home" -> VoiceInputTarget(generation, state.page, state.employeeId)
            state.page.startsWith("chat/") -> VoiceInputTarget(generation, state.page, "")
            else -> null
        }
    }
    fun startVoiceInput(taskTitle: String): Boolean {
        val state = mutable.value
        val session = state.session ?: return false
        if (voiceInputTarget != null || state.busy || state.uploading || state.sending || !active ||
            state.voiceDraftAvailable || voiceDraftWorkTopic != null) return false
        if (getApplication<Application>().checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return false
        val prefix = voiceDraftPrefix(state.draft)
        val limit = VoiceCharacterLimit - prefix.voiceCharacterCount()
        if (limit <= 0) {
            notice("草稿已达到 ${VoiceCharacterLimit} 字，请先缩短草稿。")
            return false
        }
        voiceInputTarget = currentVoiceInputTarget() ?: return false
        voiceTaskTitle = taskTitle
        val stop = CompletableDeferred<Unit>()
        voiceStop = stop
        val offline = getApplication<Application>().getSystemService(ConnectivityManager::class.java)?.activeNetwork == null
        mutable.update {
            it.copy(voiceCapture = VoiceCapture.Connecting, voicePreview = "", voiceLevel = 0f,
                voiceStartedAt = null, voiceStoppedAt = null, voiceLimit = limit, voiceWarning = null, notice = null)
        }
        voiceJob = viewModelScope.launch {
            try {
                val result = VoiceTranscription(live).recognize(session, stop, limit, offline,
                    onAudioReady = {
                        mutable.update {
                            if (voiceStop === stop && it.voiceCapture == VoiceCapture.Connecting) {
                                it.copy(voiceCapture = VoiceCapture.Recording, voiceStartedAt = SystemClock.elapsedRealtime())
                            } else it
                        }
                    },
                    onAudioStopped = {
                        mutable.update {
                            if (voiceStop === stop && it.voiceStartedAt != null && it.voiceStoppedAt == null) it.copy(voiceStoppedAt = SystemClock.elapsedRealtime())
                            else it
                        }
                    },
                    onLevel = { level ->
                        if (voiceStop === stop) mutable.update { if (it.voiceCapture == VoiceCapture.Recording) it.copy(voiceLevel = level) else it }
                    },
                    onText = { text -> if (voiceStop === stop) mutable.update { it.copy(voicePreview = text) } },
                    onNetworkFailure = { warning -> if (voiceStop === stop) mutable.update { it.copy(voiceWarning = warning) } },
                )
                if (voiceStop === stop) {
                    voicePendingAudio = result.unsentAudio
                    if (result.interrupted) voiceDestination = VoiceDestination.Edit
                    finishVoiceInput(result.text, result.warning)
                }
            } catch (canceled: CancellationException) {
                throw canceled
            } catch (failure: Exception) {
                if (voiceStop !== stop) return@launch
                val warning = when (failure) {
                    is SecurityException -> "请在系统设置中允许 CatsCo 使用麦克风。"
                    is VoiceTranscriptionFailure -> failure.message
                    is ApiFailure -> when (failure.status) {
                        401, 403, 404 -> failure.message
                        409, 429 -> "语音服务繁忙，请稍后重试。"
                        else -> "语音服务暂时不可用，请稍后重试。"
                    }
                    else -> null
                } ?: "语音识别失败，请重试。"
                finishVoiceInput(mutable.value.voicePreview, warning)
            }
        }
        return true
    }

    internal fun completeVoiceInput(destination: VoiceDestination) {
        if (mutable.value.voiceCapture == null || voiceDestination != null) return
        if (destination == VoiceDestination.Cancel) {
            discardVoiceInput()
            return
        }
        val state = mutable.value
        voiceDestination = destination
        if (state.voiceCapture == VoiceCapture.Ready) {
            finishVoiceInput(state.voicePreview, state.voiceWarning)
        } else {
            voiceStop?.complete(Unit)
            mutable.update {
                it.copy(voiceCapture = VoiceCapture.Finalizing, voiceLevel = 0f,
                    voiceStoppedAt = it.voiceStoppedAt ?: SystemClock.elapsedRealtime())
            }
        }
    }

    internal fun preserveVoiceInput() {
        if (voiceDestination == VoiceDestination.Send) voiceDestination = VoiceDestination.Edit
        else completeVoiceInput(VoiceDestination.Edit)
    }

    private fun finishVoiceInput(text: String, warning: String? = null) {
        val target = voiceInputTarget ?: return
        voiceJob = null
        voiceStop = null
        if (target != currentVoiceInputTarget()) {
            discardVoiceInput()
            return
        }
        val state = mutable.value
        val transcript = text.trim().takeVoiceCharacters(state.voiceLimit)
        val audio = voicePendingAudio
        if (transcript.isBlank() && audio == null) {
            discardVoiceInput()
            if (warning != null) notice(warning)
            return
        }
        val destination = voiceDestination
        if (destination == null) {
            mutable.update {
                it.copy(voiceCapture = VoiceCapture.Ready, voicePreview = transcript, voiceLevel = 0f, voiceWarning = warning,
                    voiceStoppedAt = it.voiceStoppedAt ?: SystemClock.elapsedRealtime())
            }
            return
        }
        val title = voiceTaskTitle
        val sendNow = destination == VoiceDestination.Send && warning == null && state.canSendVoice
        discardVoiceInput()
        val prefix = voiceDraftPrefix(state.draft)
        val remaining = (VoiceCharacterLimit - prefix.voiceCharacterCount()).coerceAtLeast(0)
        if (remaining == 0 && audio == null) {
            notice("草稿已达到 ${VoiceCharacterLimit} 字，请先缩短草稿。")
            return
        }
        val insertedText = transcript.takeVoiceCharacters(remaining)
        if (insertedText.isNotEmpty()) {
            draft(prefix + insertedText)
            persistComposer()
        }
        if (audio != null) saveVoiceDraft(VoiceDraftAudio(audio, insertedText))
        else if (sendNow) sendDraft(title)
        else if (warning != null || destination == VoiceDestination.Send) notice(warning ?: "已放入草稿，可稍后发送。")
    }

    fun discardVoiceInput() {
        if (voiceInputTarget == null) return
        val recording = voiceJob
        voiceJob = null
        voiceStop = null
        voiceInputTarget = null
        voiceDestination = null
        voicePendingAudio = null
        voiceTaskTitle = ""
        recording?.cancel()
        mutable.update {
            it.copy(voiceCapture = null, voicePreview = "", voiceLevel = 0f, voiceWarning = null,
                voiceStartedAt = null, voiceStoppedAt = null)
        }
    }

    private fun voiceDraftPrefix(draft: String): String = when {
        draft.isBlank() -> ""
        draft.endsWith('\n') -> draft
        else -> "$draft\n"
    }

    private fun saveVoiceDraft(draft: VoiceDraftAudio) {
        val session = mutable.value.session ?: return
        val topic = currentDraftTopic()
        val epoch = generation
        voiceDraftWorkTopic = topic
        mutable.update { it.copy(voiceDraftProcessing = true) }
        viewModelScope.launch {
            val saved = CompletableDeferred<Unit>()
            try {
                accountCacheWrites.send(AccountCacheWrite(session, { saveVoiceDraft(session, topic, draft) }, saved))
                saved.await()
                if (epoch == generation && currentDraftTopic() == topic) {
                    notice(if (draft.insertedText.isEmpty()) "录音已保存，可联网后重试转写。" else "已保留识别到的文字和录音。")
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { if (epoch == generation) notice("暂时无法保存本机录音。") }
            finally { finishVoiceDraftWork(session, topic, epoch) }
        }
    }

    internal fun retryVoiceDraft() = editVoiceDraft(transcribe = true)
    internal fun removeVoiceDraft() = editVoiceDraft(transcribe = false)

    private fun editVoiceDraft(transcribe: Boolean) {
        val state = mutable.value
        val session = state.session ?: return
        if (!state.voiceDraftAvailable || state.busy || state.sending || voiceDraftWorkTopic != null) return
        val topic = currentDraftTopic()
        val target = currentVoiceInputTarget() ?: return
        val epoch = generation
        if (transcribe && getApplication<Application>().getSystemService(ConnectivityManager::class.java)?.activeNetwork == null) {
            notice("当前没有网络，录音仍保存在草稿里。")
            return
        }
        voiceDraftWorkTopic = topic
        mutable.update { it.copy(voiceDraftProcessing = true) }
        voiceDraftRetry = viewModelScope.launch {
            try {
                if (transcribe) {
                    val recorded = withContext(Dispatchers.IO) { storage.loadVoiceDraft(session, topic) } ?: return@launch
                    val initial = voiceDraftTextBase(state.draft, recorded.insertedText)
                    val limit = VoiceCharacterLimit - voiceDraftPrefix(initial).voiceCharacterCount()
                    require(limit > 0) { "输入框已满，请先缩短草稿。" }
                    val text = VoiceTranscription(live).retry(session, recorded.pcm, limit).trim()
                    if (target != currentVoiceInputTarget() || topic != currentDraftTopic()) return@launch
                    check(text.isNotBlank()) { "未识别到语音，录音仍保存在草稿里。" }
                    val current = mutable.value
                    val prefix = voiceDraftPrefix(voiceDraftTextBase(current.draft, recorded.insertedText))
                    val remaining = VoiceCharacterLimit - prefix.voiceCharacterCount()
                    require(remaining >= text.voiceCharacterCount()) { "输入框空间不足，请缩短草稿后重试。" }
                    val combined = prefix + text
                    draft(combined)
                    persistDeliveryDraft(session, topic, composerDraft(session, topic).copy(text = combined,
                        attachments = current.attachments, quote = current.quote, taskTitle = current.newTaskTitle))
                }
                val removed = CompletableDeferred<Unit>()
                accountCacheWrites.send(AccountCacheWrite(session, { removeVoiceDraft(session, topic) }, removed))
                removed.await()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                if (epoch == generation && currentDraftTopic() == topic) {
                    notice(if (error is IllegalArgumentException || error is IllegalStateException) error.message.orEmpty()
                        else if (transcribe) "暂时无法转写，录音仍保存在草稿里。" else "暂时无法移除录音。")
                }
            } finally { finishVoiceDraftWork(session, topic, epoch) }
        }
    }

    private fun voiceDraftTextBase(text: String, inserted: String): String = when {
        inserted.isEmpty() -> text
        text == inserted -> ""
        else -> text.removeSuffix("\n$inserted")
    }

    private fun finishVoiceDraftWork(session: Session, topic: String, epoch: Int) {
        if (epoch != generation) return
        voiceDraftWorkTopic = null
        if (currentDraftTopic() == topic) {
            mutable.update { it.copy(voiceDraftProcessing = false) }
            checkVoiceDraft(session, topic)
        }
    }
    fun removeAttachment(index: Int) {
        mutable.update { it.copy(attachments = it.attachments.filterIndexed { i, _ -> i != index }) }; persistComposer()
    }
    fun dismissError() { mutable.update { it.copy(error = null, notice = null, conversationNotice = null) } }
    fun consumeError(message: String) { mutable.update { if (it.error == message) it.copy(error = null) else it } }
    fun retryCurrent() {
        dismissError()
        when {
            mutable.value.messageTarget > 0 -> loadSearchContext()
            mutable.value.page.startsWith("chat/") -> loadMessages()
            mutable.value.page in setOf("home", "settings") -> refresh()
            mutable.value.page in localAccountPages -> Unit
            else -> loadResource()
        }
    }
    fun renameConversation(id: String, name: String) = action {
        repository.renameConversation(it, id, name)
        mutable.update { state -> state.copy(workspace = state.workspace.copy(conversations = state.workspace.conversations.map { chat -> if (chat.id == id) chat.copy(name = name) else chat })) }
    }

    fun setConversationHistoryHidden(ids: Set<String>, hidden: Boolean, onSaved: () -> Unit) = action { session ->
        val reply = request(session, "/api/conversations/visibility", method = "PUT", body = JSONObject()
            .put("topic_ids", JSONArray(ids.toList())).put("hidden", hidden))
        check(reply.opt("history_hidden") == hidden) { "隐藏状态未保存，请重试。" }
        refreshJob?.join()
        mutable.update { state ->
            val conversations = state.workspace.conversations.map { chat ->
                if (chat.id in ids) chat.copy(historyHidden = hidden) else chat
            }
            state.copy(workspace = state.workspace.copy(conversations = conversations))
        }
        val workspace = mutable.value.workspace
        withContext(Dispatchers.IO) { storage.saveWorkspace(session, workspace) }
        onSaved()
        refreshConversations()
    }

    private fun rememberHistory(topic: String, snapshot: RecentHistory) {
        if (snapshot.messages.sumOf { it.raw.length.toLong() } > RecentHistoryCharLimit) {
            recentHistory.remove(topic)
            return
        }
        recentHistory[topic] = snapshot
        if (recentHistory.size > RecentHistoryLimit) recentHistory.remove(recentHistory.keys.first())
    }

    private fun saveRecentHistory(session: Session, topic: String, snapshot: RecentHistory) {
        rememberHistory(topic, snapshot)
        val pending = pendingHistoryWrites[topic]
        if (pending != null) {
            pending.snapshot = snapshot
        } else {
            val write = PendingHistoryWrite(topic, snapshot)
            pendingHistoryWrites[topic] = write
            accountCacheWrites.trySend(AccountCacheWrite(session, {}, history = write)).getOrThrow()
        }
    }

    fun loadMessages(older: Boolean = false, quiet: Boolean = false, restoreCache: Boolean = false) {
        val state = mutable.value
        val session = state.session ?: return
        if (!state.page.startsWith("chat/") || state.preview || state.messageTarget > 0 ||
            (older && (!state.hasMore || state.beforeId <= 0))) return
        if ((if (older) olderHistoryJob else historyJob)?.isActive == true) return
        val topic = state.page.removePrefix("chat/")
        val epoch = generation
        val requestedTimeline = timeline
        if (older) mutable.update { it.copy(loadingOlderMessages = true, olderMessagesFailed = false) }
        else if (!quiet) mutable.update { it.copy(loadingMessages = true) }
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                if (restoreCache) {
                    val cached = recentHistory[topic] ?: withContext(Dispatchers.IO) {
                        storage.read(session, "messages:$topic")?.let { raw ->
                            runCatching {
                                val snapshot = JSONObject(raw)
                                val messages = snapshot.objects("messages").map(::chatMessage)
                                val oldestCached = messages.filter { it.sequence > 0 && it.kind != "runtime_plan" }
                                    .minOfOrNull { it.sequence } ?: 0
                                RecentHistory(messages, snapshot.optLong("history_synced_through", oldestCached))
                            }.getOrNull()
                        }
                    }
                    ensureActive()
                    if (generation != epoch || timelineTopic != topic || timeline !== requestedTimeline) return@launch
                    if (cached != null) {
                        rememberHistory(topic, cached)
                        val (cachedMessages, syncedThrough) = cached
                        requestedTimeline.markHistorySyncedThrough(syncedThrough)
                        val liveKeys = requestedTimeline.messages.mapTo(hashSetOf()) { it.key }
                        requestedTimeline.merge(cachedMessages.filterNot { it.key in liveKeys })
                        mutable.update { it.withTimeline(topic, requestedTimeline.messages) }
                    }
                }
                val syncedThrough = requestedTimeline.historySyncedThrough
                val fetchPage: suspend (Long, Int) -> MessageHistoryPage = { beforeId, limit ->
                    val result = request(session, "/api/messages", mapOf("topic_id" to topic,
                        "limit" to limit.toString(), "latest" to "1", "before_id" to beforeId.toString()))
                    withContext(Dispatchers.Default) {
                        val messages = result.objects("messages").map(::chatMessage)
                        val next = result.optLong("next_before_id", messages.minOfOrNull { it.sequence } ?: 0)
                        val more = result.optBoolean("has_more", messages.size == limit)
                        MessageHistoryPage(messages, next, more)
                    }
                }
                val page = if (older) fetchPage(state.beforeId, 50) else loadLatestHistory(syncedThrough, fetchPage)
                ensureActive()
                if (generation != epoch || timelineTopic != topic || timeline !== requestedTimeline) return@launch
                requestedTimeline.merge(page.messages)
                if (!older) requestedTimeline.markHistorySyncedThrough(page.messages
                    .filterNot { it.kind in setOf("runtime_plan", "stream_delta", "stream_cancel") || it.streamEvent in setOf("delta", "cancel") }
                    .maxOfOrNull { it.sequence } ?: 0)
                val merged = requestedTimeline.messages
                val messagesChanged = merged != mutable.value.messages
                val completedThrough = requestedTimeline.historySyncedThrough
                val hasOlderPage = page.beforeId > 0 && (!older || page.beforeId < state.beforeId) && page.hasMore
                mutable.update { current ->
                    val revealAfter = if (active && quiet && !older && !restoreCache &&
                        (syncedThrough > 0 || topic in current.awaitingReplyAfter)) current.latestMessageSequence() else null
                    current.withTimeline(topic, merged, revealAfter).copy(
                        beforeId = if (older || current.beforeId == 0L) page.beforeId.takeIf { it > 0 } ?: current.beforeId else current.beforeId,
                        hasMore = if (older || current.beforeId == 0L) hasOlderPage else current.hasMore)
                }
                if (messagesChanged || completedThrough != syncedThrough) {
                    val messages = merged.filter { it.sequence in 1L..completedThrough || it.kind == "runtime_plan" }.takeLast(100)
                    val snapshot = RecentHistory(messages, completedThrough)
                    if (snapshot != recentHistory[topic]) saveRecentHistory(session, topic, snapshot)
                }
                if (active && mutable.value.page == "chat/$topic") channel.read(topic, completedThrough)
                reconcileConfirmedDelivery(topic, merged)
                val position = mutable.value.readingPosition
                if (restoreCache && position?.topic == topic && merged.none { it.sequence == position.messageId }) {
                    val target = position.messageId
                    // Keep the latest messages visible if the server cannot restore this position.
                    val result = request(session, "/api/messages", mapOf("topic_id" to topic,
                        "around_id" to target.toString(), "limit" to "50"))
                    val context = withContext(Dispatchers.Default) { result.objects("messages").map(::chatMessage) }
                    ensureActive()
                    if (epoch != generation || timeline !== requestedTimeline || mutable.value.readingPosition != position) return@launch
                    if (context.any { it.sequence == target }) {
                        timeline = MessageTimeline().apply { merge(context) }
                        mutable.update { it.copy(messages = timeline.messages, messageTarget = target,
                            messageContextLabel = "历史阅读位置", hasMore = false) }
                    } else {
                        mutable.update { it.copy(readingPosition = null) }
                    }
                }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (epoch == generation && timelineTopic == topic && timeline === requestedTimeline) {
                    if (error is ApiFailure && error.status == 403) {
                        if (older) historyJob?.cancel() else olderHistoryJob?.cancel()
                        timeline = MessageTimeline()
                        recentHistory.remove(topic)
                        pendingHistoryWrites.remove(topic)
                        accountCacheWrites.trySend(AccountCacheWrite(session, { removeHistory(session, topic) }))
                        mutable.update { it.copy(messages = emptyList(), hasMore = false, beforeId = 0) }
                    }
                    if (older && (error !is ApiFailure || error.status !in setOf(401, 403))) {
                        mutable.update { it.copy(olderMessagesFailed = true) }
                    } else if ((!quiet || error is ApiFailure) && (!restoreCache || mutable.value.messages.isEmpty() ||
                            error is ApiFailure && error.status == 401)) {
                        report(error)
                    }
                }
            }
            finally {
                if (epoch == generation) {
                    if (older && olderHistoryJob === coroutineContext[Job]) mutable.update { it.copy(loadingOlderMessages = false) }
                    if (!older && historyJob === coroutineContext[Job]) mutable.update { it.copy(loadingMessages = false) }
                }
            }
        }
        if (older) olderHistoryJob = job else historyJob = job
        job.start()
    }

    private fun synchronizeLiveWorkspace() {
        if (!active || mutable.value.session == null || mutable.value.preview) return
        val epoch = generation
        val page = mutable.value.page
        val previousRefresh = refreshJob
        val previousHistory = historyJob
        liveResyncJob?.cancel()
        liveResyncJob = viewModelScope.launch {
            launch {
                previousRefresh?.join()
                if (active && epoch == generation) refreshConversations()
            }
            launch {
                previousHistory?.join()
                if (active && epoch == generation && mutable.value.page == page) loadMessages(quiet = true)
            }
        }
    }

    private fun receive(event: JSONObject) {
        if (mutable.value.session == null || mutable.value.preview) return
        if (event.optString("_type") == "ws_open") {
            realtimeFallback = false
            synchronizeLiveWorkspace()
            return
        }
        val aggregateFrame = event.optJSONObject("task_status")
            ?: event.optJSONObject("ctrl")?.optJSONObject("params")?.optJSONObject("task_status")
        val sourceStatus = event.optJSONObject("task_status_source")?.let { conversationRunStatus(it) }
        val aggregate = aggregateFrame?.let { conversationRunStatus(it) }
            ?: sourceStatus?.takeIf { !it.isRunning && aggregateFrame?.optString("state") == "idle" }
        val runStatus = sourceStatus ?: aggregate
        val previousRun = aggregate?.let { status -> mutable.value.workspace.conversations.find { it.id == status.topic }?.runStatus }
        if (aggregate != null && (previousRun == null || aggregate.updatedAt >= previousRun.updatedAt) && aggregate != previousRun) {
            mutable.update { state -> state.copy(workspace = state.workspace.copy(conversations = state.workspace.conversations.map {
                if (it.id == aggregate.topic) it.copy(active = aggregate.isRunning, runStatus = aggregate) else it
            })) }
        }
        runStatus?.let(::receiveRunStatus)
        val data = event.optJSONObject("data")
        if (data?.optJSONObject("metadata")?.optString("stream_event") == "task_control") return
        val state = mutable.value
        val topic = timelineTopic
        val dataTopic = data?.first("topic", "topic_id")
        val staged = stagedTask
        val showingLive = dataTopic == topic && state.page == "chat/$topic" && state.messageTarget == 0L
        val message = data?.takeIf { showingLive || staged?.first == dataTopic }?.let { frame ->
            val decoded = chatMessage(frame)
            val run = state.workspace.conversations.find { it.id == dataTopic }?.runStatus
            if (decoded.kind == "stream_delta" && decoded.runId.isBlank() && run?.isRunning == true && run.sourceId == decoded.senderId) {
                decoded.copy(runId = run.runId)
            } else decoded
        }
        if (message != null && showingLive) {
            timeline.receive(message)
            if (message.clientId.isNotBlank()) reconcileConfirmedDelivery(topic, listOf(message))
            val publishedStream = if (message.kind == "stream_delta" || message.streamEvent == "delta") {
                state.messages.lastOrNull {
                    it.streaming && it.senderId == message.senderId && it.streamId == message.streamId && it.text.isNotBlank()
                }
            } else null
            if (publishedStream == null) {
                streamingPublishJob?.cancel()
                streamingPublishJob = null
                mutable.update { current ->
                    val revealAfter = if (active && message.sequence > 0) current.latestMessageSequence() else null
                    current.withTimeline(topic, timeline.messages, revealAfter)
                }
            } else if (streamingPublishJob?.isActive != true) {
                val liveTimeline = timeline
                // A longer bubble takes more work to lay out. Keep the first and final frames immediate.
                val frameDelay = when {
                    publishedStream.text.length >= 2400 -> 128L
                    publishedStream.text.length >= 900 -> 88L
                    else -> 48L
                }
                streamingPublishJob = viewModelScope.launch {
                    delay(frameDelay)
                    val current = mutable.value
                    if (timeline === liveTimeline && timelineTopic == topic && current.page == "chat/$topic" && current.messageTarget == 0L) {
                        mutable.update { it.withTimeline(topic, liveTimeline.messages) }
                    }
                }
            }
        } else if (message != null && staged != null && dataTopic == staged.first) {
            staged.second.receive(message)
        }
        val runChanged = runStatus != null && (previousRun?.runId != runStatus.runId || previousRun.state != runStatus.state)
        val rosterChanged = event.optJSONObject("pres")?.first("topic", "src")?.startsWith("grp_") == true ||
            event.has("session_fork") || event.optBoolean("conversation_visibility_changed") || runChanged ||
            (data != null && data.optLong("seq", data.optLong("id")) > 0)
        if (rosterChanged && metadataJob?.isActive != true) {
            metadataJob = viewModelScope.launch {
                delay(350)
                refreshJob?.join()
                refreshConversations()
            }
        }
        if (event.has("friend")) refresh()
    }

    private fun receiveRunStatus(status: ConversationRunStatus) {
        val conversation = mutable.value.workspace.conversations.find { it.id == status.topic }
        val stop = pendingTaskStop
        if (status.state in setOf("completed", "cancelled", "failed", "stale", "idle") && stop != null &&
            stop.topic == status.topic && stop.runId == status.runId && stop.agentId == status.sourceId) {
            stopJob?.cancel()
            pendingTaskStop = null
            mutable.update { it.copy(stoppingTopic = "", awaitingReplyAfter = it.awaitingReplyAfter - status.topic) }
            if (mutable.value.page == "chat/${status.topic}") {
                val feedback = when (status.state) {
                    "cancelled" -> "任务已停止。"
                    "completed" -> "该轮任务已完成。"
                    "failed" -> "该轮任务已失败。"
                    else -> "任务状态已失效，尚未确认停止。"
                }
                val message = timeline.messages.lastOrNull {
                    it.senderId == status.sourceId && it.runId == status.runId && it.sequence > 0 &&
                        it.kind == "text" && (it.text.isNotBlank() || it.blocks.isNotEmpty() || it.attachments.isNotEmpty())
                }
                mutable.update { it.copy(notice = feedback,
                    conversationNotice = message?.let { ConversationNotice(feedback, it.sequence) }) }
            }
        }
        if (status.state in setOf("completed", "cancelled", "failed", "stale")) {
            stagedTask?.takeIf { it.first == status.topic }?.second?.finishRunStreams(status.sourceId, status.runId)
            if (timelineTopic == status.topic && mutable.value.page == "chat/${status.topic}" && mutable.value.messageTarget == 0L) {
                if (timeline.finishRunStreams(status.sourceId, status.runId)) {
                    mutable.update { current -> current.withTimeline(status.topic, timeline.messages) }
                }
            }
        }
        if (conversation == null) return
        val run = Triple(status.topic, status.sourceId, status.runId)
        if (status.isRunning) {
            observedRunStarts.putIfAbsent(run, status.updatedAt)
            if (observedRunStarts.size > 128) observedRunStarts.remove(observedRunStarts.keys.first())
            return
        }
        val startedAt = observedRunStarts.remove(run) ?: 0L
        if (status.updatedAt < notificationInbox.value.since) return
        val item = runNotification(status, conversation, startedAt) ?: return
        addNotification(item, if (item.kind == WorkspaceNotificationKind.Quota) "chat/${status.topic}" else null)
    }

    private fun addNotification(item: WorkspaceNotification, quotaPage: String? = null) {
        mergeNotifications(listOf(item), quotaPage = quotaPage)
    }

    private fun syncTaskOutcomes(session: Session, manual: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (outcomeHistoryUnavailable || outcomeSyncJob?.isActive == true ||
            (!manual && lastOutcomeAttempt >= 0 && now - lastOutcomeAttempt < 60_000L)) return
        lastOutcomeAttempt = now
        val epoch = generation
        outcomeSyncJob = viewModelScope.launch {
            try {
                val inbox = notificationInbox.value
                // Replay a short overlap for concurrent commits that become visible out of order.
                var pageCursor = OutcomeCursor(maxOf(inbox.since * 1000, inbox.cursor.micros - 60_000_000), 0)
                do {
                    val page = live.taskOutcomes(session, pageCursor)
                    if (epoch != generation) return@launch
                    val conversations = mutable.value.workspace.conversations.associateBy { it.id }
                    val items = page.statuses.mapNotNull { status ->
                        val conversation = conversations[status.topic] ?: Conversation(status.topic, "任务")
                        runNotification(status, conversation, 0)
                    }
                    mergeNotifications(items, cursor = page.next, announce = !page.hasMore)
                    pageCursor = page.next
                } while (page.hasMore)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: ApiFailure) {
                if (epoch != generation) return@launch
                if (error.status in setOf(404, 405, 501)) outcomeHistoryUnavailable = true
                if (error.status == 401) report(error)
            } catch (_: java.io.IOException) {
                // Retry from the last committed page on reconnect.
            } catch (_: org.json.JSONException) {
                // Older deployments may return non-API content for unknown routes.
            } catch (_: IllegalStateException) {
                // A proxy may serve HTML or a body exceeding the API response limit.
            }
        }
    }

    private fun mergeNotifications(newItems: List<WorkspaceNotification>, cursor: OutcomeCursor? = null, quotaPage: String? = null, announce: Boolean = true) {
        val inbox = notificationInbox.value
        val visiblePage = mutable.value.page.takeIf { active }
        val keys = inbox.items.mapTo(mutableSetOf()) { it.key }
        val arrivals = newItems.filter { keys.add(it.key) }.map { item ->
            if (!item.silent && visiblePage == "chat/${item.topic}") item.copy(unread = false) else item
        }
        val items = if (arrivals.isEmpty()) inbox.items else recentNotices(inbox.items + arrivals)
        val latest = if (announce && arrivals.isNotEmpty()) {
            val newKeys = arrivals.filter { it.canAnnounce(visiblePage) }.mapTo(mutableSetOf()) { it.key }
            items.firstOrNull { it.key in newKeys }
        } else null
        val inlineQuotaPage = quotaPage?.takeIf { arrivals.any { !it.silent && it.kind == WorkspaceNotificationKind.Quota } }
        val next = inbox.copy(items = items, cursor = maxOf(cursor ?: inbox.cursor, inbox.cursor),
            latestKey = latest?.key ?: inbox.latestKey, arrivalElapsed = if (latest != null) SystemClock.elapsedRealtime() else inbox.arrivalElapsed,
            quotaPage = inlineQuotaPage ?: inbox.quotaPage)
        if (next != inbox) {
            notificationInbox.value = next
            persistNotifications()
        }
    }

    private fun persistNotifications() {
        val session = mutable.value.session ?: return
        val inbox = notificationInbox.value
        accountCacheWrites.trySend(AccountCacheWrite(session, { saveNotificationInbox(session, inbox) }))
    }

    internal fun readAllNotifications() {
        val items = notificationInbox.value.items.map { it.copy(unread = false) }
        notificationInbox.update { it.copy(items = items) }
        persistNotifications()
    }

    internal fun readNotification(item: WorkspaceNotification) {
        if (notificationInbox.value.items.none { it.key == item.key && it.unread }) return
        val items = notificationInbox.value.items.map { if (it.key == item.key) it.copy(unread = false) else it }
        notificationInbox.update { it.copy(items = items) }
        persistNotifications()
    }

    internal suspend fun openSystemTaskNotice(key: String): Boolean {
        val session = mutable.value.session ?: return false
        val epoch = generation
        val item = notificationInbox.value.items.firstOrNull { it.key == key }
            ?: withContext(Dispatchers.IO) { storage.backgroundNotices(session).firstOrNull { it.key == key } }
        if (epoch != generation || item == null || item.silent) return false
        if (notificationInbox.value.items.none { it.key == key }) mergeNotifications(listOf(item), announce = false)
        openNotification(item)
        return true
    }

    internal fun openNotification(item: WorkspaceNotification) {
        readNotification(item)
        if (item.kind == WorkspaceNotificationKind.Quota) navigate("commercial")
        else {
            openConversation(item.topic, item.title)
            val session = mutable.value.session ?: return
            val page = "chat/${item.topic}"
            if (mutable.value.page != page || mutable.value.preview || item.sourceId.isBlank()) return
            val epoch = generation
            val localSend = mutable.value.localSendRevision
            notificationNavigationJob?.cancel()
            notificationNavigationJob = viewModelScope.launch {
                try {
                    historyJob?.join()
                    if (epoch != generation || mutable.value.page != page || mutable.value.localSendRevision != localSend) return@launch
                    val cached = timeline.messages.lastOrNull {
                        item.runId.isNotBlank() && it.runId == item.runId && it.senderId == item.sourceId &&
                            it.kind == "text" && it.sequence > 0 && it.streamEvent !in setOf("delta", "cancel")
                    }
                    if (cached != null) {
                        locateMessage(cached.sequence, "任务结果")
                        return@launch
                    }
                    var before = 0L
                    repeat(5) {
                        if (epoch != generation || mutable.value.page != page || mutable.value.localSendRevision != localSend) return@launch
                        val result = request(session, "/api/messages", mapOf("topic_id" to item.topic, "latest" to "1",
                            "limit" to "50", "before_id" to before.toString()))
                        val (target, next, hasMore) = withContext(Dispatchers.Default) {
                            val ids = notificationReplyMessages(item, result)
                            val raw = result.objects("messages")
                            Triple(ids.lastOrNull()?.sequence, result.optLong("next_before_id", raw.minOfOrNull { chatMessage(it).sequence } ?: 0L),
                                result.optBoolean("has_more", raw.size == 50))
                        }
                        ensureActive()
                        if (mutable.value.localSendRevision != localSend) return@launch
                        if (target != null || !hasMore || next <= 0 || (before > 0 && next >= before)) {
                            target?.let { locateMessage(it, "任务结果") }
                            return@launch
                        }
                        before = next
                    }
                } catch (canceled: CancellationException) { throw canceled }
                catch (_: Exception) { /* The destination conversation remains available. */ }
            }
        }
    }

    internal suspend fun resolveNotificationReply(item: WorkspaceNotification): String? {
        val session = mutable.value.session ?: return null
        if (item.kind == WorkspaceNotificationKind.Quota || item.sourceId.isBlank()) return null
        return try {
            val result = request(session, "/api/messages", mapOf("topic_id" to item.topic, "latest" to "1", "limit" to "50"))
            withContext(Dispatchers.Default) { replyForNotification(item, result) }
        } catch (canceled: CancellationException) {
            throw canceled
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun verifyRealtimeSession() {
        val session = mutable.value.session ?: return
        val epoch = generation
        try {
            live.restore(session)
            currentCoroutineContext().ensureActive()
            if (epoch != generation) return
            // Older servers authenticate sockets only through URL parameters.
            // HTTP success proves this is a transport mismatch, not an expired account.
            realtimeFallback = true
            mutable.update { it.copy(connection = "自动同步") }
            startPolling()
        } catch (error: CancellationException) { throw error }
        catch (error: Exception) {
            if (epoch == generation) {
                if (error is ApiFailure && error.status == 401) logout(error.message, keepAccountData = true)
                else {
                    realtimeFallback = true
                    mutable.update { it.copy(connection = "自动同步") }
                    startPolling()
                }
            }
        }
    }

    private fun WorkspaceState.latestMessageSequence() =
        messages.lastOrNull { it.sequence > 0 && it.kind != "runtime_plan" }?.sequence ?: 0L

    private fun WorkspaceState.withTimeline(
        topic: String,
        updatedMessages: List<ChatMessage>,
        revealAfter: Long? = null,
    ): WorkspaceState {
        val after = awaitingReplyAfter[topic]
        val agent = workspace.conversations.find { it.id == topic }?.agentId
        val replyStarted = after != null && updatedMessages.any { message ->
            message.senderId == agent && ((message.streaming && message.text.isNotBlank()) ||
                message.sequence > after || message.afterSequence >= after)
        }
        val fresh = revealAfter?.let { boundary ->
            updatedMessages.lastOrNull { incoming ->
                incoming.sequence > boundary && incoming.senderId.isNotBlank() && incoming.senderId != session?.userId &&
                    incoming.kind == "text" && incoming.text.isNotBlank() &&
                    (incoming.senderId == agent || workspace.employees.any { it.id == incoming.senderId } ||
                        runCatching { JSONObject(incoming.raw).optString("role") == "assistant" }.getOrDefault(false)) &&
                    (incoming.streamId.isEmpty() || messages.none {
                        it.sequence == 0L && it.senderId == incoming.senderId && it.streamId == incoming.streamId && it.text.isNotBlank()
                    })
            }
        }
        val arrival = fresh?.let { message ->
            val textParts = message.blocks.count { block ->
                runCatching { JSONObject(block).optString("type") == "text" }.getOrDefault(false)
            }.coerceAtLeast(1)
            ReplyArrival(topic, message.sequence, SystemClock.elapsedRealtime(), textParts)
        } ?: replyArrival
        return copy(messages = updatedMessages, replyArrival = arrival,
            awaitingReplyAfter = if (replyStarted) awaitingReplyAfter - topic else awaitingReplyAfter)
    }

    internal fun consumeReplyArrival(arrival: ReplyArrival) {
        mutable.update { if (it.replyArrival == arrival) it.copy(replyArrival = null) else it }
    }

    private fun awaitAgentReply(topic: String, sequence: Long) {
        if (sequence <= 0 || agentFor(topic).isBlank()) return
        if (mutable.value.workspace.conversations.any { it.id == topic && it.active }) return
        mutable.update { it.copy(awaitingReplyAfter = it.awaitingReplyAfter + (topic to sequence)) }
        val epoch = generation
        viewModelScope.launch {
            delay(20_000)
            if (epoch == generation) mutable.update {
                if (it.awaitingReplyAfter[topic] == sequence) it.copy(awaitingReplyAfter = it.awaitingReplyAfter - topic) else it
            }
        }
    }

    private fun startPolling() {
        if (pollingJob?.isActive == true) return
        pollingJob = viewModelScope.launch {
            var tick = 0
            while (active && mutable.value.session != null && !mutable.value.preview) {
                if (realtimeFallback && tick > 0 && tick % 12 == 0) mutable.value.session?.let(channel::connect)
                if (!realtimeFallback || tick++ % 3 == 0) refreshConversations()
                loadMessages(quiet = true)
                delay(if (realtimeFallback) 5_000 else 15_000)
            }
        }
    }

    fun quoteMessage(turn: MessageTurn) {
        val state = mutable.value
        if (!state.page.startsWith("chat/") || turn.messageId <= 0 || turn.streaming) return
        if (state.messages.none { it.sequence == turn.messageId && it.senderId == turn.senderId }) return
        val name = turn.senderName.ifBlank { state.workspace.employees.find { it.id == turn.senderId }?.name.orEmpty() }
        mutable.update { it.copy(quote = MessageQuote(turn.messageId, name, turn.text.joinToString("\n\n"))) }
        persistComposer()
    }

    fun clearQuote() {
        mutable.update { it.copy(quote = null) }
        persistComposer()
    }

    fun regenerate(turn: MessageTurn) {
        val state = mutable.value
        if (!state.page.startsWith("chat/")) return
        val draft = regenerationDraft(state.messages, turn, state.session?.userId.orEmpty())
        if (draft == null) { notice("未找到原任务，请加载更早的消息后重试。"); return }
        sendDraft(regeneration = draft)
    }

    fun send(taskTitle: String = "") {
        val state = mutable.value
        val attempt = state.unconfirmedSend
        if (attempt == null) sendDraft(taskTitle)
        else if (ComposerDraft(state.draft, state.attachments, quote = state.quote).deliveryFingerprint() == attempt.fingerprint) {
            retryFailedSend()
        }
    }

    fun retryFailedSend() {
        val attempt = mutable.value.unconfirmedSend ?: return
        sendDraft(retry = attempt)
    }

    fun continueEditingAfterSend() {
        val state = mutable.value
        val session = state.session ?: return
        if (state.unconfirmedSend == null || state.sending) return
        persistComposer()
        saveComposerDraft(session, sendAttemptTopic(currentDraftTopic()), ComposerDraft())
        mutable.update { it.copy(unconfirmedSend = null) }
    }

    fun loadProjects() {
        val state = mutable.value
        val session = state.session ?: return
        if (state.preview || state.projectsLoading) return
        val epoch = generation
        mutable.update { it.copy(projectsLoading = true, projectsError = null) }
        projectsJob = viewModelScope.launch {
            try {
                val projects = request(session, "/api/projects").objects("projects").mapNotNull(::parseProject)
                mutable.update { it.copy(projectsLoaded = true, workspace = it.workspace.copy(projects = projects)) }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                if (epoch == generation) mutable.update { it.copy(projectsError = "项目暂时无法读取。") }
            } finally {
                if (epoch == generation) mutable.update { it.copy(projectsLoading = false) }
            }
        }
    }

    private fun parseProject(value: JSONObject): Project? {
        val id = value.optLong("id")
        val name = value.first("name")
        return if (id > 0 && name.isNotBlank()) Project(id.toString(), name) else null
    }

    fun createProject(name: String, onCreated: (Project) -> Unit) = action { session ->
        val response = request(session, "/api/projects", method = "POST", body = JSONObject().put("name", name.trim()))
        val project = response.optJSONObject("project")?.let(::parseProject) ?: error("未收到可用的项目信息。")
        updateProjects(session) {
            it.copy(workspace = it.workspace.copy(projects = listOf(project) + it.workspace.projects.filterNot { item -> item.id == project.id }))
        }
        onCreated(project)
    }

    fun renameProject(id: String, name: String, onSuccess: () -> Unit) = action { session ->
        val trimmed = name.trim()
        require(trimmed.isNotEmpty()) { "请输入项目名称。" }
        request(session, "/api/projects", method = "PATCH", body = JSONObject().put("project_id", id.toLong()).put("name", trimmed))
        updateProjects(session) { state ->
            state.copy(workspace = state.workspace.copy(projects = state.workspace.projects.map { if (it.id == id) it.copy(name = trimmed) else it }))
        }
        onSuccess()
    }

    fun deleteProject(id: String, onSuccess: () -> Unit) = action { session ->
        request(session, "/api/projects", query = mapOf("project_id" to id), method = "DELETE")
        updateProjects(session) { state ->
            state.copy(newTaskProjectId = state.newTaskProjectId.takeUnless { it == id }.orEmpty(),
                workspace = state.workspace.copy(projects = state.workspace.projects.filterNot { it.id == id },
                    conversations = state.workspace.conversations.map { if (it.projectId == id) it.copy(projectId = "") else it }))
        }
        onSuccess()
    }

    private fun updateProjects(session: Session, change: (WorkspaceState) -> WorkspaceState) {
        projectsJob?.cancel()
        mutable.update { change(it).copy(projectsLoading = false) }
        val updated = mutable.value.workspace
        accountCacheWrites.trySend(AccountCacheWrite(session, { saveWorkspace(session, updated) }))
    }

    private suspend fun assignProject(session: Session, topic: String, projectId: String) {
        if (projectId.isEmpty()) {
            request(session, "/api/projects/topic", query = mapOf("topic_id" to topic), method = "DELETE")
        } else {
            request(session, "/api/projects/topic", method = "POST",
                body = JSONObject().put("topic_id", topic).put("project_id", projectId.toLong()))
        }
        mutable.update { current ->
            current.copy(workspace = current.workspace.copy(conversations = current.workspace.conversations.map {
                if (it.id == topic) it.copy(projectId = projectId) else it
            }))
        }
    }

    fun moveToProject(topic: String, projectId: String, onSuccess: () -> Unit) = action { session ->
        assignProject(session, topic, projectId)
        refreshConversations()
        onSuccess()
    }

    fun startProjectTask(projectId: String = "") {
        val state = mutable.value
        if (state.sending || state.uploading || state.taskCreationUncertain) return
        if (state.newTaskProjectId == projectId && state.page == "home") return
        persistComposer()
        discardVoiceInput()
        mutable.update { it.copy(newTaskProjectId = projectId) }
        if (state.page == "home") restoreComposer(currentDraftTopic())
        else {
            pages.clear()
            openPage("home")
        }
    }

    fun renameNewTask(title: String) {
        if (mutable.value.page != "home") return
        mutable.update { it.copy(newTaskTitle = title.trim()) }
        persistComposer()
    }

    private fun sendDraft(taskTitle: String = "", regeneration: ComposerDraft? = null, retry: ComposerDraft? = null) {
        val state = mutable.value
        val session = state.session ?: return
        if (sendJob?.isActive == true || state.uploading || (regeneration == null && state.failedAttachmentCount > 0)) return
        if (state.preview) { report(IllegalStateException("调试预览不发送任务，请使用真实账号登录。")); return }
        if (regeneration == null && retry == null && state.draft.isBlank() && state.attachments.isEmpty()) return
        if (state.taskCreationUncertain && state.page == "home") { report(IllegalStateException("上次创建结果未确认，请先刷新并检查历史任务。")); return }
        val originalTopic = currentDraftTopic()
        val newTask = state.page == "home"
        if (!newTask && state.stoppingTopic == originalTopic) return
        val followup = regeneration == null && state.conversationRunning
        if (state.messageTarget > 0) showLatestMessages()
        draftSaveJob?.cancel()
        persistComposer()
        val epoch = generation
        val original = regeneration ?: retry ?: composerDraft(session, originalTopic)
        val snapshot = if (newTask && original.taskCreationId.isBlank()) {
            original.copy(taskCreationId = UUID.randomUUID().toString())
        } else original
        mutable.update {
            it.copy(sending = true, unconfirmedSend = null, localSendRevision = it.localSendRevision + 1, error = null,
                pendingSend = if (regeneration == null) PendingSend(state.page, snapshot) else null)
        }
        sendJob = viewModelScope.launch {
            var topic = originalTopic
            var assigningProject = false
            try {
                if (newTask) {
                    require(state.employeeId.toLongOrNull()?.let { it > 0 } == true) { "请先选择 Agent。" }
                    val name = taskTitle.ifBlank { snapshot.taskTitle }.takeUnless { it.isBlank() || it == "新任务" }
                        ?: snapshot.text.trim().replace(Regex("\\s+"), " ").take(36).ifBlank { "附件任务" }
                    persistDeliveryDraft(session, topic, snapshot.copy(pendingTaskAgent = state.employeeId))
                    val created = request(session, "/api/groups/create", method = "POST", body = JSONObject()
                        .put("name", name).put("kind", "agent_task").put("client_task_id", snapshot.taskCreationId)
                        .put("member_ids", JSONArray().put(state.employeeId.toLong())))
                    ensureActive()
                    if (epoch != generation) return@launch
                    val groupId = maxOf(created.optJSONObject("group")?.optLong("id") ?: 0, created.optLong("group_id"))
                    check(groupId > 0) { "创建结果未确认，请检查历史任务。" }
                    topic = "grp_$groupId"
                    stagedTask = topic to MessageTimeline()
                    persistDeliveryDraft(session, topic, snapshot.copy(pendingTaskAgent = "", taskTitle = "", taskCreationId = ""))
                    persistComposer()
                    refreshJob?.cancel()
                    refreshJob = null
                    val conversation = Conversation(topic, name, agentId = state.employeeId, task = true, date = Instant.now().toString())
                    mutable.update {
                        it.copy(workspace = it.workspace.copy(conversations =
                            listOf(conversation) + it.workspace.conversations.filterNot { item -> item.id == topic }),
                            taskCreationUncertain = false)
                    }
                    if (state.newTaskProjectId.isNotBlank()) {
                        assigningProject = true
                        assignProject(session, topic, state.newTaskProjectId)
                        assigningProject = false
                    }
                }
                val deliverySlot = if (regeneration != null) "regenerate:$topic" else topic
                val fingerprint = snapshot.deliveryFingerprint()
                val saved = if (regeneration != null) withContext(Dispatchers.IO) { storage.draft(session, deliverySlot) }
                    else composerDraft(session, deliverySlot)
                val clientId = when {
                    retry != null -> retry.clientId
                    saved.fingerprint == fingerprint && saved.clientId.isNotBlank() -> saved.clientId
                    newTask -> snapshot.taskCreationId
                    else -> UUID.randomUUID().toString()
                }
                val sendingFollowup = retry?.followup ?: (followup || (saved.clientId == clientId && saved.followup) ||
                    clientId in mutable.value.conversationFollowups[topic]?.pendingClientIds.orEmpty())
                val delivery = snapshot.copy(clientId = clientId, fingerprint = fingerprint,
                    taskTitle = "", taskCreationId = "", followup = sendingFollowup)
                if (regeneration != null) persistDeliveryDraft(session, deliverySlot, delivery)
                else {
                    if (currentDraftTopic() == topic) persistComposer()
                    val current = composerDraft(session, topic)
                    val completion = CompletableDeferred<Unit>()
                    saveComposerDrafts(session, mapOf(
                        topic to current.copy(clientId = clientId, fingerprint = fingerprint, followup = sendingFollowup),
                        sendAttemptTopic(topic) to delivery,
                    ), completion)
                    completion.await()
                }
                if (sendingFollowup) {
                    mutable.update {
                        val batch = it.conversationFollowups[topic] ?: ConversationFollowups()
                        it.copy(conversationFollowups = it.conversationFollowups +
                            (topic to batch.copy(pendingClientIds = batch.pendingClientIds + clientId)))
                    }
                }
                val body = messageSendBody(topic, snapshot, clientId)
                if (sendingFollowup) body.put("metadata", JSONObject().put("task_followup", true))
                mutable.update { it.copy(pendingSend = it.pendingSend?.copy(clientId = clientId)) }
                val result = request(session, "/api/messages/send", method = "POST", body = body)
                ensureActive()
                if (epoch != generation) return@launch
                notificationInbox.update { inbox ->
                    if (inbox.quotaPage == state.page || inbox.quotaPage == "chat/$topic") inbox.copy(quotaPage = null) else inbox
                }
                val receipt = result.optJSONObject("message") ?: result
                val delivered = JSONObject(body.toString()).put("from_uid", session.userId).put("from_name", session.name)
                receipt.keys().forEach { key -> delivered.put(key, receipt.get(key)) }
                val deliveredMessage = chatMessage(delivered)
                if (regeneration == null && !sendingFollowup) awaitAgentReply(topic, deliveredMessage.sequence)
                if (newTask) {
                    lastTaskEmployeeId = state.employeeId
                    val savedSelection = CompletableDeferred<Unit>()
                    accountCacheWrites.send(AccountCacheWrite(session, {
                        saveLastTaskEmployeeId(session, state.employeeId)
                    }, savedSelection))
                    try { savedSelection.await() }
                    catch (canceled: CancellationException) { throw canceled }
                    catch (_: Exception) { notice("任务已发送，暂时无法保存默认员工。") }
                    if (epoch != generation) return@launch
                    finishCreatedTask(session, originalTopic, topic, snapshot, confirmedMessage = deliveredMessage.takeIf { it.sequence > 0 })
                }
                if (currentDraftTopic() == topic) persistComposer()
                val latest = composerDraft(session, topic)
                val clearComposer = regeneration == null && latest.text == snapshot.text &&
                    latest.attachments == snapshot.attachments && latest.quote == snapshot.quote
                if (regeneration != null) saveComposerDraft(session, deliverySlot, ComposerDraft())
                else {
                    val nextDraft = if (clearComposer) ComposerDraft()
                        else latest.copy(clientId = "", fingerprint = "", followup = false)
                    saveComposerDrafts(session, mapOf(topic to nextDraft, sendAttemptTopic(topic) to ComposerDraft()))
                }
                val currentTimeline = timeline.takeIf { timelineTopic == topic }
                currentTimeline?.receive(deliveredMessage)
                mutable.update { state ->
                    val batch = state.conversationFollowups[topic]
                    val withReceipt = if (batch != null && sendingFollowup && deliveredMessage.sequence > 0) {
                        val sequence = deliveredMessage.sequence
                        state.copy(conversationFollowups = state.conversationFollowups + (topic to batch.copy(
                            pendingClientIds = batch.pendingClientIds - clientId,
                            sentMessageIds = batch.sentMessageIds + sequence,
                            lastSentMessageId = sequence,
                        )))
                    } else state
                    val received = currentTimeline?.let { withReceipt.withTimeline(topic, it.messages) } ?: withReceipt
                    val confirmed = received.copy(pendingSend = null,
                        unconfirmedSend = if (received.page == "chat/$topic") null else received.unconfirmedSend)
                    if (clearComposer && confirmed.page == "chat/$topic") confirmed.copy(draft = "", attachments = emptyList(), quote = null)
                    else confirmed
                }
                if (currentTimeline != null) {
                    historyJob?.cancel(); historyJob = null; loadMessages(quiet = true)
                }
                refresh()
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (epoch == generation) {
                    if ((error as? ApiFailure)?.status == 402 && !assigningProject) {
                        val now = System.currentTimeMillis()
                        val destination = if (topic.startsWith("grp_") || topic.startsWith("p2p_")) "chat/$topic" else state.page
                        addNotification(WorkspaceNotification(
                            topic, WorkspaceNotificationKind.Quota, "模型额度不足", "未能发送消息。请查看模型额度和套餐权益。",
                            notificationTime(now), "", key = "quota:${UUID.randomUUID()}", finishedAt = now,
                            silent = mutable.value.workspace.conversations.any { it.id == topic && it.notificationsMuted },
                        ), destination)
                    }
                    if (newTask && topic != originalTopic) finishCreatedTask(session, originalTopic, topic, snapshot)
                    if (regeneration == null && mutable.value.page == "chat/$topic") {
                        val attempt = composerDraft(session, sendAttemptTopic(topic)).takeIf { it.clientId.isNotBlank() }
                        mutable.update { it.copy(unconfirmedSend = attempt) }
                    }
                    if (newTask && topic == originalTopic) {
                        val uncertain = error !is ApiFailure || error.status >= 500
                        val latest = composerDraft(session, topic)
                        saveComposerDraft(session, topic, latest.copy(pendingTaskAgent = if (uncertain) state.employeeId else "",
                            taskCreationId = if (uncertain) snapshot.taskCreationId else ""))
                        mutable.update { it.copy(taskCreationUncertain = uncertain) }
                    }
                    report(error, when {
                        regeneration != null -> "重新生成结果未确认，请刷新对话后重试此操作。"
                        assigningProject -> "任务已创建，归入项目未确认。请在历史任务中检查项目归属，草稿仍在任务内。"
                        newTask && topic == originalTopic -> "创建结果未确认，草稿已保留。请先检查历史任务。"
                        else -> "发送结果未确认，草稿已保留。刷新对话后可重试，相同内容会沿用发送编号。"
                    })
                }
            } finally {
                if (epoch == generation) {
                    if (newTask) stagedTask = null
                    mutable.update { it.copy(sending = false, pendingSend = null) }
                    if (timelineTopic == topic) reconcileConfirmedDelivery(topic, timeline.messages)
                }
            }
        }
    }

    private fun finishCreatedTask(session: Session, draftTopic: String, topic: String, sent: ComposerDraft,
        confirmedMessage: ChatMessage? = null) {
        persistComposer()
        val latest = composerDraft(session, draftTopic)
        if (latest.text == sent.text && latest.attachments == sent.attachments && latest.quote == sent.quote && latest.taskTitle == sent.taskTitle) {
            saveComposerDraft(session, draftTopic, ComposerDraft())
        } else {
            saveComposerDraft(session, draftTopic, latest.copy(pendingTaskAgent = "", taskCreationId = ""))
        }
        if (mutable.value.page == "home") {
            mutable.update { it.copy(newTaskProjectId = "") }
            openPage("chat/$topic", confirmedMessage = confirmedMessage)
        }
    }

    fun acknowledgeTaskCreation() {
        val session = mutable.value.session ?: return
        val draftTopic = currentDraftTopic()
        val saved = composerDraft(session, draftTopic)
        saveComposerDraft(session, draftTopic, saved.copy(pendingTaskAgent = ""))
        mutable.update { it.copy(taskCreationUncertain = false, error = null) }
    }

    private suspend fun uploadUri(
        session: Session, uri: Uri, maxMiB: Int, imagesOnly: Boolean = false, type: String? = null,
    ): JSONObject = withContext(Dispatchers.IO) {
        val resolver = getApplication<Application>().contentResolver
        val mime = resolver.getType(uri) ?: "application/octet-stream"
        require(!imagesOnly || mime in setOf("image/png", "image/jpeg", "image/gif", "image/webp")) {
            "请选择 PNG、JPG、GIF 或 WebP 图片。"
        }
        var name = "attachment"
        var size = -1L
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) { name = cursor.getString(0) ?: name; if (!cursor.isNull(1)) size = cursor.getLong(1) }
        }
        val limit = maxMiB * 1024L * 1024
        require(size <= limit) { "请选择 ${maxMiB} MB 以内的文件。" }
        val staging = java.io.File(getApplication<Application>().cacheDir, "upload-staging").apply { mkdirs() }
        staging.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > 86_400_000L }?.forEach { it.delete() }
        val temp = java.io.File.createTempFile("upload-", ".part", staging)
        try {
            resolver.openInputStream(uri)?.use { input -> temp.outputStream().use { output ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var total = 0L
                while (true) {
                    ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    require(total <= limit) { "文件超过 ${maxMiB} MB。" }
                    output.write(buffer, 0, count)
                }
            } } ?: error("无法读取所选文件。")
            JSONObject(if (type == null) repository.upload(session, temp, name, mime)
                else repository.upload(session, temp, name, mime, type))
        } finally {
            temp.delete()
        }
    }

    suspend fun uploadFeedbackImage(session: Session, uri: Uri): JSONObject {
        check(repository === live && !mutable.value.preview) { "请使用真实账号上传反馈图片。" }
        return uploadUri(session, uri, 8, imagesOnly = true, type = "feedback")
    }

    fun attach(uri: Uri) = attachMany(listOf(uri))

    fun attachMany(uris: List<Uri>, limit: Int = Int.MAX_VALUE) {
        val state = mutable.value
        val session = state.session ?: return
        if (uris.isEmpty() || state.preview || uploadJob?.isActive == true || state.sending) return
        val topic = currentDraftTopic()
        val available = (limit - state.attachments.size - state.pendingAttachments.size).coerceAtLeast(0)
        if (uris.size > available) notice("最多添加 ${ComposerPhotoLimit} 个照片附件。")
        if (available == 0) return
        uploadAttachments(session, topic, uris.distinct().take(available), emptyList())
    }

    fun retryAttachments() {
        val state = mutable.value
        val session = state.session ?: return
        val topic = currentDraftTopic()
        val pending = state.pendingAttachments
        if (pending.isEmpty() || state.sending || uploadJob?.isActive == true) return
        uploadAttachments(session, topic, emptyList(), pending)
    }

    fun discardFailedAttachments() {
        val state = mutable.value
        val session = state.session ?: return
        if (state.uploading || state.pendingAttachments.isEmpty()) return
        val topic = currentDraftTopic()
        val saved = composerDraft(session, topic)
        val completion = CompletableDeferred<Unit>()
        saveComposerDraft(session, topic, saved.copy(pendingAttachments = emptyList()), completion)
        mutable.update { it.copy(pendingAttachments = emptyList()) }
        viewModelScope.launch {
            try {
                completion.await()
                withContext(Dispatchers.IO) { saved.pendingAttachments.forEach { storage.removeAttachmentDraft(session, it) } }
            } catch (canceled: CancellationException) { throw canceled }
            catch (failure: Exception) {
                if (mutable.value.session == session && currentDraftTopic() == topic) report(failure)
            }
        }
    }

    private suspend fun stageAttachment(session: Session, uri: Uri): LocalAttachmentDraft = withContext(Dispatchers.IO) {
        val resolver = getApplication<Application>().contentResolver
        val mime = resolver.getType(uri) ?: "application/octet-stream"
        val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }.orEmpty().ifBlank { "附件" }.take(255)
        val draft = LocalAttachmentDraft(UUID.randomUUID().toString(), name, mime)
        val context = currentCoroutineContext()
        resolver.openInputStream(uri)?.use {
            storage.stageAttachmentDraft(session, draft, it, 100L * 1024 * 1024) { context.ensureActive() }
        } ?: error("无法读取所选文件。")
        draft
    }

    private suspend fun saveAttachmentEdit(session: Session, topic: String, draft: ComposerDraft) {
        val completion = CompletableDeferred<Unit>()
        saveComposerDraft(session, topic, draft, completion)
        if (currentDraftTopic() == topic) mutable.update {
            it.copy(attachments = draft.attachments, pendingAttachments = draft.pendingAttachments)
        }
        completion.await()
    }

    private fun uploadAttachments(session: Session, topic: String, uris: List<Uri>, retry: List<LocalAttachmentDraft>) {
        persistComposer()
        val epoch = generation
        mutable.update { it.copy(uploading = true, error = null) }
        uploadJob = viewModelScope.launch {
            try {
                val staged = retry.toMutableList()
                var stagingFailure: Exception? = null
                for (uri in uris) {
                    try {
                        val file = stageAttachment(session, uri)
                        val saved = composerDraft(session, topic)
                        saveAttachmentEdit(session, topic, saved.copy(pendingAttachments = saved.pendingAttachments + file))
                        staged += file
                    } catch (canceled: CancellationException) { throw canceled }
                    catch (failure: Exception) { stagingFailure = failure }
                }
                for (file in staged) {
                    try {
                        val uploaded = withContext(Dispatchers.IO) {
                            val local = storage.attachmentDraftFile(session, file)
                            require(local.isFile) { "本机附件无法读取，请重新选择。" }
                            attachment(JSONObject(repository.upload(session, local, file.name, file.mime)))
                        }
                        val saved = composerDraft(session, topic)
                        saveAttachmentEdit(session, topic, saved.copy(attachments = saved.attachments + uploaded,
                            pendingAttachments = saved.pendingAttachments - file))
                        withContext(Dispatchers.IO) { storage.removeAttachmentDraft(session, file) }
                    } catch (canceled: CancellationException) { throw canceled }
                    catch (failure: Exception) {
                        if ((failure as? ApiFailure)?.status == 401) {
                            report(failure)
                            return@launch
                        }
                        if (currentDraftTopic() == topic &&
                            (failure is IllegalArgumentException || (failure as? ApiFailure)?.status in setOf(400, 413, 415))) {
                            report(failure, "无法上传「${file.name}」。")
                        }
                    }
                }
                if (epoch == generation && currentDraftTopic() == topic) stagingFailure?.let { report(it, "有附件未能保存到本机。") }
            }
            finally { if (epoch == generation) mutable.update { it.copy(uploading = false) } }
        }
    }

    fun stop() {
        val state = mutable.value
        val session = state.session ?: return
        if (state.preview || !state.conversationRunning || pendingTaskStop != null) return
        val topic = state.page.removePrefix("chat/")
        val conversation = state.workspace.conversations.find { it.id == topic }
        val run = conversation?.runStatus?.takeIf { it.canStopNow }
        var stop = TaskStop(topic, run?.sourceId ?: conversation?.agentId.orEmpty(), run?.runId.orEmpty())
        val epoch = generation
        pendingTaskStop = stop
        mutable.update { it.copy(stoppingTopic = topic, error = null, notice = null) }
        stopJob = viewModelScope.launch {
            try {
                if (channel.canSendControl && stop.runId.isEmpty()) {
                    val latest = repository.conversations(session).firstOrNull { it.id == topic }?.runStatus
                    currentCoroutineContext().ensureActive()
                    if (epoch != generation || mutable.value.page != "chat/$topic") return@launch
                    if (latest == null || !latest.canStopNow) {
                        refreshConversations()
                        notice("没有找到仍在执行的这轮任务，正在同步最新进度。")
                        return@launch
                    }
                    stop = TaskStop(topic, latest.sourceId, latest.runId)
                    pendingTaskStop = stop
                }
                val dispatch = channel.stop(topic, stop.agentId, stop.runId)
                if (dispatch == StopDispatch.Unavailable) {
                    val controlId = UUID.randomUUID().toString()
                    val receipt = try {
                        request(session, "/api/messages/stop", method = "POST", body = JSONObject()
                            .put("topic_id", topic).put("control_id", controlId)
                            .put("target_bot_uid", stop.agentId.toLongOrNull())
                            .put("expected_run_id", stop.runId.ifBlank { null }))
                    } catch (error: ApiFailure) {
                        if (error.status !in setOf(404, 405, 501)) throw error
                        if (realtimeFallback) throw IllegalStateException("服务器尚未开放安卓实时连接，停止请求未送达。")
                        if (channel.canSendControl) throw IllegalStateException("当前服务器不支持停止这轮任务，请刷新查看最新状态。")
                        throw IllegalStateException("当前服务器需要实时连接才能停止任务，请恢复连接后重试。")
                    }
                    check(receipt.optString("control_id") == controlId && receipt.optString("topic_id") == topic &&
                        (stop.runId.isEmpty() || receipt.optString("expected_run_id") == stop.runId)) {
                        "停止请求尚未确认，请检查任务状态。"
                    }
                }
                if (epoch == generation && pendingTaskStop === stop) {
                    refreshConversations()
                    if (mutable.value.page == "chat/$topic") loadMessages(quiet = true)
                    delay(30_000)
                    if (pendingTaskStop === stop) {
                        refreshConversations()
                        notice(when (dispatch) {
                            StopDispatch.AgentAccepted -> "Agent 已收到停止请求，尚未确认退出，可以稍后重试。"
                            StopDispatch.Forwarded -> "停止请求已转发，尚未确认 Agent 已停止。"
                            StopDispatch.Unavailable -> "尚未收到任务结束状态，请查看最新进度。"
                        })
                    }
                }
            } catch (canceled: CancellationException) { throw canceled }
            catch (error: Exception) {
                if (epoch == generation && pendingTaskStop === stop) {
                    if (error is ApiFailure && error.status == 409) {
                        refreshConversations()
                        if (mutable.value.page == "chat/$topic") loadMessages(quiet = true)
                        notice("任务运行状态已变更，正在同步最新进度。")
                    } else report(error)
                }
            } finally {
                if (epoch == generation && pendingTaskStop === stop) {
                    pendingTaskStop = null
                    mutable.update { it.copy(stoppingTopic = "") }
                }
            }
        }
    }

    suspend fun request(session: Session, path: String, query: Map<String, String> = emptyMap(), method: String = "GET", body: JSONObject? = null): JSONObject {
        val epoch = generation
        val source = repository
        val result = if (source is HttpWorkspaceRepository) {
            source.api(session.server, path, session.token, method, query, body)
        } else {
            JSONObject(source.resource(session, path, query, method, body?.toString()))
        }
        currentCoroutineContext().ensureActive()
        if (epoch != generation) throw CancellationException()
        return result
    }

    fun action(onFailure: ((String) -> Unit)? = null, block: suspend (Session) -> Unit) {
        val session = mutable.value.session ?: return
        if (mutable.value.busy) return
        val epoch = generation
        mutable.update { it.copy(busy = true, error = null, notice = null) }
        val job = viewModelScope.launch {
            try { block(session); ensureActive() }
            catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (epoch == generation) {
                    if (onFailure == null || (error is ApiFailure && error.status == 401)) report(error)
                    else onFailure(operationErrorMessage(error))
                }
            }
            finally { if (epoch == generation) mutable.update { it.copy(busy = false) } }
        }
        actions.add(job)
        job.invokeOnCompletion { actions.remove(job) }
    }

    fun notice(text: String) { mutable.update { it.copy(notice = text, conversationNotice = null) } }

    internal fun createCommercialPurchase(purchase: CommercialPurchase, onFailure: (String) -> Unit) {
        val current = mutable.value
        val page = current.page
        val expectedPage = if (purchase.planId == null) "commercial-topup" else "commercial-plans"
        if (!current.resource.loaded || current.resource.loading || current.resource.error != null) return
        val catalog = current.resource.value
        if (page != expectedPage || !alipayAvailable(catalog)) return
        action(onFailure) { session ->
            val saved = withContext(Dispatchers.IO) {
                storage.read(session, purchase.storageKey)?.takeIf(String::isNotBlank)?.let(::JSONObject)
                    ?: JSONObject().put("id", UUID.randomUUID().toString()).also {
                        storage.write(session, purchase.storageKey, it.toString())
                    }
            }
            // Reuse the request after a timeout, or reopen the order if we already received it.
            val existingOrder = commercialOrderNumber(saved.optString("order_no"))
            val response = try {
                if (existingOrder != null) request(session, CommercialOrdersPath, mapOf("order_no" to existingOrder))
                else request(session, CommercialOrdersPath, method = "POST", body = purchase.requestBody(saved.getString("id")))
            } catch (error: ApiFailure) {
                throw commercialActionError(error)
            }
            val order = response.optJSONObject("order")
            check(order != null && purchase.matchesOrder(order)) { "订单内容暂时无法确认，请在订单记录中查看。" }
            val orderNo = commercialOrderNumber(order.optString("order_no"))
            check(orderNo != null && (existingOrder == null || existingOrder == orderNo)) { "暂时无法读取订单编号，请在订单记录中查看。" }
            withContext(Dispatchers.IO) {
                val value = if (commercialOrderFinished(order)) "" else saved.put("order_no", orderNo).toString()
                storage.write(session, purchase.storageKey, value)
            }
            if (mutable.value.page == page) navigate("commercial-order/$orderNo")
        }
    }

    internal fun cancelCommercialOrder(orderNo: String, onFailure: (String) -> Unit) {
        val page = "commercial-order/$orderNo"
        val current = mutable.value
        val order = current.resource.value.optJSONObject("order")
        if (current.page != page || commercialOrderNumber(orderNo) == null || order == null ||
            order.optString("order_no") != orderNo || !commercialOrderCancelable(order)) return
        action(onFailure) { session ->
            try {
                request(session, "$CommercialOrdersPath/cancel", method = "POST", body = JSONObject().put("order_no", orderNo))
            } catch (error: ApiFailure) {
                throw commercialActionError(error)
            } finally {
                if (mutable.value.page == page) loadResource()
            }
        }
    }

    private fun commercialActionError(error: ApiFailure): Exception {
        if (error.status == 401) return error
        val localized = commercialPurchaseError(error.detail)
        return when {
            localized != error.detail -> IllegalStateException(localized)
            error.detail in setOf("当前套餐已生效，不能重复购买", "当前套餐已包含该套餐，不能降级购买", "套餐额度暂时无法同步，请稍后重试") ->
                IllegalStateException(error.detail)
            error.detail == "已有待支付套餐订单，请先完成或取消" -> IllegalStateException("已有待支付套餐订单，请在订单记录中完成或取消。")
            else -> error
        }
    }

    private suspend fun loadCommercialOrder(session: Session, orderNo: String): JSONObject {
        if (commercialOrderNumber(orderNo) == null) throw ApiFailure(404)
        val result = request(session, CommercialOrdersPath, mapOf("order_no" to orderNo))
        val order = checkNotNull(result.optJSONObject("order")) { "暂时无法读取订单，请重试。" }
        check(order.optString("order_no") == orderNo) { "暂时无法读取订单，请重试。" }
        if (commercialOrderFinished(order)) commercialPurchaseKey(order)?.let { key ->
            if (order.optString("status") == "fulfilled") accountPages.clear()
            withContext(Dispatchers.IO) {
                val saved = storage.read(session, key)?.takeIf(String::isNotBlank)?.let(::JSONObject)
                if (saved?.optString("order_no") == orderNo) storage.write(session, key, "")
            }
        }
        return result
    }

    fun report(error: Exception, prefix: String = "") {
        if (error is ApiFailure && error.status == 401) { logout(error.message, keepAccountData = true); return }
        mutable.update { it.copy(error = listOf(prefix, operationErrorMessage(error)).filter(String::isNotBlank).joinToString("\n")) }
    }

    private fun operationErrorMessage(error: Exception): String = when (error) {
        is java.io.IOException -> "连接失败，请检查网络后重试。"
        else -> error.message ?: "无法完成操作，请重试。"
    }

    fun selectTheme(mode: String) {
        val selected = if (mode == MobileAppearance.SUNNY)
            MobileAppearance.lastWeather(preferences.getString("qingjian_weather", null)) else mode
        appearance(selected)
    }

    fun appearance(mode: String) {
        if (mode !in MobileAppearance.supported) return
        val editor = preferences.edit().putString("mode", mode)
        if (mode in MobileAppearance.weather) editor.putString("qingjian_weather", mode)
        editor.apply()
        mutable.update { it.copy(appearance = mode) }
    }

    fun saveProfile(name: String, photo: Uri?, onSuccess: () -> Unit = {}) = action { session ->
        require(name.isNotBlank()) { "请填写显示名称。" }
        val avatar = if (photo == null) {
            session.avatarUrl
        } else {
            check(!mutable.value.preview) { "请使用真实账号更换头像。" }
            val uploaded = uploadUri(session, photo, 100, imagesOnly = true).optString("url")
            check(mediaUrl(session.server, uploaded) != null) { "头像上传后未返回可用的图片地址。" }
            uploaded
        }
        val result = request(session, "/api/me/update", method = "POST",
            body = JSONObject().put("display_name", name.trim()).put("avatar_url", avatar))
        val updated = session.copy(name = name.trim(), avatarUrl = avatar).withProfile(result)
        val accounts = vault.updateActive(updated)
        mutable.update { it.copy(session = updated, savedAccounts = accounts.map(Session::accountSummary), notice = "资料已保存。") }
        onSuccess()
        if (mutable.value.page == "profile") loadResource()
    }

    fun configureServer(address: String) {
        try {
            val server = ServerAddress.parse(address)
            val state = mutable.value
            if (server == state.session?.server) return
            state.savedAccounts.firstOrNull { it.server == server }?.let { account ->
                switchAccount(account)
                return
            }
            require(state.savedAccounts.size < SavedAccountLimit) { "请先退出一个账号，再登录其他服务器。" }
            preferences.edit().putString("server", server.value).apply()
            logout()
        } catch (error: Exception) { report(error) }
    }
    val serverAddress: String get() = preferences.getString("server", "https://app.catsco.cc") ?: "https://app.catsco.cc"

    fun clearOfflineData(includeDrafts: Boolean) = action { session ->
        historyJob?.cancel()
        olderHistoryJob?.cancel()
        refreshJob?.cancel()
        if (includeDrafts) {
            draftSaveJob?.cancel()
            voiceDraftRetry?.cancel()
            uploadJob?.cancel()
        }
        libraryResources.clear()
        accountPages.clear()
        recentHistory.clear()
        pendingHistoryWrites.clear()
        val cleared = CompletableDeferred<Unit>()
        accountCacheWrites.send(AccountCacheWrite(session, { clearOfflineData(session, includeDrafts) }, cleared))
        cleared.await()
        attachmentFiles.clear(session)
        if (!mutable.value.sending) {
            timeline = MessageTimeline()
            timelineTopic = ""
            mutable.update { it.copy(messages = emptyList(), beforeId = 0, hasMore = false) }
        }
        if (includeDrafts) {
            val prefix = moduleDraftKey(session, "")
            composerDrafts.keys.removeAll { it.startsWith(prefix) }
            moduleDrafts.keys.removeAll { it.startsWith(prefix) }
            moduleQueries.keys.removeAll { it.startsWith(prefix) }
            mutable.update { it.copy(draft = "", attachments = emptyList(), taskCreationUncertain = false,
                voiceDraftAvailable = false, pendingAttachments = emptyList(), unconfirmedSend = null,
                localDataEpoch = it.localDataEpoch + 1) }
        }
        notice(if (includeDrafts) "离线缓存和本机草稿已清除。" else "本机缓存已清除。")
    }

    fun openUrl(url: String) {
        val session = mutable.value.session ?: return
        val resolved = runCatching { java.net.URI(session.server.value + "/").resolve(url) }.getOrNull()
        if (resolved?.scheme != "https" || resolved.rawUserInfo != null) { notice("无法打开这个链接。"); return }
        mutable.update { it.copy(openUrl = resolved.toASCIIString()) }
    }
    fun urlOpened() { mutable.update { it.copy(openUrl = null) } }
    internal fun releaseTaskApp(session: Session, opened: TaskAppLaunch) {
        viewModelScope.launch {
            try { request(session, "/api/artifacts/open-bindings/" + encodeSegment(opened.reference), method = "DELETE") }
            catch (canceled: CancellationException) { throw canceled }
            catch (_: Exception) { /* Offline references expire on the server. */ }
        }
    }
    fun fileOpened() { mutable.update { it.copy(localFile = null) } }

    fun openAttachment(file: Attachment) = obtainAttachment(file, export = false)
    fun downloadAttachment(file: Attachment) = obtainAttachment(file, export = true)

    private fun obtainAttachment(file: Attachment, export: Boolean) {
        val initial = mutable.value
        if (initial.exportFile != null) return
        action(onFailure = { message ->
            if (mutable.value.page == initial.page) mutable.update { it.copy(attachmentFailure = file.url to message) }
        }) { session ->
            mutable.update { it.copy(attachmentFailure = null) }
            val opened = cachedAttachment(session, file)
            if (mutable.value.page == initial.page) {
                mutable.update { if (export) it.copy(exportFile = opened) else it.copy(localFile = opened) }
            }
        }
    }

    fun saveAttachment(destination: Uri?) {
        val file = mutable.value.exportFile ?: return
        if (destination == null) {
            mutable.update { it.copy(exportFile = null) }
            return
        }
        action {
            try {
                withContext(Dispatchers.IO) {
                    val resolver = getApplication<Application>().contentResolver
                    try {
                        resolver.openInputStream(file.uri)?.use { input ->
                            resolver.openOutputStream(destination, "w")?.use { output -> input.copyTo(output) }
                                ?: error("无法写入所选位置。")
                        } ?: error("无法读取已下载的文件。")
                    } catch (error: Exception) {
                        runCatching { android.provider.DocumentsContract.deleteDocument(resolver, destination) }
                        throw error
                    }
                }
                notice("文件已保存。")
            } finally {
                mutable.update { it.copy(exportFile = null) }
            }
        }
    }

    private suspend fun cachedAttachment(session: Session, file: Attachment): OpenLocalFile {
        val (target, mime) = attachmentFiles.read(session, file)
        val uri = androidx.core.content.FileProvider.getUriForFile(getApplication(), "${BuildConfig.APPLICATION_ID}.files", target)
        return OpenLocalFile(uri, mime, file.name)
    }

    fun loadResource(query: String? = null) {
        val session = mutable.value.session ?: return
        val page = mutable.value.page
        val epoch = generation
        val search = query ?: mutable.value.resource.query
        screenJob?.cancel()
        mutable.update { it.copy(resource = it.resource.copy(loading = true, loadingMore = false, moreError = null, error = null, errorStatus = null, query = search)) }
        screenJob = viewModelScope.launch {
            try {
                val result = loadModule(session, page, search)
                ensureActive()
                if (generation == epoch && mutable.value.page == page) {
                    val loaded = ResourceState(value = result, loaded = true, query = search)
                    val failedOutput = page.startsWith("task-outputs/") &&
                        (result.optJSONArray("failed_agents")?.length() ?: 0) > 0
                    if (cachesModuleResource(page) && !failedOutput) {
                        libraryResources[page] = loaded
                    }
                    if (page in cachedAccountPages) accountPages[page] = CachedAccountPage(loaded, SystemClock.elapsedRealtime())
                    mutable.update { it.copy(resource = loaded) }
                }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (generation == epoch && mutable.value.page == page) {
                    if (error is ApiFailure && error.status == 401) report(error)
                    else {
                        val status = (error as? ApiFailure)?.status
                        if (status == 403 || status == 404) accountPages.remove(page)
                        mutable.update { it.copy(resource = it.resource.copy(
                            loading = false,
                            error = error.message ?: "读取失败，请重试。",
                            errorStatus = status,
                        )) }
                    }
                }
            }
        }
    }

    internal suspend fun loadComputerDetails(session: Session, audit: Boolean): JSONObject =
        loadModule(session, if (audit) "device-audit" else "cloud-workers", "")

    fun loadMoreRecords() {
        val state = mutable.value
        val session = state.session ?: return
        val page = state.page
        val current = state.resource
        if (current.loading || current.loadingMore || !current.value.optBoolean("has_more")) return
        val key = if (page == "orders") "orders" else if (page.startsWith("topic-files/") || page.startsWith("task-outputs/files/")) "files" else return
        val id = current.value.optLong("next_before_id")
        val timestamp = current.value.first("next_before_created_at")
        if (id <= 0 || timestamp.isBlank()) return
        val epoch = generation
        mutable.update { it.copy(resource = current.copy(loadingMore = true, moreError = null)) }
        screenJob = viewModelScope.launch {
            try {
                val next = loadModule(session, page, current.query, mapOf("before_id" to id.toString(), "before_created_at" to timestamp))
                check(!next.optBoolean("has_more") || next.optLong("next_before_id") != id || next.first("next_before_created_at") != timestamp) {
                    "无法继续读取，请刷新后重试。"
                }
                withContext(Dispatchers.Default) {
                    val rows = (current.value.objects(key) + next.objects(key)).distinctBy {
                        if (key == "orders") it.first("order_no", "id")
                        else it.first("id").ifBlank { "${it.first("message_id")}:${it.optInt("block_index")}:${it.first("url")}" }
                    }
                    next.put(key, JSONArray(rows))
                }
                ensureActive()
                if (generation == epoch && mutable.value.page == page) {
                    val loaded = current.copy(value = next, loadingMore = false, moreError = null)
                    if (cachesModuleResource(page)) libraryResources[page] = loaded
                    mutable.update { it.copy(resource = loaded) }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (generation == epoch && mutable.value.page == page) {
                    if (error is ApiFailure && error.status == 401) report(error)
                    else mutable.update { it.copy(resource = current.copy(loadingMore = false, moreError = "读取下一页失败")) }
                }
            }
        }
    }

    private suspend fun loadModule(session: Session, page: String, search: String, cursor: Map<String, String> = emptyMap()): JSONObject = when {
        page.startsWith("task-outputs/") -> {
            val topic = taskOutputTopic(page)
            val id = topic?.let(::agentFor) ?: page.substringAfterLast('/')
            when {
                page.startsWith("task-outputs/apps/") && id.isNotBlank() -> {
                    val agent = mutable.value.workspace.employees.find { it.id == id } ?: Employee(id, "Agent")
                    loadSharedApplications(listOf(agent)) { request(session, "/api/artifacts/apps", mapOf("agent" to it)) }
                }
                page.startsWith("task-outputs/apps/") -> JSONObject()
                topic != null -> request(session, "/api/topics/${encodeSegment(topic)}/files", cursor + ("limit" to "40"))
                id.isNotBlank() -> request(session, "/api/agents/${encodeSegment(id)}/artifacts", mapOf("status" to "active"))
                else -> JSONObject()
            }
        }
        page == "apps" || page.startsWith("agent-apps/") -> {
            val selected = page.removePrefix("agent-apps/").takeIf { page.startsWith("agent-apps/") }
            val agents = if (selected == null) mutable.value.workspace.employees else listOf(
                mutable.value.workspace.employees.find { it.id == selected } ?: Employee(selected, "Agent"),
            )
            loadSharedApplications(agents) { id -> request(session, "/api/artifacts/apps", mapOf("agent" to id)) }
        }
        page.startsWith("agent-prompt/") -> request(session, "/api/agents/prompt", mapOf("uid" to page.removePrefix("agent-prompt/")))
        page.startsWith("agent-skills/") -> request(session, "/api/bots/definition/skills", mapOf("uid" to page.removePrefix("agent-skills/")))
        page == "skills" -> request(session, "/api/skillhub/skills", if (search.isBlank()) emptyMap() else mapOf("q" to search))
        page.startsWith("skill/") -> request(session, "/api/skillhub/skills/" + page.removePrefix("skill/").split('/').joinToString("/") { encodeSegment(it) })
        page == "devices" -> request(session, "/api/devices")
        page == "device-audit" -> request(session, "/api/devices/audit", mapOf("limit" to "30"))
        page == "profile" -> request(session, "/api/me").also { profile ->
            val updated = session.withProfile(profile)
            if (updated != session) {
                val accounts = vault.updateActive(updated)
                mutable.update { it.copy(session = updated, savedAccounts = accounts.map(Session::accountSummary)) }
            }
        }
        page == "usage" -> request(session, "/api/relay/usage")
        page == "commercial" -> request(session, "/api/relay/commercial").also { commercial ->
            try { commercial.put("model_usage", request(session, "/api/relay/usage")) }
            catch (canceled: CancellationException) { throw canceled }
            catch (_: Exception) { commercial.put("model_usage_error", "模型用量暂时无法读取。") }
        }
        page == "commercial-plans" -> coroutineScope {
            val account = async { request(session, "/api/relay/commercial") }
            request(session, "/api/relay/commercial/catalog").put("account", account.await())
        }
        page == "commercial-topup" -> coroutineScope {
            val credits = async {
                try { request(session, "/api/relay/credits") }
                catch (error: CancellationException) { throw error }
                catch (error: Exception) {
                    if (error is ApiFailure && error.status == 401) throw error
                    null
                }
            }
            request(session, "/api/relay/commercial/catalog").put("credit_account", credits.await())
        }
        page.startsWith("commercial-order/") -> loadCommercialOrder(session, page.removePrefix("commercial-order/"))
        page == "orders" -> request(session, CommercialOrdersPath, cursor + ("limit" to "20"))
        page == "cloud-workers" -> request(session, "/api/cloud-workers")
        page == "agents" -> request(session, "/api/bots")
        page.startsWith("agent-access/") -> {
            val id = page.removePrefix("agent-access/")
            request(session, "/api/bots").objects("bots", "agents")
                .firstOrNull { it.first("id", "uid", "user_id") == id } ?: throw ApiFailure(404)
        }
        page.startsWith("agent/") -> request(session, "/api/bots/definition", mapOf("uid" to page.removePrefix("agent/")))
        page.startsWith("model/") -> request(session, "/api/bots/model-config", mapOf("uid" to page.removePrefix("model/"), "include_usage" to "1"))
        page.startsWith("files/") -> request(session, "/api/agents/${encodeSegment(page.removePrefix("files/"))}/artifacts", mapOf("status" to "active"))
        page.startsWith("topic-files/") -> request(session, "/api/topics/${encodeSegment(page.removePrefix("topic-files/"))}/files", cursor + ("limit" to "40"))
        page.startsWith("select-device/") -> request(session, "/api/conversations/device-selection", mapOf("topic_id" to page.removePrefix("select-device/"), "agent_id" to agentFor(page.removePrefix("select-device/"))))
        page == "contacts" -> request(session, "/api/friends").put("groups", request(session, "/api/groups").optJSONArray("groups") ?: JSONArray())
            .put("requests", request(session, "/api/friends/pending").optJSONArray("requests") ?: JSONArray())
        page == "people-search" -> if (search.isBlank()) JSONObject() else request(session, "/api/users/search", mapOf("q" to search, "mode" to if (search.toLongOrNull() == null) "name" else "id"))
        page == "message-search" -> if (search.isBlank()) JSONObject() else request(session, "/api/messages/search", mapOf("q" to search, "type" to "all"))
        page == "relay-key" -> {
            val config = request(session, "/api/relay/config")
            if (config.optBoolean("self_service_enabled")) config.put("credential", request(session, "/api/relay/key"))
            config
        }
        page == "service-agents" -> request(session, "/api/service-agents/catalog")
        else -> JSONObject()
    }

    fun agentFor(topic: String): String = mutable.value.workspace.conversations.find { it.id == topic }?.agentId.orEmpty()
    override fun onCleared() { channel.disconnect(); accountImages.shutdown(); super.onCleared() }
}
