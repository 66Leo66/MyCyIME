package com.kingzcheung.xime.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kingzcheung.xime.settings.PunctuationKeySymbols
import com.kingzcheung.xime.settings.SettingsPreferences
import com.kingzcheung.xime.ui.i18n.Text
import com.kingzcheung.xime.ui.keyboard.EnglishLeftPunctuation
import com.kingzcheung.xime.ui.keyboard.SpacePunctuationKey
import com.kingzcheung.xime.ui.keyboard.rememberKeyboardInputPreferences
import com.kingzcheung.xime.ui.keyboard.spacePunctuationKeys

/**
 * 「标点键符号」：改空格两侧两个标点键的主符号和上滑符号，中文、英文各一套。
 *
 * 排版照「按键符号」（[QwertySymbolEditor]）：上方一个和真键盘底排一样的预览，点左侧或右侧那个键就弹小框改它，
 * **改完即生效，没有保存按钮**；恢复默认收在右上角菜单。「留空」一律表示用现在按全角/半角自动推导的默认符号。
 */
@Composable
@OptIn(ExperimentalMaterial3Api::class)
internal fun PunctuationSymbolEditor(onBack: () -> Unit) {
    val context = LocalContext.current
    val inputSettings = rememberKeyboardInputPreferences()
    var english by rememberSaveable { mutableStateOf(false) }
    var values by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var menu by remember { mutableStateOf(false) }
    var confirmReset by remember { mutableStateOf(false) }
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf("") }

    // 换语言页签时重读那一套（英文左侧可能是联想开关或不显示，预览要照键盘来）。
    LaunchedEffect(english) {
        values = PunctuationKeySymbols.load(context, english)
        message = ""
    }

    BackHandler { onBack() }

    KeyboardSettingsScaffold("标点键符号", onBack, preview = true, actions = {
        Box {
            IconButton(onClick = { menu = true }, modifier = Modifier.testTag("punctuation-symbol-menu")) {
                Icon(Icons.Default.MoreVert, "更多")
            }
            DropdownMenu(menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("恢复默认") }, onClick = { menu = false; confirmReset = true })
            }
        }
    }) { modifier ->
        Column(modifier.settingsVerticalScroll().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            PrimaryScrollableTabRow(selectedTabIndex = if (english) 1 else 0, edgePadding = 0.dp) {
                Tab(selected = !english, onClick = { english = false }, text = { Text("中文") })
                Tab(selected = english, onClick = { english = true }, text = { Text("英文") })
            }
            Text("点空格两侧的键修改：主符号是点一下上屏的，上滑符号是往上滑上屏的。留空用默认。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

            BottomRowPreview(
                english = english,
                leftMode = if (english) inputSettings.englishLeftPunctuation else EnglishLeftPunctuation.COMMA,
                comma = inputSettings.qwertyCommaKey,
                period = inputSettings.qwertyPeriodKey,
                values = values,
                editing = editing,
                onEdit = { column -> editing = column; message = "" },
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { editing = "left" }, modifier = Modifier.weight(1f).testTag("punctuation-edit-left")) {
                    Text("左侧：${slotSummary("left", values) ?: "默认"}")
                }
                OutlinedButton(onClick = { editing = "right" }, modifier = Modifier.weight(1f).testTag("punctuation-edit-right")) {
                    Text("右侧：${slotSummary("right", values) ?: "默认"}")
                }
            }
            if (!english) Text(
                "中文两个键默认按全角/半角自动换写法；只写了主符号或上滑符号时，另一格仍用默认。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (message.isNotEmpty()) Text(message, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }

    editing?.let { column ->
        val defaults = defaultFor(column, english, inputSettings)
        val written = PunctuationKeySymbols.written(values, column)
        PunctuationSymbolDialog(
            title = PunctuationKeySymbols.label("$column.primary").substringBefore(' '),
            primary = written?.first.orEmpty(),
            alternate = written?.second.orEmpty(),
            defaultPrimary = defaults?.primary.orEmpty(),
            defaultAlternate = defaults?.alternate.orEmpty(),
            onDismiss = { editing = null },
            onDone = { primary, alternate ->
                editing = null
                val next = values.toMutableMap()
                listOf("primary" to primary, "alternate" to alternate).forEach { (field, value) ->
                    val slot = "$column.$field"
                    if (value.isEmpty()) next.remove(slot) else next[slot] = value
                }
                PunctuationKeySymbols.save(context, english, next)
                values = next
                message = "已保存"
            })
    }

    if (confirmReset) AlertDialog(
        onDismissRequest = { confirmReset = false },
        title = { Text(if (english) "英文恢复默认？" else "中文恢复默认？") },
        text = { Text("空格两侧的符号会回到按全角/半角自动推导的默认值。") },
        confirmButton = {
            TextButton(onClick = {
                confirmReset = false
                PunctuationKeySymbols.clear(context, english)
                values = emptyMap()
                message = "已恢复默认"
            }, modifier = Modifier.testTag("punctuation-reset-confirm")) { Text("恢复默认") }
        },
        dismissButton = { TextButton(onClick = { confirmReset = false }) { Text("取消") } },
    )
}

/** 这一套（中/英）里某个键的默认样子，用来当小框里的 placeholder。 */
private fun defaultFor(column: String, english: Boolean, settings: com.kingzcheung.xime.ui.keyboard.KeyboardInputPreferences): SpacePunctuationKey? {
    val leftMode = if (english) settings.englishLeftPunctuation else EnglishLeftPunctuation.COMMA
    val comma = settings.qwertyCommaKey && leftMode == EnglishLeftPunctuation.COMMA
    val (left, right) = spacePunctuationKeys(comma, settings.qwertyPeriodKey, fullWidth = !english, english = english)
    return if (column == "left") left else right
}

/** 「左侧：，/ 。」这样的小结；一个字都没写返回 null（显示「默认」）。 */
private fun slotSummary(column: String, values: Map<String, String>): String? {
    val written = PunctuationKeySymbols.written(values, column) ?: return null
    val primary = written.first ?: "默认"
    val alternate = written.second ?: "默认"
    return "$primary / $alternate"
}

/**
 * 底排预览：和真键盘一样画出 模式键、空格两侧标点、语言键与回车。
 * 左侧那一格按英文键盘的三态来（联想开关画成「联想」、不显示就把空格加宽）。
 */
@Composable
private fun BottomRowPreview(
    english: Boolean,
    leftMode: EnglishLeftPunctuation,
    comma: Boolean,
    period: Boolean,
    values: Map<String, String>,
    editing: String?,
    onEdit: (String) -> Unit,
) {
    val leftComma = comma && leftMode == EnglishLeftPunctuation.COMMA
    val (defaultLeft, defaultRight) = spacePunctuationKeys(leftComma, period, fullWidth = !english, english = english)
    val (customLeft, customRight) = PunctuationKeySymbols.override(defaultLeft to defaultRight, values)
    val left = customLeft.takeIf { leftComma }
    val right = customRight.takeIf { period }
    val onSurface = MaterialTheme.colorScheme.onSurface
    val slotWeight = 3.9f + 1f - (if (leftComma || leftMode == EnglishLeftPunctuation.PREDICTION) 1f else 0f) -
        (if (right != null) 1f else 0f)

    @Composable
    fun RowScope.Cell(label: String, sub: String?, weight: Float, accent: Boolean = false, tag: String? = null,
        onClick: (() -> Unit)? = null) {
        val shape = RoundedCornerShape(5.dp)
        val base = Modifier.weight(weight).height(40.dp).padding(horizontal = 2.dp).clip(shape)
            .background(if (accent) MaterialTheme.colorScheme.primary.copy(alpha = 0.3f) else MaterialTheme.colorScheme.surface)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .then(if (tag != null) Modifier.testTag(tag) else Modifier)
        Box(base) {
            Text(label, Modifier.align(Alignment.Center), fontSize = 12.sp, color = onSurface, maxLines = 1,
                textAlign = TextAlign.Center)
            if (sub != null) Text(sub, Modifier.align(Alignment.TopEnd).padding(end = 3.dp), fontSize = 9.sp,
                color = onSurface.copy(alpha = 0.6f))
        }
    }

    Row(Modifier.widthIn(max = SETTINGS_LEGEND_MAX_WIDTH).fillMaxWidth().clip(RoundedCornerShape(6.dp))
        .background(MaterialTheme.colorScheme.surfaceVariant).padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
        Cell("!@#", null, 1.2f)
        Cell("123", null, 1.2f)
        when {
            left != null -> Cell(left.primary, left.alternate.ifEmpty { null }, 1f, accent = editing == "left",
                tag = "punctuation-preview-left") { onEdit("left") }
            leftMode == EnglishLeftPunctuation.PREDICTION -> Cell("联想", null, 1f, accent = editing == "left",
                tag = "punctuation-preview-left") { onEdit("left") }
            else -> Unit
        }
        Cell("空格", null, slotWeight)
        if (right != null) Cell(right.primary, right.alternate.ifEmpty { null }, 1f, accent = editing == "right",
            tag = "punctuation-preview-right") { onEdit("right") }
        Cell("中", null, 1f)
        Cell("↵", null, 1.7f)
    }
}

/** 改一个键的两个符号；留空 = 用默认。占位文字就是当前的默认符号，对照着改。 */
@Composable
private fun PunctuationSymbolDialog(
    title: String,
    primary: String,
    alternate: String,
    defaultPrimary: String,
    defaultAlternate: String,
    onDismiss: () -> Unit,
    onDone: (String, String) -> Unit,
) {
    var primaryText by rememberSaveable { mutableStateOf(primary) }
    var alternateText by rememberSaveable { mutableStateOf(alternate) }
    val changed = primaryText != primary || alternateText != alternate
    var leaving by remember { mutableStateOf(false) }

    fun finish() = onDone(primaryText.trim(), alternateText.trim())

    AlertDialog(
        onDismissRequest = { if (changed) leaving = true else onDismiss() },
        modifier = Modifier.testTag("punctuation-symbol-dialog"),
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = primaryText, onValueChange = { primaryText = it }, singleLine = true,
                    label = { Text("主符号（点一下上屏）") },
                    placeholder = { Text(defaultPrimary.ifEmpty { "默认" }) },
                    modifier = Modifier.fillMaxWidth().testTag("punctuation-symbol-primary"))
                OutlinedTextField(value = alternateText, onValueChange = { alternateText = it }, singleLine = true,
                    label = { Text("上滑符号（上滑上屏）") },
                    placeholder = { Text(defaultAlternate.ifEmpty { "不放符号" }) },
                    modifier = Modifier.fillMaxWidth().testTag("punctuation-symbol-alternate"))
                Text("留空就用默认符号；最多 ${PunctuationKeySymbols.MAX_VALUE_LENGTH} 个字符。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = { TextButton(onClick = ::finish, modifier = Modifier.testTag("punctuation-symbol-done")) { Text("完成") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
    if (leaving) UnsavedChangesDialog(onSave = { leaving = false; finish() }, onDiscard = { leaving = false; onDismiss() },
        onKeepEditing = { leaving = false })
}
