package com.pdftreasury.core

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * Lossless JBIG2 generic-region encoder (MQ arithmetic coder, template 0,
 * nominal AT pixels, TPGDON) producing the PDF-embedded stream format.
 *
 * Kotlin port of desktop/app/jbig2.py. Output is byte-for-byte identical to
 * the Python encoder (checked by Jbig2Test against golden files), which was
 * verified to decode bit-exactly in MuPDF and Poppler. Never uses symbol
 * (text-region) coding, so characters can't be substituted.
 */
object Jbig2 {
    private val QE = intArrayOf(
        0x5601, 0x3401, 0x1801, 0x0AC1, 0x0521, 0x0221, 0x5601, 0x5401, 0x4801, 0x3801, 0x3001,
        0x2401, 0x1C01, 0x1601, 0x5601, 0x5401, 0x5101, 0x4801, 0x3801, 0x3401, 0x3001, 0x2801,
        0x2401, 0x2201, 0x1C01, 0x1801, 0x1601, 0x1401, 0x1201, 0x1101, 0x0AC1, 0x09C1, 0x08A1,
        0x0521, 0x0441, 0x02A1, 0x0221, 0x0141, 0x0111, 0x0085, 0x0049, 0x0025, 0x0015, 0x0009,
        0x0005, 0x0001, 0x5601)
    private val NMPS = intArrayOf(
        1, 2, 3, 4, 5, 38, 7, 8, 9, 10, 11, 12, 13, 29, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25,
        26, 27, 28, 29, 30, 31, 32, 33, 34, 35, 36, 37, 38, 39, 40, 41, 42, 43, 44, 45, 45, 46)
    private val NLPS = intArrayOf(
        1, 6, 9, 12, 29, 33, 6, 14, 14, 14, 17, 18, 20, 21, 14, 14, 15, 16, 17, 18, 19, 19, 20, 21,
        22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33, 34, 35, 36, 37, 38, 39, 40, 41, 42, 43, 46)
    private val SWITCH = intArrayOf(
        1, 0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
        0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)

    private const val SLTP_CONTEXT_T0 = 0x9B25
    private val AT = intArrayOf(3, -1, -3, -1, 2, -2, -2, -2)

    private class MQ {
        var a = 0x8000
        var c = 0L
        var ct = 12
        var b = 0
        val out = ByteArrayOutputStream()   // first byte = dummy before BPST
        val state = ByteArray(1 shl 16)
        val mps = ByteArray(1 shl 16)

        private fun byteOut() {
            if (b == 0xFF) {
                out.write(b); b = ((c shr 20) and 0xFF).toInt(); c = c and 0xFFFFF; ct = 7; return
            }
            if (c < 0x8000000L) {
                out.write(b); b = ((c shr 19) and 0xFF).toInt(); c = c and 0x7FFFF; ct = 8; return
            }
            b += 1
            if (b == 0xFF) {
                c = c and 0x7FFFFFF
                out.write(b); b = ((c shr 20) and 0xFF).toInt(); c = c and 0xFFFFF; ct = 7; return
            }
            out.write(b); b = ((c shr 19) and 0xFF).toInt(); c = c and 0x7FFFF; ct = 8
        }

        private fun renorm() {
            do {
                a = a shl 1; c = c shl 1; ct--
                if (ct == 0) byteOut()
            } while (a and 0x8000 == 0)
        }

        fun encode(cx: Int, d: Int) {
            val i = state[cx].toInt()
            val qe = QE[i]
            a -= qe
            if (mps[cx].toInt() == d) {
                if (a and 0x8000 == 0) {
                    if (a < qe) a = qe else c += qe.toLong()
                    state[cx] = NMPS[i].toByte()
                    renorm()
                } else {
                    c += qe.toLong()
                }
            } else {
                if (a < qe) c += qe.toLong() else a = qe
                if (SWITCH[i] == 1) mps[cx] = (1 - mps[cx]).toByte()
                state[cx] = NLPS[i].toByte()
                renorm()
            }
        }

        fun flush(): ByteArray {
            val temp = c + a
            c = c or 0xFFFF
            if (c >= temp) c -= 0x8000
            c = c shl ct; byteOut()
            c = c shl ct; byteOut()
            if (b != 0xFF) { out.write(b); b = 0xFF }
            out.write(b)
            out.write(0xAC)
            val all = out.toByteArray()
            return all.copyOfRange(1, all.size)
        }
    }

