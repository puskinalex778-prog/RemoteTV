package com.tvlink.tv

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.hypot

class TvRemoteAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: TvRemoteAccessibilityService? = null
            private set
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var cursorOverlay: CursorOverlayManager? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        cursorOverlay = CursorOverlayManager(this, useAccessibilityOverlay = true)
        TvBridgeService.postLog("Служба управления Android TV подключена")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Passive listener; window tree is inspected on demand.
    }

    override fun onInterrupt() {
    }

    override fun onDestroy() {
        cursorOverlay?.destroy()
        cursorOverlay = null
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    fun handleKeyCommand(key: String): Boolean {
        return when (key.uppercase()) {
            "BACK", "ESCAPE" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "HOME" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "RECENTS" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            "NOTIFICATIONS", "MENU" -> performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
            "POWER" -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN) ||
                        performGlobalAction(GLOBAL_ACTION_POWER_DIALOG)
                } else {
                    performGlobalAction(GLOBAL_ACTION_POWER_DIALOG)
                }
            }
            "UP" -> moveFocus(View.FOCUS_UP)
            "DOWN" -> moveFocus(View.FOCUS_DOWN)
            "LEFT" -> moveFocus(View.FOCUS_LEFT)
            "RIGHT" -> moveFocus(View.FOCUS_RIGHT)
            "OK" -> performOkAction()
            "ENTER" -> performEnterAction()
            "DEL" -> performBackspace()
            "CLEAR" -> performClearField()
            "TAB" -> moveFocus(View.FOCUS_RIGHT)
            else -> false
        }
    }

    private fun moveFocus(direction: Int): Boolean {
        // If virtual cursor is active, hide it when user returns to D-Pad
        cursorOverlay?.hide()

        val root = rootInActiveWindow ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)

        // 1. Try native focusSearch first
        if (focused != null) {
            val next = focused.focusSearch(direction)
            if (next != null && next != focused) {
                if (focusNode(next)) return true
            }
        }

        // 2. Spatial search among all visible focusable/clickable nodes
        val candidates = mutableListOf<AccessibilityNodeInfo>()
        collectInteractiveNodes(root, candidates)
        if (candidates.isEmpty()) return false

        if (focused == null) {
            val first = candidates.firstOrNull() ?: return false
            return focusNode(first)
        }

        val currentRect = Rect()
        focused.getBoundsInScreen(currentRect)
        val cx = currentRect.exactCenterX()
        val cy = currentRect.exactCenterY()

        var bestNode: AccessibilityNodeInfo? = null
        var bestScore = Double.MAX_VALUE
        val rect = Rect()

        for (node in candidates) {
            if (node == focused) continue
            node.getBoundsInScreen(rect)
            if (rect.width() <= 0 || rect.height() <= 0) continue

            val nx = rect.exactCenterX()
            val ny = rect.exactCenterY()
            val dx = nx - cx
            val dy = ny - cy

            val validDirection = when (direction) {
                View.FOCUS_UP -> dy < -8f
                View.FOCUS_DOWN -> dy > 8f
                View.FOCUS_LEFT -> dx < -8f
                View.FOCUS_RIGHT -> dx > 8f
                else -> false
            }
            if (!validDirection) continue

            val primary = when (direction) {
                View.FOCUS_UP, View.FOCUS_DOWN -> abs(dy).toDouble()
                else -> abs(dx).toDouble()
            }
            val secondary = when (direction) {
                View.FOCUS_UP, View.FOCUS_DOWN -> abs(dx).toDouble()
                else -> abs(dy).toDouble()
            }
            // Prefer aligned widgets in the same column/row
            val score = primary + secondary * 2.4 + hypot(dx.toDouble(), dy.toDouble()) * 0.1
            if (score < bestScore) {
                bestScore = score
                bestNode = node
            }
        }

        if (bestNode != null && focusNode(bestNode)) {
            return true
        }

        // 3. Fallback: scroll scrollable container if reached edge
        val scrollable = findScrollableAncestor(focused) ?: findFirstScrollable(root)
        if (scrollable != null) {
            val scrollAction = when (direction) {
                View.FOCUS_DOWN, View.FOCUS_RIGHT -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                else -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            }
            if (scrollable.performAction(scrollAction)) {
                return true
            }
        }

        // 4. Last fallback: forward D-Pad key via IME if active
        val keyCode = when (direction) {
            View.FOCUS_UP -> KeyEvent.KEYCODE_DPAD_UP
            View.FOCUS_DOWN -> KeyEvent.KEYCODE_DPAD_DOWN
            View.FOCUS_LEFT -> KeyEvent.KEYCODE_DPAD_LEFT
            View.FOCUS_RIGHT -> KeyEvent.KEYCODE_DPAD_RIGHT
            else -> return false
        }
        return TvRemoteImeService.instance?.sendKeyCodeFromRemote(keyCode) == true
    }

    private fun focusNode(node: AccessibilityNodeInfo): Boolean {
        val ok1 = node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val ok2 = node.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS)
        return ok1 || ok2
    }

    private fun performOkAction(): Boolean {
        val overlay = cursorOverlay
        if (overlay != null && overlay.isVisible) {
            clickAtCursor(longClick = false)
            return true
        }

        val root = rootInActiveWindow ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)

        if (focused != null) {
            if (focused.isClickable && focused.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            // Try clickable parent
            var parent = focused.parent
            var depth = 0
            while (parent != null && depth < 5) {
                if (parent.isClickable && parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return true
                }
                parent = parent.parent
                depth++
            }
            // Tap center of focused bounds as fallback
            val rect = Rect()
            focused.getBoundsInScreen(rect)
            if (rect.width() > 0 && rect.height() > 0) {
                dispatchTapGesture(rect.exactCenterX(), rect.exactCenterY(), longClick = false)
                return true
            }
        }
        return TvRemoteImeService.instance?.sendKeyCodeFromRemote(KeyEvent.KEYCODE_DPAD_CENTER) == true
    }

    private fun performEnterAction(): Boolean {
        if (TvRemoteImeService.instance?.sendKeyCodeFromRemote(KeyEvent.KEYCODE_ENTER) == true) {
            return true
        }
        val editable = findFocusedEditableNode()
        if (editable != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (editable.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) {
                return true
            }
        }
        return performOkAction()
    }

    fun handleTextInput(text: String, mode: String, submit: Boolean): Boolean {
        val replaceAll = mode.equals("REPLACE", ignoreCase = true)

        // Prefer IME if active (works in browsers, WebViews, all EditTexts)
        val ime = TvRemoteImeService.instance
        if (ime != null && ime.hasActiveConnection()) {
            return ime.commitTextFromRemote(text, replaceAll, submit)
        }

        // Accessibility ACTION_SET_TEXT fallback
        val editable = findFocusedEditableNode()
        if (editable != null) {
            val currentText = extractCurrentText(editable)
            val updated = if (replaceAll) text else currentText + text
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, updated)
            }
            val ok = editable.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            if (ok && submit && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                mainHandler.postDelayed({
                    try {
                        editable.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                    } catch (_: Exception) {
                    }
                }, 120L)
            }
            return ok
        }

        // If no editable field is focused, still put text into clipboard and inform TV user
        setClipboard(text, paste = false)
        return false
    }

    fun performBackspace(): Boolean {
        val ime = TvRemoteImeService.instance
        if (ime != null && ime.hasActiveConnection()) {
            return ime.deleteCharFromRemote()
        }
        val editable = findFocusedEditableNode() ?: return false
        val current = extractCurrentText(editable)
        if (current.isEmpty()) return true
        val updated = current.dropLast(1)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, updated)
        }
        return editable.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun performClearField(): Boolean {
        val ime = TvRemoteImeService.instance
        if (ime != null && ime.hasActiveConnection()) {
            return ime.clearAllFromRemote()
        }
        val editable = findFocusedEditableNode() ?: return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
        }
        return editable.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun setClipboard(text: String, paste: Boolean): Boolean {
        val latch = CountDownLatch(1)
        var pasted = false
        mainHandler.post {
            try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("TV-Link", text))
                if (paste) {
                    val editable = findFocusedEditableNode()
                    if (editable != null) {
                        pasted = editable.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                        if (!pasted) {
                            pasted = handleTextInput(text, "APPEND", false)
                        }
                    } else if (TvRemoteImeService.instance?.hasActiveConnection() == true) {
                        pasted = TvRemoteImeService.instance?.commitTextFromRemote(text, false, false) == true
                    }
                }
                val toastMsg = if (paste && pasted) {
                    "Вставлено со смартфона"
                } else {
                    "Скопировано в буфер ТВ"
                }
                Toast.makeText(applicationContext, toastMsg, Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {
            } finally {
                latch.countDown()
            }
        }
        latch.await(1500, TimeUnit.MILLISECONDS)
        return true
    }

    fun getClipboardText(): String {
        val latch = CountDownLatch(1)
        var result = ""
        mainHandler.post {
            try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = cm.primaryClip
                if (clip != null && clip.itemCount > 0) {
                    result = clip.getItemAt(0).coerceToText(applicationContext)?.toString() ?: ""
                }
            } catch (_: Exception) {
            } finally {
                latch.countDown()
            }
        }
        latch.await(1500, TimeUnit.MILLISECONDS)
        return result
    }

    fun moveCursor(dx: Float, dy: Float) {
        cursorOverlay?.moveBy(dx, dy)
    }

    fun clickAtCursor(longClick: Boolean) {
        val overlay = cursorOverlay ?: return
        overlay.showClickFeedback()
        dispatchTapGesture(overlay.cursorX, overlay.cursorY, longClick)
    }

    fun scrollAtCursor(dy: Float) {
        val overlay = cursorOverlay ?: return
        val x = overlay.cursorX.coerceAtLeast(100f)
        val y = overlay.cursorY.coerceAtLeast(250f)
        val startY = y
        val endY = (y + dy).coerceIn(80f, 2000f)
        if (abs(endY - startY) < 10f) return
        val path = Path().apply {
            moveTo(x, startY)
            lineTo(x, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 180L)
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    fun hideCursor() {
        cursorOverlay?.hide()
    }

    private fun dispatchTapGesture(x: Float, y: Float, longClick: Boolean) {
        val tx = x.coerceAtLeast(1f)
        val ty = y.coerceAtLeast(1f)
        val path = Path().apply {
            moveTo(tx, ty)
            lineTo(tx + 0.5f, ty + 0.5f)
        }
        val duration = if (longClick) 650L else 60L
        val stroke = GestureDescription.StrokeDescription(path, 0L, duration)
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    private fun findFocusedEditableNode(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val inputFocused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (inputFocused != null && inputFocused.isEditable) {
            return inputFocused
        }
        return findFirstEditableRecursive(root)
    }

    private fun findFirstEditableRecursive(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable && node.isFocused) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findFirstEditableRecursive(child)
            if (found != null) return found
        }
        if (node.isEditable && node.isVisibleToUser) return node
        return null
    }

    private fun extractCurrentText(node: AccessibilityNodeInfo): String {
        val raw = node.text?.toString() ?: return ""
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val hint = node.hintText?.toString()
            if (!hint.isNullOrEmpty() && raw == hint) {
                return ""
            }
        }
        return raw
    }

    private fun collectInteractiveNodes(
        node: AccessibilityNodeInfo,
        out: MutableList<AccessibilityNodeInfo>
    ) {
        if (!node.isVisibleToUser) return
        if ((node.isFocusable || node.isClickable) && node.isEnabled) {
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.width() > 4 && r.height() > 4) {
                out.add(node)
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectInteractiveNodes(child, out)
        }
    }

    private fun findScrollableAncestor(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        var cur = node
        var depth = 0
        while (cur != null && depth < 12) {
            if (cur.isScrollable) return cur
            cur = cur.parent
            depth++
        }
        return null
    }

    private fun findFirstScrollable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isScrollable && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findFirstScrollable(child)
            if (found != null) return found
        }
        return null
    }
}
