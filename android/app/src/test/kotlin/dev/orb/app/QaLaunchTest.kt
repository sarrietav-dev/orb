package dev.orb.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QaLaunchTest {
    @Test
    fun onlyTheQaAliasMayPassIntentExtras() {
        assertTrue(QaLaunch.isAllowed("dev.orb.app.QaLaunchActivity"))
        assertFalse(QaLaunch.isAllowed("dev.orb.app.MainActivity"))
        assertFalse(QaLaunch.isAllowed(null))
        assertFalse(QaLaunch.isAllowed(""))
        assertFalse(QaLaunch.isAllowed("evil.QaLaunchActivity"))
    }
}
