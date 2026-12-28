package com.kingzcheung.xime.service

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.CursorAnchorInfo
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.kingzcheung.xime.handwriting.HandwritingEngine
import com.kingzcheung.xime.handwriting.HandwritingTemplates
import com.kingzcheung.xime.handwriting.OverlappedHandwritingRecognizer
import com.kingzcheung.xime.handwriting.StrokePoint
import com.kingzcheung.xime.handwriting.sPenWidthFactor
import com.kingzcheung.xime.settings.InputLanguage
import com.kingzcheung.xime.ui.keyboard.HandwritingInputSession
import com.kingzcheung.xime.ui.keyboard.HandwritingPhase
import com.kingzcheung.xime.ui.keyboard.recognizeForLanguage
import com.kingzcheung.xime.util.FileLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/*
 * 用笔（他 12-13：「我 S Pen 拔出来没有自动切换手写，也没有能直接在输入框写字，适配啥了？」；
 * 12-17：补齐输入框直写的 S Pen 编辑手势——横划删字、来回涂抹删字、竖线分词/合词、∨ 插入空格、∨+写字插入、⌒ 弧线合词、圈选，
 * 以及 Android 15+ 未聚焦输入框直接落笔写字）。
 * 目的：用笔的人拔笔就能写、写完能直接用笔在字上划改，不用切回键盘。这里管键盘之外的三件事：
 * 1. [PenAutoHandwriting]：拔出 S Pen / 用笔点输入框 → 进手写板；插回笔 / 用手指点输入框 → 回到原来的键盘。
 * 2. [SamsungPenSlot]：三星笔槽插拔广播（以前只在手写训练页听）。
 * 3. [StylusFieldInk]：系统手写接口（Android 13 起有，14 起系统默认开并支持编辑手势，15 起支持未聚焦直写）。
 * 键盘上「手指打字、笔写字」和防手掌在 ui/keyboard/PenKeyboardInk.kt。
 */

/**
 * 三星笔槽插拔广播（非公开，S23 Ultra 等有笔槽的机型发；外接笔的平板如 Tab S8+ 不发）。
 * extra 为 true 表示笔已插回。是粘性广播：注册时会立刻收到上一次的状态（[BroadcastReceiver.isInitialStickyBroadcast]）。
 */
internal object SamsungPenSlot {
    const val ACTION = "com.samsung.pen.INSERT"
    const val EXTRA_INSERTED = "penInsert"

    /** 开始听；返回停止听的函数。没有这个广播的设备上什么都不会收到。 */
    fun listen(context: Context, onChange: (out: Boolean, initial: Boolean) -> Unit): () -> Unit {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (!intent.hasExtra(EXTRA_INSERTED)) return
                val out = !intent.getBooleanExtra(EXTRA_INSERTED, true)
                FileLogger.w("Stylus", "S Pen ${if (out) "out" else "in"} initial=$isInitialStickyBroadcast")
                onChange(out, isInitialStickyBroadcast)
            }
        }
        // 系统发的广播，要 EXPORTED 才收得到（同手写训练页）。
        val registered = runCatching {
            ContextCompat.registerReceiver(context, receiver, IntentFilter(ACTION), ContextCompat.RECEIVER_EXPORTED)
        }.isSuccess
        return { if (registered) runCatching { context.unregisterReceiver(receiver) } }
    }
}

/**
 * 输入框上直接用笔写与编辑（系统手写接口）：系统发现笔在输入框上写字，就叫输入法接手（onStartStylusHandwriting /
 * onStartConnectionlessStylusHandwriting），之后笔的事件都进输入法的「墨迹窗」（getStylusHandwritingWindow，盖满屏幕的透明窗）。
 * - 落在已有文字上的 S Pen 编辑手势（横划删、涂抹删、竖线分/合、∨ 插空格、∨+上方写字插入、⌒ 弧线合词、圈选）走 Android 14
 *   HandwritingGesture 直接改字；若宿主报未命中任何文字，单笔形状自动回退走正常识字，绝不吞字。
 * - 空白处正常书写走手写板同一套多语言识别（[recognizeForLanguage]），首选直接上屏，然后结束这次手写，笔又能点别处。
 */
