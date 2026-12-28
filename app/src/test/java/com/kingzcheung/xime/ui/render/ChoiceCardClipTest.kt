package com.kingzcheung.xime.ui.render

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kingzcheung.xime.ui.keyboard.CornerInputChoice
import com.kingzcheung.xime.ui.settings.KeyGestureSettingsSections
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import com.kingzcheung.xime.ui.keyboard.withCornerModeAll
import com.kingzcheung.xime.ui.settings.IllustratedChoiceCard
import com.kingzcheung.xime.ui.settings.choiceCardRowHeight
import com.kingzcheung.xime.ui.theme.XimeTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 带示意图的选项卡片不能切字（11-02：「按键角标的符号和数字」三张卡固定 176dp 高，第三行「长按 → …」被切掉一半）。
 * 12-18 起是「角标输入方式」2×2 四张卡：窄手机（360dp）普通字号和调大字号都要把每行看全。
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w411dp-h891dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ChoiceCardClipTest {
    @get:Rule val rule = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private fun assertCornerCardsShowEveryLine(fontScale: Float) {
        // 开着字母气泡，长按那一行最长（「弹出 w W … 2 @」）。
        com.kingzcheung.xime.ui.keyboard.KeyboardInputPreferences(reverseSymbolSwipe = true)
            .withCornerModeAll(com.kingzcheung.xime.ui.keyboard.CornerMode.SWIPE_BUBBLE).save(rule.activity)
        rule.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
                XimeTheme(darkTheme = true, themeId = "soft_blue") {
                    androidx.compose.foundation.layout.Column(Modifier.width(360.dp)
                        .verticalScroll(androidx.compose.foundation.rememberScrollState())) { KeyGestureSettingsSections() }
                }
            }
        }
        rule.waitForIdle()
        // 2×2 四张卡里每一行字（上滑、下滑、长按和结果）都不能被切。
        for (mode in com.kingzcheung.xime.ui.keyboard.CornerMode.entries) {
            rule.onNodeWithTag("corner-mode-chinese_letters:${mode.name}").performScrollTo()
            rule.waitForIdle()
            val nodes = rule.onAllNodes(hasAnyAncestor(hasTestTag("corner-mode-plan-chinese_letters:${mode.name}")), useUnmergedTree = true)
                .fetchSemanticsNodes().filter { it.config.contains(androidx.compose.ui.semantics.SemanticsProperties.Text) }
            assertTrue("${mode.label} 卡没有字", nodes.size >= 6)
            nodes.forEach { node ->
                val full = node.size
                val visible = node.boundsInRoot
                assertTrue("字号 ×$fontScale ${mode.label}：${node.config[androidx.compose.ui.semantics.SemanticsProperties.Text]} 只露出 " +
                    "${visible.width}×${visible.height} / ${full.width}×${full.height}",
                    visible.height >= full.height - 1f && visible.width >= full.width - 1f)
            }
        }
    }

    @Test fun normalFontShowsEveryLine() = assertCornerCardsShowEveryLine(1f)

    @Test fun largeFontShowsEveryLine() = assertCornerCardsShowEveryLine(1.3f)
}
