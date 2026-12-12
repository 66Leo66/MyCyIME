package com.kingzcheung.xime.ui.keyboard

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 候选行右边缘的淡出：最后 [width] 那一段里，候选逐渐淡进候选栏底色。
 *
 * 为什么要它：候选行是 `clipToBounds` 硬裁的（右边放不下的候选照常排、被栏边切掉），
 * 紧挨着的展开按钮又垫着一层实心底。于是"第三个字恰好被切在栏边"时，人眼把它读成
 * "只有两个字"，误选（用户反馈：三个字看成两个）。
 *
 * 两种画法，按候选栏是不是玻璃主题选：
 * - **纯色主题**（[color] 不透明）：直接盖一层「透明 → [color]」的渐变，颜色和主题严格一致。
 * - **玻璃/图片主题**（[color] 为 null）：底色是半透明玻璃、底下透出键盘背景图，单色盖上去一定偏色。
 *   改成离屏图层 + [BlendMode.DstOut] 擦 alpha —— 只在**这一行自己的图层**里擦，露出父节点真实的背景。
 *   （原来不建图层直接擦，会一直擦到窗口、露出 Activity 白底，就是"一直是白色半透明"那个 bug。）
 *
 * 只在右边还有内容可看时才需要淡出；调用方按需决定要不要套这一层。
 */
@Composable
internal fun Modifier.candidateEdgeFade(
    /** 候选栏在这一行的底色；玻璃/图片主题下传 null，改用离屏图层擦 alpha。 */
    color: Color?,
    /** 右边确实还有内容、需要提示时才打开。全部放得下时套上去反而会把最后一个候选也淡掉。 */
    enabled: Boolean = true,
    width: Dp = CANDIDATE_EDGE_FADE_WIDTH,
    /** 到右端时盖到多浓 / 擦到多干净；1f 是彻底盖成底色。 */
    strength: Float = 0.82f,
): Modifier {
    if (!enabled || strength <= 0f || width <= 0.dp) return this
    if (color != null && color.alpha <= 0f) return this
    val amount = strength.coerceIn(0f, 1f)
    // 玻璃/图片主题要先建离屏图层，DstOut 才只擦这一行自己。
    val layer = if (color == null) Modifier.graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
        else Modifier
    return layer.then(Modifier.candidateEdgeFadeDraw(color, width, amount))
}

/** 真正画渐变的那一层，和 [candidateEdgeFade] 分开，方便单测与阅读。 */
private fun Modifier.candidateEdgeFadeDraw(color: Color?, width: Dp, amount: Float): Modifier =
    drawWithContent {
        drawContent()
        val fade = candidateEdgeFadeWidthPx(size.width, width.toPx())
        if (fade <= 0f) return@drawWithContent
        val stops = if (color != null) arrayOf(
            0f to sameColorWithAlpha(color, 0f),
            1f to sameColorWithAlpha(color, color.alpha * amount),
        ) else arrayOf(
            0f to Color.Black.copy(alpha = 0f),
            1f to Color.Black.copy(alpha = amount),
        )
        drawRect(
            brush = Brush.horizontalGradient(colorStops = stops, startX = size.width - fade, endX = size.width),
            topLeft = Offset(size.width - fade, 0f),
            size = Size(fade, size.height),
            blendMode = if (color == null) BlendMode.DstOut else BlendMode.SrcOver,
        )
    }

/** 同色换 alpha：保留色相，避免 [Color.Transparent] 在暗色主题里画出灰边。 */
private fun sameColorWithAlpha(color: Color, alpha: Float): Color =
    Color(color.red, color.green, color.blue, alpha.coerceIn(0f, 1f))

/** 淡出区宽度（dp）。够盖住下一个字的起笔，又不至于把完整可见的那个字也啃掉太多。 */
internal val CANDIDATE_EDGE_FADE_WIDTH = 16.dp

/**
 * 淡出区在行内占的像素宽度。整行比 [fadeWidthPx] 还窄时按整行算，不会把淡出画到行外。
 * 纯函数，便于单测。
 */
internal fun candidateEdgeFadeWidthPx(rowWidthPx: Float, fadeWidthPx: Float): Float =
    if (!rowWidthPx.isFinite() || !fadeWidthPx.isFinite() || rowWidthPx <= 0f || fadeWidthPx <= 0f) 0f
    else fadeWidthPx.coerceAtMost(rowWidthPx)

/**
 * 淡出该不该画：只有"右边还有内容被裁着"且行内确实放得下淡出区时才画。
 * 全部候选都完整可见时套上去会把最后一个候选也淡掉，所以必须由溢出状态控制。
 */
internal fun candidateEdgeFadeVisible(enabled: Boolean, rowWidthPx: Float, fadeWidthPx: Float): Boolean =
    enabled && candidateEdgeFadeWidthPx(rowWidthPx, fadeWidthPx) > 0f

/** Padding can extend beyond the viewport while the final label is still completely readable. */
internal fun candidateTailClipped(lastIndex: Int, count: Int, itemEnd: Int, padding: Int, viewportEnd: Int): Boolean =
    lastIndex < count - 1 || itemEnd - padding > viewportEnd
