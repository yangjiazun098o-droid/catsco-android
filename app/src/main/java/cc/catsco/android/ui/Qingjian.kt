package cc.catsco.android.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cc.catsco.android.R
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.min

internal enum class QingjianScene(
    val key: String, val label: String, val greeting: String, val lineTwo: String,
    val sky: Color, val paper: Color, val wash: Color, val accent: Color, val sun: Color,
) {
    Sun("qingjian", "晴天", "太阳冒头啦", "窗边的小苗又长高了一点。",
        Color(0xFFB8DDE7), Color(0xFFF7F8F2), Color(0xFFE0EDDB), Color(0xFF36664D), Color(0xFFFFF4C4)),
    Rain("rain", "小雨", "下起小雨了", "听着雨声，理一理思绪吧。",
        Color(0xFFA5BECA), Color(0xFFF0F5F5), Color(0xFFDCE8EC), Color(0xFF335F74), Color(0xFFF2F5F0)),
    Dusk("dusk", "晚霞", "天边有晚霞", "趁天色还暖，记下今天的发现。",
        Color(0xFFF2BEA6), Color(0xFFFFF6E9), Color(0xFFF6E3CF), Color(0xFF835038), Color(0xFFFFF5C3)),
    Night("night", "星夜", "星星亮了", "还有什么想法没睡？",
        Color(0xFF253F5C), Color(0xFF192735), Color(0xFF324B59), Color(0xFFB1DDCC), Color(0xFFFFEAC0));

    val night get() = key == "night"
    val card get() = if (night) Color(0xFF243745) else Color(0xFFFFFEFA)
    val ink get() = if (night) Color(0xFFF2F4EB) else Color(0xFF223F40)
    val muted get() = if (night) Color(0xFFBDD0D9) else Color(0xFF536964)
    val line get() = if (night) Color(0xFF46606D) else Color(0xFFD2DFD9)
    companion object { fun from(value: String) = entries.firstOrNull { it.key == value } }
}

internal val LocalQingjian = staticCompositionLocalOf<QingjianScene?> { null }

@Composable internal fun QingjianCat(modifier: Modifier) {
    Image(painterResource(R.drawable.qingjian_cat), "小巴", modifier)
}

@Composable internal fun QingjianBrand(large: Boolean = false) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
        QingjianCat(Modifier.size(if (large) 46.dp else 32.dp))
        Text("晴间", fontSize = if (large) 24.sp else 19.sp, fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface, letterSpacing = 1.sp)
    }
}

