package dev.orb.gliff

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.File

class GliffWireFixturesTest {
    private val fixturesDir = File("../../protocol/fixtures/gliff")

    private fun readFixture(name: String): ByteArray {
        val f = File(fixturesDir, "$name.bin")
        assertTrue("Missing fixture ${f.absolutePath}", f.exists())
        return f.readBytes()
    }

    @Test
    fun decodesAllServerFixturesAndSkipsUnknownFutureMessage() {
        val (helloAck, _) = GliffCborCodec.readServerFrame(ByteArrayInputStream(readFixture("server_hello_ack")))
        assertTrue(helloAck is GliffCborCodec.ServerMessage.HelloAck)
        helloAck as GliffCborCodec.ServerMessage.HelloAck
        assertEquals(1, helloAck.version)
        assertFalse(helloAck.session.headless)
        assertEquals("HDMI-A-1", helloAck.session.output)
        assertEquals(listOf("lock-state"), helloAck.features)

        val (ping, _) = GliffCborCodec.readServerFrame(ByteArrayInputStream(readFixture("server_ping")))
        assertEquals(GliffCborCodec.ServerMessage.Ping(1734840000123L), ping)

        val (cfg, _) = GliffCborCodec.readServerFrame(ByteArrayInputStream(readFixture("server_stream_config_single420")))
        cfg as GliffCborCodec.ServerMessage.StreamConfig
        assertEquals(GliffCborCodec.Codec.H264, cfg.codec)
        assertEquals(GliffCborCodec.ChromaMode.SINGLE_420, cfg.chroma)
        assertEquals(GliffCborCodec.VideoPipeline.GPU, cfg.pipeline)
        assertEquals(1920, cfg.width)
        assertEquals(1080, cfg.height)
        assertEquals(60, cfg.fpsCap)

        val (vf, vfPayload) = GliffCborCodec.readServerFrame(ByteArrayInputStream(readFixture("server_video_frame_idr")))
        vf as GliffCborCodec.ServerMessage.VideoFrame
        assertTrue(vf.keyframe)
        assertEquals(8, vfPayload.size)

        val (cs, csPayload) = GliffCborCodec.readServerFrame(ByteArrayInputStream(readFixture("server_cursor_shape")))
        cs as GliffCborCodec.ServerMessage.CursorShape
        assertEquals(16, csPayload.size)

        val (cp, _) = GliffCborCodec.readServerFrame(ByteArrayInputStream(readFixture("server_cursor_pos")))
        cp as GliffCborCodec.ServerMessage.CursorPos
        assertTrue(cp.visible)
        assertEquals(100.25, cp.x, 0.001)

        val (errV, _) = GliffCborCodec.readServerFrame(ByteArrayInputStream(readFixture("server_error_version")))
        assertTrue((errV as GliffCborCodec.ServerMessage.Error).isFatalIncompatible)

        val (errSetup, _) = GliffCborCodec.readServerFrame(ByteArrayInputStream(readFixture("server_error_setup")))
        assertFalse((errSetup as GliffCborCodec.ServerMessage.Error).isFatalIncompatible)

        val (errEnd, _) = GliffCborCodec.readServerFrame(ByteArrayInputStream(readFixture("server_error_ended_by_host")))
        assertEquals(GliffCborCodec.ERROR_ENDED_BY_HOST, (errEnd as GliffCborCodec.ServerMessage.Error).code)

        // Unknown future message must be skipped cleanly with its payload intact
        val (unknown, unknownPayload) = GliffCborCodec.readServerFrame(ByteArrayInputStream(readFixture("server_unknown_future_msg")))
        assertEquals(GliffCborCodec.ServerMessage.Unknown(99), unknown)
        assertEquals(16, unknownPayload.size)
    }

    @Test
    fun clientEncodingsMatchRustFixturesByteForByte() {
        val pairs = listOf(
            "client_hello_single420" to GliffCborCodec.ClientMessage.Hello(
                version = 1,
                keymap = "",
                caps = GliffCborCodec.ClientCaps(
                    codecs = listOf(GliffCborCodec.Codec.H264),
                    maxWidth = 1920,
                    maxHeight = 1080,
                    chroma = listOf(GliffCborCodec.ChromaMode.SINGLE_420),
                    features = listOf("lock-state"),
                ),
            ),
            "client_pong" to GliffCborCodec.ClientMessage.Pong(1734840000123L),
            "client_frame_ack" to GliffCborCodec.ClientMessage.FrameAck(42L, 1734840000200L),
            "client_request_keyframe" to GliffCborCodec.ClientMessage.RequestKeyframe,
            "client_key_evdev" to GliffCborCodec.ClientMessage.Key(30L, true),
            "client_pointer_motion" to GliffCborCodec.ClientMessage.PointerMotion(640.5, 360.25),
            "client_pointer_button" to GliffCborCodec.ClientMessage.PointerButton(0x110L, true),
            "client_pointer_axis" to GliffCborCodec.ClientMessage.PointerAxis(GliffCborCodec.Axis.VERTICAL, -15.0, -1, false),
            "client_locks" to GliffCborCodec.ClientMessage.Locks(false, true),
            "client_bye" to GliffCborCodec.ClientMessage.Bye,
        )
        for ((fixtureName, msg) in pairs) {
            val expected = readFixture(fixtureName)
            val actual = GliffFrameCodec.encodeFrame(GliffCborCodec.encodeClient(msg))
            assertTrue("Byte mismatch for $fixtureName", expected.contentEquals(actual))
        }
    }

