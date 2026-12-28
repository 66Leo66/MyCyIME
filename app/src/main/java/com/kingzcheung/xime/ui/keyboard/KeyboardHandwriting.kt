package com.kingzcheung.xime.ui.keyboard

import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import com.kingzcheung.xime.handwriting.HandwritingEngine
import com.kingzcheung.xime.handwriting.HandwritingStrokeFx
import com.kingzcheung.xime.handwriting.OverlappedHandwritingRecognizer
import com.kingzcheung.xime.handwriting.StrokePoint
import com.kingzcheung.xime.handwriting.renderStrokes
import com.kingzcheung.xime.keyboard.LetterKeyRect
import com.kingzcheung.xime.settings.InputLanguage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.hypot

/**
 * 键盘上手写（用户 12-04：「滑动手写好多人问」，和角标上下滑、滑行三选一；「触发的阈值稍微高点，不能稍微动一点就开始手写」）。
 *
 * 规则：
 * - 只在中文 26 键（全拼、双拼）的字母区，且没在打拼音时起笔（打着拼音时候选栏是拼音的候选，不混进手写）。
 * - 第一笔从字母键起手，手指横竖合起来走满 [KEYBOARD_HANDWRITING_CLAIM_KEYS] 个键（滑行是 0.75 个）才算手写；
 *   没走到抬手仍是点那个键（按键那边按同一距离判，见 [LocalLetterDragClaimKeys]）。按住超过 [holdMs] 才动的留给长按。
 * - 起笔以后、停顿识别之前，从字母键按下的每一下都是笔画（点、短横都写得出）；按到空格、删除等功能键照常是按键：
 *   空格、回车、标点先认完这一笔再执行（同手写板，见 [HandwritingInputSession.press]），删除键清掉这一笔。
 * - 认出的字放进候选栏（和手写板同一套候选、注音、点选），空格上屏首选，接着打字母先上屏首选。
 */
internal const val KEYBOARD_HANDWRITING_CLAIM_KEYS = 1.5f

/** 键盘上手写的一轮：笔画、识别、候选去向；键盘层（KeyboardLayout）只管把笔画交给它和画笔迹。 */
internal class KeyboardInk(
    val session: HandwritingInputSession,
    /** 现在能不能起第一笔（没在打拼音）；起笔以后的笔画不再问它。 */
    val canStart: () -> Boolean,
    val inkColor: Color,
    /** 手指在字母键上写（键上滑动选了「手写」，KeyboardLayout 接）。 */
    val fingers: Boolean = true,
    /** 笔在任何键盘上写（「键盘上用笔写字」，KeyboardView 键区外层接，见 penKeyboardInk）；开着时笔迹由外层画，笔不归手指那条路。 */
    val pen: Boolean = false,
    /** S Pen 笔迹色（与手写板统一，不再退回手指白/粉墨色）。 */
    val penColor: Color = inkColor,
)

/** KeyboardView 开着键盘上手写时提供；KeyboardLayout 读它，在中文 26 键上接笔画。 */
internal val LocalKeyboardInk = staticCompositionLocalOf<KeyboardInk?> { null }

/**
 * 判断从字母键起手的一次拖动是不是键盘上手写的第一笔，规则同 [com.kingzcheung.xime.glide.GlideTracker]，
 * 只是接管距离更远、不要求经过两个字母（手写的横可能整笔落在一排键的缝里）。坐标与 [keys] 同一套。
 */
