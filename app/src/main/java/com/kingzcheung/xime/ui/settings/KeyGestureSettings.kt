package com.kingzcheung.xime.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kingzcheung.xime.ui.i18n.Text
import com.kingzcheung.xime.ui.keyboard.CornerMode
import com.kingzcheung.xime.ui.keyboard.KeyGesturePlan
import com.kingzcheung.xime.ui.keyboard.KeyGestureSample
import com.kingzcheung.xime.ui.keyboard.KeyOutcome
import com.kingzcheung.xime.ui.keyboard.KeySlide
import com.kingzcheung.xime.ui.keyboard.KeyboardInputPreferences
import com.kingzcheung.xime.ui.keyboard.SlideKeyboard
import com.kingzcheung.xime.ui.keyboard.effectiveCornerMode
import com.kingzcheung.xime.ui.keyboard.label
import com.kingzcheung.xime.ui.keyboard.limitedTo
import com.kingzcheung.xime.ui.keyboard.planKeyGestures
import com.kingzcheung.xime.ui.keyboard.normalizeSymbolLongPressSeconds
import com.kingzcheung.xime.ui.keyboard.rememberKeyboardInputPreferences
import com.kingzcheung.xime.ui.keyboard.toggleKeySlide
import com.kingzcheung.xime.ui.keyboard.withCornerMode

/**
 * 「按键与手势」上半页（12-18 他批的结构）：顶上选一个键盘；「键上手势」「角标输入方式」只管选中的这个键盘；
 * 「所有键盘共用」放角标滑动方向、长按时长、滑动距离、自定义按键入口；最下面「试一下」是能真按的示例键。
 * 卡上、试一下、键盘都由 [planKeyGestures] 算，不手写结果。没有组合表。
 */
@Composable
internal fun KeyGestureSettingsSections(
    trailing: @Composable () -> Unit = {},
    /** 一打开选中哪个键盘（演示图、测试用；设置页默认中文 26 键）。 */
    initialKeyboard: SlideKeyboard = SlideKeyboard.CHINESE_LETTERS,
) {
    val context = LocalContext.current
    val saved = rememberKeyboardInputPreferences()
    var settings by remember { mutableStateOf(saved) }
    LaunchedEffect(saved) { settings = saved }
    var keyboardName by rememberSaveable { mutableStateOf(initialKeyboard.name) }
    val keyboard = SlideKeyboard.valueOf(keyboardName)
    val layout = rememberSlideLayout(keyboard)
    val sample = rememberKeyGestureSample(keyboard, layout.schemaId)
    // 画的是举例那个布局上真的会发生的；改设置仍改存着的那份。
    val shown = settings.limitedTo(keyboard, layout.features)
    var note by remember(keyboard) { mutableStateOf<String?>(null) }
    fun change(next: KeyboardInputPreferences) { settings = next; next.save(context) }

    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        SettingsSection(title = "选键盘") {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth().testTag("gesture-keyboard-picker"), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SlideKeyboard.entries.forEach { kb ->
                        KeyboardPickCard(kb, kb == keyboard, Modifier.weight(1f)) { keyboardName = kb.name }
                    }
                }
                Text("下面「键上手势」和「角标输入方式」只改这个键盘", fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        SettingsSection(title = "键上手势") {
            val on = settings.keySlides[keyboard]
            layout.offered.forEachIndexed { index, slide ->
                if (index > 0) HorizontalDivider()
                val title = slide.labelOn(keyboard)
                GestureSwitchRow(title, slide.gestureSubtitle(keyboard), slide in on,
                    "key-gesture-${keyboard.name.lowercase()}:${slide.name}") { turnOn ->
                    val closed = if (turnOn) keyboard.conflicts(on, slide).filter { it in layout.offered } else emptyList()
                    note = if (closed.isEmpty()) null
                        else "已关掉" + closed.joinToString("、") { "「${it.labelOn(keyboard)}」" } + "：和「$title」不能同时开"
                    change(settings.toggleKeySlide(keyboard, slide, turnOn))
                }
            }
            note?.let {
                Text(it, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).testTag("key-gesture-conflict-note"),
                    fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
            }
        }

        SettingsSection(title = "角标输入方式") {
            CornerModeCards(shown, keyboard, sample) { change(settings.withCornerMode(keyboard, it)) }
        }

        SettingsSection(title = "所有键盘共用") {
            SharedGestureSettings(settings, onChange = { settings = it }, onCommit = { settings.save(context) }, keySample = sample)
            HorizontalDivider()
            trailing()
        }

        SettingsSection(title = "试一下") {
            TryKey(shown, keyboard, sample)
        }
    }
}

