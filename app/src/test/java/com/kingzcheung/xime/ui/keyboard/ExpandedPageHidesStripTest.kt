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
import androidx.compose.ui.test.onAllNodesWithTag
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
 * 展开候选列表时候选栏不再重复放候选（用户 12-02）：全部候选都在展开页纵向列表里，
 * 上下滑就够了，不用再分心左右滑那条栏。栏里只留右边那一格「收回」。
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "zh-rCN-w440dp-h760dp-mdpi")
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
class ExpandedPageHidesStripTest {
    @get:Rule val rule = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private var expanded by mutableStateOf(false)
    private var collapses = 0

    private fun show() {
        val app = rule.activity.application
        AppFonts.initialize(app)
        com.kingzcheung.xime.ui.theme.KeyboardThemes.initFromConfig(app)
        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalKeyboardExplicitWidth provides true) {
                    Column(Modifier.background(Color.White)) {
                        CandidateBar(
                            state = CandidateBarState.ChineseCandidates(
                                listOf("一", "二", "三", "四"), inputText = "yi", hasMore = true),
                            visuals = CandidateBarVisuals(
                                backgroundColor = Color.White,
                                textColor = Color.Black,
                                dividerColor = Color.Gray,
                                accentColor = Color.Blue,
                            ),
                            callbacks = CandidateBarCallbacks(
                                onCandidateSelect = {},
                                onAssociationSelect = {},
                                onShowMoreCandidates = { expanded = true },
                                onBack = { collapses++ },
                            ),
                            candidatePageExpanded = expanded,
                            showPreeditPreview = false,
                            modifier = Modifier.width(420.dp).height(44.dp),
                        )
                    }
                }
            }
        }
        rule.waitForIdle()
    }

    @Test fun collapsedBarShowsCandidates() {
        expanded = false
        show()
        // 收起时第一个候选在栏里
        rule.onNodeWithTag("bar-candidate:0", true).assertExists()
        // 右侧是展开键
        rule.onNodeWithTag("candidate-expansion", true).assertExists()
    }

    @Test fun expandedBarShowsNoCandidatesButKeepsCollapseButton() {
        expanded = true
        show()
        // 展开时栏里一个候选都不放
        assertEquals(0, rule.onAllNodesWithTag("bar-candidate:0", true).fetchSemanticsNodes().size)
        assertEquals(0, rule.onAllNodesWithTag("bar-candidate:1", true).fetchSemanticsNodes().size)
        // 但「收回」那一格还在
        rule.onNodeWithTag("candidate-expansion", true).assertExists()
    }

    @Test fun expandedBarCollapseButtonCollapses() {
        expanded = true
        show()
        rule.onNodeWithTag("candidate-expansion", true).performClick()
        rule.waitForIdle()
        assertEquals(1, collapses)
    }
}
