package com.kingzcheung.xime.ui.keyboard

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.kingzcheung.xime.handwriting.StrokePoint

/**
 * 键盘上用笔写字（他 12-13「手指打字、笔写字，不用手动切换」）：
 * - 任何键盘（26 键、双拼、九键、14 键、自建、笔画、注音……，能力表 LayoutFeature.PEN_KEYBOARD_INK）都一样：
 *   笔点键照常打字；笔划过（走满 [PEN_CLAIM_DP]）就是写字，认出的字进候选栏（和手写板同一套候选、注音）。
 * - 手指不受影响：手指照常打字、照常做这个键盘选的那一种键上滑动（KeySlides「每个键盘只一种滑动」不变）。
 *   笔不是第二种滑动：笔的轨迹从不触发滑行（[LocalPenWritesOnKeyboard]）。
 * - 写了第一笔以后、停顿识别以前，笔落下就是下一笔（点、短横都写得出）；停顿认完以后笔点键又是打字。
 * - 正在打拼音时笔按手指算（不起笔），只是不滑行：先上屏或删掉拼音再写，和「键上滑动：手写」同一条。
 * - 防手掌误触：笔按着、或笔刚离开 [KeyboardPalmGuard.WINDOW_MS] 以内，手指（手掌）落下不算；
 *   手掌先按住、笔后落下，笔一落下手掌那一下就作废（按键看到被消费，取消自己的点按）。
 */
internal const val PEN_CLAIM_DP = 5.5f

/**
 * 这个进程里见过笔没有（悬停或按下都算）。没见过笔的手机不挂笔写字、防手掌那一层，也不建键盘上手写的那一轮，
 * 打字不多花一点时间；S Pen 靠近屏幕先有悬停事件，第一次落笔前就已经挂上。
 */
internal object StylusSeen {
    var seen by mutableStateOf(false)
}

/** 笔在键盘上写字开着：滑行（字母滑行、九键滑行）不接笔，只接手指。 */
internal val LocalPenWritesOnKeyboard = staticCompositionLocalOf { false }

/**
 * 键盘区上方观察触摸（Initial 阶段，先于按键、滑行、笔画滑动），只在确认是笔写字或手掌时才消费；
 * 坐标是这一层的本地坐标，笔迹由 [KeyboardInkOverlay] 画在同一层上。
 * [enabled]：「键盘上用笔写字」开着。开着就防手掌（英文、数字页也防）；[ink] 不为空（中文键盘、能力表允许）才写字。
 */
