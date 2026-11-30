package cc.catsco.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.catsco.android.data.decodedJson
import org.json.JSONArray
import org.json.JSONObject

@Composable
internal fun ExecutionToolCall(name: String?, input: String?) {
    val fields = remember(input) { executionFields(input) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
            Text("调用", fontSize = 13.sp, fontWeight = FontWeight.Medium)
            if (name != null) Text(name, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (fields != null) ExecutionFields(fields)
        else if (input != null) MessageCodeBlock(input, wrapLines = true)
    }
}

@Composable
internal fun ExecutionToolReturn(result: String?, error: Boolean, failureReason: String) {
    val fields = remember(result) { executionFields(result) }
    var raw by rememberSaveable { mutableStateOf(false) }
    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
            Text(
                if (error) "返回 · 失败" else "返回", fontSize = 13.sp, fontWeight = FontWeight.Medium,
                color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
            )
            if (fields != null) {
                Text("结构化结果", fontSize = 12.sp, color = secondary)
                TextButton(onClick = { raw = !raw }, colors = ButtonDefaults.textButtonColors(contentColor = secondary)) {
                    Text(if (raw) "字段视图" else "原始内容", fontSize = 12.sp)
                }
            }
        }
        if (error && failureReason.isNotBlank() && result?.trim() != failureReason) {
            Text(failureReason, fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
        }
        when {
            result == null -> Text("等待结果…", fontSize = 12.sp, color = secondary)
            result.isBlank() -> Text("空结果", fontSize = 12.sp, color = secondary)
            fields != null && !raw -> ExecutionFields(fields)
            else -> MessageCodeBlock(result, wrapLines = true)
        }
    }
}

private data class ExecutionField(val name: String, val value: String)

@Composable
private fun ExecutionFields(fields: List<ExecutionField>) {
    SelectionContainer {
        Column(
            Modifier.fillMaxWidth().heightIn(max = 220.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            fields.forEach { (name, value) ->
                Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(name, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(value, fontSize = 13.sp, lineHeight = 18.sp)
                }
            }
        }
    }
}

private fun executionFields(text: String?): List<ExecutionField>? {
    if (text.isNullOrBlank() || text.length > 24_000 || text.first { !it.isWhitespace() } !in "[{") return null
    val fields = when (val value = decodedJson(text)) {
        is JSONObject -> value.keys().asSequence().map { ExecutionField(it, value.opt(it)?.toString() ?: "null") }
        is JSONArray -> (0 until value.length()).asSequence().map { ExecutionField("[${it + 1}]", value.opt(it)?.toString() ?: "null") }
        else -> return null
    }.take(51).toList()
    return fields.takeIf { it.size in 1..50 }
}
