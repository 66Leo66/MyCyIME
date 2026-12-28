package com.kingzcheung.xime.ui.keyboard

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kingzcheung.xime.rime.T9InputController
import com.kingzcheung.xime.settings.CustomKeyboardLayout
import com.kingzcheung.xime.settings.CustomKeyboardLayouts
import com.kingzcheung.xime.settings.InputModes
import com.kingzcheung.xime.settings.InputProfiles
import com.kingzcheung.xime.settings.KeysConfigHelper
import com.kingzcheung.xime.viewmodel.KeyboardUiState
import com.kingzcheung.xime.viewmodel.KeyboardViewModel
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.robolectric.annotation.Config

/**
 * 门禁（他 12-18「看任意一个设置页就能准确预测按下、上滑、下滑、长按分别出什么」）：
 * 设置页四行字都从 [planKeyGestures] 来；这里在真键盘上（同 KeyboardView 那样先 [forSlideKeyboard]）把同一个键实际挂的手势
 * 拿出来（[LocalKeyActionsProbe]）逐个触发，和 [planKeyGestures] 算的比：每个键盘 × 能同时开的每一组键上手势 ×
 * 四种角标方式（加「仅长按」保留气泡的老用户）× 同向/反向 × 打拼音与否。上下滑交给滑行、手写、笔画的，键上不挂
 * （外层接走），这里算「不出字」；「无」的方向挂着滑到别的键松手按那个键（SLIDE_TAP）。键本身不看打没打拼音
 * （KeysStayPutWhenComposingStartsTest），打拼音时笔画在外层接走所有滑动：那时页面上的滑动写笔画、长按和键上一样。
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w400dp-h800dp-xhdpi")
class KeyGesturePlanGateTest {
    @get:Rule val rule = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private val typed = mutableListOf<String>()
    private val probed = mutableMapOf<String, KeyGestureActions>()
    private var prefs by mutableStateOf(KeyboardInputPreferences())
    private var schema by mutableStateOf("rime_ice")
    private var ascii by mutableStateOf(false)
    /** 键盘手写开着时 KeyboardView 给字母键挂的笔（测试里笔迹不用，只要它在：字母键才算被手写接管）。 */
    private var ink by mutableStateOf<KeyboardInk?>(null)
    private val pen by lazy { KeyboardInk(HandwritingInputSession(kotlinx.coroutines.MainScope(), { 500L }, { emptyList() }, {}, {}, {}), canStart = { true }, inkColor = Color.Black) }

    private fun app() = ApplicationProvider.getApplicationContext<Application>().also { app ->
        KeysConfigHelper.loadConfig(app)
        com.kingzcheung.xime.ui.theme.KeyboardThemes.initFromConfig(app)
        AppFonts.initialize(app)
    }

    @After fun reset() {
        KeysConfigHelper.setActiveKeyboardSchema("")
    }

    private fun showLetters() {
        val vm = KeyboardViewModel(app())
        rule.setContent {
            CompositionLocalProvider(LocalKeyboardExplicitWidth provides true, LocalKeyboardInputPreferences provides prefs,
                LocalKeyActionsProbe provides { key, actions -> probed[key] = actions }, LocalKeyboardInk provides ink) {
                MaterialTheme {
                    Box(Modifier.requiredSize(400.dp, 260.dp)) {
                        KeyboardLayout({ typed += it }, vm, KeyboardCallbacks(onKeyPress = { _, _ -> }, onCandidateSelect = {},
                            onCommitText = { typed += it },
                            glide = GlideCallbacks(onGlideWord = { _, _ -> }, onGlideCode = { _, _, _ -> })),
                            KeyboardUiState(currentSchemaId = schema), ascii, Modifier.requiredSize(400.dp, 260.dp))
                    }
                }
            }
        }
        rule.waitForIdle()
    }

    private fun showNine() {
        app()
        val controller = mock<T9InputController> { on { leftPanelState } doReturn T9InputController.LeftPanelState.IDLE }
        val callbacks = KeyboardCallbacks(onKeyPress = { _, _ -> }, onCandidateSelect = {},
            onCommitText = { typed += it }, inputAdmissionTicket = { 1L })
        rule.setContent {
            CompositionLocalProvider(LocalKeyboardInputPreferences provides prefs,
                LocalKeyActionsProbe provides { key, actions -> probed[key] = actions }) {
                Column(Modifier.width(380.dp)) {
                    T9KeyboardLayout({ typed += it }, callbacks, KeyboardUiState(currentSchemaId = "t9_pinyin"),
                        controller, Color.DarkGray, Color.White, Color.Gray, modifier = Modifier.height(250.dp))
                }
            }
        }
        rule.waitForIdle()
    }

    /** 存着的一份（设置页那份）：照设置页改法写好再交给键盘。 */
    private fun stored(keyboard: SlideKeyboard, set: SlideSet, mode: CornerMode, longOnlyBubble: Boolean, reverse: Boolean) =
        KeyboardInputPreferences(keySlides = KeySlides().set(keyboard, set), cornerSettings = CornerSettings(longOnlyBubble = longOnlyBubble),
            reverseSymbolSwipe = reverse).withCornerMode(keyboard, mode).withLegacyFromSlides()

    /** 键盘这一刻挂着的手势触发一遍，换成和 [KeyGesturePlan] 一样的写法。 */
    private fun observe(actions: KeyGestureActions): List<KeyOutcome?> {
        fun fire(block: () -> Unit): KeyOutcome {
            typed.clear()
            rule.runOnIdle(block)
            return typed.singleOrNull()?.let { KeyOutcome.Commit(it) } ?: KeyOutcome.None
        }
        fun swipe(handler: ((String) -> Unit)?, text: String?): KeyOutcome = when {
            handler != null -> fire { handler(text.orEmpty()) }
            actions.slideOver != null -> KeyOutcome.Feature(SLIDE_TAP)
            else -> KeyOutcome.None
        }
        val longPress = when {
            // 两格以上照键盘弹出时那样排（KeyButton 的 longPressTextMenu：默认项对着手指，其余往键盘中间展开）。
            actions.longPressItems.size > 1 -> actions.longPressTextMenu!!
                .invoke(actions.longPressItems, actions.longPressCenterItems, actions.longPressFixedOrder)
                .let { KeyOutcome.Popup(it.items, it.items[it.anchor]) }
            actions.longPressItems.isNotEmpty() -> KeyOutcome.Popup(actions.longPressItems, actions.longPressItems.first())
            actions.onLongPress != null -> fire { actions.onLongPress!!.invoke() }
            else -> KeyOutcome.None
        }
        fun side(handler: (() -> Unit)?): KeyOutcome? = handler?.let { h -> fire { h() } }
        return listOf(swipe(actions.onUp, actions.upText), swipe(actions.onDown, actions.downText), longPress,
            side(actions.onLeft), side(actions.onRight))
    }

    /** 交给外层功能（滑行、手写、笔画）的，键上不挂：算「不出字」。弹出的一排连先后、默认项一起比（12-18）。 */
    private fun KeyOutcome.normal(): Any = when (this) {
        is KeyOutcome.Feature -> if (name == SLIDE_TAP) this else KeyOutcome.None
        else -> this
    }

    /** 这个键盘能同时开的每一组（含全关）。 */
    private fun legalSets(keyboard: SlideKeyboard): List<SlideSet> {
        val f = keyboard.features
        return (0 until (1 shl f.size)).map { bits -> f.filterIndexed { i, _ -> bits and (1 shl i) != 0 }.toSet() }
            .filter { keyboard.legal(it) }
    }

    /** 键面上实际画着的上方（比中线高）、下方（比中线低）角标，同 CornerHintGestureTest。 */
    private fun drawnCorners(tag: String, key: String): Pair<String?, String?> {
        val center = rule.onNodeWithTag(tag, true).fetchSemanticsNode().boundsInRoot.center.y
        val texts = rule.onAllNodes(hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true).fetchSemanticsNodes()
            .mapNotNull { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
                    ?.takeIf { it.isNotEmpty() && !it.equals(key, ignoreCase = true) }?.let { it to node.boundsInRoot.center.y }
            }
        return texts.firstOrNull { it.second < center }?.first to texts.firstOrNull { it.second > center }?.first
    }

    private fun check(keyboard: SlideKeyboard, probeKey: String, schemaId: String = keyboard.defaultSchema,
                      showRender: (KeyboardInputPreferences) -> Unit): Int {
        var cases = 0
        val failures = mutableListOf<String>()
        val supported = keyboard.featuresOn(InputProfiles.current(schemaId), schemaId == InputModes.ENGLISH)
        val modes = CornerMode.entries.map { it to false } + (CornerMode.LONG_ONLY to true)
        for (set in legalSets(keyboard)) for ((mode, longOnlyBubble) in modes) for (reverse in listOf(false, true)) {
            val stored = stored(keyboard, set, mode, longOnlyBubble, reverse)
            probed.clear()
            rule.runOnIdle { ink = if (KeySlide.HANDWRITING in set) pen else null }
            showRender(stored.forSlideKeyboard(keyboard))
            val actions = probed.entries.firstOrNull { it.key.equals(probeKey, ignoreCase = true) }?.value
                ?: error("$probeKey 没挂上手势：${probed.keys}")
            val (up, down, long, left, right) = observe(actions)
            // 换到别的键盘时设置页也读得到这个布局的键（不看正在用的是哪个）。
            val sample = keyGestureSample(keyboard, schemaId)
            // 设置页先去掉这个布局做不到的手势再算（KeyGestureSettings 的 shown）；键盘拿到的是存着的整份。
            val page = stored.limitedTo(keyboard, supported)
            val name = "${keyboard.title} ${set.joinToString("+") { it.label }.ifEmpty { "全关" }} ${mode.label}" +
                (if (longOnlyBubble) "(留气泡)" else "") + if (reverse) " 同向" else " 反向"
            for (composing in listOf(false, true)) {
                val plan = page.planKeyGestures(keyboard, sample, composing)
                val case = name + if (composing) " 打拼音" else ""
                val strokeTakes = composing && plan.up == KeyOutcome.Feature(KeySlide.STROKE.label)
                if (strokeTakes) {
                    // 打拼音时笔画在外层接走所有滑动（KeyboardView 的 strokeSlideOn），键上挂的不用比；两边都写笔画。
                    if (plan.down != plan.up) failures += "$case 下滑：页面 ${plan.down.label()}，笔画应接走"
                } else {
                    if (plan.up.normal() != up!!.normal()) failures += "$case 上滑：页面 ${plan.up.label()}，键盘 ${up.label()}"
                    if (plan.down.normal() != down!!.normal()) failures += "$case 下滑：页面 ${plan.down.label()}，键盘 ${down.label()}"
                }
                if (plan.longPress.normal() != long!!.normal()) failures += "$case 长按：页面 ${plan.longPress.label()}，键盘 ${long.label()}"
                // 14 键左右滑选字母（九键拂动走 freeDirection，上下滑那两格已比过）。
                if (keyboard == SlideKeyboard.MERGED) {
                    if (plan.left?.normal() != left?.normal()) failures += "$case 左滑：页面 ${plan.left?.label()}，键盘 ${left?.label()}"
                    if (plan.right?.normal() != right?.normal()) failures += "$case 右滑：页面 ${plan.right?.label()}，键盘 ${right?.label()}"
                }
                cases++
            }
            // 预览键上画的角标位置和真键一样：上方角标在上半（右上），下方角标在下半（左下）。
            if (keyboard != SlideKeyboard.T9) {
                val plan = page.planKeyGestures(keyboard, sample)
                val drawn = drawnCorners("qwerty-key:$probeKey", probeKey)
                if (drawn != (plan.drawnUpper to plan.drawnLower))
                    failures += "$name 键面：页面 上${plan.drawnUpper} 下${plan.drawnLower}，键盘 上${drawn.first} 下${drawn.second}"
            }
        }
        assertTrue("页面和键盘对不上（${failures.size} 处）：\n" + failures.joinToString("\n"), failures.isEmpty())
        return cases
    }

    @Test fun chineseLettersPagesMatchTheKeyboard() {
        showLetters()
        val cases = check(SlideKeyboard.CHINESE_LETTERS, "w") { p ->
            KeysConfigHelper.setActiveKeyboardSchema("rime_ice")
            rule.runOnIdle { schema = "rime_ice"; ascii = false; prefs = p }
            rule.waitForIdle()
        }
        assertTrue(cases > 100)
    }

    @Test fun englishLettersPagesMatchTheKeyboard() {
        showLetters()
        check(SlideKeyboard.OTHER_LETTERS, "w") { p ->
            KeysConfigHelper.setActiveKeyboardSchema("rime_ice")
            rule.runOnIdle { schema = "rime_ice"; ascii = true; prefs = p }
            rule.waitForIdle()
        }
    }

    @Test fun mergedKeysPagesMatchTheKeyboard() {
        showLetters()
        check(SlideKeyboard.MERGED, "qw") { p ->
            KeysConfigHelper.setActiveKeyboardSchema("pinyin_14jian")
            rule.runOnIdle { schema = "pinyin_14jian"; ascii = false; prefs = p }
            rule.waitForIdle()
        }
    }

    private fun checkLetters(keyboard: SlideKeyboard, key: String, schemaId: String): Int {
        showLetters()
        return check(keyboard, key, schemaId) { p ->
            KeysConfigHelper.setActiveKeyboardSchema(schemaId)
            rule.runOnIdle { schema = schemaId; ascii = false; prefs = p }
            rule.waitForIdle()
        }
    }

    /** 内置 17/18 键：举例的是它们自己的双字母键，左右滑不选字母，页面也不写。 */
    @Test fun seventeenKeysPagesMatchTheKeyboard() { checkLetters(SlideKeyboard.MERGED, "we", "pinyin_17jian") }

    @Test fun eighteenKeysPagesMatchTheKeyboard() { checkLetters(SlideKeyboard.MERGED, "we", "pinyin_18jian") }

    /** 自建十八键：左右滑照样选字母。 */
    @Test fun customEighteenKeysPagesMatchTheKeyboard() =
        checkCustom("we", "w", "r", "y", "o", "a", "d", "j", "c")

    /** 只合并了右边两个键：长按那一排从右往左排，默认项在最右。 */
    @Test fun customRightHalfKeyPagesMatchTheKeyboard() = checkCustom("op", "o")

    private fun checkCustom(key: String, vararg merged: String) {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val layout = merged.fold(CustomKeyboardLayout.fresh()) { board, k -> board.merge(k) }
        val file = File(app.filesDir, "custom-keyboard-layouts.json")
        file.writeText("""[{"id":"${layout.id}","name":"自建","rows":"${layout.rows.joinToString("/") { it.joinToString(",") }}"}]""")
        CustomKeyboardLayouts.load(app)
        try {
            assertTrue("自建合并键能左右滑选字母", KeySlide.KEY_LETTERS in SlideKeyboard.MERGED.featuresOn(InputProfiles.current(layout.id), false))
            checkLetters(SlideKeyboard.MERGED, key, layout.id)
        } finally {
            file.delete()
            CustomKeyboardLayouts.load(app)
        }
    }

    /** 德语、韩语的长按本来就打字（ü、ㅃ）：角标方式怎么选，长按都先出字母。 */
    @Test fun germanPagesMatchTheKeyboard() { checkLetters(SlideKeyboard.OTHER_LETTERS, "w", "german") }

    @Test fun koreanPagesMatchTheKeyboard() { checkLetters(SlideKeyboard.OTHER_LETTERS, "ㅂ", "korean") }

    /** 发给效果图的那张表：每个布局举例的键、角标、左右字母，和不用切过去就读得到。 */
    @Test fun samplesAreTheRealKeysOfEachLayout() {
        app()
        KeysConfigHelper.setActiveKeyboardSchema("rime_ice")
        fun line(k: SlideKeyboard, id: String) = keyGestureSample(k, id).let { "${it.label} ${it.upper} ${it.lower} ${it.pair}" }
        assertEquals("w 2 @ null", line(SlideKeyboard.CHINESE_LETTERS, "rime_ice"))
        assertEquals("qw 1 + (q, w)", line(SlideKeyboard.MERGED, "pinyin_14jian"))
        assertEquals("we 2 @ null", line(SlideKeyboard.MERGED, "pinyin_17jian"))
        assertEquals("we 2 @ null", line(SlideKeyboard.MERGED, "pinyin_18jian"))
        assertEquals("ABC 2 null null", line(SlideKeyboard.T9, "t9_pinyin"))
        val swipeMenu = { k: SlideKeyboard, id: String -> KeyboardInputPreferences().withCornerMode(k, CornerMode.SWIPE_BUBBLE)
            .limitedTo(k, k.featuresOn(InputProfiles.current(id), false)).planKeyGestures(k, keyGestureSample(k, id)).longPress }
        assertEquals(KeyOutcome.Popup(listOf("W", "w", "2", "@"), "W"), swipeMenu(SlideKeyboard.CHINESE_LETTERS, "rime_ice"))
        assertEquals(KeyOutcome.Popup(listOf("Q", "W", "q", "w", "1", "+"), "Q"), swipeMenu(SlideKeyboard.MERGED, "pinyin_14jian"))
        assertEquals(KeyOutcome.Popup(listOf("W", "E", "w", "e", "2", "@"), "W"), swipeMenu(SlideKeyboard.MERGED, "pinyin_17jian"))
    }

    /** 页面列的手势按布局自己声明的来：内置 17/18 键没有左右滑选字母；同时启用了 14 键时那一行还在。 */
    @Test fun pageListsOnlyWhatTheLayoutCanDo() {
        app()
        val merged = SlideKeyboard.MERGED
        assertTrue(KeySlide.KEY_LETTERS in merged.shownLayout("pinyin_14jian", listOf("pinyin_14jian")).offered)
        for (id in listOf("pinyin_17jian", "pinyin_18jian")) {
            val only = merged.shownLayout(id, listOf(id))
            assertEquals(id, only.schemaId)
            assertTrue(id, KeySlide.KEY_LETTERS !in only.offered && KeySlide.CORNER in only.offered)
            val both = merged.shownLayout(id, listOf(id, "pinyin_14jian"))
            assertTrue(id, KeySlide.KEY_LETTERS in both.offered && KeySlide.KEY_LETTERS !in both.features)
        }
        // 滑行只有英文直接输入能用：德语、韩语键盘上开着也不起作用，英文键盘照列。
        for (id in listOf("german", "korean")) {
            val shown = SlideKeyboard.OTHER_LETTERS.shownLayout(id, listOf(id))
            assertEquals(id, shown.schemaId)
            assertTrue(id, KeySlide.GLIDE !in shown.features && KeySlide.GLIDE in shown.offered)
        }
        for (k in SlideKeyboard.entries) {
            val default = k.shownLayout("", emptyList())
            assertEquals(k.title, k.features, default.offered)
            assertEquals(k.title, k.defaultSchema, default.schemaId)
        }
    }

    @Test fun nineKeyPagesMatchTheKeyboard() {
        showNine()
        check(SlideKeyboard.T9, "ABC") { p ->
            rule.runOnIdle { prefs = p }
            rule.waitForIdle()
        }
    }
}
