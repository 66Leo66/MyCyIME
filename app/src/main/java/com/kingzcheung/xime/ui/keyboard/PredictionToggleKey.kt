package com.kingzcheung.xime.ui.keyboard

import android.content.SharedPreferences
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.twotone.AutoAwesome
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.kingzcheung.xime.service.EnglishPrediction
import com.kingzcheung.xime.settings.SettingsPreferences

/**
 * 英文键盘空格左侧放的那个英文联想开关键（见 [EnglishLeftPunctuation.PREDICTION]）。
 *
 * 开着时键底色取强调色、图标提亮（复用 [IconKeyButton] 的 isHighlighted 表现：右上角小圆点 + 底色加深），
 * 关着时按普通功能键画。点一下切换「英文联想」，状态存在偏好里，下次打开键盘照旧。
 *
 * 关掉之后英文状态不出任何候选、候选栏换成工具栏，见 [com.kingzcheung.xime.service.EnglishPrediction]。
 */
@Composable
internal fun PredictionToggleKey(
    enabled: Boolean,
    onToggle: () -> Unit,
    backgroundColor: Color,
    textColor: Color,
    specialBackgroundColor: Color,
    specialTextColor: Color,
    modifier: Modifier = Modifier,
    shadowEnabled: Boolean = true,
    shadowElevation: Dp = 1.dp,
    shadowShapeRadius: Dp = 8.dp,
    /** 按下/抬起的按键反馈，和空格两侧标点键一样走按键音和振动。 */
    onPress: (() -> Unit)? = null,
    onRelease: (() -> Unit)? = null,
) {
    // 开着用普通键底色（和空格两侧标点一致），关着用功能键底色，一眼看出状态。
    val fill = if (enabled) backgroundColor else specialBackgroundColor
    val tint = if (enabled) textColor else specialTextColor
    val currentToggle by rememberUpdatedState(onToggle)
    IconKeyButton(
        icon = rememberVectorPainter(Icons.TwoTone.AutoAwesome),
        onClick = { currentToggle() },
        backgroundColor = fill,
        iconColor = tint,
        modifier = modifier.testTag("qwerty-prediction-key"),
        isHighlighted = enabled,
        onPress = onPress,
        onRelease = onRelease,
        shadowEnabled = shadowEnabled,
        shadowElevation = shadowElevation,
        shadowShapeRadius = shadowShapeRadius,
        contentDescription = if (enabled) "英文联想已开" else "英文联想已关",
    )
}

/**
 * 英文联想现在开没开；设置页或键盘上的开关键改了立即反映（照 [rememberQuickToggleStates] 的监听范式）。
 *
 * 读的是 [EnglishPrediction.isEnabled]。
 */
@Composable
internal fun rememberEnglishPredictionOn(): Boolean {
    val context = LocalContext.current
    fun read() = EnglishPrediction.isEnabled(context)
    var on by remember(context) { mutableStateOf(read()) }
    DisposableEffect(context) {
        val prefs = SettingsPreferences.getPrefsPublic(context)
        val keyName = SettingsPreferences.KEY_ENGLISH_PREDICTION_ENABLED
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == keyName) on = read()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return on
}
