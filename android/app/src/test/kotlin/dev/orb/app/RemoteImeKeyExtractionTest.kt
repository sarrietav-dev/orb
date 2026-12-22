package dev.orb.app

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteImeKeyExtractionTest {
    @Test
    fun extractsPrintableSymbolsAndUnicodeCharacters() {
        for (ch in listOf('.', ',', '/', ':', '@', '!', '?', '-', '_', 'ñ', '¿')) {
            assertEquals(
                "Expected '$ch' to be extracted",
                ch.toString(),
                RemoteImeProxyView.extractPrintableText(
                    action = KeyEvent.ACTION_DOWN,
                    unicodeChar = ch.code,
                    characters = null,
                    hasNonShiftModifier = false,
                ),
            )
        }
    }

    @Test
    @Suppress("DEPRECATION")
    fun extractsActionMultipleCharacters() {
        assertEquals(
            ".com",
            RemoteImeProxyView.extractPrintableText(
                action = KeyEvent.ACTION_MULTIPLE,
                unicodeChar = 0,
                characters = ".com",
                hasNonShiftModifier = false,
            ),
        )
    }

    @Test
    fun ignoresShortcutsControlCharsAndEmptyUnicode() {
        assertNull(
            RemoteImeProxyView.extractPrintableText(
                action = KeyEvent.ACTION_DOWN,
                unicodeChar = '.'.code,
                characters = null,
                hasNonShiftModifier = true,
            ),
        )
        assertNull(
            RemoteImeProxyView.extractPrintableText(
                action = KeyEvent.ACTION_DOWN,
                unicodeChar = '\n'.code,
                characters = null,
                hasNonShiftModifier = false,
            ),
        )
        assertNull(
            RemoteImeProxyView.extractPrintableText(
                action = KeyEvent.ACTION_DOWN,
                unicodeChar = '\t'.code,
                characters = null,
                hasNonShiftModifier = false,
            ),
        )
        assertNull(
            RemoteImeProxyView.extractPrintableText(
                action = KeyEvent.ACTION_DOWN,
                unicodeChar = 0,
                characters = null,
                hasNonShiftModifier = false,
            ),
        )
    }

    @Test
    fun classifiesPrintableKeyUpOnlyWithoutNonShiftModifier() {
        assertTrue(RemoteImeProxyView.isPrintableKeyUp(KeyEvent.ACTION_UP, '.'.code, hasNonShiftModifier = false))
        assertFalse(RemoteImeProxyView.isPrintableKeyUp(KeyEvent.ACTION_UP, '.'.code, hasNonShiftModifier = true))
        assertFalse(RemoteImeProxyView.isPrintableKeyUp(KeyEvent.ACTION_DOWN, '.'.code, hasNonShiftModifier = false))
        assertFalse(RemoteImeProxyView.isPrintableKeyUp(KeyEvent.ACTION_UP, '\n'.code, hasNonShiftModifier = false))
        assertFalse(RemoteImeProxyView.isPrintableKeyUp(KeyEvent.ACTION_UP, 0, hasNonShiftModifier = false))
    }
}