internal class KeyboardInkTracker(
    private val keys: Map<Char, LetterKeyRect>,
    private val touchSlop: Float,
    x: Float, y: Float, private val downTime: Long,
    private val holdMs: Long,
    private val claimKeys: Float = KEYBOARD_HANDWRITING_CLAIM_KEYS,
) {
    private val keyWidth = keys.values.map { it.width }.sorted().let { it.getOrNull(it.size / 2) } ?: 1f
    private val keyHeight = keys.values.map { it.height }.sorted().let { it.getOrNull(it.size / 2) } ?: 1f
    private val startX = x
    private val startY = y
    private var minX = x; private var maxX = x; private var minY = y; private var maxY = y
    private var moved = false

    val startsOnLetter: Boolean = keys.values.any { x >= it.x && x < it.x + it.width && y >= it.y && y < it.y + it.height }
    var claimed = false
        private set
    var abandoned = !startsOnLetter || keyWidth <= 0f || keyHeight <= 0f
        private set

    /** 加入一个点；返回这一下是否刚刚确认为手写。 */
    fun move(x: Float, y: Float, eventTime: Long): Boolean {
        if (abandoned || claimed) return false
        if (!moved && (abs(x - startX) > touchSlop || abs(y - startY) > touchSlop)) {
            moved = true
            if (eventTime - downTime > holdMs) { abandoned = true; return false }
        }
        minX = minOf(minX, x); maxX = maxOf(maxX, x); minY = minOf(minY, y); maxY = maxOf(maxY, y)
        claimed = moved && hypot((maxX - minX) / keyWidth, (maxY - minY) / keyHeight) >= claimKeys
        return claimed
    }
}

/** 这一下按在字母键上（起笔以后的笔画只从字母区起，功能键照常按）。 */
internal fun Map<Char, LetterKeyRect>.containsPoint(x: Float, y: Float): Boolean =
    values.any { x >= it.x && x < it.x + it.width && y >= it.y && y < it.y + it.height }

/**
 * 在字母区上方观察触摸（Initial 阶段，先于按键），和 [glideTyping] 同一个做法：确认是手写才消费事件，
 * 按键随即取消自己的点按和长按。[rootOrigin] 把本地坐标换到键位所用的坐标；笔迹按本地坐标画、送去识别。
 */
@Composable
internal fun Modifier.keyboardHandwriting(
    ink: KeyboardInk?,
    letterGeometry: LetterGeometry?,
    rootOrigin: () -> Offset,
): Modifier {
    val currentOrigin by rememberUpdatedState(rootOrigin)
    val holdMs by rememberUpdatedState(LocalKeyboardInputPreferences.current.glideHoldMs)
    if (ink == null || letterGeometry == null || !ink.fingers) return this
    val session = ink.session
    return pointerInput(letterGeometry, ink) { awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        // 笔由外层的笔写字接（penKeyboardInk），这里只管手指，免得同一笔记两遍。
        if (ink.pen && down.type.isPen()) return@awaitEachGesture
        val keys = letterGeometry.snapshot()
        if (keys.size < 26) return@awaitEachGesture
        val origin = currentOrigin()
        val onLetter = keys.containsPoint(down.position.x + origin.x, down.position.y + origin.y)
        // 起笔以后到认出字以前：字母区按下就是下一笔，按键看不到这一下。
        if (session.hasInk && onLetter) {
            down.consume()
            val token = session.begin(down.toStrokePoint())
            trackStroke(down, token, session)
            return@awaitEachGesture
        }
        if (!onLetter || !ink.canStart()) return@awaitEachGesture
        val tracker = KeyboardInkTracker(keys, viewConfiguration.touchSlop,
            down.position.x + origin.x, down.position.y + origin.y, down.uptimeMillis, holdMs)
        val points = arrayListOf(down.toStrokePoint())
        var token = -1
        var ended = false
        try {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                // 还没确认是手写时又按下一根手指：交给按键（快打的两只拇指），这一笔不算。
                if (!tracker.claimed && event.changes.any { it.id != down.id && it.changedToDownIgnoreConsumed() }) break
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                if (!tracker.claimed && change.isConsumed) break
                val fresh = change.historical.map { StrokePoint(it.position.x, it.position.y, it.uptimeMillis) } +
                    change.toStrokePoint()
                if (!tracker.claimed) {
                    points += fresh
                    fresh.forEach { tracker.move(it.x + origin.x, it.y + origin.y, change.uptimeMillis) }
                    if (tracker.abandoned) break
                    if (tracker.claimed) {
                        // 接管这一刻把起手以来的点一起补进笔画，笔迹从按下的地方开始。
                        token = session.begin(points.first())
                        session.moveAll(token, points.drop(1))
                    }
                } else session.moveAll(token, fresh)
                if (tracker.claimed) change.consume()
                if (!change.pressed) {
                    if (tracker.claimed) { session.end(token); ended = true }
                    break
                }
            }
        } finally {
            // 手势被取消（键盘收起、换面板）：没写完的这一笔丢掉。
            if (tracker.claimed && !ended) session.end(token, cancelled = true)
        }
    } }
}

