package com.pdftreasury.core

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.util.Locale
import java.util.zip.Deflater

/** One page's image, already encoded, ready to be placed into a PDF. */
class EncodedPage(
    val kind: Kind,
    private val bytes: ByteArray?,
    val width: Int,
    val height: Int,
    val color: Boolean,         // RGB (true) or gray (false); ignored for 1-bit kinds
    val pageWidthPt: Double,
    val pageHeightPt: Double,
    val dpi: Double,
    val quality: Int? = null,
    /** big documents: the encoded bytes live in this file instead of memory */
    private val file: File? = null,
    private val length: Int = bytes?.size ?: file!!.length().toInt(),
) {
    enum class Kind { JBIG2, FLATE_1BIT, JPEG }

    val data: ByteArray get() = bytes ?: file!!.readBytes()
    val nbytes: Int get() = length

    fun writeTo(out: OutputStream) {
        if (bytes != null) out.write(bytes) else file!!.inputStream().use { it.copyTo(out, 256 * 1024) }
    }

    /** The same page with its bytes moved to a file in [dir]. */
    fun spilled(dir: File): EncodedPage {
        if (bytes == null) return this
        dir.mkdirs()
        val f = File.createTempFile("page", ".enc", dir).apply { writeBytes(bytes) }
        return EncodedPage(kind, null, width, height, color, pageWidthPt, pageHeightPt, dpi, quality, f, bytes.size)
    }
}

/** Counts bytes; optionally forwards them. */
private class Counting(private val out: OutputStream?) : OutputStream() {
    var count = 0L
    override fun write(b: Int) { out?.write(b); count++ }
    override fun write(b: ByteArray, off: Int, len: Int) { out?.write(b, off, len); count += len }
    fun skip(n: Int) { count += n }
    override fun flush() { out?.flush() }
}

/**
 * Minimal PDF 1.5 writer: one image per page, no /Info or XMP metadata, all
 * non-stream objects packed in a Flate-compressed object stream, with a
 * compressed cross-reference stream.
 */
object PdfWriter {
    private fun fmt(v: Double): String {
        val s = String.format(Locale.US, "%.3f", v)
        return s.trimEnd('0').trimEnd('.')
    }

    private fun deflate(data: ByteArray): ByteArray {
        val d = Deflater(Deflater.BEST_COMPRESSION)
        d.setInput(data); d.finish()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        while (!d.finished()) {
            val n = d.deflate(buf)
            out.write(buf, 0, n)
        }
        d.end()
        return out.toByteArray()
    }

    private fun imageDict(p: EncodedPage, length: Int): String {
        val base = "/Type /XObject /Subtype /Image /Width ${p.width} /Height ${p.height}"
        return when (p.kind) {
            EncodedPage.Kind.JBIG2 ->
                "<< $base /ColorSpace /DeviceGray /BitsPerComponent 1 /Filter /JBIG2Decode /Length $length >>"
            EncodedPage.Kind.FLATE_1BIT ->
                "<< $base /ColorSpace /DeviceGray /BitsPerComponent 1 /Filter /FlateDecode /Length $length >>"
            EncodedPage.Kind.JPEG -> {
                val cs = if (p.color) "/DeviceRGB" else "/DeviceGray"
                "<< $base /ColorSpace $cs /BitsPerComponent 8 /Filter /DCTDecode /Length $length >>"
            }
        }
    }

    fun build(pages: List<EncodedPage>): ByteArray = ByteArrayOutputStream().also { write(pages, it) }.toByteArray()

    /** Exact size of the PDF [build] would make, without touching the image bytes. */
    fun size(pages: List<EncodedPage>): Long = write(pages, null)