/** 「键上手势」每项下面那行：写清在这个键盘上做什么。 */
private fun KeySlide.gestureSubtitle(keyboard: SlideKeyboard): String = when (this) {
    KeySlide.CORNER -> "关掉后键上不画角标，滑动、长按都不出角标"
    KeySlide.KEY_LETTERS -> if (keyboard == SlideKeyboard.T9) "上下左右滑出这个键的字母，数字改为长按"
        else "左右滑出双字母键的左边、右边字母"
    KeySlide.GLIDE -> "手指连着划过几个字母打出整个词"
    KeySlide.STROKE -> "打拼音时在键上划横竖撇点折筛字"
    KeySlide.HANDWRITING -> "没在打拼音时直接在键盘上写字"
    KeySlide.CURSOR -> "在键盘上左右横扫移动光标"
    KeySlide.OFF -> ""
}

@Composable
private fun GestureSwitchRow(title: String, subtitle: String, checked: Boolean, tag: String, onChange: (Boolean) -> Unit) {
    // 搜索定位到「键上手势」这一组（每项的名字随键盘变，见 SettingsSearch 的「键上手势」）。
    Row(Modifier.fillMaxWidth().clickable { onChange(!checked) }
        .padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, colors = settingsSwitchColors(), modifier = Modifier.testTag(tag), onCheckedChange = onChange)
    }
}

@Composable
private fun KeyboardPickCard(keyboard: SlideKeyboard, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Column(modifier.clip(RoundedCornerShape(10.dp))
        .border(if (selected) 2.dp else 1.dp, if (selected) scheme.primary else scheme.outlineVariant, RoundedCornerShape(10.dp))
        .background(if (selected) scheme.primaryContainer.copy(alpha = 0.35f) else scheme.surface)
        .clickable(onClick = onClick).padding(vertical = 8.dp, horizontal = 4.dp)
        .testTag("gesture-keyboard:${keyboard.name}"), horizontalAlignment = Alignment.CenterHorizontally) {
        KeyboardThumb(keyboard)
        Spacer(Modifier.height(4.dp))
        Text(keyboard.rowTitle(), fontSize = 11.sp, lineHeight = 13.sp, textAlign = TextAlign.Center, maxLines = 2,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal)
    }
}

/** 占着上下滑、让角标临时只长按的那一样（滑行、键上手写、九键拂动），没有就是 null。 */
internal fun KeyboardInputPreferences.cornerOccupier(keyboard: SlideKeyboard): KeySlide? {
    val set = keySlides[keyboard]
    return when {
        KeySlide.GLIDE in set -> KeySlide.GLIDE
        KeySlide.HANDWRITING in set -> KeySlide.HANDWRITING
        keyboard == SlideKeyboard.T9 && KeySlide.KEY_LETTERS in set -> KeySlide.KEY_LETTERS
        else -> null
    }
}

/**
 * 2×2 四张卡：每张画示例真键和上滑、下滑、长按三行（没有写「无」）。上下滑被占着时，选着的那张标「你选的」（画的是冲突解除后的样子），
 * 「仅长按」标「现在临时用」（画的是现在键盘上真的出什么）。
 */
