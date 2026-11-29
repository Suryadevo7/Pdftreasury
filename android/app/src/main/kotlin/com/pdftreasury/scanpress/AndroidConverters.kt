package com.pdftreasury.scanpress

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.pdftreasury.core.convert.ConvertContext
import com.pdftreasury.core.convert.ConvertRegistry
import com.pdftreasury.core.convert.Fmt
import com.pdftreasury.core.convert.OfficeConverters
import com.pdftreasury.core.convert.Quality
import com.pdftreasury.core.office.Block
import com.pdftreasury.core.office.Doc
import com.pdftreasury.core.office.Docx
import com.pdftreasury.core.office.Heading
import com.pdftreasury.core.office.Para
import com.pdftreasury.core.office.Pptx
import com.pdftreasury.core.office.Run
import com.pdftreasury.core.office.SectionBreak
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** A line of PDF text with its position (for paragraph / heading detection). */
data class PdfLine(val text: String, val top: Float, val bottom: Float, val size: Float, val bold: Boolean, val x: Float, val right: Float = x, val color: Int = 0xFF000000.toInt())

/** Text of one PDF page, as positioned lines. */
private class LineStripper : PDFTextStripper() {
    val lines = mutableListOf<PdfLine>()
    init { sortByPosition = true }

    override fun writeString(text: String, textPositions: MutableList<TextPosition>) {
        if (text.isBlank() || textPositions.isEmpty()) return
        val top = textPositions.minOf { it.yDirAdj - it.heightDir }
        val bottom = textPositions.maxOf { it.yDirAdj }
        val size = textPositions.map { it.fontSizeInPt }.sorted()[textPositions.size / 2]
        val bold = textPositions.count { p -> runCatching { p.font.name?.contains("Bold", true) == true }.getOrDefault(false) } > textPositions.size / 2
        val prev = lines.lastOrNull()
        // pieces of the same visual line are joined
        val left = textPositions.minOf { it.xDirAdj }
        val right = textPositions.maxOf { it.xDirAdj + it.widthDirAdj }
        if (prev != null && kotlin.math.abs(prev.bottom - bottom) < 2f && left - prev.right < size * 3)
            lines[lines.size - 1] = prev.copy(text = prev.text + " " + text.trim(), right = maxOf(prev.right, right), top = minOf(prev.top, top))
        else lines += PdfLine(text.trim(), top, bottom, size, bold, left, right)
    }
}

object PdfText {
    /** Lines of every page (empty list for pages without a text layer). */
    fun pages(file: File, cancel: (() -> Boolean)? = null): List<List<PdfLine>> = PdfKit.load(file).use { doc ->
        (1..doc.numberOfPages).map { p ->
            if (cancel?.invoke() == true) throw com.pdftreasury.core.CancelledException()
            val s = LineStripper().apply { startPage = p; endPage = p }
            s.getText(doc)
            s.lines.toList()
        }
    }

    /** Lines → paragraphs and headings (gap and font size heuristics). */
    fun blocks(lines: List<PdfLine>): List<Block> {
        if (lines.isEmpty()) return emptyList()
        val body = lines.map { it.size }.sorted()[lines.size / 2]
        val gaps = lines.zipWithNext { a, b -> b.top - a.bottom }.filter { it > -1 }.sorted()
        val normalGap = gaps.getOrNull(gaps.size / 2) ?: (body * 0.3f)
        val out = mutableListOf<Block>()
        val cur = StringBuilder()
        fun flush() { if (cur.isNotBlank()) out += Para(listOf(Run(cur.toString().trim()))); cur.clear() }
        var prev: PdfLine? = null
        for (l in lines) {
            val heading = l.size >= body * 1.25f && l.text.length < 120
            val gap = prev?.let { l.top - it.bottom } ?: 0f
            if (heading) {
                flush()
                val last = out.lastOrNull()
                if (last is Heading && prev != null && prev.size >= body * 1.25f && gap < normalGap * 2) out[out.size - 1] = Heading(last.level, listOf(Run(last.text + " " + l.text)))
                else out += Heading(if (l.size >= body * 1.6f) 1 else 2, listOf(Run(l.text)))
            } else {
                if (prev != null && (gap > normalGap * 1.8f + 1 || prev.size >= body * 1.25f)) flush()
                if (cur.isNotEmpty()) {
                    if (cur.endsWith("-") && l.text.firstOrNull()?.isLowerCase() == true) cur.setLength(cur.length - 1) else cur.append(' ')
                }
                cur.append(l.text)
            }
            prev = l
        }
        flush()
        return out
    }
}

