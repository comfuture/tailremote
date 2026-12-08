package com.tailremote.android.input

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Applies the viewer's keyboard to Android.
 *
 * Android does not let apps inject raw key events, so keys are delivered three ways:
 *  - navigation keys become global actions (Escape = Back, Meta = Home, Alt/Meta+Tab = Recents);
 *  - on Android 13+ the accessibility input-method connection types into the focused editor
 *    exactly like a keyboard (text, editing keys, Ctrl shortcuts);
 *  - on older releases the focused editable node is edited directly (set text / selection).
 */
class KeyInjector(private val service: AccessibilityService) {

    private val held = HashSet<Int>()
    private var metaChord = false
    private val charMap: KeyCharacterMap by lazy { KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD) }

    fun key(code: String, down: Boolean, modifiers: Int = 0) {
        val keyCode = keyCodeFor(code) ?: return
        if (down) held += keyCode else held -= keyCode

        when (keyCode) {
            KeyEvent.KEYCODE_META_LEFT, KeyEvent.KEYCODE_META_RIGHT -> {
                if (down) metaChord = false
                else if (!metaChord) service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                return
            }
            KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT,
            KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_CTRL_RIGHT,
            KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_ALT_RIGHT -> return
        }
        metaChord = true
        var meta = metaState()
        // The viewer reports Caps Lock as a flag; it is a toggle, not a key we see held.
        if (modifiers and MODIFIER_CAPS_LOCK != 0) meta = meta or KeyEvent.META_CAPS_LOCK_ON
        if (meta and KeyEvent.META_META_ON != 0 && keyCode in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z) {
            // Cmd+C / Cmd+V from a Mac viewer mean Ctrl+C / Ctrl+V on Android.
            meta = (meta and (KeyEvent.META_META_ON or KeyEvent.META_META_LEFT_ON or KeyEvent.META_META_RIGHT_ON).inv()) or
                KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        }

        if (globalKey(keyCode, meta, down)) return

        if (Build.VERSION.SDK_INT >= 33 && typeWithInputMethod(keyCode, meta, down)) return
        if (down) editFocusedNode(keyCode, meta)
    }

    fun text(text: String) {
        if (text.isEmpty()) return
        if (Build.VERSION.SDK_INT >= 33) {
            val connection = service.inputMethod?.currentInputConnection
            if (connection != null) {
                connection.commitText(text, 1, null)
                return
            }
        }
        insertIntoFocusedNode(text)
    }

    fun release() {
        held.clear()
        metaChord = false
    }

    private fun globalKey(keyCode: Int, meta: Int, down: Boolean): Boolean {
        val action = when {
            keyCode == KeyEvent.KEYCODE_ESCAPE || keyCode == KeyEvent.KEYCODE_BACK ->
                AccessibilityService.GLOBAL_ACTION_BACK
            keyCode == KeyEvent.KEYCODE_HOME -> AccessibilityService.GLOBAL_ACTION_HOME
            keyCode == KeyEvent.KEYCODE_APP_SWITCH -> AccessibilityService.GLOBAL_ACTION_RECENTS
            keyCode == KeyEvent.KEYCODE_TAB && meta and (KeyEvent.META_ALT_ON or KeyEvent.META_META_ON) != 0 ->
                AccessibilityService.GLOBAL_ACTION_RECENTS
            else -> 0
        }
        if (action != 0) {
            if (down) service.performGlobalAction(action)
            return true
        }
        val volume = when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> AudioManager.ADJUST_RAISE
            KeyEvent.KEYCODE_VOLUME_DOWN -> AudioManager.ADJUST_LOWER
            KeyEvent.KEYCODE_VOLUME_MUTE -> AudioManager.ADJUST_TOGGLE_MUTE
            else -> return false
        }
        if (down) {
            val audio = service.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, volume, AudioManager.FLAG_SHOW_UI)
        }
        return true
    }

    @android.annotation.TargetApi(33)
    private fun typeWithInputMethod(keyCode: Int, meta: Int, down: Boolean): Boolean {
        val connection = service.inputMethod?.currentInputConnection ?: return false
        val shortcut = meta and (KeyEvent.META_CTRL_ON or KeyEvent.META_ALT_ON or KeyEvent.META_META_ON) != 0
        if (!shortcut) {
            // Commit printable characters as text: every editor accepts it, key events not always.
            val ch = charMap.get(keyCode, meta and (KeyEvent.META_SHIFT_ON or KeyEvent.META_CAPS_LOCK_ON))
            if (ch != 0 && ch and KeyCharacterMap.COMBINING_ACCENT == 0 && !Character.isISOControl(ch)) {
                if (down) connection.commitText(String(Character.toChars(ch)), 1, null)
                return true
            }
        }
        val now = SystemClock.uptimeMillis()
        connection.sendKeyEvent(
            KeyEvent(
                now, now, if (down) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP, keyCode, 0, meta,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, KeyEvent.FLAG_SOFT_KEYBOARD or KeyEvent.FLAG_KEEP_TOUCH_MODE,
            ),
        )
        return true
    }

    // ---- Fallback for Android 8-12: edit the focused text field through its accessibility node ----

    private fun focusedEditable(): AccessibilityNodeInfo? =
        service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }

    private fun currentText(node: AccessibilityNodeInfo): String =
        if (node.isShowingHintText) "" else node.text?.toString().orEmpty()

    private fun setText(node: AccessibilityNodeInfo, text: String, cursor: Int) {
        node.performAction(
            AccessibilityNodeInfo.ACTION_SET_TEXT,
            Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) },
        )
        select(node, cursor, cursor)
    }

    private fun select(node: AccessibilityNodeInfo, start: Int, end: Int) {
        node.performAction(
            AccessibilityNodeInfo.ACTION_SET_SELECTION,
            Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, end)
            },
        )
    }

    private fun insertIntoFocusedNode(insert: String) {
        val node = focusedEditable() ?: return
        val text = currentText(node)
        val (start, end) = selection(node, text)
        setText(node, text.substring(0, start) + insert + text.substring(end), start + insert.length)
    }

    private fun selection(node: AccessibilityNodeInfo, text: String): Pair<Int, Int> {
        val a = node.textSelectionStart
        val b = node.textSelectionEnd
        if (a < 0 || b < 0) return text.length to text.length
        return minOf(a, b).coerceIn(0, text.length) to maxOf(a, b).coerceIn(0, text.length)
    }

    private fun editFocusedNode(keyCode: Int, meta: Int) {
        val node = focusedEditable() ?: return
        val text = currentText(node)
        val (start, end) = selection(node, text)
        val ctrl = meta and (KeyEvent.META_CTRL_ON or KeyEvent.META_META_ON) != 0
        if (ctrl) {
            when (keyCode) {
                KeyEvent.KEYCODE_A -> select(node, 0, text.length)
                KeyEvent.KEYCODE_C -> node.performAction(AccessibilityNodeInfo.ACTION_COPY)
                KeyEvent.KEYCODE_X -> node.performAction(AccessibilityNodeInfo.ACTION_CUT)
                KeyEvent.KEYCODE_V -> node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            }
            return
        }
        when (keyCode) {
            KeyEvent.KEYCODE_DEL -> when {
                start != end -> setText(node, text.removeRange(start, end), start)
                start > 0 -> {
                    val from = text.offsetByCodePoints(start, -1)
                    setText(node, text.removeRange(from, start), from)
                }
            }
            KeyEvent.KEYCODE_FORWARD_DEL -> when {
                start != end -> setText(node, text.removeRange(start, end), start)
                start < text.length -> setText(node, text.removeRange(start, text.offsetByCodePoints(start, 1)), start)
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> (if (start != end) start else maxOf(0, start - 1)).let { select(node, it, it) }
            KeyEvent.KEYCODE_DPAD_RIGHT -> (if (start != end) end else minOf(text.length, end + 1)).let { select(node, it, it) }
            KeyEvent.KEYCODE_MOVE_HOME -> select(node, 0, 0)
            KeyEvent.KEYCODE_MOVE_END -> select(node, text.length, text.length)
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                val imeEnter = if (Build.VERSION.SDK_INT >= 30) {
                    node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                } else {
                    false
                }
                if (!imeEnter && node.isMultiLine) insertIntoFocusedNode("\n")
            }
            else -> {
                val ch = charMap.get(keyCode, meta and (KeyEvent.META_SHIFT_ON or KeyEvent.META_CAPS_LOCK_ON))
                if (ch != 0 && ch and KeyCharacterMap.COMBINING_ACCENT == 0 && !Character.isISOControl(ch)) {
                    insertIntoFocusedNode(String(Character.toChars(ch)))
                }
            }
        }
    }

    private fun metaState(): Int {
        var meta = 0
        for (code in held) {
            meta = meta or when (code) {
                KeyEvent.KEYCODE_SHIFT_LEFT -> KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
                KeyEvent.KEYCODE_SHIFT_RIGHT -> KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_RIGHT_ON
                KeyEvent.KEYCODE_CTRL_LEFT -> KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
                KeyEvent.KEYCODE_CTRL_RIGHT -> KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_RIGHT_ON
                KeyEvent.KEYCODE_ALT_LEFT -> KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
                KeyEvent.KEYCODE_ALT_RIGHT -> KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON
                KeyEvent.KEYCODE_META_LEFT -> KeyEvent.META_META_ON or KeyEvent.META_META_LEFT_ON
                KeyEvent.KEYCODE_META_RIGHT -> KeyEvent.META_META_ON or KeyEvent.META_META_RIGHT_ON
                else -> 0
            }
        }
        return meta
    }

    /** Maps a W3C `KeyboardEvent.code` (what the browser viewer sends) to an Android key code. */
    private fun keyCodeFor(code: String): Int? {
        if (code.length == 4 && code.startsWith("Key") && code[3] in 'A'..'Z') return KeyEvent.KEYCODE_A + (code[3] - 'A')
        if (code.length == 6 && code.startsWith("Digit") && code[5] in '0'..'9') return KeyEvent.KEYCODE_0 + (code[5] - '0')
        if (code.length == 7 && code.startsWith("Numpad") && code[6] in '0'..'9') return KeyEvent.KEYCODE_NUMPAD_0 + (code[6] - '0')
        if (code.length in 2..3 && code[0] == 'F') {
            val n = code.substring(1).toIntOrNull()
            if (n != null && n in 1..12) return KeyEvent.KEYCODE_F1 + n - 1
        }
        return KEYS[code]
    }

    private companion object {
        /** Bit the web viewer sets in a key event's `modifiers` while Caps Lock is on. */
        private const val MODIFIER_CAPS_LOCK = 16
        val KEYS = mapOf(
            "Enter" to KeyEvent.KEYCODE_ENTER, "NumpadEnter" to KeyEvent.KEYCODE_NUMPAD_ENTER,
            "Space" to KeyEvent.KEYCODE_SPACE, "Tab" to KeyEvent.KEYCODE_TAB,
            "Escape" to KeyEvent.KEYCODE_ESCAPE, "Backspace" to KeyEvent.KEYCODE_DEL,
            "Delete" to KeyEvent.KEYCODE_FORWARD_DEL, "Insert" to KeyEvent.KEYCODE_INSERT,
            "Home" to KeyEvent.KEYCODE_MOVE_HOME, "End" to KeyEvent.KEYCODE_MOVE_END,
            "PageUp" to KeyEvent.KEYCODE_PAGE_UP, "PageDown" to KeyEvent.KEYCODE_PAGE_DOWN,
            "ArrowLeft" to KeyEvent.KEYCODE_DPAD_LEFT, "ArrowRight" to KeyEvent.KEYCODE_DPAD_RIGHT,
            "ArrowUp" to KeyEvent.KEYCODE_DPAD_UP, "ArrowDown" to KeyEvent.KEYCODE_DPAD_DOWN,
            "CapsLock" to KeyEvent.KEYCODE_CAPS_LOCK, "NumLock" to KeyEvent.KEYCODE_NUM_LOCK,
            "ShiftLeft" to KeyEvent.KEYCODE_SHIFT_LEFT, "ShiftRight" to KeyEvent.KEYCODE_SHIFT_RIGHT,
            "ControlLeft" to KeyEvent.KEYCODE_CTRL_LEFT, "ControlRight" to KeyEvent.KEYCODE_CTRL_RIGHT,
            "AltLeft" to KeyEvent.KEYCODE_ALT_LEFT, "AltRight" to KeyEvent.KEYCODE_ALT_RIGHT,
            "MetaLeft" to KeyEvent.KEYCODE_META_LEFT, "MetaRight" to KeyEvent.KEYCODE_META_RIGHT,
            "Comma" to KeyEvent.KEYCODE_COMMA, "Period" to KeyEvent.KEYCODE_PERIOD,
            "Slash" to KeyEvent.KEYCODE_SLASH, "Semicolon" to KeyEvent.KEYCODE_SEMICOLON,
            "Quote" to KeyEvent.KEYCODE_APOSTROPHE, "BracketLeft" to KeyEvent.KEYCODE_LEFT_BRACKET,
            "BracketRight" to KeyEvent.KEYCODE_RIGHT_BRACKET, "Backslash" to KeyEvent.KEYCODE_BACKSLASH,
            "Minus" to KeyEvent.KEYCODE_MINUS, "Equal" to KeyEvent.KEYCODE_EQUALS,
            "Backquote" to KeyEvent.KEYCODE_GRAVE,
            "NumpadAdd" to KeyEvent.KEYCODE_NUMPAD_ADD, "NumpadSubtract" to KeyEvent.KEYCODE_NUMPAD_SUBTRACT,
            "NumpadMultiply" to KeyEvent.KEYCODE_NUMPAD_MULTIPLY, "NumpadDivide" to KeyEvent.KEYCODE_NUMPAD_DIVIDE,
            "NumpadDecimal" to KeyEvent.KEYCODE_NUMPAD_DOT,
            "BrowserBack" to KeyEvent.KEYCODE_BACK, "BrowserHome" to KeyEvent.KEYCODE_HOME,
            "AudioVolumeUp" to KeyEvent.KEYCODE_VOLUME_UP, "AudioVolumeDown" to KeyEvent.KEYCODE_VOLUME_DOWN,
            "AudioVolumeMute" to KeyEvent.KEYCODE_VOLUME_MUTE,
            "VolumeUp" to KeyEvent.KEYCODE_VOLUME_UP, "VolumeDown" to KeyEvent.KEYCODE_VOLUME_DOWN,
            "VolumeMute" to KeyEvent.KEYCODE_VOLUME_MUTE,
        )
    }
}
