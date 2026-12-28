package com.kingzcheung.xime.ui.keyboard

import android.content.res.AssetManager
import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontFamily
import java.util.concurrent.ConcurrentHashMap

/**
 * 手机字体没有字形的汉字，候选里用内置补字字体画（他 12-14「biang 打不出来」：词库早有 𰻝 biang，
 * 三星等手机的系统字体没有扩展 G 区，候选是方框，等于打不出）。
 *
 * - 只换真缺字形的那几个字：先看候选字体（用户选的或系统默认，含系统回退链）有没有，有就照旧，一个像素不变。
 * - 绝大多数候选没有补充平面的字，[mayNeed] 直接返回 false，不查字体、不建 AnnotatedString。
 * - 字体 assets/cyime_han_ext.ttf 由 tools/fonts/build_han_ext_font.py 从遍黑体（SIL OFL 1.1）取主词库里
 *   扩展 B 区以后的字和它们的简繁对应字做成；主词库里这类字缺一个，Gradle 缺字门禁就构建失败。
 * - 上屏以后在对方应用里怎么显示归那个应用的字体，输入法管不到。
 */
internal object ExtHanGlyphs {
    // 放在 assets 根目录：单测里 assets 在 classpath 上，多一个 fonts/ 目录会顶掉 Robolectric 自带的系统字体。
    const val FONT_ASSET = "cyime_han_ext.ttf"

    @Volatile private var assets: AssetManager? = null
    @Volatile private var family: FontFamily? = null
    @Volatile private var familyFailed = false
    @Volatile private var checkedWith: Typeface? = null
    private val lacking = ConcurrentHashMap<Int, Boolean>()

    fun initialize(assetManager: AssetManager) {
        assets = assetManager
    }

    /** 补充平面（扩展 B–J）和 URO 末尾后加的字才可能缺字形。 */
    fun mayNeed(text: CharSequence): Boolean {
        for (c in text) if (Character.isHighSurrogate(c) || c in '龦'..'鿿') return true
        return false
    }

    /** [text] 里 [lacks] 为真的字所在的 UTF-16 区间（相邻的合成一段）。 */
    internal fun missingRanges(text: String, lacks: (Int) -> Boolean): List<IntRange> {
        val out = ArrayList<IntRange>(1)
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val next = i + Character.charCount(cp)
            if ((cp >= 0x20000 || cp in 0x9FA6..0x9FFF) && lacks(cp)) {
                val last = out.lastOrNull()
                if (last != null && last.last + 1 == i) out[out.size - 1] = last.first until next else out += i until next
            }
            i = next
        }
        return out
    }

    private fun lacks(cp: Int): Boolean {
        val typeface = AppFonts.candidateTypeface
        if (checkedWith !== typeface) {
            lacking.clear()
            checkedWith = typeface
        }
        return lacking.getOrPut(cp) {
            runCatching { !Paint().apply { this.typeface = typeface }.hasGlyph(String(Character.toChars(cp))) }.getOrDefault(false)
        }
    }

    private fun fontFamily(): FontFamily? {
        family?.let { return it }
        if (familyFailed) return null
        val manager = assets ?: return null
        return runCatching { FontFamily(Typeface.createFromAsset(manager, FONT_ASSET)) }
            .onFailure { familyFailed = true }
            .getOrNull()?.also { family = it }
    }

    fun styled(text: String): AnnotatedString = styled(AnnotatedString(text))

    /** 在 [text] 已有样式上，给缺字形的字加补字字体；没有要补的原样返回。 */
    fun styled(text: AnnotatedString): AnnotatedString {
        if (!mayNeed(text.text)) return text
        val ranges = missingRanges(text.text, ::lacks)
        if (ranges.isEmpty()) return text
        val font = fontFamily() ?: return text
        return AnnotatedString.Builder(text).apply {
            // 后加的样式盖过前面的 fontFamily（候选字体、展开候选里的 SpanStyle）。
            ranges.forEach { addStyle(SpanStyle(fontFamily = font), it.first, it.last + 1) }
        }.toAnnotatedString()
    }
}
