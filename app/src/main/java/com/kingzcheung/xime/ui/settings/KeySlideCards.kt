package com.kingzcheung.xime.ui.settings

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kingzcheung.xime.ui.i18n.Text
import com.kingzcheung.xime.ui.keyboard.KeyboardInputPreferences
import com.kingzcheung.xime.ui.keyboard.KeySlide
import com.kingzcheung.xime.ui.keyboard.SlideKeyboard
import com.kingzcheung.xime.ui.keyboard.planKeyGestures
import com.kingzcheung.xime.ui.keyboard.toggleKeySlide

/** 「按键与手势」的键盘小图、名字、别的页上一次管所有键盘的开关（新页面见 [KeyGestureSettingsSections]）。 */
/** 行上的名字（短，不带括号）。 */
internal fun SlideKeyboard.rowTitle(): String = when (this) {
    SlideKeyboard.CHINESE_LETTERS -> "中文 26 键"
    SlideKeyboard.MERGED -> "14 键、17/18 键"
    SlideKeyboard.T9 -> "中文九键"
    SlideKeyboard.OTHER_LETTERS -> "英文及其他语言"
}

/**
 * 别的页上「打拼音时划笔画」「左右滑移动光标」这类一次管所有键盘的开关（12-18 一件事一个名字）：
 * 开关开着 = 能开它的键盘都开着；拨开 = 都加上（冲突的跟着关，[toggleKeySlide]），拨关 = 都拿掉。
 * 说明只写现在哪几个键盘开着，分键盘去「按键与手势 › 键上手势」选。
 */
internal fun KeyboardInputPreferences.keySlideKeyboards(slide: KeySlide): List<SlideKeyboard> =
    SlideKeyboard.entries.filter { slide in it.features && slide in keySlides[it] }

internal fun KeyboardInputPreferences.keySlideOnAll(slide: KeySlide): Boolean =
    SlideKeyboard.entries.filter { slide in it.features }.all { slide in keySlides[it] }

internal fun KeyboardInputPreferences.withKeySlideOnAll(slide: KeySlide, on: Boolean): KeyboardInputPreferences =
    SlideKeyboard.entries.filter { slide in it.features }.fold(this) { acc, kb -> acc.toggleKeySlide(kb, slide, on) }

/** 「已开：中文 26 键、中文九键。开关管所有键盘，分键盘在「按键与手势 › 键上手势」选」；跳转名见 [KEY_SLIDE_JUMP]。 */
internal fun KeyboardInputPreferences.keySlideAllSubtitle(slide: KeySlide): String =
    "已开：" + keySlideKeyboards(slide).joinToString("、") { it.rowTitle() }.ifEmpty { "无" } +
        "。开关管所有键盘，分键盘在「$KEY_SLIDE_JUMP」选"

internal const val KEY_SLIDE_JUMP = "按键与手势 › 键上手势"

/** 键盘小图：九键画 3×3，其余画两排字母键。 */
@Composable
internal fun KeyboardThumb(keyboard: SlideKeyboard) {
    val board = MaterialTheme.colorScheme.surfaceVariant
    val key = MaterialTheme.colorScheme.surface
    val (cols, rows) = when (keyboard) {
        SlideKeyboard.T9 -> 3 to 3
        SlideKeyboard.MERGED -> 5 to 2
        else -> 6 to 2
    }
    Canvas(Modifier.size(width = 44.dp, height = 30.dp).clip(RoundedCornerShape(5.dp)).background(board)) {
        val pad = 3.dp.toPx(); val gap = 2.dp.toPx()
        val w = (size.width - pad * 2 - gap * (cols - 1)) / cols
        val h = (size.height - pad * 2 - gap * (rows - 1)) / rows
        for (r in 0 until rows) for (c in 0 until cols) drawRoundRect(key,
            topLeft = Offset(pad + c * (w + gap), pad + r * (h + gap)), size = androidx.compose.ui.geometry.Size(w, h),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(1.5.dp.toPx()))
    }
}
