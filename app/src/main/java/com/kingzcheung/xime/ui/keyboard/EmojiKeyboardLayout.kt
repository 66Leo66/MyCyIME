package com.kingzcheung.xime.ui.keyboard

import androidx.compose.foundation.interaction.collectIsPressedAsState

import com.kingzcheung.xime.ui.common.wheelPages
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import com.kingzcheung.xime.settings.SettingsPreferences
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.kingzcheung.xime.clipboard.ClipboardManager
import com.kingzcheung.xime.data.EmojiCategory
import com.kingzcheung.xime.data.EmojiData
import com.kingzcheung.xime.data.ExpressionPanelMemory
import com.kingzcheung.xime.data.RecentUsageStore
import com.kingzcheung.xime.plugin.ExtensionManager
import com.kingzcheung.xime.plugin.core.api.PluginResultItem
import com.kingzcheung.xime.ui.common.CompactMenuStyle
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@Composable
fun EmojiKeyboardLayout(
    onEmojiSelect: (String) -> Unit,
    onImageEmojiSelect: ((String) -> Unit)? = null,
    onBack: () -> Unit,
    backgroundColor: Color,
    textColor: Color,
    accentColor: Color,
    bottomPaddingDp: Int = 0,
    modifier: Modifier = Modifier,
    onHapticFeedback: (() -> Unit)? = null,
    onDeleteFace: ((String?) -> String?)? = null,
    pickedKaomoji: ArrayDeque<String> = remember { ArrayDeque() },
    onAction: (String) -> Unit = { if (it == "delete") onEmojiSelect(it) },
    onKeyPressDown: ((String) -> Unit)? = null,
    onKeyRelease: ((String) -> Unit)? = null,
    enterKeyText: String = "回车",
    keyBgColor: Color = textColor.copy(alpha = .08f),
    specialKeyBackgroundColor: Color = textColor.copy(alpha = .12f),
    specialKeyTextColor: Color = textColor,
    shadowEnabled: Boolean = true,
    shadowElevation: Dp = 1.dp,
    shadowShapeRadius: Dp = 8.dp,
    /** 打开表情搜索（键盘上方的搜索框，同剪贴板搜索）；null 时没有搜索按钮。 */
    onOpenSearch: (() -> Unit)? = null,
    /** 打开「添加颜文字」键盘输入框；null 时在面板内展开单行输入框（预览与测试用）。 */
    onAddPersonalKaomoji: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    // 上次在 Emoji 还是颜文字，打开回到那里。
    var faces by remember { mutableStateOf(ExpressionPanelMemory.kaomojiMode(context)) }
    val chooseFaces: (Boolean) -> Unit = { value ->
        faces = value
        ExpressionPanelMemory.setKaomojiMode(context, value)
    }
    BoxWithConstraints(modifier.fillMaxSize().keyboardPanelBackground(backgroundColor).padding(bottom = bottomPaddingDp.dp)) {
        val bottom = QwertyBottomRowWeights.Standard
        val actionWidth = (maxWidth * (bottom.enter / bottom.total)).coerceIn(48.dp, 88.dp)
        Row(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f).fillMaxHeight()) {
                if (faces) KaomojiKeyboard(onEmojiSelect, textColor = textColor, accentColor = accentColor,
                    onCategoryFeedback = onHapticFeedback, picked = pickedKaomoji,
                    onAddPersonalKaomoji = onAddPersonalKaomoji)
                else EmojiContent(onEmojiSelect, onImageEmojiSelect, backgroundColor, textColor,
                    accentColor, onHapticFeedback, onOpenSearch, onBack)
            }
            Column(Modifier.width(actionWidth).fillMaxHeight().testTag("expression-actions")) {
                val cell = Modifier.fillMaxWidth().weight(1f)
                PanelDeleteKey(
                    onSelect = { action ->
                        if (faces) pickedKaomoji.clear()
                        onAction(action)
                    },
                    onDeleteWhole = if (!faces || onDeleteFace == null) null else ({
                        val last = pickedKaomoji.lastOrNull()
                        val removed = onDeleteFace(last)
                        if (last != null && removed == last) pickedKaomoji.removeLast() else pickedKaomoji.clear()
                    }),
                    onKeyPressDown = onKeyPressDown, onKeyRelease = onKeyRelease, onHapticFeedback = onHapticFeedback,
                    backgroundColor = specialKeyBackgroundColor, iconColor = specialKeyTextColor,
                    shadowEnabled = shadowEnabled, shadowElevation = shadowElevation, shadowShapeRadius = shadowShapeRadius,
                    modifier = cell, tag = "expression-delete",
                )
                val frostedGlass = LocalKeyboardInputPreferences.current.frostedGlass
                val panelColor = com.kingzcheung.xime.ui.theme.LocalKeyboardPalette.current?.surface ?: backgroundColor
                val activeModeColors = activeModeKeyColors(
                    functionBackground = specialKeyBackgroundColor,
                    functionForeground = specialKeyTextColor,
                    accent = accentColor,
                    panel = panelColor,
                    config = frostedGlass,
                )
                for (kaomoji in listOf(false, true)) {
                    val active = faces == kaomoji
                    val label = if (kaomoji) "颜文字" else "Emoji"
                    val tag = if (kaomoji) "expression-kaomoji" else "expression-emoji"
                    KeyButton(text = label, onClick = { chooseFaces(kaomoji) },
                        onPress = { if (onKeyPressDown != null) onKeyPressDown("mode_change") else onHapticFeedback?.invoke() },
                        onRelease = { onKeyRelease?.invoke("mode_change") },
                        backgroundColor = if (active) activeModeColors.background else specialKeyBackgroundColor,
                        textColor = if (active) activeModeColors.foreground else specialKeyTextColor,
                        fontSize = 14.sp,
                        shadowEnabled = shadowEnabled, shadowElevation = shadowElevation, shadowShapeRadius = shadowShapeRadius,
                        directFill = active,
                        modifier = cell.testTag(tag).semantics(mergeDescendants = true) {
                            selected = active
                            role = Role.Tab
                            onClick { chooseFaces(kaomoji); true }
                        })
                }
                ActionKeyButton(text = enterKeyText, onClick = { onAction("enter") },
                    onPress = { if (onKeyPressDown != null) onKeyPressDown("enter") else onHapticFeedback?.invoke() },
                    onRelease = { onKeyRelease?.invoke("enter") },
                    backgroundColor = specialKeyBackgroundColor, textColor = specialKeyTextColor,
                    shadowEnabled = shadowEnabled, shadowElevation = shadowElevation, shadowShapeRadius = shadowShapeRadius,
                    modifier = cell.testTag("expression-enter").semantics { onClick { onAction("enter"); true } })
            }
        }
    }
}

