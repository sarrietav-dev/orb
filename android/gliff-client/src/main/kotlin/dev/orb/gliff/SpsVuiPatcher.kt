package dev.orb.gliff

/**
 * Injects minimal H.264 VUI bitstream restrictions (`max_num_reorder_frames = 0`)
 * into SPS NAL units that omit VUI parameters.
 *
 * Empirically discovered on `gliff-server 0.5.1` GPU mode (VA-API High Profile L5.1):
 * - SPS arrives with `vui_parameters_present_flag = 0`.
 * - Android `MediaCodec` decoders (and hardware phone decoders) therefore default to
 *   `output.delay.value = 8` (H.264 Annex E), buffering frame 0..7 indefinitely on
 *   idle, damage-driven desktops where only 1–3 frames are emitted.
 * - CPU mode (OpenH264 Baseline L4.0) already sets `vui_parameters_present_flag = 1`
 *   with `max_num_reorder_frames = 0, max_dec_frame_buffering = 1`, and is left unchanged.
 */
object SpsVuiPatcher {
    private val HIGH_PROFILE_IDS = setOf(
        100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135,
    )

    data class SpsInfo(
        val profileIdc: Int,
        val levelIdc: Int,
        val maxNumRefFrames: Int,
        val vuiPresentFlagBitOffset: Int,
        val vuiParametersPresent: Boolean,
        val maxNumReorderFrames: Int?,
        val maxDecFrameBuffering: Int?,
    )

    /**
     * Patches every NAL type 7 (SPS) unit in an Annex-B access unit if it lacks VUI parameters.
     * Returns the original array instance if no SPS needed patching.
     */
    fun patchAnnexB(accessUnit: ByteArray): ByteArray {
        val nals = GliffAvcDecoder.splitAnnexB(accessUnit)
        var changed = false
        val replacements = HashMap<Int, ByteArray>(2)
        for ((idx, nal) in nals.withIndex()) {
            if (nal.type == 7) {
                val orig = accessUnit.copyOfRange(nal.startWithPrefix, nal.end)
                val patched = patchSpsNal(orig)
                if (patched !== orig) {
                    replacements[idx] = patched
                    changed = true
                }
            }
        }
        if (!changed) return accessUnit

        var outSize = 0
        for ((idx, nal) in nals.withIndex()) {
            outSize += replacements[idx]?.size ?: (nal.end - nal.startWithPrefix)
        }
        val out = ByteArray(outSize)
        var cursor = 0
        for ((idx, nal) in nals.withIndex()) {
            val rep = replacements[idx]
            if (rep != null) {
                System.arraycopy(rep, 0, out, cursor, rep.size)
                cursor += rep.size
            } else {
                val len = nal.end - nal.startWithPrefix
                System.arraycopy(accessUnit, nal.startWithPrefix, out, cursor, len)
                cursor += len
            }
        }
        return out
    }

    /**
     * Patches a single SPS NAL unit (with 3- or 4-byte Annex-B start code).
     * Returns the original `spsWithStartCode` instance unchanged when VUI is already present
     * or if parsing fails defensively.
     */
    fun patchSpsNal(spsWithStartCode: ByteArray): ByteArray {
        val scLen = startCodeLen(spsWithStartCode)
        if (scLen == 0 || scLen + 1 >= spsWithStartCode.size) return spsWithStartCode
        val nalHeader = spsWithStartCode[scLen]
        if ((nalHeader.toInt() and 0x1F) != 7) return spsWithStartCode

        val ebsp = spsWithStartCode.copyOfRange(scLen + 1, spsWithStartCode.size)
        val rbsp = removeEmulationPrevention(ebsp)
        val info = parseSps(rbsp) ?: return spsWithStartCode
        if (info.vuiParametersPresent) return spsWithStartCode

        val writer = BitWriter()
        // Copy all bits strictly before vui_parameters_present_flag.
        val reader = BitReader(rbsp)
        for (i in 0 until info.vuiPresentFlagBitOffset) {
            writer.writeBit(reader.readBit())
        }

        // Append minimal VUI specifying zero reorder frames so frame 0 renders immediately.
        writer.writeBit(1) // vui_parameters_present_flag
        writer.writeBit(0) // aspect_ratio_info_present_flag
        writer.writeBit(0) // overscan_info_present_flag
        writer.writeBit(0) // video_signal_type_present_flag
        writer.writeBit(0) // chroma_loc_info_present_flag
        writer.writeBit(0) // timing_info_present_flag
        writer.writeBit(0) // nal_hrd_parameters_present_flag
        writer.writeBit(0) // vcl_hrd_parameters_present_flag
        writer.writeBit(0) // pic_struct_present_flag
        writer.writeBit(1) // bitstream_restriction_flag
        writer.writeBit(1) // motion_vectors_over_pic_boundaries_flag
        writer.writeUe(0)  // max_bytes_per_pic_denom
        writer.writeUe(0)  // max_bits_per_mb_denom
        writer.writeUe(16) // log2_max_mv_length_horizontal
        writer.writeUe(16) // log2_max_mv_length_vertical
        writer.writeUe(0)  // max_num_reorder_frames
        writer.writeUe(info.maxNumRefFrames.coerceAtLeast(1)) // max_dec_frame_buffering
        // RBSP trailing stop bit + zero padding to byte boundary.
        writer.writeBit(1)
        writer.alignZero()

        val patchedRbsp = writer.toByteArray()
        val patchedEbsp = addEmulationPrevention(patchedRbsp)
        val result = ByteArray(scLen + 1 + patchedEbsp.size)
        System.arraycopy(spsWithStartCode, 0, result, 0, scLen)
        result[scLen] = nalHeader
        System.arraycopy(patchedEbsp, 0, result, scLen + 1, patchedEbsp.size)
        return result
    }

