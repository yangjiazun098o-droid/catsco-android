package cc.catsco.android.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

@Composable
internal fun AgentReplyBubble(
    loading: Boolean,
    modifier: Modifier = Modifier,
    streaming: Boolean = false,
    content: @Composable () -> Unit = {},
) {
    Surface(
        modifier.testTag(if (loading) "agent-loading-bubble" else "agent-response-bubble"),
        shape = AgentBubbleShape,
        color = conversationBubbleColor(mine = false),
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        if (loading) {
            Box(Modifier.size(68.dp, 42.dp), contentAlignment = Alignment.Center) { AgentExchangeDots() }
        } else {
            Box(Modifier.fillMaxWidth()) {
                content()
                if (streaming) {
                    ReplyStreamDots(Modifier.align(Alignment.BottomEnd).padding(end = 15.dp, bottom = 5.dp))
                }
            }
        }
    }
}

@Composable
private fun ReplyStreamDots(modifier: Modifier) {
    val tint = conversationBubbleTextColor(mine = false).copy(alpha = .5f)
    Canvas(modifier.size(18.dp, 4.dp).testTag("agent-stream-indicator")) {
        repeat(3) { index ->
            drawCircle(
                tint,
                radius = 1.5.dp.toPx(),
                center = Offset(size.width * (index + .5f) / 3f, size.height / 2f),
            )
        }
    }
}
