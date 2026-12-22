package dev.orb.gliff

import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import java.nio.ByteBuffer

/**
 * Native Android MediaCodec AVC decoder for Gliff Single420 streams.
 *
 * Key empirical finding from gliff-server 0.5.1 (Phase 0 live capture):
 * - `StreamConfig.extradata` is EMPTY (0 bytes) for both GPU (VA-API High L5.1) and CPU (OpenH264 Baseline L4.0).
 * - SPS (NAL 7) and PPS (NAL 8) are delivered IN-BAND inside every IDR access unit with 4-byte Annex-B start codes.
 * - CPU mode produces 4 slices per frame; pass each VideoFrame payload as one complete access unit.
 */
class GliffAvcDecoder(
    private val surface: Surface,
    private val onFrameDecoded: (frameId: Long, ptsUs: Long, width: Int, height: Int) -> Unit,
    private val onKeyframeNeeded: (reason: String) -> Unit,
    private val onLog: (level: String, tag: String, message: String) -> Unit = { _, _, _ -> },
) : AutoCloseable {
    private var codec: MediaCodec? = null
    private var width: Int = 0
    private var height: Int = 0
    private var configured = false
    private var lastFrameId: Long? = null
    private var awaitingKeyframe = true
    private var lastStreamConfig: GliffCborCodec.ServerMessage.StreamConfig? = null

    var outputWidth: Int = 0
        private set
    var outputHeight: Int = 0
        private set
    var decodedCount: Int = 0
        private set

    fun configureFromStreamConfig(cfg: GliffCborCodec.ServerMessage.StreamConfig) {
        if (cfg.codec != GliffCborCodec.Codec.H264) {
            throw IllegalArgumentException("Unsupported codec ${cfg.codec}")
        }
        if (isSameStreamFormat(lastStreamConfig, cfg) && (configured || (cfg.extradata.isEmpty() && awaitingKeyframe && codec == null))) {
            onLog("INFO", "Decoder", "duplicate StreamConfig ${cfg.width}x${cfg.height} ignored")
            return
        }
        width = cfg.width
        height = cfg.height
        val (sps, pps) = extractSpsPps(cfg.extradata)
        if (sps != null && pps != null) {
            initCodec(width, height, sps, pps)
            lastStreamConfig = cfg
        } else {
            // Normal for gliff-server 0.5.1: SPS/PPS arrive in-band on the first IDR.
            releaseCodec()
            lastStreamConfig = cfg
            awaitingKeyframe = true
            lastFrameId = null
        }
    }

    fun submitFrame(frame: GliffCborCodec.ServerMessage.VideoFrame, annexBPayload: ByteArray): Boolean {
        val hasIdr = frame.keyframe || containsNalType(annexBPayload, 5)
        val expectedNext = lastFrameId?.plus(1L)

        // Detect sequence gaps without indiscriminately dropping valid consecutive P-frames.
        if (!hasIdr && expectedNext != null && frame.frameId != expectedNext) {
            awaitingKeyframe = true
            val reason = "frame_id gap: expected $expectedNext, got ${frame.frameId}"
            onLog("WARN", "Decoder", reason)
            onKeyframeNeeded(reason)
            return false
        }

        if (awaitingKeyframe && !hasIdr) {
            onKeyframeNeeded("awaiting initial IDR keyframe")
            return false
        }

        if (!configured || (hasIdr && containsNalType(annexBPayload, 7) && codec == null)) {
            val (rawSps, pps) = extractSpsPps(annexBPayload)
            if (rawSps != null && pps != null) {
                val sps = SpsVuiPatcher.patchSpsNal(rawSps)
                onLog("INFO", "Decoder", "SPS VUI patch applied=${sps !== rawSps}")
                initCodec(width.coerceAtLeast(16), height.coerceAtLeast(16), sps, pps)
            } else {
                onLog("WARN", "Decoder", "IDR missing SPS/PPS")
                onKeyframeNeeded("IDR missing SPS/PPS")
                return false
            }
        }

        val payloadToQueue = if (hasIdr && containsNalType(annexBPayload, 7)) {
            SpsVuiPatcher.patchAnnexB(annexBPayload)
        } else {
            annexBPayload
        }

        val c = codec ?: return false
        var inIdx = -1
        val deadlineNs = System.nanoTime() + 500_000_000L
        while (inIdx < 0 && System.nanoTime() < deadlineNs) {
            drainOutput(frame.frameId, frame.ptsUs, timeoutUs = 0L)
            inIdx = c.dequeueInputBuffer(10_000)
        }
        if (inIdx < 0) {
            val reason = "decoder input buffer timeout on frame ${frame.frameId}"
            onLog("WARN", "Decoder", reason)
            onKeyframeNeeded(reason)
            return false
        }
        val inBuf = c.getInputBuffer(inIdx) ?: return false
        inBuf.clear()
        inBuf.put(payloadToQueue)
        val flags = if (hasIdr) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
        c.queueInputBuffer(inIdx, 0, payloadToQueue.size, frame.ptsUs, flags)

        lastFrameId = frame.frameId
        awaitingKeyframe = false

        val initialWaitUs = if (decodedCount == 0) 150_000L else 15_000L
        drainOutput(frame.frameId, frame.ptsUs, timeoutUs = initialWaitUs)
        return true
    }

    fun flushAndDrain() {
        val c = codec ?: return
        val inIdx = c.dequeueInputBuffer(10_000)
        if (inIdx >= 0) {
            c.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        }
        val info = MediaCodec.BufferInfo()
        val deadlineNs = System.nanoTime() + 1_500_000_000L
        while (System.nanoTime() < deadlineNs) {
            val outIdx = c.dequeueOutputBuffer(info, 20_000)
            when {
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    updateOutputSize(c.outputFormat)
                }
                outIdx >= 0 -> {
                    val render = info.size > 0
                    c.releaseOutputBuffer(outIdx, render)
                    if (render) {
                        decodedCount++
                        onFrameDecoded(lastFrameId ?: -1L, info.presentationTimeUs, outputWidth, outputHeight)
                    }
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                }
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
            }
        }
    }

    private fun drainOutput(frameId: Long, ptsUs: Long, timeoutUs: Long) {
        val c = codec ?: return
        val info = MediaCodec.BufferInfo()
        val deadlineNs = System.nanoTime() + timeoutUs * 1000L
        var firstAttempt = true
        while (true) {
            val remainingUs = if (firstAttempt) {
                minOf(timeoutUs, 25_000L)
            } else if (decodedCount == 0) {
                val left = (deadlineNs - System.nanoTime()) / 1000L
                if (left <= 0L) break
                minOf(left, 25_000L)
            } else {
                0L
            }
            firstAttempt = false
            val outIdx = c.dequeueOutputBuffer(info, remainingUs)
            when {
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    updateOutputSize(c.outputFormat)
                }
                outIdx >= 0 -> {
                    val isEosEmpty = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0 && info.size == 0
                    val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    val render = !isEosEmpty && !isConfig
                    c.releaseOutputBuffer(outIdx, render)
                    if (render) {
                        decodedCount++
                        onFrameDecoded(frameId, ptsUs, outputWidth, outputHeight)
                    }
                }
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (decodedCount > 0 || System.nanoTime() >= deadlineNs) break
                }
                else -> break
            }
        }
    }

    private fun updateOutputSize(format: MediaFormat) {
        val cw = if (format.containsKey("crop-right") && format.containsKey("crop-left")) {
            format.getInteger("crop-right") - format.getInteger("crop-left") + 1
        } else format.getInteger(MediaFormat.KEY_WIDTH)
        val ch = if (format.containsKey("crop-bottom") && format.containsKey("crop-top")) {
            format.getInteger("crop-bottom") - format.getInteger("crop-top") + 1
        } else format.getInteger(MediaFormat.KEY_HEIGHT)
        outputWidth = cw
        outputHeight = ch
        onLog("INFO", "Decoder", "output format changed ${cw}x${ch}")
    }

    private fun initCodec(w: Int, h: Int, spsWithStartCode: ByteArray, ppsWithStartCode: ByteArray) {
        releaseCodec()
        val patchedSps = SpsVuiPatcher.patchSpsNal(spsWithStartCode)
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(patchedSps))
            setByteBuffer("csd-1", ByteBuffer.wrap(ppsWithStartCode))
            setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }
        val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        c.configure(format, surface, null, 0)
        c.start()
        onLog("INFO", "Decoder", "started ${c.name} ${w}x${h} (vuiPatched=${patchedSps !== spsWithStartCode})")
        codec = c
        configured = true
        outputWidth = w
        outputHeight = h
    }

    private fun releaseCodec() {
        configured = false
        try { codec?.stop() } catch (_: Exception) {}
        try { codec?.release() } catch (_: Exception) {}
        codec = null
    }

    override fun close() {
        lastStreamConfig = null
        releaseCodec()
    }

    companion object {
        fun isSameStreamFormat(
            a: GliffCborCodec.ServerMessage.StreamConfig?,
            b: GliffCborCodec.ServerMessage.StreamConfig,
        ): Boolean = a != null &&
            a.codec == b.codec &&
            a.width == b.width &&
            a.height == b.height &&
            a.extradata.contentEquals(b.extradata)

        data class NalUnit(val startWithPrefix: Int, val payloadStart: Int, val end: Int, val type: Int)

        fun splitAnnexB(data: ByteArray): List<NalUnit> {
            val starts = ArrayList<Pair<Int, Int>>()
            var i = 0
            while (i + 3 <= data.size) {
                if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                    if (i + 4 <= data.size && data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()) {
                        starts.add(i to 4)
                        i += 4
                        continue
                    }
                    if (data[i + 2] == 1.toByte()) {
                        starts.add(i to 3)
                        i += 3
                        continue
                    }
                }
                i++
            }
            return starts.mapIndexedNotNull { idx, (pos, scLen) ->
                val payloadStart = pos + scLen
                val end = if (idx + 1 < starts.size) starts[idx + 1].first else data.size
                if (payloadStart >= end) null
                else NalUnit(pos, payloadStart, end, data[payloadStart].toInt() and 0x1F)
            }
        }

        fun extractSpsPps(data: ByteArray): Pair<ByteArray?, ByteArray?> {
            var sps: ByteArray? = null
            var pps: ByteArray? = null
            for (nal in splitAnnexB(data)) {
                if (nal.type == 7 && sps == null) {
                    sps = data.copyOfRange(nal.startWithPrefix, nal.end)
                } else if (nal.type == 8 && pps == null) {
                    pps = data.copyOfRange(nal.startWithPrefix, nal.end)
                }
            }
            return sps to pps
        }

        fun containsNalType(data: ByteArray, targetType: Int): Boolean =
            splitAnnexB(data).any { it.type == targetType }
    }
}
