package dev.orb.app

import dev.orb.gliff.GliffKeyMapper

enum class StickyKeyState { OFF, LATCHED, LOCKED }

enum class ModifierKey(val label: String, val evdevCode: Long) {
    CTRL("Ctrl", GliffKeyMapper.KEY_LEFTCTRL),
    ALT("Alt", GliffKeyMapper.KEY_LEFTALT),
    SUPER("Super", GliffKeyMapper.KEY_LEFTMETA),
    SHIFT("Shift", GliffKeyMapper.KEY_LEFTSHIFT),
}

/**
 * Pure modifier latch/lock state machine.
 *
 * - Single tap: OFF -> LATCHED (sends key-down; auto-releases after next non-modifier key)
 * - Tap while LATCHED: LATCHED -> LOCKED (stays held across multiple keys)
 * - Tap while LOCKED: LOCKED -> OFF (sends key-up)
 * - `releaseAll()`: releases EVERY active modifier immediately (call on keyboard hide,
 *   focus.changed, disconnect, ON_STOP, and agent takeover).
 */
class ModifierState(
    private val onKeyTransition: (evdevCode: Long, pressed: Boolean) -> Unit,
) {
    private val states = ModifierKey.entries.associateWith { StickyKeyState.OFF }.toMutableMap()

    fun stateOf(key: ModifierKey): StickyKeyState = states[key] ?: StickyKeyState.OFF

    fun snapshot(): Map<ModifierKey, StickyKeyState> = states.toMap()

    fun hasActiveNonShiftModifier(): Boolean =
        stateOf(ModifierKey.CTRL) != StickyKeyState.OFF ||
            stateOf(ModifierKey.ALT) != StickyKeyState.OFF ||
            stateOf(ModifierKey.SUPER) != StickyKeyState.OFF

    fun hasAnyActive(): Boolean = states.values.any { it != StickyKeyState.OFF }

    fun toggle(key: ModifierKey): StickyKeyState {
        val current = stateOf(key)
        val next = when (current) {
            StickyKeyState.OFF -> {
                onKeyTransition(key.evdevCode, true)
                StickyKeyState.LATCHED
            }
            StickyKeyState.LATCHED -> StickyKeyState.LOCKED
            StickyKeyState.LOCKED -> {
                onKeyTransition(key.evdevCode, false)
                StickyKeyState.OFF
            }
        }
        states[key] = next
        return next
    }

    /** Call after dispatching a non-modifier key press+release to clear one-shot latched modifiers. */
    fun consumeLatched() {
        for (key in ModifierKey.entries) {
            if (states[key] == StickyKeyState.LATCHED) {
                states[key] = StickyKeyState.OFF
                onKeyTransition(key.evdevCode, false)
            }
        }
    }

    /** Sends key-up for every held/latched/locked modifier and resets all to OFF. */
    fun releaseAll() {
        for (key in ModifierKey.entries) {
            if (states[key] != StickyKeyState.OFF) {
                states[key] = StickyKeyState.OFF
                onKeyTransition(key.evdevCode, false)
            }
        }
    }

    /** Sends a quick chord (press mods -> press/release target -> release mods), leaving sticky state clean. */
    fun sendChord(mods: List<Long>, targetKey: Long) {
        releaseAll()
        mods.forEach { onKeyTransition(it, true) }
        onKeyTransition(targetKey, true)
        onKeyTransition(targetKey, false)
        mods.asReversed().forEach { onKeyTransition(it, false) }
    }
}