@Composable
private fun EmojiContent(
    onEmojiSelect: (String) -> Unit,
    onImageEmojiSelect: ((String) -> Unit)?,
    backgroundColor: Color,
    textColor: Color,
    accentColor: Color,
    onHapticFeedback: (() -> Unit)?,
    onOpenSearch: (() -> Unit)?,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    var returnAfterPick by remember { mutableStateOf(SettingsPreferences.isEmojiReturnAfterPickEnabled(context)) }
    fun pick(value: String, commit: (String) -> Unit = onEmojiSelect) {
        commit(value)
        if (returnAfterPick) onBack()
    }
    val clipboardManager = remember { ClipboardManager.getInstance(context) }
    val allCategories by ExtensionManager.emojiCategoriesFlow.collectAsStateWithLifecycle()
    var recentEmojis by remember {
        mutableStateOf(RecentUsageStore.get(context, RecentUsageStore.KEY_RECENT_EMOJIS))
    }
    // One category strip for built-ins and plugins, in exactly the pager's order.
    // The mode buttons stay fixed while the categories scroll.
    val categories = remember(allCategories, recentEmojis) {
        listOf(EmojiCategory(name = "最近使用", icon = "🕘", emojis = recentEmojis)) +
            allCategories.filter { !it.isPlugin } + allCategories.filter { it.isPlugin }
    }
    // 打开时回到上次看的那一页（11-29）；没记过、或那一页的插件已经卸掉时：有最近使用就停在「最近使用」，
    // 还没有记录才去第一个内置分类（笑脸）。
    val savedPage = remember { ExpressionPanelMemory.emojiPage(context) }
    val savedIndex = remember { ExpressionPanelMemory.indexOf(categories.map(ExpressionPanelMemory::emojiPageKey), savedPage) }
    val startOnRecent = remember { recentEmojis.isNotEmpty() }
    val initialPage = savedIndex ?: if (!startOnRecent && categories.size > 1) 1 else 0
    val pager = rememberPagerState(initialPage = initialPage, pageCount = { categories.size })
    var initialCategoryChosen by remember { mutableStateOf(savedIndex != null || startOnRecent || categories.size > 1) }
    // 上次停在插件的分类、插件的分类还没读出来：读出来时再跳过去；这之前手动换过页就不跳了。
    var savedPagePending by remember { mutableStateOf(savedPage != null && savedIndex == null) }
    val tabs = rememberLazyListState()
    val scope = rememberCoroutineScope()
    LaunchedEffect(categories.size) {
        if (!initialCategoryChosen && categories.size > 1) {
            pager.scrollToPage(1)
            initialCategoryChosen = true
        }
    }
    LaunchedEffect(categories) {
        if (!savedPagePending) return@LaunchedEffect
        ExpressionPanelMemory.indexOf(categories.map(ExpressionPanelMemory::emojiPageKey), savedPage)?.let {
            pager.scrollToPage(it)
            savedPagePending = false
        }
    }
    LaunchedEffect(pager.settledPage) {
        if (savedPagePending && pager.settledPage != initialPage) savedPagePending = false
        if (!savedPagePending) categories.getOrNull(pager.settledPage)?.let {
            ExpressionPanelMemory.setEmojiPage(context, ExpressionPanelMemory.emojiPageKey(it))
        }
    }
    LaunchedEffect(pager.currentPage, categories.size) {
        if (tabs.layoutInfo.visibleItemsInfo.isNotEmpty() &&
            tabs.layoutInfo.visibleItemsInfo.none { it.index == pager.currentPage })
            tabs.animateScrollToItem(pager.currentPage.coerceAtMost(categories.lastIndex))
    }
    // 长按可加肤色的表情：在格子上方弹出原色 + 5 种肤色；点按仍是原表情。
    var tonePicker by remember { mutableStateOf<SkinTonePicker?>(null) }
    val panelCoords = remember { arrayOfNulls<LayoutCoordinates>(1) }
    LaunchedEffect(pager.currentPage) { tonePicker = null }
    // 正在「最近使用」页上点时只记下来，不立刻重排，免得表情在手指下面换位置；离开这一页再刷新。
    LaunchedEffect(pager.settledPage) {
        if (pager.settledPage != 0) recentEmojis = RecentUsageStore.get(context, RecentUsageStore.KEY_RECENT_EMOJIS)
    }
    val recordRecent: (String) -> Unit = { emoji ->
        val updated = RecentUsageStore.record(context, RecentUsageStore.KEY_RECENT_EMOJIS, emoji)
        if (pager.settledPage != 0) recentEmojis = updated
    }
    Column(Modifier.fillMaxSize().onPlaced { panelCoords[0] = it }) {
        // 分类栏在上面（他 12-13）：表情从上面工具栏打开，操作就放上面；从下面键打开的符号、数字面板栏在下面。
        // 12-05 合入时照符号面板挪到了底部，改回来。栏高占 1/4，和右列第一个键（删除）对齐。
        ExpressionPanelBar(textColor, Modifier.weight(1f)) {
            ExpressionIconAction(if (returnAfterPick) Icons.Filled.LockOpen else Icons.Filled.Lock,
                if (returnAfterPick) "选完 Emoji 回打字键盘" else "锁定在表情页",
                if (returnAfterPick) accentColor else textColor, Modifier.testTag("emoji-lock")) {
                onHapticFeedback?.invoke()
                returnAfterPick = !returnAfterPick
                SettingsPreferences.setEmojiReturnAfterPickEnabled(context, returnAfterPick)
            }
            // 搜索放在分类最前面（11-29「像 Gboard 那样」），点了换成键盘上方的搜索框。
            onOpenSearch?.let { open ->
                ExpressionIconAction(Icons.Default.Search, "搜索表情", textColor,
                    Modifier.testTag("emoji-search"), onClick = open)
            }
            LazyRow(Modifier.weight(1f).wheelPages(pager).testTag("emoji-categories"), state = tabs,
                horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
                itemsIndexed(categories) { index, category ->
                    val samePlugin = category.isPlugin && categories.count { it.isPlugin && it.pluginId == category.pluginId } > 1
                    val label = if (index == 0) "最近" else if (category.isPlugin) {
                        if (samePlugin) category.name else category.pluginIcon?.text ?: category.icon
                    } else category.icon
                    // Asset-only plugin icons keep their image; the category name is
                    // always exposed for accessibility and multi-category plugins.
                    val asset = category.pluginIcon?.assetName.takeIf { category.isPlugin && !samePlugin }
                    if (asset != null) {
                        Box(Modifier.size(32.dp).testTag("emoji-category:$index").clip(RoundedCornerShape(8.dp))
                            .background(if (index == pager.currentPage) accentColor.copy(alpha = .22f) else Color.Transparent)
                            .tolerantClick { onHapticFeedback?.invoke(); scope.launch { pager.animateScrollToPage(index) } }
                            .padding(4.dp)) {
                            AsyncImage(asset, category.name, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                        }
                    } else ExpressionTab(label, index == pager.currentPage, textColor, accentColor,
                        Modifier.testTag("emoji-category:$index"), description = category.name) {
                        onHapticFeedback?.invoke()
                        scope.launch { pager.animateScrollToPage(index) }
                    }
                }
            }
        }
        HorizontalPager(pager, Modifier.weight(3f).fillMaxWidth().testTag("emoji-pages")) { page ->
            val category = categories[page]
            BoxWithConstraints(Modifier.fillMaxSize().padding(horizontal = 4.dp)) {
                val grid = emojiGridGeometry(maxWidth.value, maxHeight.value)
                val pluginItems = category.emojiItems
                if (category.isPlugin && pluginItems != null) {
                    val hasImages = pluginItems.any { it.imageUrl != null }
                    val columns = if (category.layoutColumns > 0) category.layoutColumns
                        else if (hasImages) (maxWidth.value / 64f).toInt().coerceAtLeast(1) else grid.columns
                    val itemHeight = if (category.layoutItemHeightDp > 0) category.layoutItemHeightDp
                        else if (hasImages) 60 else 40
                    val rows = remember(pluginItems, columns) { pluginItems.chunked(columns) }
                    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(if (hasImages) 6.dp else 2.dp)) {
                        items(rows, key = { it.firstOrNull()?.id ?: it.hashCode() }) { row ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                row.forEach { item ->
                                    PluginEmojiButton(item, onClick = {
                                        val imageUrl = item.imageUrl
                                        when {
                                            imageUrl != null && onImageEmojiSelect != null -> pick(imageUrl, onImageEmojiSelect)
                                            imageUrl != null -> {
                                                val success = clipboardManager.copyImageToSystemClipboard(imageUrl, item.text)
                                                Toast.makeText(context, if (success) "已复制表情，可粘贴发送" else "复制失败", Toast.LENGTH_SHORT).show()
                                            }
                                            else -> pick(item.insertText ?: item.text)
                                        }
                                    }, defaultHeightDp = itemHeight, backgroundColor = backgroundColor,
                                        textColor = textColor, modifier = Modifier.weight(1f))
                                }
                                repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                } else if (category.emojis.isEmpty()) {
                    PanelEmptyHint("暂无表情记录", textColor, Modifier.fillMaxSize())
                } else {
                    val rows = remember(category.emojis, grid.columns) { category.emojis.chunked(grid.columns) }
                    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        items(rows) { row ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                row.forEach { emoji ->
                                    val tones = remember(emoji) { EmojiData.drawableTones(emoji) }
                                    EmojiButton(emoji, {
                                        recordRecent(emoji)
                                        pick(emoji)
                                    }, Modifier.weight(1f).height(grid.rowHeightDp.dp), grid.rowHeightDp,
                                        onLongClick = tones.takeIf { it.isNotEmpty() }?.let { { cell: LayoutCoordinates ->
                                            val panel = panelCoords[0]
                                            if (panel != null && panel.isAttached && cell.isAttached) {
                                                onHapticFeedback?.invoke()
                                                tonePicker = SkinTonePicker(tones, panel.localBoundingBoxOf(cell, false))
                                            }
                                        } })
                                }
                                repeat(grid.columns - row.size) { Spacer(Modifier.weight(1f)) }
                            }
                        }
                    }
                }
            }
        }
    }
    tonePicker?.let { picker ->
        SkinTonePickerOverlay(picker, onPick = { emoji ->
            tonePicker = null
            recordRecent(emoji)
            pick(emoji)
        }, onDismiss = { tonePicker = null })
    }
}