    /** Arithmetic-coded generic region for [black] (row-major, 1 = black). */
    fun encodeGenericRegion(black: ByteArray, w: Int, h: Int, tpgd: Boolean = true): ByteArray {
        val enc = MQ()
        fun px(x: Int, y: Int): Int =
            if (x < 0 || x >= w || y < 0) 0 else black[y * w + x].toInt()
        var ltp = 0
        for (y in 0 until h) {
            if (tpgd) {
                val typical = if (rowEquals(black, w, y)) 1 else 0
                enc.encode(SLTP_CONTEXT_T0, typical xor ltp)
                ltp = typical
                if (typical == 1) continue
            }
            for (x in 0 until w) {
                val ctx = px(x - 1, y) or
                    (px(x - 2, y) shl 1) or
                    (px(x - 3, y) shl 2) or
                    (px(x - 4, y) shl 3) or
                    (px(x + AT[0], y + AT[1]) shl 4) or
                    (px(x + 2, y - 1) shl 5) or
                    (px(x + 1, y - 1) shl 6) or
                    (px(x, y - 1) shl 7) or
                    (px(x - 1, y - 1) shl 8) or
                    (px(x - 2, y - 1) shl 9) or
                    (px(x + AT[2], y + AT[3]) shl 10) or
                    (px(x + AT[4], y + AT[5]) shl 11) or
                    (px(x + 1, y - 2) shl 12) or
                    (px(x, y - 2) shl 13) or
                    (px(x - 1, y - 2) shl 14) or
                    (px(x + AT[6], y + AT[7]) shl 15)
                enc.encode(ctx, black[y * w + x].toInt())
            }
        }
        return enc.flush()
    }

    /** Row y identical to row y-1 (row -1 is all white). */
    private fun rowEquals(black: ByteArray, w: Int, y: Int): Boolean {
        val o = y * w
        if (y == 0) {
            for (x in 0 until w) if (black[o + x].toInt() != 0) return false
            return true
        }
        val p = o - w
        for (x in 0 until w) if (black[o + x] != black[p + x]) return false
        return true
    }

    private fun segment(number: Int, type: Int, page: Int, data: ByteArray): ByteArray {
        val bb = ByteBuffer.allocate(11 + data.size)
        bb.putInt(number).put(type.toByte()).put(0).put(page.toByte()).putInt(data.size).put(data)
        return bb.array()
    }

    /** Bi-level page (white = paper) -> JBIG2 stream for PDF JBIG2Decode. */
    fun encodePdfStream(page: Bilevel, tpgd: Boolean = true): ByteArray {
        val w = page.width; val h = page.height
        val black = ByteArray(w * h) { if (page.white[it]) 0 else 1 }
        val pageInfo = ByteBuffer.allocate(19).putInt(w).putInt(h).putInt(0).putInt(0)
            .put(0x01).putShort(0).array()
        val region = ByteArrayOutputStream()
        region.write(ByteBuffer.allocate(17).putInt(w).putInt(h).putInt(0).putInt(0).put(0).array())
        region.write(if (tpgd) 0x08 else 0x00)
        for (v in AT) region.write(v and 0xFF)
        region.write(encodeGenericRegion(black, w, h, tpgd))
        return segment(0, 48, 1, pageInfo) + segment(1, 38, 1, region.toByteArray())
    }
}

/** A 1-bit page; [white] is row-major, true = paper. */
class Bilevel(val width: Int, val height: Int, val white: BooleanArray) {
    companion object {
        /** From an 8-bit Mat-like buffer: >127 = white. */
        fun fromGrayBytes(w: Int, h: Int, px: ByteArray): Bilevel =
            Bilevel(w, h, BooleanArray(w * h) { (px[it].toInt() and 0xFF) > 127 })
    }

    /** Pack as PDF DeviceGray 1-bit samples (1 = white), rows padded to bytes. */
    fun packRows(): ByteArray {
        val stride = (width + 7) / 8
        val out = ByteArray(stride * height)
        for (y in 0 until height) {
            val o = y * width
            for (x in 0 until width) if (white[o + x]) {
                val i = y * stride + (x shr 3)
                out[i] = (out[i].toInt() or (0x80 ushr (x and 7))).toByte()
            }
        }
        return out
    }
}