/** On-device OCR (Latin + Devanagari), blocking - call off the main thread. */
object OcrBlocking {
    private val latin by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }
    private val deva by lazy { TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build()) }

    fun read(bmp: Bitmap): Text {
        val img = InputImage.fromBitmap(bmp, 0)
        val a = Tasks.await(latin.process(img))
        val letters = a.text.count { it.isLetter() }
        // Devanagari text read by the Latin model gives few, odd letters: try the other model
        if (letters < 40) {
            val b = runCatching { Tasks.await(deva.process(img)) }.getOrNull()
            if (b != null && b.text.count { it.isLetter() } > letters) return b
        }
        return a
    }

    fun paragraphs(bmp: Bitmap): List<String> = read(bmp).textBlocks.map { b -> b.lines.joinToString(" ") { it.text } }.filter { it.isNotBlank() }
}

/** Converters that need Android (PDF rendering, bitmaps, fonts, OCR). */
object AndroidConverters {
    private var done = false
    private lateinit var app: Context

    fun register(ctx: Context) {
        if (done) return
        done = true
        app = ctx.applicationContext
        val R = ConvertRegistry

        // documents -> PDF through the block model
        R.register(listOf(Fmt.DOCX, Fmt.XLSX, Fmt.TXT, Fmt.MD, Fmt.HTML, Fmt.CSV), Fmt.PDF, Quality.Good) { src, out, c ->
            val doc = OfficeConverters.readDoc(src, c.report)
            c.progress?.invoke(0.5, "Laying out pages")
            DocPdf.write(doc, out, c.cancel)
            c.note("laid out on A4 pages with the phone's fonts (headings, lists, tables, pictures kept; exact page layout may differ from Office)")
        }
        R.register(Fmt.PPTX, Fmt.PDF, Quality.Approximate) { src, out, c ->
            DocPdf.write(OfficeConverters.readDoc(src, c.report), out, c.cancel)
            c.note("slides become pages of text, tables and pictures (slide design and positions are not kept)")
        }

        // images -> PDF (one page per image, JPEG kept as is)
        R.register(Fmt.IMAGES, Fmt.PDF, Quality.Exact) { src, out, _ ->
            PdfKit.imageDoc(app, src).use { it.save(out) }
        }
        // image <-> image
        for (dst in listOf(Fmt.JPG, Fmt.PNG, Fmt.WEBP)) {
            R.register(Fmt.IMAGES, dst, if (dst == Fmt.PNG) Quality.Exact else Quality.Good) { src, out, c ->
                val bmp = Inputs.loadBitmap(app, Uri.fromFile(src), 8192)
                out.outputStream().use { encode(bmp, dst, it) }
                if (dst == Fmt.JPG && bmp.hasAlpha()) c.note("transparent areas became white")
            }
        }

        // PDF -> images (one per page; a ZIP when there are several pages)
        for (dst in listOf(Fmt.JPG, Fmt.PNG, Fmt.WEBP)) {
            R.register(Fmt.PDF, dst, Quality.Good) { src, out, c ->
                PdfBytesRenderer(src).use { r ->
                    val dpi = c.options.imageDpi.toDouble()
                    if (r.pageCount == 1) {
                        out.outputStream().use { encode(r.render(0, dpi), dst, it) }
                    } else {
                        ZipOutputStream(out.outputStream()).use { z ->
                            for (i in 0 until r.pageCount) {
                                c.check()
                                c.progress?.invoke(i.toDouble() / r.pageCount, "Page ${i + 1} of ${r.pageCount}")
                                z.putNextEntry(ZipEntry("${src.nameWithoutExtension}_page${(i + 1).toString().padStart(3, '0')}.${dst.ext}"))
                                val bmp = r.render(i, dpi)
                                encode(bmp, dst, z); bmp.recycle()
                                z.closeEntry()
                            }
                        }
                        c.zipped = true
                        c.note("${r.pageCount} pages → ${r.pageCount} images in a ZIP")
                    }
                    c.note("rendered at ${c.options.imageDpi} DPI")
                }
            }
        }

        // PDF -> text / Word (text layer, OCR for scanned pages)
        R.register(Fmt.PDF, Fmt.TXT, Quality.Good) { src, out, c ->
            val doc = pdfDoc(src, c)
            out.writeText(doc.plainText().replace("\u000c\n", "\u000c"))
        }
        R.register(Fmt.PDF, Fmt.DOCX, Quality.Approximate) { src, out, c ->
            Docx.write(pdfDoc(src, c), out)
            c.note("text, paragraphs and headings recovered; page layout, columns and images are not kept")
        }
        // PDF -> PowerPoint: each page becomes a picture slide
        R.register(Fmt.PDF, Fmt.PPTX, Quality.Good) { src, out, c ->
            PdfBytesRenderer(src).use { r ->
                val pages = (0 until r.pageCount).map { i ->
                    c.check()
                    c.progress?.invoke(i.toDouble() / r.pageCount, "Page ${i + 1} of ${r.pageCount}")
                    val bmp = r.render(i, 150.0)
                    val bytes = ByteArrayOutputStream().also { encode(bmp, Fmt.JPG, it) }.toByteArray()
                    val size = bmp.width * 72.0 / 150 to bmp.height * 72.0 / 150
                    bmp.recycle()
                    bytes to size
                }
                Pptx.writePictures(pages, emptyList(), out)
                c.note("each page is a full-slide picture (150 DPI); text is not editable")
            }
        }
    }

