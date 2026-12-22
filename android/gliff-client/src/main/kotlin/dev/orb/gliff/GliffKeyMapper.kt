package dev.orb.gliff

import android.view.KeyEvent

/**
 * Maps Android [KeyEvent] keyCodes to Linux evdev keycodes expected by `hypr-input` / `gliff-server`
 * (evdev = XKB keycode - 8, matching `<linux/input-event-codes.h>`).
 */
object GliffKeyMapper {
    const val BTN_LEFT = 0x110L
    const val BTN_RIGHT = 0x111L
    const val BTN_MIDDLE = 0x112L

    const val KEY_ESC = 1L
    const val KEY_BACKSPACE = 14L
    const val KEY_TAB = 15L
    const val KEY_ENTER = 28L
    const val KEY_LEFTCTRL = 29L
    const val KEY_LEFTSHIFT = 42L
    const val KEY_RIGHTSHIFT = 54L
    const val KEY_LEFTALT = 56L
    const val KEY_SPACE = 57L
    const val KEY_RIGHTCTRL = 97L
    const val KEY_RIGHTALT = 100L
    const val KEY_HOME = 102L
    const val KEY_UP = 103L
    const val KEY_PAGEUP = 104L
    const val KEY_LEFT = 105L
    const val KEY_RIGHT = 106L
    const val KEY_END = 107L
    const val KEY_DOWN = 108L
    const val KEY_PAGEDOWN = 109L
    const val KEY_INSERT = 110L
    const val KEY_DELETE = 111L
    const val KEY_LEFTMETA = 125L
    const val KEY_RIGHTMETA = 126L

    private val map: Map<Int, Long> = mapOf(
        // Digits
        KeyEvent.KEYCODE_1 to 2L, KeyEvent.KEYCODE_2 to 3L, KeyEvent.KEYCODE_3 to 4L,
        KeyEvent.KEYCODE_4 to 5L, KeyEvent.KEYCODE_5 to 6L, KeyEvent.KEYCODE_6 to 7L,
        KeyEvent.KEYCODE_7 to 8L, KeyEvent.KEYCODE_8 to 9L, KeyEvent.KEYCODE_9 to 10L,
        KeyEvent.KEYCODE_0 to 11L,
        // Letters (QWERTY US evdev)
        KeyEvent.KEYCODE_Q to 16L, KeyEvent.KEYCODE_W to 17L, KeyEvent.KEYCODE_E to 18L,
        KeyEvent.KEYCODE_R to 19L, KeyEvent.KEYCODE_T to 20L, KeyEvent.KEYCODE_Y to 21L,
        KeyEvent.KEYCODE_U to 22L, KeyEvent.KEYCODE_I to 23L, KeyEvent.KEYCODE_O to 24L,
        KeyEvent.KEYCODE_P to 25L,
        KeyEvent.KEYCODE_A to 30L, KeyEvent.KEYCODE_S to 31L, KeyEvent.KEYCODE_D to 32L,
        KeyEvent.KEYCODE_F to 33L, KeyEvent.KEYCODE_G to 34L, KeyEvent.KEYCODE_H to 35L,
        KeyEvent.KEYCODE_J to 36L, KeyEvent.KEYCODE_K to 37L, KeyEvent.KEYCODE_L to 38L,
        KeyEvent.KEYCODE_Z to 44L, KeyEvent.KEYCODE_X to 45L, KeyEvent.KEYCODE_C to 46L,
        KeyEvent.KEYCODE_V to 47L, KeyEvent.KEYCODE_B to 48L, KeyEvent.KEYCODE_N to 49L,
        KeyEvent.KEYCODE_M to 50L,
        // Punctuation
        KeyEvent.KEYCODE_MINUS to 12L, KeyEvent.KEYCODE_EQUALS to 13L,
        KeyEvent.KEYCODE_LEFT_BRACKET to 26L, KeyEvent.KEYCODE_RIGHT_BRACKET to 27L,
        KeyEvent.KEYCODE_SEMICOLON to 39L, KeyEvent.KEYCODE_APOSTROPHE to 40L,
        KeyEvent.KEYCODE_GRAVE to 41L, KeyEvent.KEYCODE_BACKSLASH to 43L,
        KeyEvent.KEYCODE_COMMA to 51L, KeyEvent.KEYCODE_PERIOD to 52L,
        KeyEvent.KEYCODE_SLASH to 53L,
        // Navigation & editing
        KeyEvent.KEYCODE_ESCAPE to KEY_ESC,
        KeyEvent.KEYCODE_DEL to KEY_BACKSPACE,
        KeyEvent.KEYCODE_TAB to KEY_TAB,
        KeyEvent.KEYCODE_ENTER to KEY_ENTER,
        KeyEvent.KEYCODE_SPACE to KEY_SPACE,
        KeyEvent.KEYCODE_MOVE_HOME to KEY_HOME,
        KeyEvent.KEYCODE_MOVE_END to KEY_END,
        KeyEvent.KEYCODE_PAGE_UP to KEY_PAGEUP,
        KeyEvent.KEYCODE_PAGE_DOWN to KEY_PAGEDOWN,
        KeyEvent.KEYCODE_INSERT to KEY_INSERT,
        KeyEvent.KEYCODE_FORWARD_DEL to KEY_DELETE,
        KeyEvent.KEYCODE_DPAD_UP to KEY_UP,
        KeyEvent.KEYCODE_DPAD_DOWN to KEY_DOWN,
        KeyEvent.KEYCODE_DPAD_LEFT to KEY_LEFT,
        KeyEvent.KEYCODE_DPAD_RIGHT to KEY_RIGHT,
        // Modifiers
        KeyEvent.KEYCODE_CTRL_LEFT to KEY_LEFTCTRL,
        KeyEvent.KEYCODE_CTRL_RIGHT to KEY_RIGHTCTRL,
        KeyEvent.KEYCODE_SHIFT_LEFT to KEY_LEFTSHIFT,
        KeyEvent.KEYCODE_SHIFT_RIGHT to KEY_RIGHTSHIFT,
        KeyEvent.KEYCODE_ALT_LEFT to KEY_LEFTALT,
        KeyEvent.KEYCODE_ALT_RIGHT to KEY_RIGHTALT,
        KeyEvent.KEYCODE_META_LEFT to KEY_LEFTMETA,
        KeyEvent.KEYCODE_META_RIGHT to KEY_RIGHTMETA,
        // Function keys
        KeyEvent.KEYCODE_F1 to 59L, KeyEvent.KEYCODE_F2 to 60L,
        KeyEvent.KEYCODE_F3 to 61L, KeyEvent.KEYCODE_F4 to 62L,
        KeyEvent.KEYCODE_F5 to 63L, KeyEvent.KEYCODE_F6 to 64L,
        KeyEvent.KEYCODE_F7 to 65L, KeyEvent.KEYCODE_F8 to 66L,
        KeyEvent.KEYCODE_F9 to 67L, KeyEvent.KEYCODE_F10 to 68L,
        KeyEvent.KEYCODE_F11 to 87L, KeyEvent.KEYCODE_F12 to 88L,
        KeyEvent.KEYCODE_SYSRQ to 99L, // Print Screen
    )

    fun toEvdev(androidKeyCode: Int): Long? = map[androidKeyCode]
}
