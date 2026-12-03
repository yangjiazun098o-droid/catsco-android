package cc.catsco.android.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.widget.Toast
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.IntOffset
import cc.catsco.android.R
import cc.catsco.android.ReplyArrival
import cc.catsco.android.data.*
import cc.catsco.core.Attachment
import cc.catsco.core.MessageQuote

@Composable
fun MessageTurnContent(
    turn: MessageTurn,
    mine: Boolean,
    senderName: String,
    active: Boolean,
    filesEnabled: Boolean,
    onPreview: (Attachment) -> Unit,
    onDownload: (Attachment) -> Unit,
    onQuote: ((MessageTurn) -> Unit)? = null,
    onRegenerate: ((MessageTurn) -> Unit)? = null,
    regenerateEnabled: Boolean = true,
    stopping: Boolean = false,
    showSentReceipt: Boolean = false,
    attachmentFailure: Pair<String, String>? = null,
    overWallpaper: Boolean = false,
    replyArrival: ReplyArrival? = null,
    onReplyArrivalConsumed: (ReplyArrival) -> Unit = {},
) {
    if (mine) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End) {
            Surface(
                Modifier.widthIn(max = 320.dp).then(
                    if (turn.pendingDelivery) Modifier.testTag("pending-outgoing-message").semantics {
                        stateDescription = "正在发送"
                    } else Modifier,
                ),
                shape = UserBubbleShape,
                color = conversationBubbleColor(mine = true),
            ) {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 11.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    turn.quote?.let { MessageQuotePreview(it) }
                    SelectionContainer {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            turn.text.forEach {
                                Text(it, fontSize = 16.sp, lineHeight = 25.sp, color = conversationBubbleTextColor(mine = true))
                            }
                        }
                    }
                    turn.files.forEach { file -> MessageAttachment(file, filesEnabled, onPreview, onDownload, attachmentFailure) }
                }
            }
            if (showSentReceipt) {
                Text("已发送", Modifier.padding(top = 4.dp, end = 4.dp), fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        return
    }
    val activity = agentActivityLabel(turn, active, stopping)
    val loadingReply = activity != null && activity != "正在停止" && turn.text.isEmpty()
    val arrival = replyArrival?.takeIf {
        turn.assistant && !turn.streaming && !stopping && turn.executionState !in setOf("failed", "cancelled", "stopped")
    }
    val reveal = remember(arrival) {
        arrival?.takeIf { android.animation.ValueAnimator.areAnimatorsEnabled() &&
            android.os.SystemClock.elapsedRealtime() - it.receivedAt < 6_000 }
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (senderName.isNotBlank() || activity != null) AgentMessageHeader(senderName.ifBlank { "Agent" }, activity)
        turn.progress.forEach { MessageReplyBody(listOf(it)) }
        if (turn.hasProcess) MessageWorkingProcess(turn, active, overWallpaper)
        turn.files.forEach { file -> MessageAttachment(file, filesEnabled, onPreview, onDownload, attachmentFailure) }
        if (turn.text.isNotEmpty() || loadingReply) {
            val streamedCharacters = if (turn.streaming) turn.text.sumOf { it.length } else 0
            val reply: @Composable (Modifier) -> Unit = { modifier ->
                AgentReplyBubble(loadingReply, modifier, streamedCharacters = streamedCharacters, revealingReply = reveal != null) {
                    if (turn.text.isNotEmpty()) {
                        val attachedUrls = remember(turn.files) { turn.files.mapTo(mutableSetOf()) { it.url } }
                        MessageReplyContent(turn.text, attachedUrls, reveal, onReplyArrivalConsumed)
                    }
                }
            }
            if (turn.assistant && onQuote != null && onRegenerate != null) {
                MessageActionReply(turn, regenerateEnabled && !active, onQuote, onRegenerate,
                    enabled = turn.messageId > 0 && !turn.streaming && turn.text.isNotEmpty(), content = reply)
            } else reply(Modifier)
        }
        if (!turn.hasOutput && !turn.hasProcess && turn.progress.isEmpty() && !turn.streaming && activity == null) {
            Text("此消息暂无可显示内容", fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun MessageReplyBody(paragraphs: List<String>, modifier: Modifier = Modifier) {
    Surface(
        modifier.fillMaxWidth(),
        shape = AgentBubbleShape,
        color = conversationBubbleColor(mine = false),
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        MessageReplyContent(paragraphs)
    }
}

@Composable
private fun MessageReplyContent(
    paragraphs: List<String>,
    attachedUrls: Set<String> = emptySet(),
    arrival: ReplyArrival? = null,
    onArrivalConsumed: (ReplyArrival) -> Unit = {},
) {
    val firstNewPart = if (arrival == null) 0 else (paragraphs.size - arrival.textParts).coerceAtLeast(0)
    val weights = if (arrival == null) null else markdownRevealWeights(paragraphs.drop(firstNewPart))
    var revealed by remember(arrival) { mutableIntStateOf(if (arrival == null) Int.MAX_VALUE else 2) }
    val onConsumed by rememberUpdatedState(onArrivalConsumed)
    DisposableEffect(arrival) {
        onDispose { if (arrival != null) onConsumed(arrival) }
    }
    LaunchedEffect(arrival, weights) {
        if (arrival == null || weights == null) return@LaunchedEffect
        val length = weights.sum()
        var lastFrame = withFrameNanos { it }
        var credit = 0.0
        while (revealed < length) {
            val frame = withFrameNanos { it }
            if (frame - lastFrame < 16_000_000) continue
            val elapsed = (frame - lastFrame).coerceAtMost(64_000_000) / 1_000_000_000.0
            lastFrame = frame
            // Match the desktop pace for short replies, with a bounded catch-up for long ones.
            val rate = (24.0 + (length - revealed - 100).coerceAtLeast(0) / 5.0).coerceAtMost(120.0)
            credit += elapsed * rate
            val step = credit.toInt()
            if (step > 0) {
                credit -= step
                revealed = (revealed + step).coerceAtMost(length)
            }
        }
        onConsumed(arrival)
    }
    CompositionLocalProvider(LocalMarkdownForeground provides conversationBubbleTextColor(mine = false)) {
        Column(Modifier.padding(horizontal = 15.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            var remaining = revealed
            paragraphs.forEachIndexed { index, paragraph ->
                if (index >= firstNewPart && remaining <= 0) return@forEachIndexed
                val weight = weights?.getOrNull(index - firstNewPart)
                val count = if (weight == null || remaining >= weight) Int.MAX_VALUE else remaining
                if (weight != null) remaining -= weight
                MarkdownContent(paragraph, attachedImageUrls = attachedUrls, visibleCharacters = count)
            }
        }
    }
}

@Composable
private fun MessageActionReply(turn: MessageTurn, regenerateEnabled: Boolean, onQuote: (MessageTurn) -> Unit,
    onRegenerate: (MessageTurn) -> Unit, enabled: Boolean, content: @Composable (Modifier) -> Unit) {
    var expanded by remember(turn.key, turn.messageId) { mutableStateOf(false) }
    var anchor by remember { mutableStateOf<IntOffset?>(null) }
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var dragOffset by remember { mutableFloatStateOf(0f) }
    val translation by animateFloatAsState(dragOffset, spring(dampingRatio = 1.12f, stiffness = 650f), label = "replySwipe")
    val threshold = with(LocalDensity.current) { 48.dp.toPx() }
    val maxTranslation = with(LocalDensity.current) { 24.dp.toPx() }
    val context = LocalContext.current
    val view = LocalView.current
    Box(Modifier.testTag("message-reply-${turn.messageId}")
        .onGloballyPositioned { coordinates = it }
        .semantics {
            customActions = if (enabled) listOf(CustomAccessibilityAction("消息操作") { anchor = null; expanded = true; true }) else emptyList()
        }
        .pointerInput(turn.key, turn.messageId, threshold, enabled) {
            if (!enabled) return@pointerInput
            try {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    var distance = 0f
                    val start = awaitHorizontalTouchSlopOrCancellation(down.id) { change, overSlop ->
                        // A rightward drag belongs to the navigation drawer.
                        if (overSlop < 0f) {
                            distance = overSlop
                            change.consume()
                        }
                    } ?: return@awaitEachGesture
                    val released = horizontalDrag(start.id) { change ->
                        distance += change.positionChange().x
                        dragOffset = (distance * .3f).coerceIn(-maxTranslation, 0f)
                        coordinates?.takeIf { it.isAttached }?.localToWindow(change.position)?.let { point ->
                            anchor = IntOffset(point.x.toInt(), point.y.toInt())
                        }
                        change.consume()
                    }
                    if (released && distance <= -threshold) expanded = true
                    dragOffset = 0f
                }
            } finally {
                dragOffset = 0f
            }
        }) {
        content(Modifier.graphicsLayer { translationX = translation })
        CatsCoMessageActionMenu(
            expanded, anchor ?: IntOffset(view.width / 2, view.height / 2), regenerateEnabled,
            onDismiss = { expanded = false },
            onQuote = { onQuote(turn) },
            onCopy = { copyMessageText(context, turn.text.joinToString("\n\n")) },
            onRegenerate = { onRegenerate(turn) },
        )
    }
}

internal fun copyMessageText(context: Context, text: String) {
    runCatching {
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("CatsCo", text))
    }.onSuccess {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Toast.makeText(context, "已复制", Toast.LENGTH_SHORT).show()
        }
    }.onFailure { Toast.makeText(context, "暂时无法复制，请重试。", Toast.LENGTH_SHORT).show() }
}

@Composable
internal fun MessageQuotePreview(quote: MessageQuote, onClear: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.width(2.dp).height(32.dp).background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .35f)))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(quote.senderName.ifBlank { "引用的消息" }, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(quote.text, fontSize = 13.sp, lineHeight = 20.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (onClear != null) IconButton(onClick = onClear, modifier = Modifier.size(40.dp)) {
            Icon(painterResource(R.drawable.e_close), "取消引用", Modifier.size(CatsCoMobileSpec.actionIconSize))
        }
    }
}