    fun inspectSpsNal(spsWithStartCode: ByteArray): SpsInfo? {
        val scLen = startCodeLen(spsWithStartCode)
        if (scLen == 0 || scLen + 1 >= spsWithStartCode.size) return null
        val nalHeader = spsWithStartCode[scLen]
        if ((nalHeader.toInt() and 0x1F) != 7) return null
        val rbsp = removeEmulationPrevention(spsWithStartCode.copyOfRange(scLen + 1, spsWithStartCode.size))
        return parseSps(rbsp)
    }

    private fun startCodeLen(data: ByteArray): Int = when {
        data.size >= 4 && data[0] == 0.toByte() && data[1] == 0.toByte() && data[2] == 0.toByte() && data[3] == 1.toByte() -> 4
        data.size >= 3 && data[0] == 0.toByte() && data[1] == 0.toByte() && data[2] == 1.toByte() -> 3
        else -> 0
    }

    private fun parseSps(rbsp: ByteArray): SpsInfo? {
        return try {
            val r = BitReader(rbsp)
            val profileIdc = r.readBits(8)
            r.readBits(8) // constraint_set flags + reserved_zero_2bits
            val levelIdc = r.readBits(8)
            r.readUe() // seq_parameter_set_id

            if (profileIdc in HIGH_PROFILE_IDS) {
                val chromaFormatIdc = r.readUe()
                if (chromaFormatIdc == 3) {
                    r.readBit() // separate_colour_plane_flag
                }
                r.readUe() // bit_depth_luma_minus8
                r.readUe() // bit_depth_chroma_minus8
                r.readBit() // qpprime_y_zero_transform_bypass_flag
                val seqScalingMatrixPresent = r.readBit()
                if (seqScalingMatrixPresent == 1) {
                    val count = if (chromaFormatIdc != 3) 8 else 12
                    for (i in 0 until count) {
                        val listPresent = r.readBit()
                        if (listPresent == 1) {
                            val sizeOfList = if (i < 6) 16 else 64
                            var lastScale = 8
                            var nextScale = 8
                            for (j in 0 until sizeOfList) {
                                if (nextScale != 0) {
                                    val deltaScale = r.readSe()
                                    nextScale = (lastScale + deltaScale + 256) % 256
                                }
                                lastScale = if (nextScale == 0) lastScale else nextScale
                            }
                        }
                    }
                }
            }

            r.readUe() // log2_max_frame_num_minus4
            val picOrderCntType = r.readUe()
            if (picOrderCntType == 0) {
                r.readUe() // log2_max_pic_order_cnt_lsb_minus4
            } else if (picOrderCntType == 1) {
                r.readBit() // delta_pic_order_always_zero_flag
                r.readSe() // offset_for_non_ref_pic
                r.readSe() // offset_for_top_to_bottom_field
                val numRefInCycle = r.readUe()
                for (i in 0 until numRefInCycle) {
                    r.readSe()
                }
            }

            val maxNumRefFrames = r.readUe()
            r.readBit() // gaps_in_frame_num_value_allowed_flag
            r.readUe() // pic_width_in_mbs_minus1
            r.readUe() // pic_height_in_map_units_minus1
            val frameMbsOnly = r.readBit()
            if (frameMbsOnly == 0) {
                r.readBit() // mb_adaptive_frame_field_flag
            }
            r.readBit() // direct_8x8_inference_flag
            val frameCropping = r.readBit()
            if (frameCropping == 1) {
                r.readUe() // left
                r.readUe() // right
                r.readUe() // top
                r.readUe() // bottom
            }

            val vuiBitOffset = r.bitPosition
            val vuiPresent = r.readBit() == 1
            var reorder: Int? = null
            var decBuf: Int? = null
            if (vuiPresent) {
                val aspectRatioPresent = r.readBit() == 1
                if (aspectRatioPresent) {
                    val aspectIdc = r.readBits(8)
                    if (aspectIdc == 255) { // Extended_SAR
                        r.readBits(16)
                        r.readBits(16)
                    }
                }
                if (r.readBit() == 1) r.readBit() // overscan_appropriate_flag
                if (r.readBit() == 1) { // video_signal_type_present_flag
                    r.readBits(3) // video_format
                    r.readBit() // video_full_range_flag
                    if (r.readBit() == 1) { // colour_description_present_flag
                        r.readBits(8)
                        r.readBits(8)
                        r.readBits(8)
                    }
                }
                if (r.readBit() == 1) { // chroma_loc_info_present_flag
                    r.readUe()
                    r.readUe()
                }
                if (r.readBit() == 1) { // timing_info_present_flag
                    r.readBits(32)
                    r.readBits(32)
                    r.readBit()
                }
                val nalHrd = r.readBit() == 1
                if (nalHrd) skipHrd(r)
                val vclHrd = r.readBit() == 1
                if (vclHrd) skipHrd(r)
                if (nalHrd || vclHrd) r.readBit() // low_delay_hrd_flag
                r.readBit() // pic_struct_present_flag
                if (r.readBit() == 1) { // bitstream_restriction_flag
                    r.readBit() // motion_vectors_over_pic_boundaries_flag
                    r.readUe() // max_bytes_per_pic_denom
                    r.readUe() // max_bits_per_mb_denom
                    r.readUe() // log2_max_mv_length_horizontal
                    r.readUe() // log2_max_mv_length_vertical
                    reorder = r.readUe()
                    decBuf = r.readUe()
                }
            }

            SpsInfo(
                profileIdc = profileIdc,
                levelIdc = levelIdc,
                maxNumRefFrames = maxNumRefFrames,
                vuiPresentFlagBitOffset = vuiBitOffset,
                vuiParametersPresent = vuiPresent,
                maxNumReorderFrames = reorder,
                maxDecFrameBuffering = decBuf,
            )
        } catch (_: IndexOutOfBoundsException) {
            null
        }
    }