@RequiresApi(33)
internal class StylusFieldInk(
    private val context: Context,
    private val scope: CoroutineScope,
    private val host: Host,
) {
    interface Host {
        val enabled: Boolean
        /** 密码框、号码框、显式禁手写的框等不让写。 */
        fun fieldAllowsInk(): Boolean
        /** Android 15+ 未聚焦直写按 inputType 判断是否允许落笔。 */
        fun inputTypeAllowsInk(inputType: Int): Boolean = true
        /** 当前输入法语言（中文/英文/日语），输入框直写按当前语言识别。 */
        fun activeLanguage(): InputLanguage = InputLanguage.CHINESE
        val pauseMs: Long
        fun window(): android.view.Window?
        /** 向宿主请求一次最新光标与可见文字行屏幕边界（不改动常驻监听状态）。 */
        fun requestEditorLayout() {}
        fun editorSnapshot(): StylusEditorSnapshot = StylusEditorSnapshot()
        suspend fun performGesture(plan: StylusGesturePlan): Boolean = false
        suspend fun performInsertTextGesture(point: ScreenPoint, text: String): Boolean = false
        fun commit(text: String)
        fun finish()
        fun finishConnectionless(text: CharSequence) { finish() }
    }

    private sealed interface PendingResolution {
        data class DirectGesture(
            val plan: StylusGesturePlan,
            val rawStrokes: List<List<StrokePoint>>,
        ) : PendingResolution

        data class InsertText(
            val plan: StylusGesturePlan.InsertHandwrittenText,
            val segments: List<OverlappedHandwritingRecognizer.Segment>,
        ) : PendingResolution
    }

    private val mutex = Mutex()
    private var view: StylusInkView? = null
    private var connectionless = false
    private var pendingResolution: PendingResolution? = null
    var latestAnchorInfo: CursorAnchorInfo? = null
        private set

    private val gesturePlaceholderSegment = listOf(
        OverlappedHandwritingRecognizer.Segment(
            startStroke = 0,
            strokeCount = 1,
            candidates = emptyList(),
        ),
    )

    private fun currentDensity(): Float =
        (view?.resources?.displayMetrics?.density ?: context.resources.displayMetrics.density).coerceAtLeast(0.5f)

    private fun effectivePauseMs(): Long {
        val base = host.pauseMs
        if (connectionless) return base
        return if (StylusHandwritingGestures.needsCaretFollowUpWait(session.strokes, currentDensity())) {
            maxOf(base, StylusHandwritingGestures.CARET_FOLLOW_UP_PAUSE_MS)
        } else {
            base
        }
    }

    private val session: HandwritingInputSession = HandwritingInputSession(
        scope = scope,
        pauseMillis = ::effectivePauseMs,
        recognize = { strokes ->
            val (screenOffset, editorSnap, isConnless) = withContext(Dispatchers.Main.immediate) {
                Triple(
                    view?.screenOffset() ?: ScreenPoint(0f, 0f),
                    if (connectionless) StylusEditorSnapshot() else host.editorSnapshot(),
                    connectionless,
                )
            }
            val plan = if (isConnless) null else {
                val screenStrokes = StylusHandwritingGestures.offsetStrokesToScreen(strokes, screenOffset.x, screenOffset.y)
                StylusHandwritingGestures.classify(screenStrokes, currentDensity(), editorSnap)
            }
            when (plan) {
                is StylusGesturePlan.InsertHandwrittenText -> {
                    val contentSegments = recognizeForLanguage(
                        context, host.activeLanguage(), strokes.drop(1), host.pauseMs, mutex,
                    )
                    pendingResolution = PendingResolution.InsertText(plan, contentSegments)
                    contentSegments.ifEmpty { gesturePlaceholderSegment }
                }
                null -> {
                    pendingResolution = null
                    recognizeForLanguage(context, host.activeLanguage(), strokes, host.pauseMs, mutex)
                }
                else -> {
                    pendingResolution = PendingResolution.DirectGesture(plan, strokes)
                    gesturePlaceholderSegment
                }
            }
        },
        onNewCharacter = {},
        onRecognition = { segments ->
            val resolution = pendingResolution
            pendingResolution = null
            when (resolution) {
                null -> commitRecognizedSegments(segments)
                is PendingResolution.DirectGesture -> handleDirectGesture(resolution)
                is PendingResolution.InsertText -> handleInsertTextGesture(resolution)
            }
        },
        onKey = {},
    )

    private fun hasInk(): Boolean = session.strokes.isNotEmpty() || session.currentStroke.isNotEmpty()

    private fun commitRecognizedSegments(segments: List<OverlappedHandwritingRecognizer.Segment>) {
        val text = segments.mapNotNull { it.candidates.firstOrNull()?.char }.joinToString("")
        if (connectionless) {
            if (text.isNotEmpty()) HandwritingTemplates.learnSelection(context, text)
            view?.invalidate()
            if (!hasInk()) finishActiveSession(text)
            return
        }
        if (text.isNotEmpty()) {
            host.commit(text)
            // 写的字和手写板点选一样学（无痕时 learnSelection 自己不学）。
            HandwritingTemplates.learnSelection(context, text)
        }
        view?.invalidate()
        // 认完这一批、笔没在写：结束这次手写，笔又能点别处（不然系统要等 10 秒没动静才放）。
        if (!hasInk()) finishActiveSession()
    }

    private fun handleDirectGesture(resolution: PendingResolution.DirectGesture) {
        scope.launch {
            val applied = host.performGesture(resolution.plan)
            if (applied) {
                FileLogger.i("Stylus") { "gesture applied: ${resolution.plan::class.simpleName}" }
                view?.invalidate()
                if (!hasInk()) finishActiveSession()
                return@launch
            }
            // 多折返涂抹不是任何文字，未命中时直接收起墨迹，不送识别器出乱字。
            if ((resolution.plan as? StylusGesturePlan.Delete)?.isScribble == true) {
                view?.invalidate()
                if (!hasInk()) finishActiveSession()
                return@launch
            }
            // 单笔横线/竖线/∨/⌒/○ 宿主未命中任何已有文字时，自动回退按普通手写认字上屏。
            val fallbackSegments = withContext(Dispatchers.Default) {
                recognizeForLanguage(context, host.activeLanguage(), resolution.rawStrokes, host.pauseMs, mutex)
            }
            if (!hasInk()) {
                commitRecognizedSegments(fallbackSegments)
            } else {
                val text = fallbackSegments.mapNotNull { it.candidates.firstOrNull()?.char }.joinToString("")
                if (text.isNotEmpty() && !connectionless) {
                    host.commit(text)
                    HandwritingTemplates.learnSelection(context, text)
                }
                view?.invalidate()
            }
        }
    }

    private fun handleInsertTextGesture(resolution: PendingResolution.InsertText) {
        val text = resolution.segments.mapNotNull { it.candidates.firstOrNull()?.char }.joinToString("")
        if (text.isEmpty()) {
            view?.invalidate()
            if (!hasInk()) finishActiveSession()
            return
        }
        scope.launch {
            val inserted = host.performInsertTextGesture(resolution.plan.point, text)
            if (!inserted) host.commit(text)
            HandwritingTemplates.learnSelection(context, text)
            view?.invalidate()
            if (!hasInk()) finishActiveSession()
        }
    }

    private fun finishActiveSession(connectionlessText: CharSequence = "") {
        val wasConnectionless = connectionless
        connectionless = false
        if (wasConnectionless) host.finishConnectionless(connectionlessText) else host.finish()
    }

    init {
        // 没认出字（笔画太乱）：清掉笔迹，结束这次手写，不让笔卡在墨迹窗里等系统超时。
        scope.launch {
            androidx.compose.runtime.snapshotFlow { session.phase }.collect {
                if (it == HandwritingPhase.NO_RESULT) {
                    pendingResolution = null
                    session.clear()
                    view?.invalidate()
                    finishActiveSession("")
                }
            }
        }
    }

    fun onStartInput() {
        latestAnchorInfo = null
    }

    fun onCursorAnchorInfo(info: CursorAnchorInfo) {
        latestAnchorInfo = info
    }

    private fun hasModelForLanguage(lang: InputLanguage): Boolean =
        HandwritingEngine.hasModel(context, lang) ||
            (lang == InputLanguage.ENGLISH && com.kingzcheung.xime.handwriting.EnglishWordRecognizer.isAvailable(context)) ||
            (lang == InputLanguage.JAPANESE && com.kingzcheung.xime.handwriting.CyInkJaRecognizer.isAvailable(context))

    /** 系统察觉到笔要写了（悬停在输入框上）：先预取排版并后台加载模型。 */
    fun prepare() {
        if (!host.enabled) return
        host.requestEditorLayout()
        scope.launch(Dispatchers.IO) {
            val lang = host.activeLanguage()
            runCatching { HandwritingEngine.warmUp(context, lang) }
            if (lang == InputLanguage.JAPANESE && com.kingzcheung.xime.handwriting.CyInkJaRecognizer.isAvailable(context)) {
                runCatching { com.kingzcheung.xime.handwriting.CyInkJaRecognizer.ensureLoaded(context) }
            }
            if (com.kingzcheung.xime.handwriting.FormulaRecognizer.isAvailable(context)) {
                runCatching { com.kingzcheung.xime.handwriting.FormulaRecognizer.ensureLoaded(context) }
            }
        }
    }

    fun start(): Boolean {
        if (!host.enabled || !host.fieldAllowsInk()) return false
        return attachInkWindow(isConnectionless = false, initialAnchor = null)
    }

    fun startConnectionless(inputType: Int, cursorAnchorInfo: CursorAnchorInfo?): Boolean {
        if (!host.enabled || !host.inputTypeAllowsInk(inputType)) return false
        return attachInkWindow(isConnectionless = true, initialAnchor = cursorAnchorInfo)
    }

    private fun attachInkWindow(isConnectionless: Boolean, initialAnchor: CursorAnchorInfo?): Boolean {
        val lang = host.activeLanguage()
        if (!hasModelForLanguage(lang)) {
            FileLogger.w("Stylus", "field ink refused: no handwriting model for $lang")
            return false
        }
        val window = host.window() ?: return false
        connectionless = isConnectionless
        pendingResolution = null
        if (initialAnchor != null) latestAnchorInfo = initialAnchor
        if (!isConnectionless) host.requestEditorLayout()
        val ink = view ?: StylusInkView(window.context, session).also { view = it }
        if (ink.parent == null) window.setContentView(ink)
        session.clear()
        ink.invalidate()
        prepare()
        return true
    }

    /** 这次手写结束（系统超时、我们认完、输入框没了）：没认完的笔迹丢掉，不上屏半个字。 */
    fun finished() {
        connectionless = false
        pendingResolution = null
        session.clear()
        view?.invalidate()
    }
}