    /** Stream the PDF (null = only count). Returns its size. Any number of pages. */
    fun write(pages: List<EncodedPage>, target: OutputStream?): Long {
        require(pages.isNotEmpty())
        // Object numbering: 1 catalog, 2 pages, then per page (page, content, image),
        // then the object stream, then the xref stream.
        val n = pages.size
        val pageObj = { i: Int -> 3 + 3 * i }
        val contentObj = { i: Int -> 4 + 3 * i }
        val imageObj = { i: Int -> 5 + 3 * i }
        val objStmNum = 3 + 3 * n
        val xrefNum = objStmNum + 1
        val size = xrefNum + 1

        // non-stream objects -> object stream
        val small = linkedMapOf<Int, String>()
        small[1] = "<< /Type /Catalog /Pages 2 0 R >>"
        small[2] = "<< /Type /Pages /Kids [${(0 until n).joinToString(" ") { "${pageObj(it)} 0 R" }}] /Count $n >>"
        pages.forEachIndexed { i, p ->
            small[pageObj(i)] = "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 ${fmt(p.pageWidthPt)} ${fmt(p.pageHeightPt)}] " +
                "/Resources << /XObject << /Im0 ${imageObj(i)} 0 R >> >> /Contents ${contentObj(i)} 0 R >>"
        }

        val out = Counting(target?.buffered(256 * 1024))
        fun w(s: String) = out.write(s.toByteArray(Charsets.ISO_8859_1))
        w("%PDF-1.5\n")
        out.write(byteArrayOf('%'.code.toByte(), 0xE2.toByte(), 0xE3.toByte(), 0xCF.toByte(), 0xD3.toByte(), '\n'.code.toByte()))

        val offsets = HashMap<Int, Long>()
        fun stream(num: Int, dict: String, data: ByteArray?, page: EncodedPage? = null) {
            offsets[num] = out.count
            w("$num 0 obj\n$dict\nstream\n")
            when {
                data != null -> out.write(data)
                target == null -> out.skip(page!!.nbytes)
                else -> page!!.writeTo(out)
            }
            w("\nendstream\nendobj\n")
        }

        pages.forEachIndexed { i, p ->
            val content = "q ${fmt(p.pageWidthPt)} 0 0 ${fmt(p.pageHeightPt)} 0 0 cm /Im0 Do Q"
                .toByteArray(Charsets.ISO_8859_1)
            stream(contentObj(i), "<< /Length ${content.size} >>", content)
            stream(imageObj(i), imageDict(p, p.nbytes), null, p)
        }

        // object stream
        val header = StringBuilder()
        val body = StringBuilder()
        val indexInStm = HashMap<Int, Int>()
        small.entries.forEachIndexed { k, (num, obj) ->
            indexInStm[num] = k
            header.append(num).append(' ').append(body.length).append(' ')
            body.append(obj).append('\n')
        }
        val first = header.length
        val stmRaw = (header.toString() + body.toString()).toByteArray(Charsets.ISO_8859_1)
        val stmData = deflate(stmRaw)
        stream(objStmNum, "<< /Type /ObjStm /N ${small.size} /First $first /Filter /FlateDecode /Length ${stmData.size} >>", stmData)

        // cross-reference stream: W [1 4 2]
        val xrefOffset = out.count
        offsets[xrefNum] = xrefOffset
        val rows = ByteArrayOutputStream()
        fun row(type: Int, f2: Long, f3: Int) {
            rows.write(type)
            for (s in intArrayOf(24, 16, 8, 0)) rows.write(((f2 shr s) and 0xFF).toInt())
            rows.write((f3 shr 8) and 0xFF); rows.write(f3 and 0xFF)
        }
        for (num in 0 until size) {
            when {
                num == 0 -> row(0, 0, 0xFFFF)
                indexInStm.containsKey(num) -> row(2, objStmNum.toLong(), indexInStm[num]!!)
                else -> row(1, offsets[num]!!, 0)
            }
        }
        val xrefData = deflate(rows.toByteArray())
        w("$xrefNum 0 obj\n<< /Type /XRef /Size $size /W [1 4 2] /Root 1 0 R /Filter /FlateDecode /Length ${xrefData.size} >>\nstream\n")
        out.write(xrefData)
        w("\nendstream\nendobj\nstartxref\n$xrefOffset\n%%EOF\n")
        out.flush()
        return out.count
    }

    /** Flate-compressed 1-bit page data (fallback when JBIG2 is off). */
    fun flate1bit(page: Bilevel): ByteArray = deflate(page.packRows())
}
