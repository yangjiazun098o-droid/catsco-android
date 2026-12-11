package cc.catsco.android.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import cc.catsco.android.ConversationReadingPosition
import cc.catsco.android.data.MessageTurn
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** Following is user intent, retained across incoming messages and streaming remeasurement. */
@Composable
internal fun ConversationTimeline(
    topic: String,
    turns: List<MessageTurn>,
    loading: Boolean,
    hasMore: Boolean,
    onLoadOlder: () -> Unit,
    modifier: Modifier = Modifier,
    emptyText: String = "还没有消息，输入内容开始任务。",
    targetMessageId: Long = 0,
    topContentPadding: Dp = 0.dp,
    loadingOlder: Boolean = false,
    olderLoadFailed: Boolean = false,
    localSendRevision: Long = 0,
    onMessagesBehindHeader: ((Boolean) -> Unit)? = null,
    readingPosition: ConversationReadingPosition? = null,
    onReadingPositionChanged: ((Long, Int) -> Unit)? = null,
    content: @Composable (MessageTurn) -> Unit,
) {
    key(topic) {
        val list = rememberLazyListState()
        val topGap = 10.dp
        val topGapPx = with(LocalDensity.current) { topGap.roundToPx() }
        val bottomMarkerPx = with(LocalDensity.current) { 1.dp.roundToPx() }
        val smoothFollowLimit = with(LocalDensity.current) { 72.dp.roundToPx() }
        val usesOverlayHeader = topContentPadding > 0.dp
        val reportHeaderOverlap by rememberUpdatedState(onMessagesBehindHeader)
        if (onMessagesBehindHeader != null) {
            LaunchedEffect(list, usesOverlayHeader, topGapPx) {
                snapshotFlow {
                    usesOverlayHeader && (list.firstVisibleItemIndex > 0 || list.firstVisibleItemScrollOffset > topGapPx)
                }.collectLatest { reportHeaderOverlap?.invoke(it) }
            }
        }
        var following by rememberSaveable { mutableStateOf(targetMessageId == 0L && readingPosition == null) }
        var userScrolling by remember { mutableStateOf(false) }
        var previousLocalSend by rememberSaveable { mutableLongStateOf(localSendRevision) }
        val atLatest by remember { derivedStateOf { !list.canScrollForward } }
        val nearOldest by remember {
            derivedStateOf { list.layoutInfo.visibleItemsInfo.isNotEmpty() && list.firstVisibleItemIndex <= 1 }
        }
        val canLoadOlder by rememberUpdatedState(hasMore && !loading && !loadingOlder && !olderLoadFailed &&
            targetMessageId == 0L && turns.isNotEmpty())
        val loadOlder by rememberUpdatedState(onLoadOlder)
        var touchActive by remember { mutableStateOf(false) }
        var requestedOnTouch by remember { mutableStateOf(false) }
        val olderPageScroll = remember(list) {
            object : NestedScrollConnection {
                override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                    if (source == NestedScrollSource.UserInput && touchActive && !requestedOnTouch &&
                        consumed.y + available.y > 0f && nearOldest && canLoadOlder) {
                        requestedOnTouch = true
                        following = false
                        loadOlder()
                    }
                    return Offset.Zero
                }
            }
        }
        var locatedTarget by rememberSaveable { mutableLongStateOf(0) }
        var priorTarget by rememberSaveable { mutableLongStateOf(0) }
        var highlightedKey by remember { mutableStateOf<String?>(null) }
        val scope = rememberCoroutineScope()
        var returningToLatest by remember { mutableStateOf(false) }
        val highlightColor = MaterialTheme.colorScheme.primary
        val reportReadingPosition by rememberUpdatedState(onReadingPositionChanged)
        val currentTurns by rememberUpdatedState(turns)
        val inContext by rememberUpdatedState(targetMessageId > 0)
        var restoredAnchor by rememberSaveable { mutableLongStateOf(0L) }

        if (readingPosition != null && restoredAnchor != readingPosition.messageId && targetMessageId == 0L) {
            LaunchedEffect(readingPosition, turns) {
                val index = turns.indexOfFirst { it.messageId == readingPosition.messageId || readingPosition.messageId in it.sourceMessageIds }
                if (index >= 0) {
                    following = false
                    list.requestScrollToItem(index, readingPosition.offset)
                    restoredAnchor = readingPosition.messageId
                }
            }
        }

        LaunchedEffect(targetMessageId) {
            if (targetMessageId == 0L && priorTarget > 0) {
                following = true
                locatedTarget = 0
                highlightedKey = null
            }
            priorTarget = targetMessageId
        }

        LaunchedEffect(targetMessageId, turns) {
            if (targetMessageId <= 0 || locatedTarget == targetMessageId) return@LaunchedEffect
            following = false
            val index = turns.indexOfFirst { it.messageId == targetMessageId || targetMessageId in it.sourceMessageIds }
            if (index >= 0) {
                list.scrollToItem(index, readingPosition?.takeIf { it.messageId == targetMessageId }?.offset ?: 0)
                locatedTarget = targetMessageId
                highlightedKey = turns[index].key
            }
        }
        LaunchedEffect(highlightedKey) {
            if (highlightedKey != null) { kotlinx.coroutines.delay(1800); highlightedKey = null }
        }

        LaunchedEffect(localSendRevision) {
            if (targetMessageId == 0L && localSendRevision > previousLocalSend) {
                following = true
                reportReadingPosition?.invoke(0, 0)
            }
            previousLocalSend = localSendRevision
        }
        LaunchedEffect(list) {
            list.interactionSource.interactions.collect { interaction ->
                if (interaction is DragInteraction.Start) {
                    following = false
                    userScrolling = true
                }
            }
        }
        LaunchedEffect(list) {
            snapshotFlow { list.isScrollInProgress }.collect { scrolling ->
                if (!scrolling && userScrolling) {
                    following = !list.canScrollForward
                    userScrolling = false
                    if (!inContext) {
                        val anchor = currentTurns.getOrNull(list.firstVisibleItemIndex)
                        val id = anchor?.messageId?.takeIf { it > 0 } ?: anchor?.sourceMessageIds?.firstOrNull()
                        if (following) reportReadingPosition?.invoke(0, 0)
                        else if (id != null) reportReadingPosition?.invoke(id, list.firstVisibleItemScrollOffset)
                    }
                }
            }
        }
        LaunchedEffect(list, bottomMarkerPx, smoothFollowLimit) {
            snapshotFlow {
                val layout = list.layoutInfo
                listOf(following, layout.totalItemsCount, layout.viewportEndOffset,
                    layout.visibleItemsInfo.lastOrNull { it.index == layout.totalItemsCount - 2 }?.size,
                    list.canScrollForward)
            }.collectLatest {
                if (following && !userScrolling && list.canScrollForward && list.layoutInfo.totalItemsCount > 0) {
                    val layout = list.layoutInfo
                    val bottomIndex = layout.totalItemsCount - 1
                    val lastVisible = layout.visibleItemsInfo.lastOrNull()
                    val end = when (lastVisible?.index) {
                        bottomIndex -> lastVisible.offset + lastVisible.size
                        bottomIndex - 1 -> lastVisible.offset + lastVisible.size + layout.mainAxisItemSpacing + bottomMarkerPx
                        else -> null
                    }
                    val distance = end?.let { it + layout.afterContentPadding - layout.viewportEndOffset }
                    if (distance != null && distance in 1..smoothFollowLimit) {
                        list.animateScrollBy(distance.toFloat(), tween(90, easing = LinearOutSlowInEasing))
                    } else {
                        list.requestScrollToItem(bottomIndex)
                    }
                }
            }
        }
        Box(modifier) {
            LazyColumn(
                state = list,
                modifier = Modifier.fillMaxSize().testTag("conversation_timeline").nestedScroll(olderPageScroll)
                    .pointerInput(list) {
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                            touchActive = true
                            requestedOnTouch = false
                            try {
                                do {
                                    val event = awaitPointerEvent(PointerEventPass.Final)
                                } while (event.changes.any { it.pressed })
                            } finally {
                                touchActive = false
                            }
                        }
                    },
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = topContentPadding + topGap, bottom = 10.dp),
                verticalArrangement = Arrangement.spacedBy(22.dp),
            ) {
                items(turns, key = { it.key }) { turn ->
                    Box(Modifier.fillMaxWidth().then(if (highlightedKey == turn.key)
                        Modifier.background(highlightColor.copy(alpha = .06f), RoundedCornerShape(15.dp)) else Modifier)) {
                        content(turn)
                    }
                }
                if (turns.isEmpty()) item(key = "empty") {
                    Text(if (loading) "正在读取消息…" else emptyText, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                item(key = "bottom") { Spacer(Modifier.height(1.dp)) }
            }
            val canTapLoadOlder = canLoadOlder && !list.canScrollBackward
            if (nearOldest && (loadingOlder || olderLoadFailed || canTapLoadOlder)) {
                Surface(
                    modifier = Modifier.align(Alignment.TopCenter).padding(top = topContentPadding + 8.dp),
                    shape = RoundedCornerShape(24.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                ) {
                    if (loadingOlder) Text("正在加载更早的消息…", Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                        style = MaterialTheme.typography.labelMedium)
                    else TextButton(
                        onClick = {
                            following = false
                            onLoadOlder()
                        },
                        enabled = !loading,
                    ) { Text(if (olderLoadFailed) "加载失败，点此重试" else "加载更早消息") }
                }
            }
            AnimatedVisibility(
                visible = targetMessageId == 0L && !atLatest && !following && turns.isNotEmpty(),
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp),
                enter = fadeIn(tween(140)),
                exit = fadeOut(tween(100)),
            ) {
                FilledTonalButton(
                    onClick = {
                        if (!returningToLatest) {
                            returningToLatest = true
                            scope.launch {
                                val layout = list.layoutInfo
                                val destination = layout.totalItemsCount - 1
                                val lastVisible = layout.visibleItemsInfo.lastOrNull()
                                val viewport = layout.viewportEndOffset - layout.viewportStartOffset
                                val nearby = lastVisible != null && destination - lastVisible.index <= 3 &&
                                    lastVisible.offset + lastVisible.size - layout.viewportEndOffset <= viewport
                                try {
                                    if (destination >= 0) {
                                        if (nearby) list.animateScrollToItem(destination) else list.scrollToItem(destination)
                                        following = true
                                        reportReadingPosition?.invoke(0, 0)
                                    }
                                } finally {
                                    returningToLatest = false
                                }
                            }
                        }
                    },
                    enabled = !returningToLatest && !atLatest && !following,
                    modifier = Modifier.testTag("conversation_latest"),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    ),
                    border = androidx.compose.foundation.BorderStroke(.5.dp, MaterialTheme.colorScheme.outlineVariant),
                    elevation = ButtonDefaults.filledTonalButtonElevation(defaultElevation = 3.dp),
                ) { Text("↓ 回到最新") }
            }
        }
    }
}
