package dev.orb.gliff

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets

/**
 * Minimal, strict CBOR codec matching `gliff-proto` v0.5.1 minicbor numeric layout:
 * every message is encoded as `[variantIndex, [field0, field1, ...]]`.
 * Unknown top-level server message variants are returned as [ServerMessage.Unknown] so
 * callers can skip their payload cleanly without failing the session.
 */
object GliffCborCodec {
    const val PROTOCOL_VERSION: Int = 1
    const val FEATURE_LOCK_STATE: String = "lock-state"

    const val ERROR_VERSION = 1
    const val ERROR_NO_CHROMA = 2
    const val ERROR_NO_CODEC = 3
    const val ERROR_SETUP = 256
    const val ERROR_ENDED_BY_HOST = 257

    enum class Codec(val id: Int) {
        RAW_BGRA(0),
        H264(1),
        H265(2),
        AV1(3);
        companion object {
            fun fromId(id: Int): Codec? = entries.firstOrNull { it.id == id }
        }
    }

    enum class ChromaMode(val id: Int) {
        NATIVE_444(0),
        DUAL_420(1),
        SINGLE_420(2);
        companion object {
            fun fromId(id: Int): ChromaMode? = entries.firstOrNull { it.id == id }
        }
    }

    enum class VideoPipeline(val id: Int) {
        GPU(0),
        CPU(1);
        companion object {
            fun fromId(id: Int): VideoPipeline? = entries.firstOrNull { it.id == id }
        }
    }

    enum class Axis(val id: Int) {
        VERTICAL(0),
        HORIZONTAL(1);
        companion object {
            fun fromId(id: Int): Axis? = entries.firstOrNull { it.id == id }
        }
    }

    data class Rect(val x: Int, val y: Int, val width: Int, val height: Int)
    data class OutputInfo(val name: String, val width: Long, val height: Long, val scaleMilli: Long)
    data class SessionInfo(val headless: Boolean, val output: String)
    data class ClientCaps(
        val codecs: List<Codec>,
        val maxWidth: Long,
        val maxHeight: Long,
        val chroma: List<ChromaMode>,
        val features: List<String>,
    )

    sealed class ClientMessage {
        data class Hello(val version: Int = PROTOCOL_VERSION, val keymap: String = "", val caps: ClientCaps) : ClientMessage()
        data class Resize(val width: Long, val height: Long, val scale: Float) : ClientMessage()
        data class Key(val keycode: Long, val pressed: Boolean) : ClientMessage()
        data class PointerMotion(val x: Double, val y: Double) : ClientMessage()
        data class PointerButton(val button: Long, val pressed: Boolean) : ClientMessage()
        data class PointerAxis(val axis: Axis, val value: Double, val discrete: Int?, val stop: Boolean) : ClientMessage()
        data class FrameAck(val frameId: Long, val decodedAtMs: Long) : ClientMessage()
        data object RequestKeyframe : ClientMessage()
        data class Ping(val t: Long) : ClientMessage()
        data object Bye : ClientMessage()
        data class Pong(val t: Long) : ClientMessage()
        data class Locks(val caps: Boolean, val num: Boolean) : ClientMessage()
    }

