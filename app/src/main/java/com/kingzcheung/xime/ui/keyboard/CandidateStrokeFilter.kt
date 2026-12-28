package com.kingzcheung.xime.ui.keyboard

import android.content.Context
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitTouchSlopOrCancellation
import androidx.compose.foundation.gestures.drag
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.composed
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs

/** The packaged Rime stroke table may give a character more than one valid spelling. */
internal class CandidateStrokeTable(private val codes: Map<String, List<String>>) {
    fun matches(text: String, prefix: String): Boolean {
        if (prefix.isEmpty()) return true
        if (text.isEmpty()) return false
        val first = text.substring(0, Character.charCount(text.codePointAt(0)))
        return codes[first]?.any { code ->
            code.length >= prefix.length && prefix.indices.all { i ->
                code[i] == prefix[i] || prefix[i] == 'N' && (code[i] == 'n' || code[i] == 'p')
            }
        } == true
    }
    companion object {
        fun load(context: Context): CandidateStrokeTable =
            context.assets.open("rime_chinese/stroke.dict.yaml").bufferedReader().useLines { parse(it) }

        /**
         * 码表分三段：台湾标准笔顺（CNS11643）、「以下詞條繼承自原碼表…兼容大陸規範字形」、人手增加和超级笔画。
         * 一个字在大陆那段有笔顺时只用大陆的：草字头台湾写 丨一一丨（4 笔），大陆规范是 一丨丨，
         * 以前两种都算，点 丨 也出 薯蔬著菽（12-06 平板）。大陆那段没有这个字（两边一样，已去重）时照旧全用。
         */
        internal fun parse(lines: Sequence<String>): CandidateStrokeTable {
            val rows = HashMap<String, MutableList<String>>()
            val mainland = HashMap<String, MutableList<String>>()
            var section = 0
            lines.forEach { line ->
                if (line.startsWith("#")) {
                    if ("繼承自原碼表" in line || "继承自原码表" in line) section = 1
                    else if ("人手增加" in line) section = 2
                    return@forEach
                }
                val fields = line.split('\t', limit = 3)
                if (fields.size >= 2 && fields[0].isNotEmpty() && fields[1].isNotEmpty() && fields[1].all { it in "hspnz" }) {
                    rows.getOrPut(fields[0]) { mutableListOf() }.add(fields[1])
                    if (section == 1) mainland.getOrPut(fields[0]) { mutableListOf() }.add(fields[1])
                }
            }
            rows.putAll(mainland)
            return CandidateStrokeTable(rows)
        }
    }
}

@Composable
internal fun rememberCandidateStrokeTable(): CandidateStrokeTable? {
    val context = androidx.compose.ui.platform.LocalContext.current.applicationContext
    val table by produceState<CandidateStrokeTable?>(null, context) {
        value = withContext(Dispatchers.IO) { runCatching { CandidateStrokeTable.load(context) }.getOrNull() }
    }
    return table
}

/** N is an ambiguous left-falling dot/撇: show 点, but match either code. */
internal fun classifyCandidateStroke(points: List<Offset>, density: Float = 1f): Char? {
    if (points.size < 2) return null
    val start = points.first(); val end = points.last()
    val dx = end.x - start.x; val dy = end.y - start.y
    var path = 0f
    for (i in 1 until points.size) path += (points[i] - points[i - 1]).getDistance()
    if (path < 4f * density) return null
    val straight = (end - start).getDistance()
    if (path > straight * 1.35f && path - straight > 6f * density) return 'z'
    // A dot can be quite long or steep; a nearly straight vertical drag remains 竖.
    // Left-falling dots may also be short 撇, so preserve both readings in the filter.
    val minimumDotLean = if (path <= 32f * density) 0.15f else 0.25f
    if (path <= 64f * density && dy > 0f && abs(dy) >= abs(dx) * 0.4f && abs(dx) >= abs(dy) * minimumDotLean)
        return if (dx < 0f) 'N' else 'n'
    if (abs(dx) > abs(dy) * 1.6f) return 'h'
    if (abs(dy) > abs(dx) * 2.2f) return 's'
    return if (dx < 0f) 'p' else 'n'
}

