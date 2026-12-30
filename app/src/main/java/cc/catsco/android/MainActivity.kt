package cc.catsco.android

import android.os.Bundle
import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.SystemBarStyle
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.*
import androidx.core.content.IntentCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import cc.catsco.android.ui.CatsCoApp
import cc.catsco.android.ui.CatsCoSessionSplash
import cc.catsco.android.ui.CatsCoTheme
import cc.catsco.android.ui.WorkspaceNotificationApp
import cc.catsco.android.ui.WorkspaceNotificationKind

class MainActivity : ComponentActivity() {
    private var inboundIntent by mutableStateOf<Intent?>(null)
    private var inboundHandled = false
    private var notificationCenterRequest by mutableIntStateOf(0)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        inboundHandled = savedInstanceState?.getBoolean("inboundHandled") ?: false
        if (!inboundHandled) inboundIntent = intent?.takeIf {
            it.action == Intent.ACTION_VIEW || it.isShare() || it.action == openTaskNotices
        }
        setContent {
            val model: WorkspaceViewModel = viewModel()
            val state by model.state.collectAsStateWithLifecycle()
            val inbox by model.notifications.collectAsStateWithLifecycle()
            val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
            DisposableEffect(owner, model) {
                val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
                    when (event) {
                        androidx.lifecycle.Lifecycle.Event.ON_START -> model.foreground(true)
                        androidx.lifecycle.Lifecycle.Event.ON_PAUSE -> model.preserveVoiceInput()
                        androidx.lifecycle.Lifecycle.Event.ON_STOP -> model.foreground(false)
                        else -> Unit
                    }
                }
                owner.lifecycle.addObserver(observer)
                onDispose { owner.lifecycle.removeObserver(observer) }
            }
            LaunchedEffect(state.session?.server, state.session?.userId, state.busy, state.sending, state.uploading, inboundIntent) {
                val incoming = inboundIntent
                if (state.session != null && !state.busy && incoming != null) {
                    if (incoming.action == openTaskNotices) {
                        if (incoming.getStringExtra("account") == state.session?.userId &&
                            incoming.getStringExtra("server") == state.session?.server?.value) {
                            val key = incoming.getStringExtra(taskNoticeKeyExtra)
                            if (key.isNullOrBlank() || !model.openSystemTaskNotice(key)) notificationCenterRequest++
                        }
                        inboundIntent = null
                        inboundHandled = true
                    } else if (incoming.isShare()) {
                        if (state.sending || state.uploading) return@LaunchedEffect
                        model.navigate("home")
                        incoming.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.let { text ->
                            model.draft(listOf(model.state.value.draft, text).filter(String::isNotBlank).joinToString("\n\n"))
                        }
                        val files = sharedAttachmentUris(incoming)
                        if (incoming.action == Intent.ACTION_SEND_MULTIPLE) model.attachMany(files, ComposerPhotoLimit)
                        else files.firstOrNull()?.let(model::attach)
                        inboundIntent = null
                        inboundHandled = true
                    } else {
                        conversationTopic(incoming.data)?.let { model.openConversation(it, "会话") }
                        inboundIntent = null
                        inboundHandled = true
                    }
                }
            }
            val dark = cc.catsco.android.ui.QingjianScene.from(state.appearance)?.night
                ?: when (state.appearance) { "light" -> false; "dark" -> true; else -> isSystemInDarkTheme() }
            LaunchedEffect(dark) {
                val transparent = android.graphics.Color.TRANSPARENT
                val bars = if (dark) SystemBarStyle.dark(transparent) else SystemBarStyle.light(transparent, transparent)
                enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
            }
            CatsCoTheme(dark = dark, appearance = state.appearance) {
                if (state.restoringSession) {
                    CatsCoSessionSplash()
                } else if (state.session == null || state.preview) {
                    CatsCoApp(state, model)
                } else key(state.session?.server, state.session?.userId, state.localDataEpoch) {
                    val quotaNotice = if (state.page == inbox.quotaPage) inbox.items.firstOrNull {
                        !it.silent && it.kind == WorkspaceNotificationKind.Quota &&
                            (state.page == "home" || state.page == "chat/${it.topic}")
                    } else null
                    WorkspaceNotificationApp(state, model, inbox.items, inbox.latestKey,
                        model::readAllNotifications, model::openNotification, model::resolveNotificationReply, quotaNotice,
                        onRead = model::readNotification, arrivalElapsed = inbox.arrivalElapsed,
                        openCenterRequest = notificationCenterRequest, onCenterOpened = { notificationCenterRequest = 0 })
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        inboundHandled = false
        inboundIntent = intent
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("inboundHandled", inboundHandled)
        super.onSaveInstanceState(outState)
    }
}

private fun Intent.isShare() = action == Intent.ACTION_SEND || action == Intent.ACTION_SEND_MULTIPLE

internal fun sharedAttachmentUris(intent: Intent): List<Uri> {
    if (!intent.isShare()) return emptyList()
    val streams = if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
        IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
    } else listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
    val clip = intent.clipData
    return (streams.asSequence() + (0 until (clip?.itemCount ?: 0)).asSequence().mapNotNull { clip?.getItemAt(it)?.uri })
        .filter { it.scheme == "content" }.distinct().toList()
}

internal fun conversationTopic(uri: android.net.Uri?): String? {
    if (uri?.scheme != "catsco" || uri.host != "conversation" || uri.pathSegments.size != 1) return null
    return uri.lastPathSegment?.takeIf { it.matches(Regex("(?:grp_[0-9]+|p2p_[0-9]+_[0-9]+)")) }
}