    sealed class ServerMessage {
        data class HelloAck(val version: Int, val session: SessionInfo, val outputs: List<OutputInfo>, val features: List<String>) : ServerMessage()
        data class StreamConfig(
            val codec: Codec,
            val chroma: ChromaMode,
            val pipeline: VideoPipeline?,
            val width: Int,
            val height: Int,
            val scaleMilli: Int,
            val extradata: ByteArray,
            val auxExtradata: ByteArray?,
            val viewWidth: Int,
            val viewHeight: Int,
            val fpsCap: Int,
        ) : ServerMessage() {
            override fun equals(other: Any?): Boolean =
                this === other || (other is StreamConfig &&
                    codec == other.codec && chroma == other.chroma && pipeline == other.pipeline &&
                    width == other.width && height == other.height && scaleMilli == other.scaleMilli &&
                    extradata.contentEquals(other.extradata) &&
                    ((auxExtradata == null && other.auxExtradata == null) || (auxExtradata != null && other.auxExtradata != null && auxExtradata.contentEquals(other.auxExtradata))) &&
                    viewWidth == other.viewWidth && viewHeight == other.viewHeight && fpsCap == other.fpsCap)
            override fun hashCode(): Int = 31 * width + height + extradata.contentHashCode()
        }
        data class VideoFrame(
            val frameId: Long,
            val ptsUs: Long,
            val keyframe: Boolean,
            val damage: List<Rect>,
            val dataLen: Int,
            val auxLen: Int,
        ) : ServerMessage()
        data class CursorShape(val id: Long, val width: Int, val height: Int, val hotX: Int, val hotY: Int, val argbLen: Int) : ServerMessage()
        data class CursorPos(val x: Double, val y: Double, val shapeId: Long, val visible: Boolean) : ServerMessage()
        data class Pong(val t: Long, val serverNowMs: Long) : ServerMessage()
        data class Error(val code: Int, val message: String, val version: Int?) : ServerMessage() {
            val isFatalIncompatible: Boolean get() = code in 1..255
        }
        data class Ping(val t: Long) : ServerMessage()
        data class Unknown(val variant: Int) : ServerMessage()
    }

    fun encodeClient(msg: ClientMessage): ByteArray {
        val w = CborWriter()
        w.writeArrayHeader(2)
        when (msg) {
            is ClientMessage.Hello -> {
                w.writeUint(0)
                w.writeArrayHeader(3)
                w.writeUint(msg.version.toLong())
                w.writeText(msg.keymap)
                w.writeArrayHeader(5)
                w.writeArrayHeader(msg.caps.codecs.size)
                msg.caps.codecs.forEach { w.writeUint(it.id.toLong()) }
                w.writeUint(msg.caps.maxWidth)
                w.writeUint(msg.caps.maxHeight)
                w.writeArrayHeader(msg.caps.chroma.size)
                msg.caps.chroma.forEach { w.writeUint(it.id.toLong()) }
                w.writeArrayHeader(msg.caps.features.size)
                msg.caps.features.forEach { w.writeText(it) }
            }
            is ClientMessage.Resize -> {
                w.writeUint(1)
                w.writeArrayHeader(3)
                w.writeUint(msg.width)
                w.writeUint(msg.height)
                w.writeFloat32(msg.scale)
            }
            is ClientMessage.Key -> {
                w.writeUint(2)
                w.writeArrayHeader(2)
                w.writeUint(msg.keycode)
                w.writeBool(msg.pressed)
            }
            is ClientMessage.PointerMotion -> {
                w.writeUint(3)
                w.writeArrayHeader(2)
                w.writeFloat64(msg.x)
                w.writeFloat64(msg.y)
            }
            is ClientMessage.PointerButton -> {
                w.writeUint(4)
                w.writeArrayHeader(2)
                w.writeUint(msg.button)
                w.writeBool(msg.pressed)
            }
            is ClientMessage.PointerAxis -> {
                w.writeUint(5)
                w.writeArrayHeader(4)
                w.writeUint(msg.axis.id.toLong())
                w.writeFloat64(msg.value)
                if (msg.discrete != null) w.writeInt(msg.discrete.toLong()) else w.writeNull()
                w.writeBool(msg.stop)
            }
            is ClientMessage.FrameAck -> {
                w.writeUint(6)
                w.writeArrayHeader(2)
                w.writeUint(msg.frameId)
                w.writeUint(msg.decodedAtMs)
            }
            is ClientMessage.RequestKeyframe -> {
                w.writeUint(7)
                w.writeArrayHeader(0)
            }
            is ClientMessage.Ping -> {
                w.writeUint(11)
                w.writeArrayHeader(1)
                w.writeUint(msg.t)
            }
            is ClientMessage.Bye -> {
                w.writeUint(12)
                w.writeArrayHeader(0)
            }
            is ClientMessage.Pong -> {
                w.writeUint(16)
                w.writeArrayHeader(1)
                w.writeUint(msg.t)
            }
            is ClientMessage.Locks -> {
                w.writeUint(17)
                w.writeArrayHeader(2)
                w.writeBool(msg.caps)
                w.writeBool(msg.num)
            }
        }
        return w.toByteArray()
    }

