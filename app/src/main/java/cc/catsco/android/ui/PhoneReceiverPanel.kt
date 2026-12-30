package cc.catsco.android.ui

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import cc.catsco.android.WorkspaceViewModel
import cc.catsco.android.data.PhoneReceiver
import cc.catsco.core.PhoneFileTask
import cc.catsco.core.Session
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.UUID

@Composable
internal fun PhoneReceiverPanel(session: Session, model: WorkspaceViewModel) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var connecting by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("在电脑上选择这台手机。读取或保存文本时，由你逐次确认。") }
    var request by remember { mutableStateOf<PhoneFileTask?>(null) }
    var choosing by remember { mutableStateOf<PhoneFileTask?>(null) }
    var sending by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<String?>(null) }
    val phone = remember(session) {
        val prefs = app.getSharedPreferences("mobile_devices", Context.MODE_PRIVATE)
        val key = session.server.value + "/" + session.userId
        val id = prefs.getString(key, null) ?: ("mobile-" + UUID.randomUUID()).also {
            prefs.edit().putString(key,it).apply()
        }
        PhoneReceiver(session,id,model.phoneTransport,scope) { status, next, running ->
            val refresh = connecting != running || status.startsWith("已连接")
            message = status
            request = next
            connecting = running
            if (next == null) selected = null
            if (refresh && model.state.value.session == session && model.state.value.page == "devices") {
                model.loadResource()
            }
        }
    }
    DisposableEffect(phone,lifecycle) {
        val observer = LifecycleEventObserver { _,event ->
            if (event == Lifecycle.Event.ON_STOP && connecting && choosing == null) {
                phone.stop("已暂停接收，回到这里可重新打开。")
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            phone.stop()
        }
    }
    fun picked(uri: Uri?, reading: Boolean) {
        val task = choosing ?: return
        choosing = null
        if (uri == null || uri.scheme != "content" || !phone.current(task) ||
            reading != (task.text == null) || model.state.value.session != session) {
            phone.finish(task, null, "已取消，没有发送文件。")
            return
        }
        sending = true
        scope.launch {
            try {
                if (reading) {
                    val content = withContext(Dispatchers.IO) {
                        app.contentResolver.openInputStream(uri)?.use { PhoneFileTask.readText(it) } ?: error("missing")
                    }
                    if (phone.current(task) && model.state.value.session == session) selected = content
                } else {
                    val body = requireNotNull(task.text)
                    withContext(Dispatchers.IO) {
                        requireNotNull(app.contentResolver.openOutputStream(uri,"wt")).use { it.write(body.toByteArray()) }
                    }
                    phone.finish(task,JSONObject().put("ok",true).put("path",task.file))
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                phone.finish(task,null, if (reading) "未发送，请选用 64 KB 以内的 UTF-8 文本。" else "文件没有保存成功，请重试。")
            } finally { sending = false }
        }
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { picked(it,true) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { picked(it,false) }
    Surface(Modifier.fillMaxWidth().padding(horizontal=16.dp,vertical=10.dp),shape=MaterialTheme.shapes.large,
        color=MaterialTheme.colorScheme.secondaryContainer) {
        Column(Modifier.padding(horizontal=16.dp,vertical=12.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
            Text("这台手机",style=MaterialTheme.typography.titleMedium)
            Text(message,style=MaterialTheme.typography.bodySmall)
            TextButton(onClick={
                if (connecting) phone.stop("已停止接收。") else phone.open()
            }) { Text(if (connecting) "停止接收" else "用手机接任务") }
        }
    }
    request?.let { task ->
        val receive = task.text == null
        val body = selected ?: task.text
        AlertDialog(onDismissRequest={ if (!sending) phone.finish(task,null) },
            title={ Text(if (receive) "发送文本给助手？" else "保存到手机？") },
            text={ Column(Modifier.heightIn(max=300.dp).verticalScroll(rememberScrollState()),
                verticalArrangement=Arrangement.spacedBy(10.dp)) {
                Text("助手 " + task.agent + "  ·  " + task.file)
                if (body != null) {
                    if (receive) Text("确认后会发送所选文件的全部文字。")
                    Text(body.take(1800) + if (body.length > 1800) "…" else "")
                } else Text("由你选择一份 UTF-8 文本，最大 64 KB。选择后可先预览，再确认发送。")
            } },
            dismissButton={ TextButton(enabled=!sending,onClick={ phone.finish(task,null) }) { Text("拒绝") } },
            confirmButton={ Button(enabled=!sending && choosing == null,onClick={
                if (selected != null) {
                    phone.finish(task,JSONObject().put("ok",true).put("content",selected))
                } else if (phone.current(task)) {
                    choosing = task
                    try {
                        if (receive) open.launch(arrayOf("text/*","application/json")) else save.launch(task.file)
                    } catch (_: android.content.ActivityNotFoundException) {
                        choosing = null
                        phone.finish(task,null,"找不到系统文件选择器。")
                    }
                }
            }) { Text(when { sending -> "处理中"; selected != null -> "确认发送"; receive -> "选择文件"; else -> "选择保存位置" }) } })
    }
}