@Composable
private fun MessageWorkingProcess(turn: MessageTurn, active: Boolean, overWallpaper: Boolean) {
    var expanded by rememberSaveable(turn.key) { mutableStateOf(false) }
    val running = if (turn.executionState.isNotBlank()) turn.executionState == "running" else active || turn.streaming
    val label = when (turn.executionState) {
        "failed" -> "执行失败"
        "cancelled", "stopped" -> "已停止"
        "waiting_for_input" -> "等待输入"
        "paused" -> "已暂停"
        "queued", "waiting" -> "等待执行"
        "disconnected" -> "连接已断开"
        "stopping" -> "正在停止"
        "stop-requested" -> "等待停止确认"
        "completed", "replied" -> "已完成"
        else -> if (running) "正在执行" else ""
    }
    val hasDetails = turn.steps.isNotEmpty()
    val (count, failures) = remember(turn.steps, turn.plan) {
        val actionCount = turn.steps.count { it.kind != "thinking" }
        val summary = when {
            turn.plan.isNotEmpty() -> "${turn.plan.count { it.status == "completed" }}/${turn.plan.size}"
            actionCount > 0 -> "$actionCount 项"
            else -> ""
        }
        summary to turn.steps.count { it.error }
    }
    val colors = MaterialTheme.colorScheme
    val summaryColor = if (overWallpaper) lerp(colors.onSurface, colors.onSurfaceVariant, .55f)
        else colors.onSurfaceVariant
    val wallpaperSurface = colors.surface.copy(alpha = .9f)
    val showStatus = label.isNotBlank() && !(hasDetails && label == "已完成")
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (showStatus || hasDetails) {
            val toggle = if (hasDetails) Modifier.catsCoDisclosureClickable(
                expanded = expanded,
                onClickLabel = if (expanded) "收起执行详情" else "展开执行详情",
            ) { expanded = !expanded }
            else Modifier
            val summaryPadding = if (overWallpaper) {
                Modifier.padding(vertical = 5.dp)
                    .background(wallpaperSurface, RoundedCornerShape(50))
                    .padding(horizontal = 10.dp, vertical = 5.dp)
            } else Modifier.padding(horizontal = 4.dp, vertical = 8.dp)
            FlowRow(
                Modifier.testTag("execution-details-summary").then(toggle).heightIn(min = 44.dp).then(summaryPadding),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.Center,
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                if (showStatus) {
                    Text(label, fontSize = 13.sp, color = if (label == "执行失败") MaterialTheme.colorScheme.error else summaryColor)
                }
                if (hasDetails) {
                    Text("执行详情", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = summaryColor)
                    if (count.isNotBlank()) Text(count, fontSize = 12.sp, color = summaryColor)
                    CatsCoDisclosureChevron(expanded, size = 14.dp, tint = summaryColor)
                }
                if (failures > 0) Text("${failures} 项异常", fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
            }
        }
        CatsCoSectionReveal(expanded && hasDetails) {
            val maxHeight = minOf(360.dp, LocalConfiguration.current.screenHeightDp.dp * .5f)
            val panel = if (overWallpaper) {
                Modifier.clip(RoundedCornerShape(12.dp)).background(wallpaperSurface).padding(horizontal = 5.dp)
            } else Modifier
            Column(Modifier.fillMaxWidth().then(panel)) {
                if (!overWallpaper) HorizontalDivider(color = colors.outlineVariant.copy(alpha = .65f))
                val traceColors = remember(colors, summaryColor, overWallpaper) {
                    if (overWallpaper) colors.copy(onSurfaceVariant = summaryColor) else colors
                }
                MaterialTheme(colorScheme = traceColors) {
                    LazyColumn(
                        Modifier.fillMaxWidth().heightIn(max = maxHeight).testTag("execution-details-list"),
                        contentPadding = PaddingValues(vertical = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        items(turn.steps, key = { it.id }) { MessageWorkingStep(it) }
                    }
                }
            }
        }
        if (turn.plan.isNotEmpty()) MessagePlanCard(turn.plan)
    }
}

@Composable
private fun MessageWorkingStep(step: MessageWorkStep) {
    var expanded by rememberSaveable(step.id) { mutableStateOf(false) }
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    val errorColor = MaterialTheme.colorScheme.error
    val (title, icon) = remember(step.kind, step.name) {
        when (step.kind) {
            "thinking" -> step.name to R.drawable.e_chat
            "subagent" -> step.name to R.drawable.e_people
            else -> when (step.name) {
                "execute_shell" -> "运行命令" to R.drawable.message_terminal
                "read_file" -> "读取文件" to R.drawable.message_document
                "write_file" -> "写入文件" to R.drawable.e_edit
                "edit_file" -> "编辑文件" to R.drawable.e_edit
                "import_file" -> "导入文件" to R.drawable.message_document
                "glob" -> "查找文件" to R.drawable.e_attachment_folder
                "grep", "ripgrep" -> "搜索内容" to R.drawable.e_search
                "web_search", "search_web" -> "搜索网页" to R.drawable.e_language
                "web_fetch", "fetch_url" -> "读取网页" to R.drawable.e_language
                "memory_search", "memory_remote_search" -> "搜索记忆" to R.drawable.e_knowledge
                "spawn_subagent" -> "启动子任务" to R.drawable.e_people
                "skill" -> "使用技能" to R.drawable.e_sparkle
                "update_plan" -> "更新计划" to R.drawable.message_document
                else -> step.name to R.drawable.message_terminal
            }
        }
    }
    val hasInput = step.input.isNotBlank() && step.input != "{}" && step.input != "[]"
    val hasThinking = step.kind == "thinking" && step.summary.isNotBlank()
    val detail = when {
        step.kind == "tool" -> step.description.ifBlank { step.summary }
        hasThinking && !expanded -> remember(step.summary) { step.summary.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().take(160) }
        else -> ""
    }
    val canExpand = hasInput || hasThinking || step.result != null || step.children.isNotEmpty()
    val shape = RoundedCornerShape(8.dp)
    val toggle = if (canExpand) Modifier.catsCoDisclosureClickable(expanded) { expanded = !expanded }
        else Modifier
    Column(
        Modifier.fillMaxWidth().background(
            if (expanded) MaterialTheme.colorScheme.onSurface.copy(alpha = .04f) else Color.Transparent,
            shape,
        ),
    ) {
        Row(
            Modifier.fillMaxWidth().then(toggle).heightIn(min = 44.dp).padding(horizontal = 5.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (canExpand) CatsCoDisclosureChevron(expanded, size = 14.dp, tint = secondary)
            else Spacer(Modifier.width(14.dp))
            Icon(painterResource(icon), null, Modifier.size(14.dp), tint = secondary)
            Text(
                title, if (detail.isEmpty()) Modifier.weight(1f) else Modifier.widthIn(max = 108.dp),
                fontSize = 13.sp, color = if (detail.isEmpty()) MaterialTheme.colorScheme.onSurface else secondary,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            if (detail.isNotEmpty()) {
                Text(
                    detail, Modifier.weight(1f), fontSize = 13.sp, maxLines = if (expanded) 3 else 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (step.error) Text("失败", fontSize = 12.sp, color = errorColor)
        }
        CatsCoSectionReveal(expanded && canExpand) {
            Column(
                Modifier.fillMaxWidth().padding(start = 32.dp, end = 8.dp, bottom = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (hasThinking) MarkdownContent(step.summary)
                if (step.kind == "tool" || hasInput) {
                    ExecutionToolCall(step.name.takeIf { step.kind == "tool" }, step.input.takeIf { hasInput })
                }
                if (step.result != null || step.kind == "tool") {
                    ExecutionToolReturn(step.result, step.error, step.failureReason)
                }
                step.children.forEach { MessageWorkingStep(it) }
            }
        }
    }
}

@Composable
internal fun MessageCodeBlock(text: String, fontSize: TextUnit = 12.sp, wrapLines: Boolean = false) {
    Surface(shape = CatsCoMobileSpec.codeShape, color = MaterialTheme.colorScheme.onSurface.copy(alpha = .045f)) {
        val horizontal = if (wrapLines) Modifier else Modifier.horizontalScroll(rememberScrollState())
        Box(Modifier.fillMaxWidth().heightIn(max = 240.dp).verticalScroll(rememberScrollState()).then(horizontal).padding(10.dp)) {
            SelectionContainer { Text(text, fontFamily = CatsCoFontFamily, fontSize = fontSize, lineHeight = (fontSize.value + 7).sp, color = MaterialTheme.colorScheme.onSurface) }
        }
    }
}

@Composable
internal fun MessagePlanCard(steps: List<MessagePlanStep>) {
    var expanded by rememberSaveable { mutableStateOf(true) }
    Surface(
        Modifier.fillMaxWidth(), shape = CatsCoMobileSpec.contentCardShape,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(.5.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(12.dp)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 40.dp).catsCoDisclosureClickable(expanded) { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(painterResource(R.drawable.message_document), null, Modifier.size(18.dp), tint = Mint.copy(alpha = .8f))
                Text("计划", Modifier.weight(1f), fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                Text("${steps.count { it.status == "completed" }}/${steps.size} 已完成", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                CatsCoDisclosureChevron(expanded)
            }
            CatsCoSectionReveal(expanded) {
              Column(Modifier.padding(top = 6.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                steps.forEach { step ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
                    PlanStatusIcon(step.status, Modifier.padding(top = 2.dp).size(17.dp))
                    Text(step.text, Modifier.weight(1f), fontSize = 14.sp, lineHeight = 21.sp,
                        fontWeight = if (step.status == "in_progress") FontWeight.Medium else FontWeight.Normal,
                        color = if (step.status == "pending") MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface.copy(alpha = .83f))
                }
                }
              }
            }
        }
    }
}

@Composable
private fun PlanStatusIcon(status: String, modifier: Modifier) {
    Crossfade(status, modifier.semantics {
        stateDescription = when (status) { "completed" -> "已完成"; "in_progress" -> "进行中"; else -> "待处理" }
    }, animationSpec = tween(145), label = "planStatus") { value ->
        val color = if (value == "completed") Mint else if (value == "in_progress") MaterialTheme.colorScheme.onSurface.copy(alpha = .75f) else MaterialTheme.colorScheme.onSurfaceVariant
        val icon = when (value) { "completed" -> R.drawable.e_check_circle; "in_progress" -> R.drawable.e_progress_circle; else -> R.drawable.e_circle }
        Icon(painterResource(icon), null, Modifier.fillMaxSize(), tint = color)
    }
}

@Composable
private fun MessageAttachment(
    file: Attachment,
    enabled: Boolean,
    onPreview: (Attachment) -> Unit,
    onDownload: (Attachment) -> Unit,
    attachmentFailure: Pair<String, String>?,
) {
    val error = attachmentFailure?.takeIf { it.first == file.url }?.second
    val request = messageImageRequest(file)
    if (request != null) MessageImageThumbnail(file, request, enabled, onPreview, onDownload, error)
    else MessageFileCard(file, enabled, onPreview, onDownload, error)
}

@Composable
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
private fun MessageFileCard(file: Attachment, enabled: Boolean, onPreview: (Attachment) -> Unit, onDownload: (Attachment) -> Unit, error: String? = null) {
    var details by remember { mutableStateOf(false) }
    if (details) CatsCoAlertDialog(onDismissRequest = { details = false }, title = { Text("文件信息") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SelectionContainer { Text(file.name, fontSize = 16.sp, lineHeight = 24.sp) }
            Text(attachmentDescription(file), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }, confirmButton = { CatsCoButton(onClick = { details = false; onPreview(file) }, enabled = enabled) { Text("预览") } },
        dismissButton = { CatsCoSecondaryButton(onClick = { details = false }) { Text("关闭") } })
    Surface(
        Modifier.fillMaxWidth(), shape = CatsCoMobileSpec.contentCardShape,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(.5.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(Modifier.padding(start = 9.dp, end = 3.dp, top = 7.dp, bottom = 7.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).combinedClickable(enabled = enabled, role = Role.Button, onClickLabel = "预览 ${file.name}",
                onLongClickLabel = "文件信息", onLongClick = { details = true }, onClick = { onPreview(file) }), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Surface(shape = RoundedCornerShape(9.dp), color = MaterialTheme.colorScheme.onSurface.copy(alpha = .045f)) {
                    Box(Modifier.size(38.dp), contentAlignment = Alignment.Center) {
                        Icon(painterResource(if (file.mime.startsWith("image/")) R.drawable.e_image else R.drawable.message_document), null, Modifier.size(CatsCoMobileSpec.actionIconSize), tint = MaterialTheme.colorScheme.onSurface.copy(alpha = .75f))
                    }
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(file.name, fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(error ?: attachmentDescription(file), fontSize = 12.sp, color = if (error == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
                }
            }
            IconButton(onClick = { onPreview(file) }, enabled = enabled, modifier = Modifier.size(48.dp)) {
                Icon(painterResource(R.drawable.message_eye), "预览 ${file.name}", Modifier.size(CatsCoMobileSpec.actionIconSize), tint = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else .38f))
            }
            IconButton(onClick = { onDownload(file) }, enabled = enabled, modifier = Modifier.size(48.dp)) {
                Icon(painterResource(R.drawable.e_download), "下载 ${file.name}", Modifier.size(CatsCoMobileSpec.actionIconSize), tint = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else .38f))
            }
        }
    }
}