    private fun skipHrd(r: BitReader) {
        val cpbCntMinus1 = r.readUe()
        r.readBits(4) // bit_rate_scale
        r.readBits(4) // cpb_size_scale
        for (i in 0..cpbCntMinus1) {
            r.readUe()
            r.readUe()
            r.readBit()
        }
        r.readBits(5) // initial_cpb_removal_delay_length_minus1
        r.readBits(5) // cpb_removal_delay_length_minus1
        r.readBits(5) // dpb_output_delay_length_minus1
        r.readBits(5) // time_offset_length
    }

    private fun removeEmulationPrevention(ebsp: ByteArray): ByteArray {
        val out = ByteArray(ebsp.size)
        var outLen = 0
        var zeros = 0
        for (b in ebsp) {
            val v = b.toInt() and 0xFF
            if (zeros >= 2 && v == 0x03) {
                zeros = 0
                continue
            }
            out[outLen++] = b
            zeros = if (v == 0x00) zeros + 1 else 0
        }
        return out.copyOf(outLen)
    }

    private fun addEmulationPrevention(rbsp: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream(rbsp.size + 8)
        var zeros = 0
        for (b in rbsp) {
            val v = b.toInt() and 0xFF
            if (zeros >= 2 && v <= 0x03) {
                out.write(0x03)
                zeros = 0
            }
            out.write(v)
            zeros = if (v == 0x00) zeros + 1 else 0
        }
        return out.toByteArray()
    }

    private class BitReader(private val data: ByteArray) {
        var bitPosition: Int = 0
            private set

        fun readBit(): Int {
            val byteIdx = bitPosition ushr 3
            if (byteIdx >= data.size) throw IndexOutOfBoundsException("BitReader EOF at bit $bitPosition")
            val shift = 7 - (bitPosition and 7)
            bitPosition++
            return (data[byteIdx].toInt() ushr shift) and 1
        }

        fun readBits(count: Int): Int {
            var v = 0
            repeat(count) {
                v = (v shl 1) or readBit()
            }
            return v
        }

        fun readUe(): Int {
            var zeros = 0
            while (readBit() == 0) {
                zeros++
                if (zeros > 31) throw IndexOutOfBoundsException("Invalid Exp-Golomb code")
            }
            if (zeros == 0) return 0
            return ((1 shl zeros) - 1) + readBits(zeros)
        }

        fun readSe(): Int {
            val k = readUe()
            return if ((k and 1) == 1) (k + 1) ushr 1 else -(k ushr 1)
        }
    }

    private class BitWriter {
        private val bytes = java.io.ByteArrayOutputStream()
        private var current = 0
        private var bitCount = 0

        fun writeBit(bit: Int) {
            current = (current shl 1) or (bit and 1)
            bitCount++
            if (bitCount == 8) {
                bytes.write(current)
                current = 0
                bitCount = 0
            }
        }

        fun writeUe(value: Int) {
            require(value >= 0)
            val codeNum = value + 1
            val bits = 32 - Integer.numberOfLeadingZeros(codeNum)
            repeat(bits - 1) { writeBit(0) }
            for (i in (bits - 1) downTo 0) {
                writeBit((codeNum ushr i) and 1)
            }
        }

        fun alignZero() {
            while (bitCount != 0) writeBit(0)
        }

        fun toByteArray(): ByteArray {
            check(bitCount == 0) { "BitWriter not byte-aligned" }
            return bytes.toByteArray()
        }
    }
}