@Composable
private fun CornerModeCards(settings: KeyboardInputPreferences, keyboard: SlideKeyboard, sample: KeyGestureSample,
                            onPick: (CornerMode) -> Unit) {
    val hints = com.kingzcheung.xime.ui.keyboard.rememberSwipeHintsEnabled()
    val cornerOn = KeySlide.CORNER in settings.keySlides[keyboard]
    val occupier = settings.cornerOccupier(keyboard)
    val stored = settings.cornerModes[keyboard]
    val effective = settings.effectiveCornerMode(keyboard)
    val tag = keyboard.name.lowercase()
    // 卡上画的是「输入角标」开着、上下滑空着时选这种的样子。
    val free = settings.copy(keySlides = settings.keySlides.set(keyboard, (settings.keySlides[keyboard] + KeySlide.CORNER)
        .filter { occupier == null || it != occupier }.toSet()))
    Column(Modifier.padding(12.dp).alpha(if (cornerOn) 1f else 0.5f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!cornerOn) Text("「${KeySlide.CORNER.label}」关着，这个键盘没有角标", fontSize = 12.sp,
            color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("corner-mode-off-note"))
        CornerMode.entries.chunked(2).forEach { row ->
            Row(Modifier.fillMaxWidth().choiceCardRowHeight(150.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { mode ->
                    val temporary = cornerOn && occupier != null && mode == effective && mode != stored
                    val plan = if (temporary) settings.planKeyGestures(keyboard, sample)
                        else free.withCornerMode(keyboard, mode).planKeyGestures(keyboard, sample)
                    val badge = when {
                        temporary -> "现在临时用"
                        occupier != null && mode == stored -> "你选的"
                        else -> null
                    }
                    Box(Modifier.weight(1f).fillMaxHeight()) {
                        IllustratedChoiceCard(mode.label, mode == stored, onClick = { if (cornerOn) onPick(mode) }, enabled = cornerOn,
                            modifier = Modifier.fillMaxSize(), tag = "corner-mode-$tag:${mode.name}", illustrationPadding = 3.dp) {
                            KeyGesturePlanCard(sample, plan, tag = "corner-mode-plan-$tag:${mode.name}",
                                upperShown = hints.up, lowerShown = hints.down, showTap = false)
                        }
                        if (badge != null) Text(badge, Modifier.align(Alignment.TopStart).padding(6.dp).clip(RoundedCornerShape(6.dp))
                            .background(if (temporary) MaterialTheme.colorScheme.tertiaryContainer else MaterialTheme.colorScheme.primaryContainer)
                            .padding(horizontal = 5.dp, vertical = 1.dp).testTag("corner-mode-badge-$tag:${mode.name}"),
                            fontSize = 10.sp, lineHeight = 12.sp)
                        if (mode == stored && occupier == null) Box(Modifier.align(Alignment.TopEnd).padding(6.dp).size(16.dp)
                            .clip(CircleShape).background(MaterialTheme.colorScheme.primary), contentAlignment = Alignment.Center) {
                            Icon(Icons.Filled.Check, contentDescription = null, Modifier.size(12.dp),
                                tint = MaterialTheme.colorScheme.onPrimary)
                        }
                    }
                }
            }
        }
        if (cornerOn && occupier != null) Text("上下滑现在给了「${occupier.labelOn(keyboard)}」，这个键盘临时按「${CornerMode.LONG_ONLY.label}」出角标；" +
            "关掉「${occupier.labelOn(keyboard)}」自动回到「${stored.label}」", fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("corner-mode-temporary-note"))
        if (cornerOn && KeySlide.STROKE in settings.keySlides[keyboard]) {
            val long = settings.planKeyGestures(keyboard, sample, composing = true).longPress.label()
            Text("开着「${KeySlide.STROKE.label}」：打拼音时滑动都归笔画，长按 $long", fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("corner-mode-stroke-note"))
        }
    }
}

/** 「所有键盘共用」：角标滑动方向（同向 / 反向，旁边画真键）、长按时长、两个滑动距离。 */
@Composable
internal fun SharedGestureSettings(
    settings: KeyboardInputPreferences,
    onChange: (KeyboardInputPreferences) -> Unit,
    onCommit: () -> Unit,
    /** 自定义按键页传这一套里 A 键的真实符号（键名、上方、下方）。 */
    cornerSample: Triple<String, String, String>? = null,
    /** 「按键与手势」页传上面选着的键盘的真键；没传用 26 键的 w。 */
    keySample: KeyGestureSample? = null,
    withSliders: Boolean = true,
) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.settingsSearchAnchor("角标滑动方向", bleed = 16.dp, bleedVertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("角标滑动方向", style = MaterialTheme.typography.titleSmall)
            val real = keySample ?: rememberKeyGestureSample(SlideKeyboard.CHINESE_LETTERS)
            val key = if (cornerSample == null) real else real.copy(label = cornerSample.first,
                upper = cornerSample.second.ifEmpty { null }, lower = cornerSample.third.ifEmpty { null })
            Row(Modifier.fillMaxWidth().choiceCardRowHeight(112.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(true to "同向", false to "反向").forEach { (same, label) ->
                    IllustratedChoiceCard(label, settings.reverseSymbolSwipe == same,
                        onClick = { onChange(settings.copy(reverseSymbolSwipe = same)); onCommit() },
                        modifier = Modifier.weight(1f), tag = "corner-direction:${if (same) "SAME" else "REVERSE"}") {
                        DirectionIllustration(key.label, key.upper, key.lower, same)
                    }
                }
            }
            Text("所有键盘一样；删除键的方向在「删除键」里单独设", fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (!withSliders) return@Column
        HorizontalDivider()
        Column(Modifier.settingsSearchAnchor("长按时长", bleed = 16.dp, bleedVertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("长按时长：${symbolLongPressLabel(settings.symbolLongPressSeconds)} 秒", style = MaterialTheme.typography.titleSmall)
            Text(longPressDurationNote(settings, SlideKeyboard.entries.any { settings.effectiveCornerMode(it) == CornerMode.SWIPE_LONG }),
                style = MaterialTheme.typography.bodySmall)
            Slider(value = settings.symbolLongPressSeconds, modifier = Modifier.testTag("symbol-long-press-slider"),
                onValueChange = { onChange(settings.copy(symbolLongPressSeconds = normalizeSymbolLongPressSeconds(it), longPressScalesAll = true)) },
                onValueChangeFinished = onCommit, valueRange = 0.1f..1f, steps = 17)
        }
        HorizontalDivider()
        Column(Modifier.settingsSearchAnchor("角标与动作滑动距离", bleed = 16.dp, bleedVertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("角标与动作滑动距离：${settings.symbolSwipeDp.toInt()} dp", style = MaterialTheme.typography.titleSmall)
            Text("滑多远出角标或按键滑动动作，越大越不容易误触", style = MaterialTheme.typography.bodySmall)
            Slider(value = settings.symbolSwipeDp, modifier = Modifier.testTag("symbol-swipe-distance-slider"),
                onValueChange = { onChange(settings.copy(symbolSwipeDp = com.kingzcheung.xime.ui.keyboard.normalizeSymbolSwipeDistance(it))) },
                onValueChangeFinished = onCommit, valueRange = 30f..90f, steps = 14)
        }
        HorizontalDivider()
        Column(Modifier.settingsSearchAnchor("选字母与拂动距离", bleed = 16.dp, bleedVertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("选字母与拂动距离：${settings.fourteenLetterSwipeDp.toInt()} dp", style = MaterialTheme.typography.titleSmall)
            Text("双字母键左右滑、九键拂动、日语假名拂动选字母的距离", style = MaterialTheme.typography.bodySmall)
            Slider(value = settings.fourteenLetterSwipeDp, modifier = Modifier.testTag("fourteen-letter-distance"),
                onValueChange = { onChange(settings.copy(fourteenLetterSwipeDp = com.kingzcheung.xime.ui.keyboard.normalizeLetterSwipeDistance(it))) },
                onValueChangeFinished = onCommit, valueRange = 12f..72f, steps = 29)
        }
    }
}

/** 方向卡上的真键：上方角标在右上、下方角标在左下；两行写上滑、下滑各出哪个（字从键上来，不写死）。 */
@Composable
private fun DirectionIllustration(label: String, upper: String?, lower: String?, same: Boolean) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        SettingsKeyFace(label, upper, lower, Modifier.size(40.dp), mainSize = 17.sp, cornerSize = 10.sp)
        Spacer(Modifier.height(4.dp))
        val up = if (same) upper else lower
        val down = if (same) lower else upper
        Text("↑上滑 ${up ?: "无"}   ↓下滑 ${down ?: "无"}", fontSize = 11.sp, color = MaterialTheme.colorScheme.primary,
            fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

/**
 * 「试一下」：能真按的示例键（点、上下左右滑、长按），按完在上面写出了什么；下面列点按、上滑、下滑、左右滑、长按各出什么。
 * 都由 [planKeyGestures] 算（和键盘、卡片同一个函数）。
 */
@Composable
private fun TryKey(settings: KeyboardInputPreferences, keyboard: SlideKeyboard, sample: KeyGestureSample) {
    val plan = settings.planKeyGestures(keyboard, sample)
    val sides = sideOutcome(settings, keyboard, plan)
    var last by remember(keyboard, settings) { mutableStateOf<String?>(null) }
    val swipePx = with(androidx.compose.ui.platform.LocalDensity.current) { (settings.symbolSwipeDp * 0.6f).dp.toPx() }
    val longMs = settings.symbolLongPressMs
    Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(last ?: "按一下、滑一下或长按这个键", Modifier.testTag("try-key-result"),
            style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
        Box(Modifier.size(width = 72.dp, height = 72.dp).testTag("try-key")
            .pointerInput(plan, sides, swipePx, longMs) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    var position = down.position
                    var end = down.uptimeMillis
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        position = change.position
                        end = change.uptimeMillis
                        change.consume()
                        if (!change.pressed) break
                    }
                    val dx = position.x - down.position.x
                    val dy = position.y - down.position.y
                    last = when {
                        maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) >= swipePx -> when {
                            kotlin.math.abs(dy) >= kotlin.math.abs(dx) && dy < 0 -> "上滑 → " + plan.up.label()
                            kotlin.math.abs(dy) >= kotlin.math.abs(dx) -> "下滑 → " + plan.down.label()
                            dx < 0 -> "左滑 → " + (plan.left?.label() ?: sides)
                            else -> "右滑 → " + (plan.right?.label() ?: sides)
                        }
                        end - down.uptimeMillis >= longMs -> "长按 → " + plan.longPress.label()
                        else -> "点按 → " + plan.tap.label()
                    }
                }
            }) {
            SettingsKeyFace(sample.label, plan.drawnUpper, plan.drawnLower, Modifier.fillMaxSize(),
                mainSize = if (sample.label.length > 2) 18.sp else 26.sp, cornerSize = 13.sp)
        }
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.surfaceVariant)
            .padding(horizontal = 12.dp, vertical = 8.dp).testTag("try-key-list"), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            TryLine("点按", plan.tap.label())
            TryLine("↑上滑", plan.up.label())
            TryLine("↓下滑", plan.down.label())
            TryLine("←→左右滑", if (plan.left != null || plan.right != null)
                "${plan.left?.label() ?: "无"} / ${plan.right?.label() ?: "无"}" else sides)
            TryLine("长按", plan.longPress.label())
            if (KeySlide.STROKE in settings.keySlides[keyboard])
                TryLine("打拼音时", "滑动 ${KeySlide.STROKE.label}，长按 " +
                    settings.planKeyGestures(keyboard, sample, composing = true).longPress.label())
        }
        Text("「无」= 这个方向没绑动作：滑到别的键松手按那个键", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** 左右滑：开着左右滑移动光标就是它，否则是「无」。 */
private fun sideOutcome(settings: KeyboardInputPreferences, keyboard: SlideKeyboard, plan: KeyGesturePlan): String =
    if (KeySlide.CURSOR in settings.keySlides[keyboard]) KeySlide.CURSOR.label else KeyOutcome.None.label()

@Composable
private fun TryLine(gesture: String, result: String) {
    Row(verticalAlignment = Alignment.Top) {
        Text(gesture, Modifier.width(72.dp), fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(result, fontSize = 13.sp, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
    }
}
