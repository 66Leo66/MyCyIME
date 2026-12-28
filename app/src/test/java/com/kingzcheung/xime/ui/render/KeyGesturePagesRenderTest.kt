package com.kingzcheung.xime.ui.render

import android.app.Application
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kingzcheung.xime.settings.KeysConfigHelper
import com.kingzcheung.xime.settings.SettingsPreferences
import com.kingzcheung.xime.ui.keyboard.*
import com.kingzcheung.xime.ui.settings.*
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * 「键上滑动」「角标与长按」两页的卡（他 12-18）：每张卡画真键（26 键 w：上方 2 在右上、下方 @ 在左下），四行字和
 * [planKeyGestures] 算的一样。设 CYIME_RENDER_OUT 时把两页存成图，供交付前看图核对。
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w400dp-h2200dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class KeyGesturePagesRenderTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun shot(name: String) {
        val out = System.getenv("CYIME_RENDER_OUT") ?: return
        val root = rule.activity.window.decorView
        val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        rule.runOnIdle { root.draw(android.graphics.Canvas(bitmap)) }
        File(out).mkdirs()
        File(out, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    private fun texts(tag: String): List<String> = rule.onAllNodes(hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true)
        .fetchSemanticsNodes().mapNotNull { node ->
            node.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.Text)?.joinToString("") { it.text }
        }

    /** 12-18 新结构：卡上三行、试一下的列表都由 planKeyGestures 算，和键盘同一个函数（他：不手写结果）。 */
    @Test fun gesturePageDrawsTheRealKeyAndThePlannedLines() {
        KeysConfigHelper.loadConfig(rule.activity)
        AppFonts.initialize(rule.activity)
        val prefs = KeyboardInputPreferences()
        prefs.save(rule.activity)
        rule.setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.verticalScroll(rememberScrollState())) { KeyGestureSettingsSections() }
                }
            }
        }
        rule.waitForIdle()
        val sample = keyGestureSample(SlideKeyboard.CHINESE_LETTERS)
        assertEquals("w", sample.label)
        val plan = prefs.planKeyGestures(SlideKeyboard.CHINESE_LETTERS, sample)
        // 「滑动输入」卡：键面 w、上方、下方，然后三行「↑上滑」「↓下滑」「长按」（没有的写「无」）。
        val card = texts("corner-mode-plan-chinese_letters:SWIPE")
        assertEquals(listOf("w", sample.upper, sample.lower, "↑上滑", plan.up.label(), "↓下滑", plan.down.label(),
            "长按", plan.longPress.label()), card.take(9))
        assertEquals("无", plan.longPress.label())
        // 「仅长按」卡：上下滑都写「无」，长按弹出两格。
        val longOnly = prefs.withCornerMode(SlideKeyboard.CHINESE_LETTERS, CornerMode.LONG_ONLY)
            .planKeyGestures(SlideKeyboard.CHINESE_LETTERS, sample)
        assertEquals("无", longOnly.up.label())
        assertEquals("无", longOnly.down.label())
        assertEquals(longOnly.longPress.label(), texts("corner-mode-plan-chinese_letters:LONG_ONLY").last())
        // 试一下的列表和卡同一套。
        val tryList = texts("try-key-list")
        assertEquals(listOf("点按", plan.tap.label(), "↑上滑", plan.up.label(), "↓下滑", plan.down.label()), tryList.take(6))
        shot("key-gesture-page")
        // 换到九键：键上手势换成九键那几项。
        rule.onNodeWithTag("gesture-keyboard:T9").performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
        rule.onNodeWithTag("key-gesture-t9:KEY_LETTERS").assertExists()
        rule.onNodeWithText("拂动选字母").assertExists()
        shot("key-gesture-page-t9")
    }

    /** 12-18：正在用内置 17 键时，合并键那一页拿 17 键自己的键举例，不列它做不到的「左右滑选字母」。 */
    @Test fun seventeenKeyPageShowsItsOwnKeyAndHidesLetterSlide() {
        KeysConfigHelper.loadConfig(rule.activity)
        AppFonts.initialize(rule.activity)
        KeyboardInputPreferences().save(rule.activity)
        SettingsPreferences.setCurrentSchema(rule.activity, "pinyin_17jian")
        rule.setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.verticalScroll(rememberScrollState())) { KeyGestureSettingsSections() }
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("gesture-keyboard:MERGED").performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
        assertEquals(listOf("we", "2", "@"), texts("corner-mode-plan-merged:SWIPE").take(3))
        rule.onNodeWithTag("key-gesture-merged:CORNER").assertExists()
        rule.onNodeWithTag("key-gesture-merged:KEY_LETTERS").assertDoesNotExist()
        shot("key-gesture-page-17")
    }
}
