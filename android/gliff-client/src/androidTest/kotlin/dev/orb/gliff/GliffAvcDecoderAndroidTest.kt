package dev.orb.gliff

import android.graphics.ImageFormat
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.EOFException
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class GliffAvcDecoderAndroidTest {
    private fun runStreamDecode(assetPath: String, expectedFramesMin: Int) {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val ht = HandlerThread("orb-img-reader").apply { start() }
        val handler = Handler(ht.looper)
        val renderedImages = AtomicInteger(0)
        val nonZeroPixelsSeen = AtomicInteger(0)
        val reader = ImageReader.newInstance(1904, 1072, ImageFormat.PRIVATE, 4)
        reader.setOnImageAvailableListener({ ir ->
            val img = ir.acquireLatestImage() ?: return@setOnImageAvailableListener
            if (img.width > 0 && img.height > 0) {
                renderedImages.incrementAndGet()
                nonZeroPixelsSeen.incrementAndGet()
            }
            img.close()
        }, handler)

        val acks = mutableListOf<Long>()
        val keyframeRequests = mutableListOf<String>()

        GliffAvcDecoder(
            surface = reader.surface,
            onFrameDecoded = { fid, _, w, h ->
                assertEquals(1904, w)
                assertEquals(1072, h)
                acks.add(fid)
            },
            onKeyframeNeeded = { reason -> keyframeRequests.add(reason) },
        ).use { decoder ->
            ctx.assets.open(assetPath).use { input ->
                val (cfg, _) = GliffCborCodec.readServerFrame(input)
                cfg as GliffCborCodec.ServerMessage.StreamConfig
                decoder.configureFromStreamConfig(cfg)

                var submitted = 0
                while (true) {
                    val (msg, payload) = try {
                        GliffCborCodec.readServerFrame(input)
                    } catch (_: EOFException) {
                        break
                    }
                    if (msg is GliffCborCodec.ServerMessage.VideoFrame) {
                        // Simulate one skipped P-frame after frame 10 only? No — first decode cleanly!
                        val ok = decoder.submitFrame(msg, payload)
                        assertTrue("Failed submitting frame ${msg.frameId} from $assetPath: reasons=$keyframeRequests", ok)
                        submitted++
                    }
                }
                decoder.flushAndDrain()
                assertTrue("Expected >= $expectedFramesMin submitted frames, got $submitted", submitted >= expectedFramesMin)
                assertTrue("Expected >= $expectedFramesMin decoded callbacks for $assetPath, got ${decoder.decodedCount}", decoder.decodedCount >= expectedFramesMin)
                assertTrue("Expected >= 1 rendered ImageReader buffer for $assetPath, got ${renderedImages.get()}", renderedImages.get() >= 1)
                assertTrue("Expected no keyframe requests on clean stream $assetPath, got $keyframeRequests", keyframeRequests.isEmpty())
                assertTrue("Expected FrameAck callbacks for $assetPath", acks.isNotEmpty())
            }
        }
        reader.close()
        ht.quitSafely()
    }

    @Test
    fun decodesRealGliffGpuSingle420Stream() {
        runStreamDecode("gliff/live-single420-gpu.bin", 10)
    }

    @Test
    fun decodesRealGliffCpuSingle420Stream() {
        runStreamDecode("gliff/live-single420-cpu.bin", 10)
    }

    @Test
    fun rendersFirstGpuIdrFrameWithoutFlush() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val ht = HandlerThread("orb-img-reader-idr").apply { start() }
        val handler = Handler(ht.looper)
        val renderedImages = AtomicInteger(0)
        val reader = ImageReader.newInstance(1904, 1072, ImageFormat.PRIVATE, 4)
        reader.setOnImageAvailableListener({ ir ->
            val img = ir.acquireLatestImage() ?: return@setOnImageAvailableListener
            if (img.width > 0 && img.height > 0) renderedImages.incrementAndGet()
            img.close()
        }, handler)

        GliffAvcDecoder(
            surface = reader.surface,
            onFrameDecoded = { _, _, _, _ -> },
            onKeyframeNeeded = { },
        ).use { decoder ->
            ctx.assets.open("gliff/live-single420-gpu.bin").use { input ->
                val (cfg, _) = GliffCborCodec.readServerFrame(input)
                decoder.configureFromStreamConfig(cfg as GliffCborCodec.ServerMessage.StreamConfig)
                val (f0, p0) = GliffCborCodec.readServerFrame(input)
                assertTrue(decoder.submitFrame(f0 as GliffCborCodec.ServerMessage.VideoFrame, p0))
                // Intentionally do NOT call flushAndDrain(): idle desktops emit only frame 0.
                val deadline = System.currentTimeMillis() + 1000L
                while (renderedImages.get() == 0 && System.currentTimeMillis() < deadline) {
                    Thread.sleep(20)
                }
                assertTrue("Expected frame 0 decoded immediately without flush, got ${decoder.decodedCount}", decoder.decodedCount >= 1)
                assertTrue("Expected frame 0 rendered to Surface without flush, got ${renderedImages.get()}", renderedImages.get() >= 1)
            }
        }
        reader.close()
        ht.quitSafely()
    }

    @Test
    fun requestsKeyframeOnFrameIdGap() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val reader = ImageReader.newInstance(1904, 1072, ImageFormat.PRIVATE, 2)
        val reasons = mutableListOf<String>()
        GliffAvcDecoder(
            surface = reader.surface,
            onFrameDecoded = { _, _, _, _ -> },
            onKeyframeNeeded = { reasons.add(it) },
        ).use { decoder ->
            ctx.assets.open("gliff/live-single420-gpu.bin").use { input ->
                val (cfg, _) = GliffCborCodec.readServerFrame(input)
                decoder.configureFromStreamConfig(cfg as GliffCborCodec.ServerMessage.StreamConfig)
                val (f0, p0) = GliffCborCodec.readServerFrame(input)
                assertTrue(decoder.submitFrame(f0 as GliffCborCodec.ServerMessage.VideoFrame, p0))
                val (f1, p1) = GliffCborCodec.readServerFrame(input)
                val gapFrame = (f1 as GliffCborCodec.ServerMessage.VideoFrame).copy(frameId = 99L)
                val accepted = decoder.submitFrame(gapFrame, p1)
                assertTrue("Expected gap P-frame to be rejected", !accepted)
                assertTrue("Expected keyframe request on gap", reasons.any { it.contains("gap") })
            }
        }
        reader.close()
    }
}