    fun decodeClient(bytes: ByteArray): ClientMessage {
        val r = CborReader(bytes)
        val outerLen = r.readArrayHeader()
        if (outerLen != 2) throw MalformedCborException("Expected 2-element message array, got $outerLen")
        val variant = r.readUint().toInt()
        val fieldCount = r.readArrayHeader()
        return when (variant) {
            0 -> {
                val version = r.readUint().toInt()
                val keymap = r.readText()
                val capsLen = r.readArrayHeader()
                val codecs = readKnownEnumList(r) { Codec.fromId(it) }
                val maxW = r.readUint()
                val maxH = r.readUint()
                val chroma = readKnownEnumList(r) { ChromaMode.fromId(it) }
                val featLen = r.readArrayHeader()
                val features = List(featLen) { r.readText() }
                repeat((capsLen - 5).coerceAtLeast(0)) { r.skipValue() }
                repeat((fieldCount - 3).coerceAtLeast(0)) { r.skipValue() }
                ClientMessage.Hello(version, keymap, ClientCaps(codecs, maxW, maxH, chroma, features))
            }
            2 -> ClientMessage.Key(r.readUint(), r.readBool())
            3 -> ClientMessage.PointerMotion(r.readDouble(), r.readDouble())
            4 -> ClientMessage.PointerButton(r.readUint(), r.readBool())
            5 -> {
                val axis = Axis.fromId(r.readUint().toInt()) ?: throw MalformedCborException("Unknown axis")
                val value = r.readDouble()
                val discrete = if (r.isNextNull()) { r.readNull(); null } else r.readInt().toInt()
                val stop = r.readBool()
                ClientMessage.PointerAxis(axis, value, discrete, stop)
            }
            6 -> ClientMessage.FrameAck(r.readUint(), r.readUint())
            7 -> ClientMessage.RequestKeyframe
            11 -> ClientMessage.Ping(r.readUint())
            12 -> ClientMessage.Bye
            16 -> ClientMessage.Pong(r.readUint())
            17 -> ClientMessage.Locks(r.readBool(), r.readBool())
            else -> throw MalformedCborException("Unsupported ClientMsg variant $variant")
        }
    }

