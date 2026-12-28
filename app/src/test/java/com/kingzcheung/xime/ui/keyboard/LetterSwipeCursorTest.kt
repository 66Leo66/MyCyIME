package com.kingzcheung.xime.ui.keyboard

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kingzcheung.xime.rime.PinyinEditSession
import com.kingzcheung.xime.rime.T9InputController
import com.kingzcheung.xime.service.CandidateState
import com.kingzcheung.xime.settings.KeysConfigHelper
import com.kingzcheung.xime.settings.LetterSwipeBindings
import com.kingzcheung.xime.settings.SettingsPreferences
import com.kingzcheung.xime.viewmodel.KeyboardUiState
import com.kingzcheung.xime.viewmodel.KeyboardViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.spy
import org.mockito.kotlin.whenever
import org.robolectric.annotation.Config

/**
 * G 键四向滑动移光标（用户 12-02）：真的在 G 键上滑，四个方向分别发出
 * arrow_left / arrow_right / arrow_up / arrow_down（交给编辑面板同一套移光标逻辑）。
 * 没设这个动作的键照旧打字，不受影响。
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w800dp-h1280dp-xhdpi")
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
class LetterSwipeCursorTest {
    @get:Rule val rule = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private val typed = mutableListOf<String>()
    private val editingActions = mutableListOf<String>()
    private val moves = mutableListOf<String>()
    private lateinit var composingCallbacks: KeyboardCallbacks

    @Before fun clearBindings() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        // 干净起点：中文键盘的四向绑定清空
        SettingsPreferences.getPrefsPublic(app).edit()
            .remove(LetterSwipeBindings.CHINESE).apply()
    }

    private fun configure(bindings: Map<String, String>): Application {
        val app = ApplicationProvider.getApplicationContext<Application>()
        SettingsPreferences.getPrefsPublic(app).edit()
            .putStringSet(LetterSwipeBindings.CHINESE,
                bindings.map { (slot, value) -> "$slot\t$value" }.toSet()).apply()
        KeysConfigHelper.loadConfig(app)
        KeysConfigHelper.setActiveKeyboardSchema("")
        com.kingzcheung.xime.ui.theme.KeyboardThemes.initFromConfig(app)
        AppFonts.initialize(app)
        return app
    }

    private fun show(bindings: Map<String, String>) {
        val app = configure(bindings)
        val prefs = KeyboardInputPreferences.read(app)
        val vm = KeyboardViewModel(app)
        rule.setContent {
            CompositionLocalProvider(LocalKeyboardExplicitWidth provides true,
                LocalKeyboardInputPreferences provides prefs,
                // 正式键盘在 KeyboardView 里注入这一层；直接组合 KeyboardLayout 时得自己给，
                // 否则 onLetterSwipeAction 为 null、字母滑动动作整套不生效。
                LocalKeyboardInputActions provides KeyboardInputActions(
                    englishLetters = false,
                    onLetterSwipeAction = { editingActions += it },
                )) {
                MaterialTheme {
                    Box(Modifier.requiredSize(800.dp, 320.dp)) {
                        KeyboardLayout({ typed += it }, vm,
                            KeyboardCallbacks(onKeyPress = { _, _ -> }, onCandidateSelect = {},
                                onToolbarEditingAction = { editingActions += it }),
                            KeyboardUiState(currentSchemaId = ""), false,
                            Modifier.requiredSize(800.dp, 320.dp))
                    }
                }
            }
        }
        rule.waitForIdle()
    }

    private fun center(tag: String) = rule.onNode(androidx.compose.ui.test.hasTestTag(tag), true)
        .fetchSemanticsNode().boundsInRoot.center

    private fun drag(from: Offset, by: Offset) {
        val to = from + by
        rule.onRoot().performTouchInput {
            down(from)
            for (step in 1..10) moveTo(from + (to - from) * (step / 10f))
            up()
        }
        rule.waitForIdle()
    }

    private fun gKey() = center("qwerty-key:g")

    private fun composingKeyboard(
        bindings: Map<String, String>,
        slide: KeySlide = KeySlide.CORNER,
        location: String = SettingsPreferences.INPUT_TEXT_CANDIDATE_BAR,
    ) {
        val app = configure(bindings)
        KeyboardInputPreferences.read(app).withKeySlide(SlideKeyboard.CHINESE_LETTERS, slide).save(app)
        SettingsPreferences.setInputTextLocation(app, location)
        SettingsPreferences.setPreeditStyle(app, SettingsPreferences.PREEDIT_STYLE_BUBBLE)
        val snapshot = mutableStateOf(CandidateState(inputText = "nihao", preeditText = "ni hao",
            candidates = listOf("你好"), isComposing = true))
        var edit = PinyinEditSession(1, "rime_ice", "nihao", "", "", "nihao", 5, false)
        val callbacks = KeyboardCallbacks(
            onKeyPress = { key, _ -> typed += key }, onCandidateSelect = {}, onCommitText = { typed += it },
            onToolbarEditingAction = { editingActions += it },
            onCursorMove = { editingActions += "horizontal:$it" },
            onCursorMoveVertical = { editingActions += "vertical:$it" },
            glide = GlideCallbacks(onGlideCode = { _, _, _ -> },
                onGlidePreviewHold = { editingActions += "glide"; null }),
            preeditEdit = PreeditEditCallbacks(
                onOpenPreeditEditor = { reply -> reply(edit) },
                onLivePreeditEdit = { _, key, _, _, reply ->
                    moves += key.orEmpty()
                    val step = key?.removePrefix("preedit_cursor:")?.toIntOrNull() ?: 0
                    edit = edit.copy(caret = (edit.caret + step).coerceIn(0, edit.text.length))
                    reply(edit)
                },
            ),
        )
        val vm = spy(KeyboardViewModel(app))
        doReturn(mock<T9InputController>()).whenever(vm).bindT9Controller(callbacks)
        rule.setContent {
            KeyboardView(vm, KeyboardUiState(currentSchemaId = "rime_ice"), callbacks,
                Modifier.requiredSize(400.dp, 300.dp), candidateState = snapshot, inputSessionManagedByHost = true)
        }
        rule.waitForIdle()
        composingCallbacks = callbacks
    }

    private fun swipe(x: Int, y: Int, letter: String = "g") {
        rule.onNodeWithTag("qwerty-key:$letter", true).performTouchInput {
            val by = Offset(x * 100f, y * 100f) * rule.density.density
            down(center)
            for (step in 1..10) moveTo(center + by * (step / 10f))
            up()
        }
        rule.waitForIdle()
    }

    @Test fun tappingPinyinRedirectsOnlyGUntilEditorCloses() {
        composingKeyboard(LetterSwipeBindings.withCursorPreset(mapOf("h.left" to "arrow_left")))
        swipe(-1, 0)
        assertEquals(listOf("arrow_left"), editingActions) // Composing alone is not editing.
        rule.onNodeWithTag("candidate-preedit", true).performClick()
        val code = rule.onNodeWithTag("preedit-editor-code", true)
        fun caret() = code.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange].start
        assertEquals(5, caret())
        val initial = moves.size
        swipe(-1, 0)
        assertEquals(4, caret())
        swipe(0, -1)
        swipe(0, 1)
        assertEquals(4, caret())
        swipe(1, 0)
        swipe(1, 0) // Reaching the end must not leak a move to the host.
        assertEquals(5, caret())
        assertEquals(listOf("preedit_cursor:-1", "preedit_cursor:1", "preedit_cursor:1"), moves.drop(initial))
        assertEquals(listOf("arrow_left"), editingActions)
        assertTrue(typed.isEmpty())
        swipe(-1, 0, letter = "h")
        assertEquals(listOf("arrow_left", "arrow_left"), editingActions)
        rule.onNodeWithTag("preedit-editor-close", true).performClick()
        swipe(1, 0)
        swipe(0, -1)
        swipe(0, 1)
        assertEquals(listOf("arrow_right", "arrow_up", "arrow_down"), editingActions.drop(2))
    }

    @Test fun inlinePinyinUsesTheSameSwipesWithoutShowingTheEditorBar() {
        composingKeyboard(LetterSwipeBindings.withCursorPreset(emptyMap()), location = SettingsPreferences.INPUT_TEXT_INPUT_BOX)
        rule.runOnIdle {
            assertTrue(composingCallbacks.onPreeditCursorMove?.invoke("preedit_cursor:inline:2") == true)
        }
        rule.onNodeWithTag("preedit-editor-code", true).assertDoesNotExist()
        swipe(-1, 0)
        swipe(0, 1)
        swipe(0, -1)
        swipe(1, 0)
        assertEquals(listOf("preedit_cursor:inline:2", "preedit_cursor:-1", "preedit_cursor:1"), moves)
        assertTrue(editingActions.isEmpty())
        assertTrue(typed.isEmpty())
        rule.runOnIdle { composingCallbacks.onDismissPreeditEditor?.invoke() }
        swipe(-1, 0)
        assertEquals(listOf("arrow_left"), editingActions)
    }

    @Test fun editingPinyinReservesGWithoutRequiringTheCursorPreset() = checkPreeditSwipes(KeySlide.CORNER)

    @Test fun glideDoesNotStealPreeditSwipes() {
        checkPreeditSwipes(KeySlide.GLIDE)
        swipe(1, 0, letter = "h")
        assertEquals(listOf("glide"), editingActions)
    }

    @Test fun strokeAssistDoesNotStealPreeditSwipes() = checkPreeditSwipes(KeySlide.STROKE)

    private fun checkPreeditSwipes(slide: KeySlide) {
        composingKeyboard(emptyMap(), slide)
        rule.onNodeWithTag("candidate-preedit", true).performClick()
        rule.waitForIdle()
        val initial = moves.size
        swipe(-1, 0)
        swipe(0, -1)
        swipe(0, 1)
        swipe(1, 0)
        assertEquals(listOf("preedit_cursor:-1", "preedit_cursor:1"), moves.drop(initial))
        assertTrue(typed.isEmpty())
        assertTrue(editingActions.isEmpty())
    }

    @Test fun swipeLeftOnGMovesCursorLeft() {
        show(LetterSwipeBindings.withCursorPreset(emptyMap()))
        drag(gKey(), Offset(-120f * rule.density.density, 0f))
        assertEquals(listOf("arrow_left"), editingActions)
        assertTrue("移光标不该上屏文字", typed.isEmpty())
    }

    @Test fun swipeRightOnGMovesCursorRight() {
        show(LetterSwipeBindings.withCursorPreset(emptyMap()))
        drag(gKey(), Offset(120f * rule.density.density, 0f))
        assertEquals(listOf("arrow_right"), editingActions)
        assertTrue(typed.isEmpty())
    }

    @Test fun swipeUpOnGMovesCursorUp() {
        show(LetterSwipeBindings.withCursorPreset(emptyMap()))
        drag(gKey(), Offset(0f, -120f * rule.density.density))
        assertEquals(listOf("arrow_up"), editingActions)
        assertTrue(typed.isEmpty())
    }

    @Test fun swipeDownOnGMovesCursorDown() {
        show(LetterSwipeBindings.withCursorPreset(emptyMap()))
        drag(gKey(), Offset(0f, 120f * rule.density.density))
        assertEquals(listOf("arrow_down"), editingActions)
        assertTrue(typed.isEmpty())
    }

    @Test fun tappingGStillTypesTheLetter() {
        show(LetterSwipeBindings.withCursorPreset(emptyMap()))
        val g = gKey()
        rule.onRoot().performTouchInput { down(g); up() }
        rule.waitForIdle()
        assertEquals(listOf("g"), typed)
        assertTrue(editingActions.isEmpty())
    }
}