/** 已经是笔画的一根手指：跟到抬起，每批点都追加进当前笔画并消费掉。 */
private suspend fun androidx.compose.ui.input.pointer.AwaitPointerEventScope.trackStroke(
    down: PointerInputChange, token: Int, session: HandwritingInputSession,
) {
    var ended = false
    try {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val change = event.changes.firstOrNull { it.id == down.id } ?: break
            session.moveAll(token, change.historical.map { StrokePoint(it.position.x, it.position.y, it.uptimeMillis) } +
                change.toStrokePoint())
            change.consume()
            if (!change.pressed) { session.end(token); ended = true; break }
        }
    } finally {
        if (!ended) session.end(token, cancelled = true)
    }
}

private fun PointerInputChange.toStrokePoint() = StrokePoint(position.x, position.y, uptimeMillis)

/** 键盘上手写的笔迹，画在键帽上面；不接触摸。 */
@Composable
internal fun KeyboardInkOverlay(ink: KeyboardInk, modifier: Modifier = Modifier) {
    val session = ink.session
    Canvas(modifier) {
        if (!session.hasInk) return@Canvas
        renderStrokes(session.strokes, session.currentStroke, ink.inkColor, transparentPaper = true, penColor = ink.penColor)
    }
}

/**
 * KeyboardView 用：建一轮键盘上手写。按当前语言（中/英/日）统一调度识别，
 * 停顿时间和「边写边识别」跟手写板同一组设置；结果和按键交给 [onRecognition]、[onKey]（同手写板的写法）。
 */
@Composable
internal fun rememberKeyboardInk(
    sessionKey: Any,
    canStart: () -> Boolean,
    inkColor: Color,
    onNewCharacter: () -> Unit,
    onRecognition: (List<OverlappedHandwritingRecognizer.Segment>) -> Unit,
    onPreview: (List<OverlappedHandwritingRecognizer.Segment>) -> Unit,
    onKey: (String) -> Unit,
    /** 候选队列末尾还没上屏的那个字（停顿后接着写同一个字，见 HandwritingJoin）。 */
    pendingTail: () -> OverlappedHandwritingRecognizer.Segment? = { null },
    fingers: Boolean = true,
    pen: Boolean = false,
    penColor: Color = inkColor,
    language: InputLanguage = InputLanguage.CHINESE,
): KeyboardInk {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val prefs = LocalKeyboardInputPreferences.current
    val pauseMs by rememberUpdatedState((prefs.handwritingPauseSeconds * 1000).toLong())
    val early by rememberUpdatedState(prefs.handwritingRecognizeWhileWriting)
    val newCharacter by rememberUpdatedState(onNewCharacter)
    val result by rememberUpdatedState(onRecognition)
    val preview by rememberUpdatedState(onPreview)
    val key by rememberUpdatedState(onKey)
    val start by rememberUpdatedState(canStart)
    val tail by rememberUpdatedState(pendingTail)
    val activeLang by rememberUpdatedState(language)
    val mutex = remember { Mutex() }
    val session = remember(scope, sessionKey, language) {
        HandwritingInputSession(scope, { pauseMs },
            recognize = { strokes ->
                recognizeForLanguage(context, activeLang, strokes, pauseMs, mutex, if (activeLang == InputLanguage.CHINESE) tail() else null)
            },
            onNewCharacter = {
                // 落笔就先把模型加载上（键盘收起后会卸载），同手写板（11-23）。
                scope.launch(Dispatchers.IO) {
                    HandwritingEngine.warmUp(context, activeLang)
                    if (activeLang == InputLanguage.JAPANESE && com.kingzcheung.xime.handwriting.CyInkJaRecognizer.isAvailable(context)) {
                        com.kingzcheung.xime.handwriting.CyInkJaRecognizer.ensureLoaded(context)
                    }
                    if (activeLang == InputLanguage.ENGLISH && com.kingzcheung.xime.handwriting.FormulaRecognizer.isAvailable(context)) {
                        com.kingzcheung.xime.handwriting.FormulaRecognizer.ensureLoaded(context)
                    }
                }
                newCharacter()
            },
            onRecognition = { result(it) }, onKey = { key(it) },
            recognizeEarly = { early && activeLang != InputLanguage.ENGLISH }, onPreview = { preview(it) },
            guard = HandwritingTouchGuard { android.os.SystemClock.uptimeMillis() })
    }
    androidx.compose.runtime.DisposableEffect(session) { onDispose { session.clear() } }
    return remember(session, inkColor, penColor, fingers, pen) { KeyboardInk(session, { start() }, inkColor, fingers, pen, penColor) }
}