    fun encode(bmp: Bitmap, fmt: Fmt, out: java.io.OutputStream) {
        val b = if (fmt == Fmt.JPG && bmp.hasAlpha()) Bitmap.createBitmap(bmp.width, bmp.height, Bitmap.Config.ARGB_8888).also {
            it.eraseColor(Color.WHITE); android.graphics.Canvas(it).drawBitmap(bmp, 0f, 0f, null)
        } else bmp
        @Suppress("DEPRECATION")
        val cf = when (fmt) {
            Fmt.PNG -> Bitmap.CompressFormat.PNG
            Fmt.WEBP -> if (android.os.Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP
            else -> Bitmap.CompressFormat.JPEG
        }
        b.compress(cf, if (fmt == Fmt.PNG) 100 else 90, out)
    }

    /** PDF → block model: text layer per page, OCR when a page has none. */
    fun pdfDoc(src: File, c: ConvertContext): Doc {
        val pages = PdfText.pages(src, c.cancel)
        val blocks = mutableListOf<Block>()
        var ocred = 0
        var renderer: PdfBytesRenderer? = null
        try {
            pages.forEachIndexed { i, lines ->
                c.check()
                c.progress?.invoke(i.toDouble() / pages.size, "Reading page ${i + 1} of ${pages.size}")
                if (i > 0) blocks += SectionBreak()
                if (lines.sumOf { it.text.length } >= 10) blocks += PdfText.blocks(lines)
                else {
                    val r = renderer ?: PdfBytesRenderer(src).also { renderer = it }
                    val bmp = r.render(i, 300.0)
                    val paras = runCatching { OcrBlocking.paragraphs(bmp) }.getOrDefault(emptyList())
                    bmp.recycle()
                    if (paras.isNotEmpty()) ocred++
                    blocks += paras.map { Para(listOf(Run(it))) }
                }
            }
        } finally { renderer?.close() }
        if (ocred > 0) c.note("$ocred scanned page(s) read with on-device OCR (Latin and Devanagari scripts) - check the text")
        if (blocks.none { it !is SectionBreak }) c.note("no text found in this PDF")
        return Doc(blocks)
    }
}
