package com.kingzcheung.xime.ui.keyboard

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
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
    private lateinit var prefs: com.kingzcheung.xime.ui.keyboard.KeyboardInputPreferences

    @Before fun clearBindings() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        // 干净起点：中文键盘的四向绑定清空
        SettingsPreferences.getPrefsPublic(app).edit()
            .remove(LetterSwipeBindings.CHINESE).apply()
    }

    private fun show(bindings: Map<String, String>) {
        val app = ApplicationProvider.getApplicationContext<Application>()
        SettingsPreferences.getPrefsPublic(app).edit()
            .putStringSet(LetterSwipeBindings.CHINESE,
                bindings.map { (slot, value) -> "$slot\t$value" }.toSet()).apply()
        KeysConfigHelper.loadConfig(app)
        KeysConfigHelper.setActiveKeyboardSchema("")
        com.kingzcheung.xime.ui.theme.KeyboardThemes.initFromConfig(app)
        AppFonts.initialize(app)
        prefs = com.kingzcheung.xime.ui.keyboard.KeyboardInputPreferences.read(app)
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