/** 墨迹窗里的笔迹：只画、只收笔的事件（系统只把笔的事件送进来），沿用手写板 S Pen 压感贝塞尔与护底描边。 */
@SuppressLint("ViewConstructor")
internal class StylusInkView(context: Context, private val session: HandwritingInputSession) : View(context) {
    private val night = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
        Configuration.UI_MODE_NIGHT_YES
    private val density = resources.displayMetrics.density
    private val baseStrokeWidthPx = 3.4f * density
    private val haloExtraPx = 1.1f * density
    private val eraserRadiusPx = 20f * density

    private val inkColor = if (night) Color.rgb(0x58, 0xB4, 0xFF) else Color.rgb(0x1A, 0x73, 0xE8)
    private val haloColor = if (night) Color.argb(0x73, 0x00, 0x00, 0x00) else Color.argb(0x73, 0xFF, 0xFF, 0xFF)

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val eraserFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = if (night) Color.argb(0x28, 0x58, 0xB4, 0xFF) else Color.argb(0x22, 0x1A, 0x73, 0xE8)
    }
    private val eraserRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.4f * density
        color = if (night) Color.argb(0xB0, 0x58, 0xB4, 0xFF) else Color.argb(0x99, 0x1A, 0x73, 0xE8)
    }

    private val locationBuf = IntArray(2)
    private val curveBuf = ArrayList<Float>(256)
    private var token = -1
    private var erasing = false
    private var lastErase: StrokePoint? = null
    private var eraserCursor: ScreenPoint? = null

    init {
        setBackgroundColor(Color.TRANSPARENT)
    }

    fun screenOffset(): ScreenPoint {
        getLocationOnScreen(locationBuf)
        return ScreenPoint(locationBuf[0].toFloat(), locationBuf[1].toFloat())
    }

    private fun isPenErasing(event: MotionEvent): Boolean {
        val tool = if (event.pointerCount > 0) event.getToolType(0) else MotionEvent.TOOL_TYPE_UNKNOWN
        return tool == MotionEvent.TOOL_TYPE_ERASER ||
            (tool == MotionEvent.TOOL_TYPE_STYLUS &&
                (event.buttonState and (MotionEvent.BUTTON_STYLUS_PRIMARY or MotionEvent.BUTTON_SECONDARY)) != 0)
    }

    fun onPen(event: MotionEvent) {
        fun points(): List<StrokePoint> = (0 until event.historySize).map {
            StrokePoint(event.getHistoricalX(it), event.getHistoricalY(it), event.getHistoricalEventTime(it), pen = true,
                pressure = event.getHistoricalPressure(it))
        } + StrokePoint(event.x, event.y, event.eventTime, pen = true, pressure = event.pressure)
        val pts = points()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                erasing = isPenErasing(event)
                lastErase = null
                if (erasing) {
                    session.erase(pts, eraserRadiusPx, null)
                    lastErase = pts.lastOrNull()
                    eraserCursor = lastErase?.let { ScreenPoint(it.x, it.y) }
                } else {
                    eraserCursor = null
                    token = session.begin(pts.last())
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (!erasing && isPenErasing(event)) {
                    session.end(token, cancelled = true)
                    erasing = true
                    lastErase = null
                }
                if (erasing) {
                    session.erase(pts, eraserRadiusPx, lastErase)
                    lastErase = pts.lastOrNull()
                    eraserCursor = lastErase?.let { ScreenPoint(it.x, it.y) }
                } else {
                    session.moveAll(token, pts)
                }
            }
            MotionEvent.ACTION_UP -> {
                if (erasing) {
                    session.erase(pts, eraserRadiusPx, lastErase)
                } else {
                    session.moveAll(token, pts)
                    session.end(token)
                }
                erasing = false
                lastErase = null
                eraserCursor = null
            }
            MotionEvent.ACTION_CANCEL -> {
                if (!erasing) session.end(token, cancelled = true)
                erasing = false
                lastErase = null
                eraserCursor = null
            }
        }
        invalidate()
    }

    override fun onHoverEvent(event: MotionEvent): Boolean {
        val showRing = session.hasInk && isPenErasing(event) &&
            event.actionMasked != MotionEvent.ACTION_HOVER_EXIT
        val next = if (showRing) ScreenPoint(event.x, event.y) else null
        if (next != eraserCursor) {
            eraserCursor = next
            invalidate()
        }
        return super.onHoverEvent(event)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        onPen(event)
        return true
    }

    override fun onDraw(canvas: Canvas) {
        val ring = eraserCursor
        val idleEmpty = session.phase == HandwritingPhase.IDLE &&
            session.strokes.isEmpty() && session.currentStroke.isEmpty()
        if (idleEmpty && ring == null) return
        for (stroke in session.strokes) drawPressureBezierStroke(canvas, stroke)
        drawPressureBezierStroke(canvas, session.currentStroke)
        if (ring != null) {
            canvas.drawCircle(ring.x, ring.y, eraserRadiusPx, eraserFillPaint)
            canvas.drawCircle(ring.x, ring.y, eraserRadiusPx, eraserRingPaint)
        }
    }

    private fun drawPressureBezierStroke(canvas: Canvas, points: List<StrokePoint>) {
        if (points.isEmpty()) return
        if (points.size == 1) {
            val r = baseStrokeWidthPx * sPenWidthFactor(points[0].pressure) * 0.5f
            dotPaint.color = haloColor
            canvas.drawCircle(points[0].x, points[0].y, r + 0.6f * density, dotPaint)
            dotPaint.color = inkColor
            canvas.drawCircle(points[0].x, points[0].y, r, dotPaint)
            return
        }
        val smoothP = FloatArray(points.size)
        smoothP[0] = points[0].pressure.coerceIn(0f, 1f)
        for (i in 1 until points.size) {
            smoothP[i] = smoothP[i - 1] * 0.6f + points[i].pressure.coerceIn(0f, 1f) * 0.4f
        }
        curveBuf.clear()
        fun push(x: Float, y: Float, w: Float) {
            curveBuf.add(x)
            curveBuf.add(y)
            curveBuf.add(w)
        }
        push(points[0].x, points[0].y, baseStrokeWidthPx * sPenWidthFactor(smoothP[0]))
        if (points.size == 2) {
            push(points[1].x, points[1].y, baseStrokeWidthPx * sPenWidthFactor(smoothP[1]))
        } else {
            var sx = points[0].x
            var sy = points[0].y
            var sw = baseStrokeWidthPx * sPenWidthFactor(smoothP[0])
            for (i in 1 until points.lastIndex) {
                val cx = points[i].x
                val cy = points[i].y
                val ex = (cx + points[i + 1].x) * 0.5f
                val ey = (cy + points[i + 1].y) * 0.5f
                val ew = baseStrokeWidthPx * sPenWidthFactor((smoothP[i] + smoothP[i + 1]) * 0.5f)
                for (step in 1..3) {
                    val t = step / 3f
                    val inv = 1f - t
                    val px = inv * inv * sx + 2f * inv * t * cx + t * t * ex
                    val py = inv * inv * sy + 2f * inv * t * cy + t * t * ey
                    val pw = sw + (ew - sw) * t
                    push(px, py, pw)
                }
                sx = ex
                sy = ey
                sw = ew
            }
            val last = points.last()
            push(last.x, last.y, baseStrokeWidthPx * sPenWidthFactor(smoothP.last()))
        }
        val count = curveBuf.size / 3
        for (pass in 0..1) {
            strokePaint.color = if (pass == 0) haloColor else inkColor
            for (i in 1 until count) {
                val aIdx = (i - 1) * 3
                val bIdx = i * 3
                val w = (curveBuf[aIdx + 2] + curveBuf[bIdx + 2]) * 0.5f
                strokePaint.strokeWidth = if (pass == 0) w + haloExtraPx else w
                canvas.drawLine(curveBuf[aIdx], curveBuf[aIdx + 1], curveBuf[bIdx], curveBuf[bIdx + 1], strokePaint)
            }
        }
    }
}