    fun decodeServer(bytes: ByteArray): ServerMessage {
        val r = CborReader(bytes)
        val outerLen = r.readArrayHeader()
        if (outerLen != 2) throw MalformedCborException("Expected 2-element server message, got $outerLen")
        val variant = r.readUint().toInt()
        val fieldsLen = r.readArrayHeader()
        return when (variant) {
            0 -> {
                val version = r.readUint().toInt()
                r.readArrayHeader() // SessionInfo
                val headless = r.readBool()
                val output = r.readText()
                val outCount = r.readArrayHeader()
                val outputs = List(outCount) {
                    val oLen = r.readArrayHeader()
                    val o = OutputInfo(r.readText(), r.readUint(), r.readUint(), r.readUint())
                    repeat((oLen - 4).coerceAtLeast(0)) { r.skipValue() }
                    o
                }
                val fCount = r.readArrayHeader()
                val features = List(fCount) { r.readText() }
                repeat((fieldsLen - 4).coerceAtLeast(0)) { r.skipValue() }
                ServerMessage.HelloAck(version, SessionInfo(headless, output), outputs, features)
            }
            1 -> {
                val codec = Codec.fromId(r.readUint().toInt()) ?: throw MalformedCborException("Unknown codec")
                val chroma = ChromaMode.fromId(r.readUint().toInt()) ?: throw MalformedCborException("Unknown chroma")
                val pipeline = if (r.isNextNull()) {
                    r.readNull(); null
                } else {
                    VideoPipeline.fromId(r.readUint().toInt())
                }
                val width = r.readUint().toInt()
                val height = r.readUint().toInt()
                val scaleMilli = r.readUint().toInt()
                val extradata = r.readBytes()
                val auxExtradata = if (r.isNextNull()) { r.readNull(); null } else r.readBytes()
                val viewWidth = r.readUint().toInt()
                val viewHeight = r.readUint().toInt()
                val fpsCap = r.readUint().toInt()
                repeat((fieldsLen - 11).coerceAtLeast(0)) { r.skipValue() }
                ServerMessage.StreamConfig(codec, chroma, pipeline, width, height, scaleMilli, extradata, auxExtradata, viewWidth, viewHeight, fpsCap)
            }
            2 -> {
                val frameId = r.readUint()
                val ptsUs = r.readUint()
                val keyframe = r.readBool()
                val dmgLen = r.readArrayHeader()
                val damage = List(dmgLen) {
                    r.readArrayHeader()
                    Rect(r.readInt().toInt(), r.readInt().toInt(), r.readInt().toInt(), r.readInt().toInt())
                }
                val dataLen = r.readUint().toInt()
                val auxLen = r.readUint().toInt()
                repeat((fieldsLen - 6).coerceAtLeast(0)) { r.skipValue() }
                ServerMessage.VideoFrame(frameId, ptsUs, keyframe, damage, dataLen, auxLen)
            }
            3 -> {
                val id = r.readUint()
                val w = r.readUint().toInt()
                val h = r.readUint().toInt()
                val hx = r.readInt().toInt()
                val hy = r.readInt().toInt()
                val argbLen = r.readUint().toInt()
                repeat((fieldsLen - 6).coerceAtLeast(0)) { r.skipValue() }
                ServerMessage.CursorShape(id, w, h, hx, hy, argbLen)
            }
            4 -> {
                val x = r.readDouble()
                val y = r.readDouble()
                val shapeId = r.readUint()
                val visible = r.readBool()
                repeat((fieldsLen - 4).coerceAtLeast(0)) { r.skipValue() }
                ServerMessage.CursorPos(x, y, shapeId, visible)
            }
            8 -> {
                val t = r.readUint()
                val now = r.readUint()
                repeat((fieldsLen - 2).coerceAtLeast(0)) { r.skipValue() }
                ServerMessage.Pong(t, now)
            }
            9 -> {
                val code = r.readUint().toInt()
                val message = r.readText()
                val version = if (fieldsLen >= 3 && !r.isNextNull()) r.readUint().toInt() else {
                    if (fieldsLen >= 3) r.readNull()
                    null
                }
                repeat((fieldsLen - 3).coerceAtLeast(0)) { r.skipValue() }
                ServerMessage.Error(code, message, version)
            }
            12 -> {
                val t = r.readUint()
                repeat((fieldsLen - 1).coerceAtLeast(0)) { r.skipValue() }
                ServerMessage.Ping(t)
            }
            else -> {
                repeat(fieldsLen) { r.skipValue() }
                ServerMessage.Unknown(variant)
            }
        }
    }

