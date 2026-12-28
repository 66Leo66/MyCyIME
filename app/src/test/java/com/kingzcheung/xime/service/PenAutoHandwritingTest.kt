package com.kingzcheung.xime.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 拔笔/插笔、用笔/手指点输入框进出手写（12-13 他：拔笔没自动切手写）。 */
class PenAutoHandwritingTest {
    private class FakeHost : PenAutoHandwriting.Host {
        override var enabled = true
        var shown = true
        var textField = true
        var handwriting = false
        var canEnter = true
        val calls = mutableListOf<String>()
        override fun keyboardShown() = shown
        override fun fieldAcceptsHandwriting() = textField
        override fun inHandwriting() = handwriting
        override fun enterHandwriting(): Boolean {
            calls += "enter"
            if (canEnter) handwriting = true
            return canEnter
        }
        override fun leaveHandwriting() { calls += "leave"; handwriting = false }
    }

    private val host = FakeHost()
    private val pen = PenAutoHandwriting(host)

    @Test fun pullingThePenOpensHandwritingAndInsertingRestores() {
        pen.onPenSlot(out = false, initial = true)
        pen.onPenSlot(out = true, initial = false)
        assertTrue(host.handwriting)
        pen.onPenSlot(out = false, initial = false)
        assertFalse(host.handwriting)
        assertEquals(listOf("enter", "leave"), host.calls)
    }

    @Test fun stickyStateOnRegisterIsOnlyRecorded() {
        pen.onPenSlot(out = true, initial = true)
        assertTrue(host.calls.isEmpty())
        assertEquals(true, pen.penOut)
    }

    @Test fun repeatedSameStateDoesNothing() {
        pen.onPenSlot(out = true, initial = false)
        host.handwriting = false // 用户自己退出了手写板
        pen.onKeyboardShown()
        pen.onPenSlot(out = true, initial = false)
        assertEquals(listOf("enter"), host.calls)
    }

    @Test fun withoutFocusedFieldItWaitsForTheKeyboard() {
        host.shown = false
        pen.onPenSlot(out = true, initial = false)
        assertTrue(host.calls.isEmpty())
        assertEquals(true, pen.pending)
        host.shown = true
        pen.onKeyboardShown()
        assertTrue(host.handwriting)
        assertNull(pen.pending)
    }

    @Test fun insertedWhileHiddenRestoresOnNextShow() {
        pen.onPenSlot(out = true, initial = false)
        host.shown = false
        pen.onPenSlot(out = false, initial = false)
        assertTrue(host.handwriting)
        host.shown = true
        pen.onKeyboardShown()
        assertFalse(host.handwriting)
    }

    @Test fun pullAndInsertWhileHiddenCancelOut() {
        host.shown = false
        pen.onPenSlot(out = true, initial = false)
        pen.onPenSlot(out = false, initial = false)
        host.shown = true
        pen.onKeyboardShown()
        assertTrue(host.calls.isEmpty())
    }

    @Test fun handwritingTheUserOpenedIsNotClosedByThePen() {
        host.handwriting = true
        pen.onPenSlot(out = true, initial = false)
        pen.onPenSlot(out = false, initial = false)
        assertTrue(host.handwriting)
        assertTrue(host.calls.isEmpty())
    }

    @Test fun userLeavingHandwritingStopsPenOwnership() {
        pen.onPenSlot(out = true, initial = false)
        host.handwriting = false
        pen.onKeyboardShown()
        assertFalse(pen.enteredByPen)
        host.handwriting = true // 用户后来自己开了手写
        pen.onPenSlot(out = false, initial = false)
        assertTrue(host.handwriting)
    }

    @Test fun stylusTapOpensFingerTapRestores() {
        pen.onEditorToolType(stylus = true)
        assertTrue(host.handwriting)
        pen.onEditorToolType(stylus = false)
        assertFalse(host.handwriting)
    }

    @Test fun fingerTapKeepsHandwritingWhilePenIsOut() {
        pen.onPenSlot(out = true, initial = false)
        pen.onEditorToolType(stylus = false)
        assertTrue(host.handwriting)
    }

    @Test fun numberAndPasswordFieldsStayOnTheKeyboard() {
        host.textField = false
        pen.onPenSlot(out = true, initial = false)
        assertFalse(host.handwriting)
        assertTrue(host.calls.isEmpty())
    }

    @Test fun missingModelQuietlyStays() {
        host.canEnter = false
        pen.onPenSlot(out = true, initial = false)
        assertFalse(pen.enteredByPen)
        pen.onPenSlot(out = false, initial = false)
        assertEquals(listOf("enter"), host.calls)
    }

    @Test fun switchOffDoesNothing() {
        host.enabled = false
        pen.onPenSlot(out = true, initial = false)
        pen.onEditorToolType(stylus = true)
        assertTrue(host.calls.isEmpty())
    }
}
