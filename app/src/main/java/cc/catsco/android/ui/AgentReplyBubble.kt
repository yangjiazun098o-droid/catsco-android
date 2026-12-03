package cc.catsco.android.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.constrainHeight
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.roundToInt

private val bubbleOpeningEasing = CubicBezierEasing(.2f, .8f, .2f, 1f)

@Composable
internal fun AgentReplyBubble(
    loading: Boolean,
    modifier: Modifier = Modifier,
    streamedCharacters: Int = 0,
    revealingReply: Boolean = false,
    content: @Composable () -> Unit = {},
) {
    val streaming = streamedCharacters > 0
    val showBodyDirectly = streaming || revealingReply
    val phase = remember { Animatable(if (loading) 0f else 1f) }
    LaunchedEffect(loading, showBodyDirectly) {
        when {
            loading -> phase.snapTo(0f)
            showBodyDirectly -> phase.snapTo(1f)
            else -> phase.animateTo(1f, tween(155, easing = LinearEasing))
        }
    }
    val showDots by remember(phase) { derivedStateOf { phase.value < .62f } }
    Surface(
        modifier.testTag(if (loading) "agent-loading-bubble" else "agent-response-bubble"),
        shape = AgentBubbleShape,
        color = conversationBubbleColor(mine = false),
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Layout(content = {
            Box(Modifier.fillMaxWidth().graphicsLayer {
                alpha = if (showBodyDirectly) 1f else ((phase.value - .30f) / .62f).coerceIn(0f, 1f)
            }) {
                content()
                if (streaming) {
                    ReplyStreamDots(streamedCharacters, Modifier.align(Alignment.BottomEnd).padding(end = 15.dp, bottom = 5.dp))
                }
            }
            if (!showBodyDirectly && showDots) {
                Box(Modifier.size(68.dp, 42.dp).graphicsLayer {
                    alpha = (1f - ((phase.value - .22f) / .40f)).coerceIn(0f, 1f)
                }, contentAlignment = Alignment.Center) { AgentExchangeDots() }
            }
        }) { measurables, constraints ->
            val body = measurables.first().measure(constraints.copy(minWidth = 0, minHeight = 0))
            val dots = measurables.getOrNull(1)?.measure(constraints.copy(minWidth = 0, minHeight = 0))
            val smallWidth = 68.dp.roundToPx().coerceAtMost(constraints.maxWidth)
            val smallHeight = 42.dp.roundToPx()
            val opening = if (showBodyDirectly) 1f else bubbleOpeningEasing.transform(phase.value)
            val width = constraints.constrainWidth((smallWidth + (body.width - smallWidth) * opening).roundToInt())
            val height = constraints.constrainHeight((smallHeight + (body.height - smallHeight) * opening).roundToInt())
            layout(width, height) {
                body.placeRelative(0, 0)
                dots?.placeRelative(0, 0)
            }
        }
    }
}

@Composable
private fun ReplyStreamDots(characters: Int, modifier: Modifier) {
    val paused by produceState(false, characters) {
        value = false
        delay(450)
        value = true
    }
    val progress = if (paused) rememberInfiniteTransition(label = "replyStream").animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1100, easing = LinearEasing)),
        label = "replyStreamPhase",
    ) else null
    val tint = conversationBubbleTextColor(mine = false)
    Canvas(modifier.size(18.dp, 4.dp).testTag("agent-stream-indicator").graphicsLayer()) {
        val phase = progress?.value
        repeat(3) { index ->
            val distance = phase?.let { abs(it - index / 3f) }
            val pulse = if (distance == null) .4f else (1f - minOf(distance, 1f - distance) * 3f).coerceAtLeast(0f)
            drawCircle(
                tint,
                radius = 1.5.dp.toPx(),
                center = Offset(size.width * (index + .5f) / 3f, size.height / 2f),
                alpha = .34f + .38f * pulse,
            )
        }
    }
}