internal fun Modifier.candidateStrokeGesture(
    enabled: Boolean,
    onStroke: (Char) -> Unit,
    onDrawing: (Boolean) -> Unit = {},
    onInk: (Offset?) -> Unit = {},
): Modifier = if (!enabled) this else composed {
    val current = rememberUpdatedState(onStroke)
    val drawing = rememberUpdatedState(onDrawing)
    val ink = rememberUpdatedState(onInk)
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    Modifier.onGloballyPositioned { coordinates = it }.pointerInput(Unit) {
        val points = ArrayList<Offset>()
        fun append(point: Offset) {
            points.add(point)
            coordinates?.takeIf { it.isAttached }?.localToRoot(point)?.let { ink.value(it) }
        }
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val start = awaitTouchSlopOrCancellation(down.id) { change, _ -> change.consume() }
                ?: return@awaitEachGesture
            drawing.value(true)
            points.clear(); ink.value(null)
            append(down.position)
            append(start.position)
            try {
                val finished = drag(start.id) { change ->
                    change.historical.forEach { append(it.position) }
                    append(change.position)
                    change.consume()
                }
                if (finished) classifyCandidateStroke(points, density)?.let { current.value(it) }
            } finally {
                drawing.value(false); points.clear(); ink.value(null)
            }
        }
    }
}

internal fun candidateStrokeLabel(code: String): String = code.map {
    when (it) { 'h' -> '一'; 's' -> '丨'; 'p' -> '丿'; 'n', 'N' -> '丶'; else -> '乛' }
}.joinToString("")

/**
 * 键盘滑动 › 笔画辅助（12-08）：打拼音时直接在键区上划一笔（横竖撇点折）筛当前候选字。
 * 在 Initial 阶段监听，移动超过 `max(touchSlop*2, 20dp)` 且按下未停顿过久才接管消费；
 * 普通点按打字、长按出角标、底排空格/Ctrl 按住不拦截。
 */
internal fun Modifier.keyboardStrokeAssistGesture(
    enabled: Boolean,
    onStroke: (Char) -> Unit,
    onDrawing: (Boolean) -> Unit = {},
    onInk: (Offset?) -> Unit = {},
): Modifier = if (!enabled) this else composed {
    val preeditCursor by rememberUpdatedState(LocalPreeditCursorSwipe.current)
    val current = rememberUpdatedState(onStroke)
    val drawing = rememberUpdatedState(onDrawing)
    val ink = rememberUpdatedState(onInk)
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    Modifier.onGloballyPositioned { coordinates = it }.pointerInput(Unit) {
        val points = ArrayList<Offset>()
        fun append(point: Offset) {
            points.add(point)
            coordinates?.takeIf { it.isAttached }?.localToRoot(point)?.let { ink.value(it) }
        }
        awaitEachGesture {
            val first = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
            val down = first.changes.firstOrNull { it.pressed } ?: return@awaitEachGesture
            val boxHeight = size.height.toFloat()
            val boxWidth = size.width.toFloat()
            // 避开底排空格/Ctrl 起笔与右侧删除键区域起笔，避免抢走删除键上下滑清空和底排按住手势。
            if (boxHeight > 0f && down.position.y >= boxHeight * 0.78f) return@awaitEachGesture
            if (boxWidth > 0f && down.position.x >= boxWidth * 0.84f && down.position.y >= boxHeight * 0.48f) return@awaitEachGesture
            val downId = down.id
            val downPos = down.position
            val downUptime = down.uptimeMillis
            val claimPx = maxOf(viewConfiguration.touchSlop * 2f, 20f * density)
            var claimed = false
            points.clear()
            try {
                while (true) {
                    val event = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                    if (!claimed && (preeditCursor?.pointer == downId || event.changes.count { it.pressed } > 1)) return@awaitEachGesture
                    val change = event.changes.firstOrNull { it.id == downId } ?: break
                    if (!change.pressed) {
                        if (claimed) {
                            change.consume()
                            classifyCandidateStroke(points, density)?.let { current.value(it) }
                        }
                        break
                    }
                    val dist = (change.position - downPos).getDistance()
                    if (!claimed) {
                        if (change.uptimeMillis - downUptime > 180L && dist < claimPx) return@awaitEachGesture
                        if (dist >= claimPx) {
                            claimed = true
                            drawing.value(true)
                            ink.value(null)
                            append(downPos)
                        }
                    }
                    if (claimed) {
                        change.historical.forEach { append(it.position) }
                        append(change.position)
                        change.consume()
                    }
                }
            } finally {
                if (claimed) drawing.value(false)
                points.clear()
                ink.value(null)
            }
        }
    }
}
