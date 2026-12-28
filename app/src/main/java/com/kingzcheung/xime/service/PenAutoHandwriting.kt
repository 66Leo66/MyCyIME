package com.kingzcheung.xime.service

/**
 * 拔笔/插笔、用笔/手指点输入框时进出手写板。规则：
 * - 进手写用「临时手写」（KeyboardViewModel.enterTemporaryHandwriting）：它记着进之前的页面和键盘（小鹤、九键、14 键、自建……），
 *   退出时原样放回，不会一律回 26 键。
 * - 只关自己开的：用户自己打开的手写板（手写方案、工具栏手写）插笔时不动；自动开的手写板用户自己退了，就不再管它。
 * - 键盘没弹出（没有输入框聚焦）时只记下，下次弹出再做（[pending]）。
 * - 用笔点输入框只在系统告诉我们（Android 14 起）时有用；手指点输入框只在笔插着或没有笔槽时退回，笔拔着时还在手写。
 * - 号码、日期、密码框不自动进手写（[Host.fieldAcceptsHandwriting]）。
 */
internal class PenAutoHandwriting(private val host: Host) {
    interface Host {
        /** 设置「拔出笔自动手写」开着。 */
        val enabled: Boolean
        /** 键盘这会儿显示着。 */
        fun keyboardShown(): Boolean
        /** 这个输入框适合手写（普通文字框；不是密码、号码、日期）。 */
        fun fieldAcceptsHandwriting(): Boolean
        /** 手写板开着（不管谁开的）。 */
        fun inHandwriting(): Boolean
        /** 进手写板，记住现在的键盘；进不了（模型没装、语言不能手写）返回 false，不弹提示、不跳页。 */
        fun enterHandwriting(): Boolean
        /** 退出临时手写，回到进之前的键盘。 */
        fun leaveHandwriting()
    }

    /** 三星笔槽：true 拔出、false 插着、null 不知道（没有笔槽的手机、外接笔的平板）。 */
    var penOut: Boolean? = null
        private set

    /** 手写板是这里自动打开的；只关自己开的。 */
    var enteredByPen = false
        private set

    /** 键盘没弹出时记下的：下次弹出时进（true）/退（false）手写。 */
    var pending: Boolean? = null
        private set

    /** 笔槽广播。[initial]：注册时系统补发的上一次状态（粘性广播），只记不做。 */
    fun onPenSlot(out: Boolean, initial: Boolean) {
        val previous = penOut
        penOut = out
        if (initial || previous == out) return
        want(out)
    }

    /** 系统告诉我们这个输入框是用什么点开的（Android 14 起，onUpdateEditorToolType，在键盘弹出之前）。 */
    fun onEditorToolType(stylus: Boolean) {
        when {
            stylus -> want(true)
            // 笔还拔着：手指点一下输入框不算放下笔。
            penOut != true -> want(false)
        }
    }

    /** 键盘弹出（onStartInputView）。 */
    fun onKeyboardShown() {
        // 自动开的手写板已经不在了（用户自己退了、换了方案、这个框不让手写）：以后插笔不再动键盘。
        if (enteredByPen && !host.inHandwriting()) enteredByPen = false
        val wanted = pending ?: return
        pending = null
        want(wanted)
    }

    private fun want(handwriting: Boolean) {
        if (!host.enabled) {
            pending = null
            return
        }
        if (!host.keyboardShown()) {
            pending = when {
                handwriting -> true
                enteredByPen -> false
                else -> null
            }
            return
        }
        pending = null
        if (handwriting) {
            if (!host.inHandwriting() && host.fieldAcceptsHandwriting() && host.enterHandwriting()) enteredByPen = true
        } else if (enteredByPen) {
            enteredByPen = false
            if (host.inHandwriting()) host.leaveHandwriting()
        }
    }
}