private data class SkinTonePicker(val variants: List<String>, val anchor: Rect)

/** 肤色条：盖在表情面板上，点条外任何地方只关闭，不会顺手打出下面的表情。 */
@Composable
private fun SkinTonePickerOverlay(picker: SkinTonePicker, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    val colors = keyboardCardColors()
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val cardPadding = 4.dp
        val fitWidth = (maxWidth - cardPadding * 2) / picker.variants.size
        val itemSize = with(density) { picker.anchor.height.toDp() }.coerceIn(40.dp, 56.dp).coerceAtMost(fitWidth)
        val anchor = picker.anchor
        Layout(content = {
            Box(Modifier.fillMaxSize().testTag("emoji-skin-tone-dismiss")
                .pointerInput(Unit) { detectTapGestures { onDismiss() } })
            Row(Modifier.shadow(CompactMenuStyle.Elevation, CompactMenuStyle.Shape)
                .clip(CompactMenuStyle.Shape).background(colors.card)
                .pointerInput(Unit) { detectTapGestures { } }
                .testTag("emoji-skin-tones").padding(cardPadding)) {
                picker.variants.forEachIndexed { index, variant ->
                    Box(Modifier.size(itemSize).clip(RoundedCornerShape(8.dp))
                        .clickable { onPick(variant) }.testTag("emoji-skin-tone:$index"),
                        contentAlignment = Alignment.Center) {
                        Text(variant, fontSize = (itemSize.value * 0.55f).coerceIn(20f, 32f).sp,
                            textAlign = TextAlign.Center)
                    }
                }
            }
        }, modifier = Modifier.fillMaxSize()) { measurables, constraints ->
            val width = constraints.maxWidth
            val height = constraints.maxHeight
            val scrim = measurables[0].measure(Constraints.fixed(width, height))
            val card = measurables[1].measure(constraints.copy(minWidth = 0, minHeight = 0))
            val gap = 4.dp.roundToPx()
            val x = (anchor.center.x - card.width / 2f).roundToInt()
                .coerceIn(0, (width - card.width).coerceAtLeast(0))
            val above = anchor.top - gap - card.height
            val y = (if (above >= 0f) above else anchor.bottom + gap).roundToInt()
                .coerceIn(0, (height - card.height).coerceAtLeast(0))
            layout(width, height) {
                scrim.place(0, 0)
                card.place(x, y)
            }
        }
    }
}