/** 按当前输入语言（中文/英文/日语）统一识别：键盘上手写、S Pen 笔写、输入框直接用笔写共用同一管线。 */
internal suspend fun recognizeForLanguage(
    context: Context,
    language: InputLanguage,
    strokes: List<List<StrokePoint>>,
    pauseMs: Long,
    mutex: Mutex,
    previous: OverlappedHandwritingRecognizer.Segment? = null,
): List<OverlappedHandwritingRecognizer.Segment> = when (language) {
    InputLanguage.ENGLISH -> recognizeEnglishInk(context, strokes, pauseMs, mutex)
    InputLanguage.JAPANESE -> recognizeJapaneseInk(context, strokes, pauseMs, mutex)
    else -> recognizeChinese(context, strokes, pauseMs, mutex, previous)
}

internal suspend fun recognizeEnglishInk(
    context: Context,
    strokes: List<List<StrokePoint>>,
    pauseMs: Long,
    mutex: Mutex,
): List<OverlappedHandwritingRecognizer.Segment> {
    val gaps = HandwritingStrokeFx.windowGaps(strokes).map { it * OverlappedHandwritingRecognizer.GAP_SPLIT_MS / pauseMs.coerceAtLeast(1L) }
    return mutex.withLock {
        withContext(Dispatchers.Default) {
            val points = strokes.map { stroke -> stroke.map { it.x to it.y } }
            if (com.kingzcheung.xime.handwriting.EnglishWordRecognizer.isAvailable(context)) {
                val chunk = com.kingzcheung.xime.handwriting.EnglishWordSpacing().next(points)
                val words = com.kingzcheung.xime.handwriting.EnglishWordRecognizer.recognizeWords(context, points, chunk.words)
                if (words.isNotEmpty()) {
                    return@withContext listOf(
                        OverlappedHandwritingRecognizer.Segment(
                            0, strokes.size,
                            words.map { (w, s) -> com.kingzcheung.xime.handwriting.HandwritingCandidate(w, s) },
                        ),
                    )
                }
            }
            HandwritingEngine.initialize(context, InputLanguage.ENGLISH)
            OverlappedHandwritingRecognizer(
                maxSegments = 12, maxStrokesPerSegment = 4, sideBySide = true, lettersApart = true,
                letterCost = OverlappedHandwritingRecognizer.MODEL_LETTER_COST,
            ).recognize(points, gaps) { seg, topK ->
                ensureActive()
                HandwritingEngine.predict(seg, topK, InputLanguage.ENGLISH)
            }.segments
        }
    }
}

internal suspend fun recognizeJapaneseInk(
    context: Context,
    strokes: List<List<StrokePoint>>,
    pauseMs: Long,
    mutex: Mutex,
): List<OverlappedHandwritingRecognizer.Segment> {
    val gaps = HandwritingStrokeFx.windowGaps(strokes).map { it * OverlappedHandwritingRecognizer.GAP_SPLIT_MS / pauseMs.coerceAtLeast(1L) }
    return mutex.withLock {
        withContext(Dispatchers.Default) {
            val points = strokes.map { stroke -> stroke.map { it.x to it.y } }
            OverlappedHandwritingRecognizer(maxSegments = 12, japaneseSideBySide = true).recognize(points, gaps) { seg, k ->
                ensureActive()
                com.kingzcheung.xime.handwriting.HandwritingTemplates.recognize(
                    context, com.kingzcheung.xime.handwriting.HandwritingTemplates.Script.KANA, seg, k, remember = false,
                ).map { (text, score) ->
                    com.kingzcheung.xime.handwriting.HandwritingCandidate(text, (2f * score - 1f).coerceAtLeast(0.0001f))
                }
            }.segments
        }
    }
}