    fun readServerFrame(input: InputStream): Pair<ServerMessage, ByteArray> {
        val raw = GliffFrameCodec.readFrame(input)
        val msg = decodeServer(raw.body)
        // Validate declared payload lengths against actual received payload
        when (msg) {
            is ServerMessage.VideoFrame -> {
                val expected = msg.dataLen.toLong() + msg.auxLen.toLong()
                if (raw.payload.size.toLong() != expected) {
                    throw MalformedCborException("VideoFrame payload mismatch: expected $expected, got ${raw.payload.size}")
                }
            }
            is ServerMessage.CursorShape -> {
                if (raw.payload.size != msg.argbLen) {
                    throw MalformedCborException("CursorShape payload mismatch: expected ${msg.argbLen}, got ${raw.payload.size}")
                }
            }
            else -> {}
        }
        return msg to raw.payload
    }

    private fun <T> readKnownEnumList(r: CborReader, mapper: (Int) -> T?): List<T> {
        val len = r.readArrayHeader()
        val out = ArrayList<T>(len)
        repeat(len) {
            val v = mapper(r.readUint().toInt())
            if (v != null) out.add(v)
        }
        return out
    }

    private class CborWriter {
        private val out = ByteArrayOutputStream()

        fun toByteArray(): ByteArray = out.toByteArray()

        private fun writeHeader(major: Int, value: Long) {
            val prefix = major shl 5
            when {
                value in 0..23 -> out.write(prefix or value.toInt())
                value in 24..0xFF -> {
                    out.write(prefix or 24)
                    out.write(value.toInt())
                }
                value in 0x100..0xFFFF -> {
                    out.write(prefix or 25)
                    out.write((value ushr 8).toInt() and 0xFF)
                    out.write(value.toInt() and 0xFF)
                }
                value in 0x1_0000..0xFFFF_FFFFL -> {
                    out.write(prefix or 26)
                    for (s in 24 downTo 0 step 8) out.write((value ushr s).toInt() and 0xFF)
                }
                else -> {
                    out.write(prefix or 27)
                    for (s in 56 downTo 0 step 8) out.write((value ushr s).toInt() and 0xFF)
                }
            }
        }

        fun writeUint(v: Long) = writeHeader(0, v)
        fun writeInt(v: Long) {
            if (v >= 0) writeHeader(0, v) else writeHeader(1, -1L - v)
        }
        fun writeArrayHeader(len: Int) = writeHeader(4, len.toLong())
        fun writeText(s: String) {
            val b = s.toByteArray(StandardCharsets.UTF_8)
            writeHeader(3, b.size.toLong())
            out.write(b)
        }
        fun writeBool(v: Boolean) = out.write(if (v) 0xF5 else 0xF4)
        fun writeNull() = out.write(0xF6)
        fun writeFloat32(v: Float) {
            out.write(0xFA)
            val bits = java.lang.Float.floatToRawIntBits(v)
            for (s in 24 downTo 0 step 8) out.write((bits ushr s) and 0xFF)
        }
        fun writeFloat64(v: Double) {
            out.write(0xFB)
            val bits = java.lang.Double.doubleToRawLongBits(v)
            for (s in 56 downTo 0 step 8) out.write((bits ushr s).toInt() and 0xFF)
        }
    }

    private class CborReader(private val data: ByteArray) {
        private var pos = 0

        private fun nextByte(): Int {
            if (pos >= data.size) throw MalformedCborException("Unexpected EOF in CBOR at offset $pos")
            return data[pos++].toInt() and 0xFF
        }

        private fun peekByte(): Int {
            if (pos >= data.size) throw MalformedCborException("Unexpected EOF in CBOR at offset $pos")
            return data[pos].toInt() and 0xFF
        }

        private fun readArg(ai: Int): Long = when {
            ai < 24 -> ai.toLong()
            ai == 24 -> nextByte().toLong()
            ai == 25 -> (nextByte().toLong() shl 8) or nextByte().toLong()
            ai == 26 -> {
                var v = 0L
                repeat(4) { v = (v shl 8) or nextByte().toLong() }
                v
            }
            ai == 27 -> {
                var v = 0L
                repeat(8) { v = (v shl 8) or nextByte().toLong() }
                v
            }
            else -> throw MalformedCborException("Unsupported CBOR additional info $ai at offset $pos")
        }

