package com.kingzcheung.xime.ui.keyboard

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kingzcheung.xime.keyboard.KeyboardPage
import com.kingzcheung.xime.keyboard.OverlayRoute
import com.kingzcheung.xime.settings.KeysConfigHelper
import com.kingzcheung.xime.viewmodel.KeyboardUiState
import com.kingzcheung.xime.viewmodel.KeyboardViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * 回车键上滑打开剪贴板：回车在底排最右，上滑比去工具栏点快一步。
 * 点按回车的作用不变（还是回车），只有往上滑过门槛才打开剪贴板。
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w800dp-h1280dp-xhdpi")
class EnterSwipeClipboardTest {
    @get:Rule val rule = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private val keys = mutableListOf<String>()
    private lateinit var vm: KeyboardViewModel

    private fun show(schema: String = "") {
        val app = ApplicationProvider.getApplicationContext<Application>()
        KeysConfigHelper.loadConfig(app)
        KeysConfigHelper.setActiveKeyboardSchema(schema)
        com.kingzcheung.xime.ui.theme.KeyboardThemes.initFromConfig(app)
        AppFonts.initialize(app)
        vm = KeyboardViewModel(app)
        val onKeyPress: (String) -> Unit = { keys += it }
        rule.setContent {
            CompositionLocalProvider(LocalKeyboardExplicitWidth provides true) {
                MaterialTheme {
                    Box(Modifier.requiredSize(800.dp, 320.dp)) {
                        KeyboardLayout(onKeyPress, vm,
                            KeyboardCallbacks(onKeyPress = { _, _ -> }, onCandidateSelect = {}),
                            KeyboardUiState(currentSchemaId = schema), false,
                            Modifier.requiredSize(800.dp, 320.dp))
                    }
                }
            }
        }
        rule.waitForIdle()
    }

    private fun enterCenter() = rule.onNodeWithTag("qwerty-enter-key", true).fetchSemanticsNode().boundsInRoot.center

    private fun currentRoute() = (vm.page.value as? KeyboardPage.Overlay)?.route

    private fun swipeEnterUp() {
        val enter = enterCenter()
        val to = Offset(enter.x, enter.y - 110f * rule.density.density)
        rule.onRoot().performTouchInput {
            down(enter)
            for (step in 1..10) moveTo(enter + (to - enter) * (step / 10f))
            up()
        }
        rule.waitForIdle()
    }

    @Test fun swipingUpOnEnterOpensTheClipboard() {
        show()
        swipeEnterUp()
        assertTrue("上滑回车应打开剪贴板，实际是 ${currentRoute()}",
            currentRoute() is OverlayRoute.Clipboard)
        // 上滑不该顺带发一次回车。
        assertEquals(emptyList<String>(), keys)
    }

    @Test fun tappingEnterStillJustSendsEnter() {
        show()
        val enter = enterCenter()
        rule.onRoot().performTouchInput { down(enter); up() }
        rule.waitForIdle()
        // 点按照旧送回车，剪贴板不打开。
        assertEquals(listOf("enter"), keys)
        assertEquals(null, currentRoute())
    }
}
