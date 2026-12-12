package com.kingzcheung.xime.ui.keyboard

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * 候选栏右边的键（用户 12-02）：联想态是「×」，点一下关掉联想；关掉后回到空闲，
 * 同一格变成收起键盘，再点才收起。打字时候选栏右侧照旧是「展开候选」。
 *
 * 这里直接驱动 state 模拟「点 × 之后联想被清空」，两段式在真实键盘里由 onClearAssociation
 * 清空 associationCandidates 后自然发生。
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "zh-rCN-w440dp-h760dp-mdpi")
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
class AssociationRightKeyTest {
    @get:Rule val rule = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private var hides = 0
    private var moreClicks = 0
    private var cancels = 0
    private var state by mutableStateOf<CandidateBarState>(
        CandidateBarState.ChineseCandidates(listOf("一", "二", "三"), inputText = "yi", hasMore = true))

    private fun show(initial: CandidateBarState) {
        state = initial
        hides = 0
        moreClicks = 0
        cancels = 0
        val app = rule.activity.application
        AppFonts.initialize(app)
        com.kingzcheung.xime.ui.theme.KeyboardThemes.initFromConfig(app)
        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalKeyboardExplicitWidth provides true) {
                    Column(Modifier.background(Color.White)) {
                        CandidateBar(
                            state = state,
                            visuals = CandidateBarVisuals(
                                backgroundColor = Color.White,
                                textColor = Color.Black,
                                dividerColor = Color.Gray,
                                accentColor = Color.Blue,
                            ),
                            callbacks = CandidateBarCallbacks(
                                onCandidateSelect = {},
                                onAssociationSelect = {},
                                onHideKeyboard = { hides++ },
                                onShowMoreCandidates = { moreClicks++ },
                                // 真实键盘里这一格关联想；测试里点完把联想清掉，模拟「回到空闲」。
                                onCancelInput = { cancels++; state = CandidateBarState.Idle },
                            ),
                            showPreeditPreview = false,
                            modifier = Modifier.width(420.dp).height(44.dp),
                        )
                    }
                }
            }
        }
        rule.waitForIdle()
    }

    @Test fun associationRowShowsACloseCross() {
        show(CandidateBarState.AssociationOnly(listOf("一下", "一遍", "结果")))
        rule.onNodeWithTag("candidate-association-close", true).assertExists()
    }

    @Test fun firstTapClosesTheAssociationWithoutHidingTheKeyboard() {
        show(CandidateBarState.AssociationOnly(listOf("一下", "一遍")))
        rule.onNodeWithTag("candidate-association-close", true).performClick()
        rule.waitForIdle()
        assertEquals("第一下只关联想", 1, cancels)
        assertEquals("第一下不该收起键盘", 0, hides)
    }

    @Test fun secondTapOnTheSameSlotHidesTheKeyboard() {
        show(CandidateBarState.AssociationOnly(listOf("一下", "一遍")))
        // 第一下：关联想 → 状态回到 Idle
        rule.onNodeWithTag("candidate-association-close", true).performClick()
        rule.waitForIdle()
        // 第二下：同一格现在是收起键盘
        rule.onNodeWithTag("toolbar-hide", true).performClick()
        rule.waitForIdle()
        assertEquals(1, hides)
    }

    @Test fun associationRowHasNoExpandButton() {
        show(CandidateBarState.AssociationOnly(listOf("一下", "一遍"), hasMore = true))
        // 联想态右边不是 ▾ 展开候选
        rule.onNodeWithTag("candidate-expansion", true).assertDoesNotExist()
        rule.onNodeWithTag("candidate-association-close", true).assertExists()
    }

    @Test fun typingRowStillShowsTheExpandButton() {
        show(CandidateBarState.ChineseCandidates(listOf("一", "二", "三"), inputText = "yi", hasMore = true))
        val node = rule.onNodeWithTag("candidate-expansion", true).fetchSemanticsNode()
        println("DBG bounds=" + node.boundsInRoot + " state=" + state)
        rule.onNodeWithTag("candidate-expansion", true).performClick()
        rule.waitForIdle()
        println("DBG moreClicks=$moreClicks hides=$hides cancels=$cancels state=" + state)
        assertEquals(1, moreClicks)
        assertEquals(0, hides)
        assertEquals(0, cancels)
    }
}
