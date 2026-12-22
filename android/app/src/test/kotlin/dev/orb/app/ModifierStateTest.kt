package dev.orb.app

import dev.orb.gliff.GliffKeyMapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModifierStateTest {
    @Test
    fun latchLockAndReleaseTransitionsEmitExactEvents() {
        val events = mutableListOf<Pair<Long, Boolean>>()
        val mods = ModifierState { code, pressed -> events.add(code to pressed) }

        assertEquals(StickyKeyState.OFF, mods.stateOf(ModifierKey.CTRL))
        assertEquals(StickyKeyState.LATCHED, mods.toggle(ModifierKey.CTRL))
        assertTrue(mods.hasActiveNonShiftModifier())
        assertEquals(listOf(GliffKeyMapper.KEY_LEFTCTRL to true), events)

        // Latch consumed after one non-modifier key
        mods.consumeLatched()
        assertEquals(StickyKeyState.OFF, mods.stateOf(ModifierKey.CTRL))
        assertEquals(listOf(GliffKeyMapper.KEY_LEFTCTRL to true, GliffKeyMapper.KEY_LEFTCTRL to false), events)

        // Double tap locks across multiple keys
        mods.toggle(ModifierKey.ALT)
        assertEquals(StickyKeyState.LOCKED, mods.toggle(ModifierKey.ALT))
        mods.consumeLatched()
        assertEquals(StickyKeyState.LOCKED, mods.stateOf(ModifierKey.ALT))

        // releaseAll clears locked modifiers
        mods.releaseAll()
        assertFalse(mods.hasAnyActive())
        assertEquals(GliffKeyMapper.KEY_LEFTALT to false, events.last())
    }

    @Test
    fun sendChordReleasesStuckModifiersAndOrdersProperly() {
        val events = mutableListOf<Pair<Long, Boolean>>()
        val mods = ModifierState { code, pressed -> events.add(code to pressed) }
        mods.toggle(ModifierKey.SHIFT)
        mods.sendChord(listOf(GliffKeyMapper.KEY_LEFTCTRL), 46L) // Ctrl+C
        assertFalse(mods.hasAnyActive())
        assertEquals(
            listOf(
                GliffKeyMapper.KEY_LEFTSHIFT to true,
                GliffKeyMapper.KEY_LEFTSHIFT to false,
                GliffKeyMapper.KEY_LEFTCTRL to true,
                46L to true,
                46L to false,
                GliffKeyMapper.KEY_LEFTCTRL to false,
            ),
            events,
        )
    }
}