/** 中文叠写识别（键盘上手写、输入框上用笔写共用；含 CyInk-Zh 与中英混写兜底）。 */
internal suspend fun recognizeChinese(
    context: Context, strokes: List<List<StrokePoint>>, pauseMs: Long, mutex: Mutex,
    previous: OverlappedHandwritingRecognizer.Segment? = null,
): List<OverlappedHandwritingRecognizer.Segment> {
    val gaps = HandwritingStrokeFx.windowGaps(strokes).map { it * OverlappedHandwritingRecognizer.GAP_SPLIT_MS / pauseMs.coerceAtLeast(1L) }
    return mutex.withLock {
        withContext(Dispatchers.Default) {
            HandwritingEngine.initialize(context, InputLanguage.CHINESE)
            val points = strokes.map { stroke -> stroke.map { it.x to it.y } }
            val useCyInkZh = com.kingzcheung.xime.handwriting.CyInkZhRecognizer.isAvailable(context)
            if (useCyInkZh) {
                val rawSegments = com.kingzcheung.xime.handwriting.CyInkZhRecognizer.recognizeUnified(
                    context = context,
                    strokes = points,
                    topK = 10,
                    filter = { cands ->
                        com.kingzcheung.xime.settings.CharacterSwitchLists.withoutHidden(context, cands) { it.char }
                    },
                    checkActive = { ensureActive() },
                )
                val segments = com.kingzcheung.xime.handwriting.EnglishWordRecognizer.maybeRescueMixedChinese(context, points, rawSegments)
                val firstText = segments.firstOrNull()?.candidates?.firstOrNull()?.char.orEmpty()
                val isSingleHan = firstText.length == 1 && com.kingzcheung.xime.handwriting.HandwritingCandidatePolicy.isHanCharacter(firstText)
                val joinTail = if (isSingleHan) previous else null
                return@withContext com.kingzcheung.xime.handwriting.HandwritingJoin.join(
                    joinTail, points,
                    com.kingzcheung.xime.handwriting.HandwritingParts.suggest(context, segments),
                    OverlappedHandwritingRecognizer.DEFAULT_MAX_STROKES_PER_SEGMENT,
                ) { ink ->
                    ensureActive()
                    com.kingzcheung.xime.settings.CharacterSwitchLists.withoutHidden(
                        context,
                        com.kingzcheung.xime.handwriting.CyInkZhRecognizer.recognizeSingle(context, ink, 8),
                    ) { it.char }
                }
            }
            fun predict(seg: List<List<Pair<Float, Float>>>, topK: Int): List<com.kingzcheung.xime.handwriting.HandwritingCandidate> {
                ensureActive()
                return com.kingzcheung.xime.settings.CharacterSwitchLists.withoutHidden(context,
                    HandwritingEngine.predict(seg, topK, InputLanguage.CHINESE)) { it.char }
            }
            val rawSegments = OverlappedHandwritingRecognizer(hanWideRatio = OverlappedHandwritingRecognizer.HAN_WIDE_RATIO)
                .recognize(points, gaps, predictFn = { seg, topK -> predict(seg, topK) }).segments
            val segments = com.kingzcheung.xime.handwriting.EnglishWordRecognizer.maybeRescueMixedChinese(context, points, rawSegments)
            val firstText = segments.firstOrNull()?.candidates?.firstOrNull()?.char.orEmpty()
            val isSingleHan = firstText.length == 1 && com.kingzcheung.xime.handwriting.HandwritingCandidatePolicy.isHanCharacter(firstText)
            com.kingzcheung.xime.handwriting.HandwritingJoin.join(
                if (isSingleHan) previous else null, points, segments,
                OverlappedHandwritingRecognizer.DEFAULT_MAX_STROKES_PER_SEGMENT,
            ) { predict(it, 8) }
        }
    }
}