        fun isNextNull(): Boolean = pos < data.size && peekByte() == 0xF6
        fun readNull() {
            if (nextByte() != 0xF6) throw MalformedCborException("Expected null")
        }

        fun readBool(): Boolean = when (val b = nextByte()) {
            0xF4 -> false
            0xF5 -> true
            else -> throw MalformedCborException("Expected bool, got 0x${b.toString(16)}")
        }

        fun readUint(): Long {
            val b = nextByte()
            if ((b ushr 5) != 0) throw MalformedCborException("Expected uint, got major ${b ushr 5}")
            return readArg(b and 0x1F)
        }

        fun readInt(): Long {
            val b = nextByte()
            val major = b ushr 5
            val arg = readArg(b and 0x1F)
            return when (major) {
                0 -> arg
                1 -> -1L - arg
                else -> throw MalformedCborException("Expected int, got major $major")
            }
        }

        fun readArrayHeader(): Int {
            val b = nextByte()
            if ((b ushr 5) != 4) throw MalformedCborException("Expected array, got major ${b ushr 5}")
            val ai = b and 0x1F
            if (ai == 31) throw MalformedCborException("Indefinite arrays not supported in strict reader")
            val len = readArg(ai)
            if (len < 0 || len > 100_000) throw MalformedCborException("Invalid array length $len")
            return len.toInt()
        }

        fun readBytes(): ByteArray {
            val b = nextByte()
            if ((b ushr 5) != 2) throw MalformedCborException("Expected bytes, got major ${b ushr 5}")
            val len = readArg(b and 0x1F)
            if (len < 0 || pos + len > data.size) throw MalformedCborException("Invalid bytes length $len")
            val out = data.copyOfRange(pos, pos + len.toInt())
            pos += len.toInt()
            return out
        }

        fun readText(): String {
            val b = nextByte()
            if ((b ushr 5) != 3) throw MalformedCborException("Expected text, got major ${b ushr 5}")
            val len = readArg(b and 0x1F)
            if (len < 0 || pos + len > data.size) throw MalformedCborException("Invalid text length $len")
            val out = String(data, pos, len.toInt(), StandardCharsets.UTF_8)
            pos += len.toInt()
            return out
        }

        fun readDouble(): Double {
            val b = nextByte()
            return when (b) {
                0xFA -> {
                    var bits = 0
                    repeat(4) { bits = (bits shl 8) or nextByte() }
                    java.lang.Float.intBitsToFloat(bits).toDouble()
                }
                0xFB -> {
                    var bits = 0L
                    repeat(8) { bits = (bits shl 8) or nextByte().toLong() }
                    java.lang.Double.longBitsToDouble(bits)
                }
                else -> throw MalformedCborException("Expected float/double, got 0x${b.toString(16)}")
            }
        }

        fun skipValue() {
            val b = nextByte()
            val major = b ushr 5
            val ai = b and 0x1F
            when (major) {
                0, 1 -> readArg(ai)
                2, 3 -> {
                    val len = readArg(ai)
                    if (len < 0 || pos + len > data.size) throw MalformedCborException("Skip overrun")
                    pos += len.toInt()
                }
                4 -> {
                    val len = readArg(ai)
                    repeat(len.toInt()) { skipValue() }
                }
                5 -> {
                    val len = readArg(ai)
                    repeat(len.toInt() * 2) { skipValue() }
                }
                6 -> { readArg(ai); skipValue() }
                7 -> when {
                    ai < 24 -> {}
                    ai == 24 -> nextByte()
                    ai == 25 -> { pos += 2 }
                    ai == 26 -> { pos += 4 }
                    ai == 27 -> { pos += 8 }
                    else -> throw MalformedCborException("Invalid simple/float value 0x${b.toString(16)}")
                }
            }
            if (pos > data.size) throw MalformedCborException("Skip overflow")
        }
    }
}
