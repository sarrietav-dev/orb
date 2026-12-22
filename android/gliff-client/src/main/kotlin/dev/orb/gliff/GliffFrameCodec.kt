package dev.orb.gliff

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Wire framing matching gliff-proto v0.5.1 (`crates/gliff-proto/src/frame.rs`):
 * `u32 body_len (LE) | u32 payload_len (LE) | body_len bytes CBOR | payload_len bytes raw`
 */
object GliffFrameCodec {
    const val HEADER_LEN = 8
    const val MAX_FRAME_BODY = 1 shl 20 // 1 MiB
    const val MAX_PAYLOAD = 64L * 1024L * 1024L // 64 MiB
    const val MAX_FRAME_PAYLOAD = 2L * MAX_PAYLOAD // 128 MiB

    data class FrameHeader(val bodyLen: Int, val payloadLen: Long)

    data class RawFrame(val body: ByteArray, val payload: ByteArray) {
        override fun equals(other: Any?): Boolean =
            this === other || (other is RawFrame && body.contentEquals(other.body) && payload.contentEquals(other.payload))

        override fun hashCode(): Int = 31 * body.contentHashCode() + payload.contentHashCode()
    }

    fun parseHeader(header: ByteArray, offset: Int = 0): FrameHeader {
        if (header.size - offset < HEADER_LEN) {
            throw IOException("Header too short: ${header.size - offset}")
        }
        val bb = ByteBuffer.wrap(header, offset, HEADER_LEN).order(ByteOrder.LITTLE_ENDIAN)
        val bodyLenUnsigned = bb.int.toLong() and 0xFFFF_FFFFL
        val payloadLenUnsigned = bb.int.toLong() and 0xFFFF_FFFFL
        if (bodyLenUnsigned > MAX_FRAME_BODY.toLong()) {
            throw FrameLimitException("Frame body length $bodyLenUnsigned exceeds max $MAX_FRAME_BODY")
        }
        if (payloadLenUnsigned > MAX_FRAME_PAYLOAD) {
            throw FrameLimitException("Frame payload length $payloadLenUnsigned exceeds max $MAX_FRAME_PAYLOAD")
        }
        return FrameHeader(bodyLenUnsigned.toInt(), payloadLenUnsigned)
    }

    fun encodeFrame(body: ByteArray, payload: ByteArray = ByteArray(0)): ByteArray {
        require(body.size <= MAX_FRAME_BODY) { "body too large: ${body.size}" }
        require(payload.size.toLong() <= MAX_FRAME_PAYLOAD) { "payload too large: ${payload.size}" }
        val out = ByteArray(HEADER_LEN + body.size + payload.size)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(body.size)
        bb.putInt(payload.size)
        bb.put(body)
        bb.put(payload)
        return out
    }

    fun writeFrame(out: OutputStream, body: ByteArray, payload: ByteArray = ByteArray(0)) {
        require(body.size <= MAX_FRAME_BODY) { "body too large: ${body.size}" }
        require(payload.size.toLong() <= MAX_FRAME_PAYLOAD) { "payload too large: ${payload.size}" }
        val hdr = ByteArray(HEADER_LEN)
        val bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(body.size)
        bb.putInt(payload.size)
        out.write(hdr)
        out.write(body)
        if (payload.isNotEmpty()) out.write(payload)
        out.flush()
    }

    fun readFrame(input: InputStream, maxAllowedPayload: Long = MAX_FRAME_PAYLOAD): RawFrame {
        val hdrBytes = readExact(input, HEADER_LEN)
        val hdr = parseHeader(hdrBytes)
        if (hdr.payloadLen > maxAllowedPayload) {
            throw FrameLimitException("Frame payload length ${hdr.payloadLen} exceeds caller limit $maxAllowedPayload")
        }
        val body = readExact(input, hdr.bodyLen)
        val payload = if (hdr.payloadLen == 0L) {
            ByteArray(0)
        } else {
            readExact(input, hdr.payloadLen.toInt())
        }
        return RawFrame(body, payload)
    }

    fun readExact(input: InputStream, count: Int): ByteArray {
        if (count == 0) return ByteArray(0)
        val buf = ByteArray(count)
        var off = 0
        while (off < count) {
            val n = input.read(buf, off, count - off)
            if (n < 0) {
                throw EOFException("Truncated stream: expected $count bytes, got $off")
            }
            off += n
        }
        return buf
    }
}

class FrameLimitException(message: String) : IOException(message)
class MalformedCborException(message: String, cause: Throwable? = null) : IOException(message, cause)
