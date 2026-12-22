package dev.orb.gliff

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SpsVuiPatcherTest {
    private fun loadFirstSpsFromFixture(fileName: String): ByteArray {
        val candidates = listOf(
            File("src/androidTest/assets/gliff/$fileName"),
            File("android/gliff-client/src/androidTest/assets/gliff/$fileName"),
        )
        val file = candidates.firstOrNull { it.exists() }
            ?: error("Fixture not found: $fileName (cwd=${File(".").absolutePath})")
        val bytes = file.readBytes()
        val nals = GliffAvcDecoder.splitAnnexB(bytes)
        val sps = nals.firstOrNull { it.type == 7 } ?: error("No SPS found in $fileName")
        return bytes.copyOfRange(sps.startWithPrefix, sps.end)
    }

    @Test
    fun patchesGpuSpsWithoutVuiToZeroReorder() {
        val rawSps = loadFirstSpsFromFixture("live-single420-gpu.bin")
        val before = SpsVuiPatcher.inspectSpsNal(rawSps)
        assertNotNull(before)
        assertEquals(100, before!!.profileIdc)
        assertEquals(51, before.levelIdc)
        assertEquals(false, before.vuiParametersPresent)

        val patched = SpsVuiPatcher.patchSpsNal(rawSps)
        assertTrue("Expected patched SPS to differ from original", patched !== rawSps)

        val after = SpsVuiPatcher.inspectSpsNal(patched)
        assertNotNull(after)
        assertEquals(100, after!!.profileIdc)
        assertEquals(51, after.levelIdc)
        assertEquals(true, after.vuiParametersPresent)
        assertEquals(0, after.maxNumReorderFrames)
        assertEquals(before.maxNumRefFrames.coerceAtLeast(1), after.maxDecFrameBuffering)

        // Running patchSpsNal a second time must be a no-op returning the same array.
        val twice = SpsVuiPatcher.patchSpsNal(patched)
        assertSame(patched, twice)
    }

    @Test
    fun leavesCpuSpsWithExistingVuiUnchanged() {
        val rawSps = loadFirstSpsFromFixture("live-single420-cpu.bin")
        val before = SpsVuiPatcher.inspectSpsNal(rawSps)
        assertNotNull(before)
        assertEquals(true, before!!.vuiParametersPresent)
        assertEquals(0, before.maxNumReorderFrames)

        val patched = SpsVuiPatcher.patchSpsNal(rawSps)
        assertSame(rawSps, patched)
    }
}