@Composable
internal fun Modifier.penKeyboardInk(enabled: Boolean, ink: KeyboardInk?, palm: KeyboardPalmGuard): Modifier {
    val holdMs by rememberUpdatedState(LocalKeyboardInputPreferences.current.glideHoldMs)
    val density = LocalDensity.current
    val claimPx = with(density) { PEN_CLAIM_DP.dp.toPx() }
    val eraserRadiusPx = with(density) { com.kingzcheung.xime.handwriting.PenEraser.Radius.toPx() }
    if (!enabled) return this
    val session = ink?.session
    val watched = this
        // 只观察不消费：悬停、按下、抬起都记下笔在不在（防手掌），第一次见到笔时挂上下面那层。
        .pointerInput(palm) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (event.changes.none { it.type.isPen() }) continue
                    val pens = event.changes.filter { it.type.isPen() }
                    palm.pen(pens.any { it.pressed }, pens.maxOf { it.uptimeMillis })
                    if (!StylusSeen.seen) StylusSeen.seen = true
                }
            }
        }
    if (!StylusSeen.seen) return watched
    return watched
        .pointerInput(ink, palm, claimPx) {
            awaitEachGesture {
                val first = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                val palms = HashSet<PointerId>()
                var penId: PointerId? = null
                var claim: PenStrokeClaim? = null
                val early = ArrayList<StrokePoint>()
                var token = -1
                var writing = false
                var erasing = false
                var lastErase: StrokePoint? = null
                var lastPenPressure = 0.5f

                fun points(change: PointerInputChange): List<StrokePoint> {
                    val prevP = lastPenPressure
                    val curP = change.pressure
                    lastPenPressure = curP
                    val steps = change.historical.size + 1
                    return change.historical.mapIndexed { i, h ->
                        val p = prevP + (curP - prevP) * (i + 1) / steps
                        StrokePoint(h.position.x, h.position.y, h.uptimeMillis, pen = true, pressure = p)
                    } + StrokePoint(change.position.x, change.position.y, change.uptimeMillis, pen = true, pressure = curP)
                }

                fun startWriting(change: PointerInputChange, from: List<StrokePoint>) {
                    if (session == null) return
                    token = session.begin(from.first())
                    if (from.size > 1) session.moveAll(token, from.drop(1))
                    writing = true
                    change.consume()
                }

                fun onDown(change: PointerInputChange, buttonState: Int) {
                    if (!change.type.isPen()) {
                        // 笔按着或刚离开时落下的手指 = 手掌。
                        if (palm.rejectsTouch(change.uptimeMillis)) { palms += change.id; change.consume() }
                        return
                    }
                    if (penId != null) return
                    penId = change.id
                    lastPenPressure = change.pressure
                    // 手掌先按住、笔后落下：手掌那一下作废。
                    // （手掌的后续事件在下面统一消费，按键看到被消费就取消自己的点按、长按。）
                    palm.pen(pressed = true, now = change.uptimeMillis)
                    val start = points(change)
                    if (session != null && session.hasInk && isErasing(change.type, buttonState)) {
                        erasing = true
                        lastErase = null
                        session.erase(start, eraserRadiusPx, null)
                        lastErase = start.lastOrNull()
                        change.consume()
                        return
                    }
                    when {
                        // 不写字的页面：笔只是点键，这里只为防手掌记下笔在。
                        ink == null || session == null -> Unit
                        // 起笔以后到认出字以前：笔落下就是下一笔。
                        session.hasInk -> startWriting(change, start)
                        ink.canStart() -> {
                            claim = PenStrokeClaim(claimPx, holdMs, change.position.x, change.position.y, change.uptimeMillis)
                            early += start
                        }
                        // 正在打拼音：笔按手指算（按键自己处理），只是滑行不接笔（LocalPenWritesOnKeyboard）。
                        else -> Unit
                    }
                }

                onDown(first, currentEvent.motionEvent?.buttonState ?: 0)
                // 普通的手指按键也跟到抬起（只看不消费）：手掌先着屏、笔随后落下时要接住笔，并把手掌那一下作废。
                try {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val btnState = event.motionEvent?.buttonState ?: 0
                        for (change in event.changes) {
                            if (change.changedToDownIgnoreConsumed() && change.id != first.id) onDown(change, btnState)
                        }
                        // 笔落下的这一刻，还按着的手指都当手掌。
                        val pen = event.changes.firstOrNull { it.id == penId }
                        if (pen != null && pen.pressed) {
                            event.changes.filter { !it.type.isPen() && it.pressed }.forEach { palms += it.id }
                        }
                        event.changes.filter { it.id in palms }.forEach { it.consume() }
                        if (pen != null) {
                            val fresh = points(pen)
                            val c = claim
                            if (!erasing && session != null && session.hasInk && isErasing(pen.type, btnState)) {
                                if (writing) { session.end(token, cancelled = true); writing = false }
                                claim = null; early.clear()
                                erasing = true; lastErase = null
                            }
                            when {
                                erasing -> {
                                    if (fresh.isNotEmpty()) {
                                        session?.erase(fresh, eraserRadiusPx, lastErase)
                                        lastErase = fresh.last()
                                    }
                                    pen.consume()
                                }
                                writing -> { session?.moveAll(token, fresh); pen.consume() }
                                c != null && !c.abandoned && !pen.isConsumed -> {
                                    early += fresh
                                    if (fresh.any { c.move(it.x, it.y, pen.uptimeMillis) }) startWriting(pen, early)
                                }
                            }
                            if (!pen.pressed) {
                                palm.pen(pressed = false, now = pen.uptimeMillis)
                                if (writing) { session?.end(token); writing = false }
                                erasing = false
                                lastErase = null
                                penId = null
                                claim = null
                                early.clear()
                            }
                        }
                        if (event.changes.none { it.pressed }) break
                    }
                } finally {
                    // 手势被取消（键盘收起、换面板）：没写完的这一笔丢掉。
                    if (writing) session?.end(token, cancelled = true)
                }
            }
        }
}
