package dev.orb.app

import android.text.InputType
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ImeVideoSurfaceAndroidTest {
    @get:Rule
    val rule = createAndroidComposeRule<ImeVideoSpikeActivity>()

    @Test
    fun orbTapDoesNotLeakToSurfaceAndHandlesSpanishCompositionAndPasswordFlags() {
        rule.onNodeWithTag("floating_orb").assertIsDisplayed()
        rule.onNodeWithTag("floating_orb").performClick()

        rule.runOnIdle {
            val act = rule.activity
            assertTrue("SurfaceView must be created", act.surfaceCreated)
            assertEquals("Orb tap must be counted once", 1, act.orbTaps)
            assertEquals("Orb tap must NOT pass through to SurfaceView", 0, act.surfaceTaps)

            // Test normal Spanish composing -> single commit (no duplicate intermediate commits)
            act.committedLog.clear()
            act.imeProxyView.sensitiveContext = false
            val ic = act.imeProxyView.onCreateInputConnection(EditorInfo())
            ic.setComposingText("n", 1)
            assertEquals("No commit during composing 'n'", 0, act.committedLog.size)
            ic.setComposingText("ñ", 1)
            assertEquals("No commit during composing 'ñ'", 0, act.committedLog.size)
            ic.finishComposingText()
            assertEquals(listOf("ñ"), act.committedLog)

            ic.setComposingText("a", 1)
            ic.commitText("á", 1)
            assertEquals(listOf("ñ", "á"), act.committedLog)

            var deletes = 0
            var enters = 0
            act.imeProxyView.onDeleteBackward = { deletes += it }
            act.imeProxyView.onEditorEnter = { enters++ }
            ic.deleteSurroundingText(1, 0)
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
            assertEquals(1, deletes)
            assertEquals(1, enters)

            // Test sensitive/password EditorInfo flags
            act.imeProxyView.sensitiveContext = true
            val pwAttrs = EditorInfo()
            act.imeProxyView.onCreateInputConnection(pwAttrs)
            assertTrue((pwAttrs.inputType and InputType.TYPE_TEXT_VARIATION_PASSWORD) != 0)
            assertTrue((pwAttrs.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0)
            assertTrue((pwAttrs.imeOptions and EditorInfo.IME_FLAG_NO_EXTRACT_UI) != 0)

            // Trigger IME visibility check
            act.imeProxyView.requestFocus()
            val imm = act.getSystemService(InputMethodManager::class.java)
            imm.showSoftInput(act.imeProxyView, InputMethodManager.SHOW_IMPLICIT)
        }

        // Wait briefly for soft keyboard insets to settle and verify non-negative orb bounds above IME
        val orbBefore = rule.onNodeWithTag("floating_orb").fetchSemanticsNode().boundsInRoot
        Thread.sleep(1000)
        var imeBottom = 0
        rule.runOnIdle {
            val insets = ViewCompat.getRootWindowInsets(rule.activity.window.decorView)
            imeBottom = insets?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0
        }
        val orbAfter = rule.onNodeWithTag("floating_orb").fetchSemanticsNode().boundsInRoot
        if (imeBottom > 0) {
            val rootHeight = rule.activity.window.decorView.height.toFloat()
            assertTrue(
                "Orb bottom (${orbAfter.bottom}) must stay above IME top (${rootHeight - imeBottom})",
                orbAfter.bottom <= rootHeight - imeBottom + 4f,
            )
        } else {
            // Document if emulator IME did not raise insets in headless mode
            assertTrue("Orb stayed visible: before=$orbBefore after=$orbAfter", orbAfter.height > 0f)
        }
    }
}