@Composable
fun EmojiButton(
    emoji: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    cellHeightDp: Float? = null,
    /** 非空时长按回调，带上格子坐标（肤色条据此定位）。 */
    onLongClick: ((LayoutCoordinates) -> Unit)? = null,
) {
    val cell = remember { arrayOfNulls<LayoutCoordinates>(1) }
    val presses = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val held = presses.collectIsPressedAsState()
    Box(
        modifier = modifier
            .then(if (cellHeightDp == null) Modifier.aspectRatio(1f) else Modifier)
            .then(if (onLongClick != null) Modifier.onPlaced { cell[0] = it } else Modifier)
            .clip(RoundedCornerShape(4.dp))
            .tolerantClick(showRipple = false, interactionSource = presses,
                onLongClick = onLongClick?.let { callback -> { cell[0]?.let(callback) } },
                onClick = onClick)
            .keyGlow(Modifier.clip(RoundedCornerShape(4.dp)).keyHeldHighlight(
                LocalKeyboardInputPreferences.current.keyHighlightEnabled && held.value), liquid = false),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = emoji,
            fontSize = (cellHeightDp?.let { (it * 0.45f).coerceIn(22f, 36f) } ?: 22f).sp,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
fun PluginEmojiButton(
    emojiItem: PluginResultItem,
    onClick: () -> Unit,
    defaultHeightDp: Int = 40,
    backgroundColor: Color = Color.Unspecified,
    textColor: Color = Color.Unspecified,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val isLightTheme =
        (backgroundColor.red + backgroundColor.green + backgroundColor.blue) / 3f > 0.5f
    val buttonBackgroundColor = if (isLightTheme) Color.White.copy(alpha = 0.8f)
    else Color.LightGray.copy(alpha = 0.15f)
    val contentColor = if (isLightTheme) Color.Black else textColor

    Box(
        modifier = modifier
            .height(defaultHeightDp.dp)
            .then(
                if (emojiItem.imageUrl != null) Modifier.aspectRatio(1f)
                else Modifier.fillMaxWidth()
            )
            .clip(RoundedCornerShape(4.dp))
            .background(buttonBackgroundColor)
            .tolerantClick(onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 2.dp),
        contentAlignment = Alignment.Center
    ) {
        if (emojiItem.imageUrl != null) {
            AsyncImage(
                model = ImageRequest.Builder(context)
                    .data(emojiItem.imageUrl)
                    // 高频网格滚动场景：关闭渐显动画，降低加载突发期的重绘压力
                    .crossfade(false)
                    .build(),
                contentDescription = emojiItem.text,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(2.dp),
                contentScale = ContentScale.Fit
            )
        } else {
            Text(
                text = emojiItem.text,
                fontSize = 12.sp,
                color = contentColor,
                textAlign = TextAlign.Center,
                maxLines = 2,
                softWrap = true,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