    @Test
    fun rejectsAllNegativeFixturesBeforeAllocation() {
        try {
            GliffCborCodec.readServerFrame(ByteArrayInputStream(readFixture("neg_oversized_body")))
            fail("Expected FrameLimitException for oversized body")
        } catch (_: FrameLimitException) {}

        try {
            GliffCborCodec.readServerFrame(ByteArrayInputStream(readFixture("neg_oversized_payload")))
            fail("Expected FrameLimitException for oversized payload")
        } catch (_: FrameLimitException) {}

        try {
            GliffCborCodec.readServerFrame(ByteArrayInputStream(readFixture("neg_truncated_frame")))
            fail("Expected EOFException for truncated frame")
        } catch (_: EOFException) {}

        try {
            GliffCborCodec.readServerFrame(ByteArrayInputStream(readFixture("neg_malformed_cbor")))
            fail("Expected MalformedCborException for malformed CBOR")
        } catch (_: MalformedCborException) {}
    }

    @Test
    fun readsLiveSingle420CapturedStreamsAndExtractsSpsPps() {
        for (name in listOf("live-single420-gpu", "live-single420-cpu")) {
            val stream = ByteArrayInputStream(readFixture(name))
            val (cfg, _) = GliffCborCodec.readServerFrame(stream)
            cfg as GliffCborCodec.ServerMessage.StreamConfig
            assertEquals(1904, cfg.width)
            assertEquals(1072, cfg.height)
            assertEquals(0, cfg.extradata.size) // Verified Phase 0 invariant!
            val (vf, payload) = GliffCborCodec.readServerFrame(stream)
            vf as GliffCborCodec.ServerMessage.VideoFrame
            assertTrue(vf.keyframe)
            val (sps, pps) = GliffAvcDecoder.extractSpsPps(payload)
            assertNotNull("Expected in-band SPS in $name", sps)
            assertNotNull("Expected in-band PPS in $name", pps)
        }
    }

    @Test
    fun keyMapperMatchesLinuxEvdev() {
        assertEquals(30L, GliffKeyMapper.toEvdev(KeyEvent.KEYCODE_A))
        assertEquals(1L, GliffKeyMapper.toEvdev(KeyEvent.KEYCODE_ESCAPE))
        assertEquals(15L, GliffKeyMapper.toEvdev(KeyEvent.KEYCODE_TAB))
        assertEquals(28L, GliffKeyMapper.toEvdev(KeyEvent.KEYCODE_ENTER))
        assertEquals(14L, GliffKeyMapper.toEvdev(KeyEvent.KEYCODE_DEL))
        assertEquals(29L, GliffKeyMapper.toEvdev(KeyEvent.KEYCODE_CTRL_LEFT))
        assertEquals(125L, GliffKeyMapper.toEvdev(KeyEvent.KEYCODE_META_LEFT))
        assertEquals(103L, GliffKeyMapper.toEvdev(KeyEvent.KEYCODE_DPAD_UP))
        assertEquals(59L, GliffKeyMapper.toEvdev(KeyEvent.KEYCODE_F1))
        assertEquals(88L, GliffKeyMapper.toEvdev(KeyEvent.KEYCODE_F12))
        assertNull(GliffKeyMapper.toEvdev(KeyEvent.KEYCODE_UNKNOWN))
    }

    @Test
    fun isSameStreamFormatDetectsDuplicateAndChangedConfigs() {
        val base = GliffCborCodec.ServerMessage.StreamConfig(
            codec = GliffCborCodec.Codec.H264,
            chroma = GliffCborCodec.ChromaMode.SINGLE_420,
            pipeline = GliffCborCodec.VideoPipeline.GPU,
            width = 1904,
            height = 1072,
            scaleMilli = 992,
            extradata = byteArrayOf(),
            auxExtradata = null,
            viewWidth = 1904,
            viewHeight = 1072,
            fpsCap = 60,
        )
        val duplicateDiffMeta = base.copy(pipeline = GliffCborCodec.VideoPipeline.CPU, fpsCap = 30)
        val diffSize = base.copy(width = 1280, height = 720)
        val diffCodec = base.copy(codec = GliffCborCodec.Codec.H265)
        val diffExtradata = base.copy(extradata = byteArrayOf(0, 0, 0, 1))

        assertFalse(GliffAvcDecoder.isSameStreamFormat(null, base))
        assertTrue(GliffAvcDecoder.isSameStreamFormat(base, base.copy()))
        assertTrue(GliffAvcDecoder.isSameStreamFormat(base, duplicateDiffMeta))
        assertFalse(GliffAvcDecoder.isSameStreamFormat(base, diffSize))
        assertFalse(GliffAvcDecoder.isSameStreamFormat(base, diffCodec))
        assertFalse(GliffAvcDecoder.isSameStreamFormat(base, diffExtradata))
    }
}
