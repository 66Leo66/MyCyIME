package com.kingzcheung.xime.ui.render

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.kingzcheung.xime.ui.keyboard.AppFonts
import com.kingzcheung.xime.ui.keyboard.CandidateBar
import com.kingzcheung.xime.ui.keyboard.CandidateBarCallbacks
import com.kingzcheung.xime.ui.keyboard.CandidateBarState
import com.kingzcheung.xime.ui.keyboard.CandidateBarVisuals
import com.kingzcheung.xime.ui.keyboard.candidateEdgeFade
import com.kingzcheung.xime.ui.theme.KeyboardThemes
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * 候选栏右缘淡出要跟主题走（用户 12-02：一直是白色半透明，丑）。
 *
 * 根因是原来用 BlendMode.DstOut 直接擦 alpha、没建离屏图层，一直擦到窗口，
 * 露出 Activity 白底。现在纯色主题直接盖候选栏自己的底色。
 * 这条测试在深色主题下确认淡出区是深色、不是白的。
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "zh-rCN-w440dp-h760dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CandidateEdgeFadeColorTest {
    @get:Rule val rule = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    // 长候选，撑到栏边溢出
    private val words = listOf("测试测试测试测试测试", "插电式混合动力汽车", "不都是这样的吧")
    private var dark by mutableStateOf(true)

    private fun show() {
        val app = rule.activity.application
        KeyboardThemes.initFromConfig(app)
        AppFonts.initialize(app)
        rule.setContent {
            // 用和候选栏相同的底色做外框，模拟真实键盘背景（不是白）
            val bg = if (dark) Color(0xFF1B1B1F) else Color(0xFFF2F2F2)
            val fg = if (dark) Color(0xFFE8EAED) else Color(0xFF202124)
            Box(Modifier.background(bg).testTag("sample").width(360.dp).height(44.dp)) {
                CandidateBar(
                    state = CandidateBarState.ChineseCandidates(words, inputText = "ceshi", hasMore = true),
                    visuals = CandidateBarVisuals(
                        backgroundColor = bg,
                        textColor = fg,
                        dividerColor = fg.copy(alpha = 0.3f),
                        accentColor = Color(0xFF8AB4F8),
                        isDarkTheme = dark,
                    ),
                    callbacks = CandidateBarCallbacks(onCandidateSelect = {}, onAssociationSelect = {},
                        onShowMoreCandidates = {}),
                    showPreeditPreview = false,
                    modifier = Modifier.width(360.dp).height(44.dp),
                )
            }
        }
        rule.waitForIdle()
    }

    private fun capture(name: String): Bitmap {
        rule.waitForIdle()
        val root = rule.activity.window.decorView
        val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        rule.runOnIdle { root.draw(android.graphics.Canvas(bitmap)) }
        System.getenv("CYIME_RENDER_OUT")?.let { out ->
            File(out).mkdirs()
            val b = rule.onNodeWithTag("sample").fetchSemanticsNode().boundsInWindow
            File(out, "edge-fade-$name.png").outputStream().use {
                Bitmap.createBitmap(bitmap, b.left.toInt(), b.top.toInt(), b.width.toInt(), b.height.toInt())
                    .compress(Bitmap.CompressFormat.PNG, 100, it)
            }
        }
        return bitmap
    }

    /** 取样点：候选行最右侧那一窄条（淡出区）。返回平均亮度 0-255。 */
    private fun rightEdgeLuminance(bitmap: Bitmap, rightInsetDp: Float = 4f): Double {
        val b = rule.onNodeWithTag("sample").fetchSemanticsNode().boundsInWindow
        val density = rule.density.density
        val x = (b.right - rightInsetDp * density).toInt().coerceIn(0, bitmap.width - 1)
        var sum = 0.0
        var count = 0
        // 避开上下边缘，取候选文字那一行高度
        val fromY = (b.top + b.height * 0.35f).toInt()
        val toY = (b.top + b.height * 0.65f).toInt()
        for (y in fromY until toY) {
            if (y !in 0 until bitmap.height) continue
            val pixel = bitmap.getPixel(x, y)
            val r = (pixel shr 16) and 0xFF
            val g = (pixel shr 8) and 0xFF
            val bb = pixel and 0xFF
            sum += 0.299 * r + 0.587 * g + 0.114 * bb
            count++
        }
        return if (count == 0) 0.0 else sum / count
    }

    @Test fun darkThemeEdgeIsDarkNotWhite() {
        dark = true
        show()
        val lum = rightEdgeLuminance(capture("dark"))
        // 深色主题下右缘必须落在深色范围；以前那块白（lum ≈ 255）会在这里失败
        assertTrue("深色主题右缘应偏暗，实际亮度 $lum", lum < 110)
    }

    @Test fun lightThemeEdgeIsLight() {
        dark = false
        show()
        val lum = rightEdgeLuminance(capture("light"))
        // 浅色主题下右缘应是浅色，但不能纯白（那是 bug 的样子）
        assertTrue("浅色主题右缘应偏亮，实际亮度 $lum", lum > 150)
    }

    /**
     * 玻璃主题走的是离屏图层 + DstOut 那条路（[CandidateEdgeFade] 的 color == null 分支）。
     * 直接测那个 Modifier：在深色底上画一条白字，右缘应淡出成深色而不是留白。
     */
    @Test fun offscreenFadeRevealsTheParentBackgroundInsteadOfWhite() {
        val darkBg = Color(0xFF1B1B1F)
        rule.setContent {
            Box(Modifier.background(darkBg).testTag("glass-host").width(300.dp).height(40.dp)) {
                Box(Modifier.fillMaxWidth().fillMaxHeight()
                    .candidateEdgeFade(color = null, enabled = true, width = 60.dp, strength = 1f)
                    .background(Color.White)) {
                    androidx.compose.material3.Text("WWWWWWWWWWWW", color = Color.Black)
                }
            }
        }
        rule.waitForIdle()
        val root = rule.activity.window.decorView
        val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        rule.runOnIdle { root.draw(android.graphics.Canvas(bitmap)) }
        val b = rule.onNodeWithTag("glass-host").fetchSemanticsNode().boundsInWindow
        // 最右 3dp：白色内容应被擦掉，露出父节点的深色底
        val x = (b.right - 3f * rule.density.density).toInt().coerceIn(0, bitmap.width - 1)
        val y = (b.center.y).toInt()
        val pixel = bitmap.getPixel(x, y)
        val r = (pixel shr 16) and 0xFF
        val g = (pixel shr 8) and 0xFF
        val bb = pixel and 0xFF
        val lum = 0.299 * r + 0.587 * g + 0.114 * bb
        assertTrue("离屏淡出后右缘应是父底色（深色），实际亮度 $lum", lum < 110)
    }
}