// Draw in the background layer only. No per-frame recomposition while typing.
@Composable internal fun QingjianSky(modifier: Modifier, subtle: Boolean = false) {
    val scene = LocalQingjian.current ?: return
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val span = min(w, h)
        val light = Offset(w * .78f, min(h * .22f, span * .49f))
        drawRect(Brush.verticalGradient(0f to scene.sky, .52f to scene.paper, 1f to scene.wash))
        if (subtle) {
            drawRect(scene.paper.copy(alpha = .74f))
            return@Canvas
        }
        val radius = span * .066f
        drawCircle(Brush.radialGradient(listOf(scene.sun.copy(alpha = .52f), scene.sun.copy(alpha = 0f)),
            light, radius * 3.2f), radius * 3.2f, light)
        drawCircle(scene.sun, radius, light)
        if (scene.night) {
            drawCircle(lerp(scene.sky, scene.paper, .26f), radius * .91f, light + Offset(radius * .42f, -radius * .21f))
            repeat(38) { i ->
                drawCircle(scene.sun.copy(alpha = .32f + (i % 4) * .13f), (if (i%5==0) 1.2.dp else .7.dp).toPx(),
                    Offset(((i*73)%101)/101f*w, ((i*i*31+5)%103)/103f*h*.46f))
            }
        } else {
            fun cloud(x: Float, y: Float, scale: Float) {
                val p = Path().apply {
                    moveTo(x-scale, y)
                    cubicTo(x-scale*.6f,y-scale*.2f,x-scale*.48f,y-scale*.05f,x-scale*.29f,y-scale*.18f)
                    cubicTo(x,y-scale*.61f,x+scale*.26f,y-scale*.08f,x+scale*.42f,y-scale*.11f)
                    quadraticTo(x+scale*.75f,y-scale*.12f,x+scale,y)
                    close()
                }
                drawPath(p, Brush.verticalGradient(listOf(Color.White.copy(alpha=.64f), Color.White.copy(alpha=.04f)), y-scale*.43f, y))
            }
            cloud(.09f*w, .24f*h, span*.36f)
            cloud(.96f*w, .275f*h, span*.31f)
            cloud(.4f*w, .15f*h, span*.16f)
            if (scene == QingjianScene.Rain) repeat(100) { i ->
                val start = Offset(((i*83)%109)*w/109, ((i*i*11+3)%107)*h/107)
                drawLine(Color.White.copy(alpha=.54f), start, start + Offset(-2.dp.toPx(),9.dp.toPx()), .8.dp.toPx())
            } else repeat(3) { i ->
                val x = (.215f+.074f*i)*w
                val y = (.31f-.027f*i)*h
                val s = span*(.013f+.003f*i)
                val bird = Path().apply {
                    moveTo(x-s,y-s*.38f)
                    quadraticTo(x-s*.22f,y-s*.44f,x,y)
                    quadraticTo(x+s*.28f,y-s*.66f,x+s,y-s*.68f)
                }
                drawPath(bird, scene.ink.copy(alpha=.46f), style=Stroke(width=1.15.dp.toPx(),cap=StrokeCap.Round))
            }
        }
        repeat(3) { i ->
            val y = h*(.744f+i*.043f)
            val p = Path().apply {
                moveTo(0f,y)
                cubicTo(w*.18f,y-span*.18f,w*.39f,y+span*.13f,w*.64f,y-span*.02f)
                cubicTo(w*.83f,y-span*.13f,w*.92f,y-span*.14f,w,y-span*.07f)
                lineTo(w,h); lineTo(0f,h); close()
            }
            drawPath(p, scene.accent.copy(alpha=if (scene.night) .04f else .055f))
        }
    }
}

@Composable internal fun QingjianWeather(scene: QingjianScene, onWeather: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val date = LocalDate.now().format(DateTimeFormatter.ofPattern("M月d日  E", Locale.CHINA))
    Box {
        Surface(onClick = { open = true }, shape = CircleShape, color = scene.card.copy(alpha=.76f),
            modifier = Modifier.heightIn(min = 44.dp)) {
            Row(Modifier.padding(horizontal=16.dp), verticalAlignment=Alignment.CenterVertically) {
                Text(date, color = scene.muted, fontSize=13.sp)
                Text("   " + scene.label + " ⌄", color=scene.accent, fontSize=13.sp)
            }
        }
        DropdownMenu(expanded=open, onDismissRequest={ open=false }) {
            QingjianScene.entries.forEach { option ->
                DropdownMenuItem(text={ Text(if (option == scene) option.label + "  ✓" else option.label) },
                    onClick={ open=false; onWeather(option.key) })
            }
        }
    }
}

@Composable internal fun QingjianGreeting(scene: QingjianScene, name: String) {
    var alternate by rememberSaveable(scene.key, name) { mutableStateOf(false) }
    Column(Modifier.clickable(role=Role.Button, onClickLabel="换一句问候") { alternate = !alternate }
        .padding(horizontal=6.dp,vertical=8.dp), horizontalAlignment=Alignment.CenterHorizontally) {
        AnimatedContent(targetState = alternate, label = "greeting") { other ->
            val prefix = name.trim().takeIf { it.length in 1..7 }?.let { "$it，" }.orEmpty()
            Text(if (other) "今天想做点什么？" else prefix + scene.greeting, color = scene.ink,
                fontSize=22.sp, lineHeight=31.sp, textAlign=TextAlign.Center, fontWeight=FontWeight.Medium,
                maxLines=2,overflow=TextOverflow.Ellipsis)
        }
        Spacer(Modifier.height(7.dp))
        Text(scene.lineTwo,color=scene.muted,fontSize=14.sp,lineHeight=21.sp,textAlign=TextAlign.Center)
    }
}
