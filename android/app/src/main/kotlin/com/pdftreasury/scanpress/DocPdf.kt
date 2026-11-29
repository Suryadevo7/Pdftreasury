package com.pdftreasury.scanpress

import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.UnderlineSpan
import com.pdftreasury.core.office.Block
import com.pdftreasury.core.office.Doc
import com.pdftreasury.core.office.Heading
import com.pdftreasury.core.office.ListItem
import com.pdftreasury.core.office.Para
import com.pdftreasury.core.office.Picture
import com.pdftreasury.core.office.Run
import com.pdftreasury.core.office.SectionBreak
import com.pdftreasury.core.office.Table
import java.io.File
import kotlin.math.max
import kotlin.math.min

/**
 * Renders the shared document model to PDF with Android's own text layout,
 * so every script the phone can display (Hindi, Tamil, Arabic...) shapes correctly.
 * Units are PDF points (A4 = 595 x 842).
 */
object DocPdf {
    private const val W = 595f
    private const val H = 842f
    private const val M = 48f

    fun spans(runs: List<Run>): CharSequence {
        val sb = SpannableStringBuilder()
        for (r in runs) {
            val s = sb.length
            sb.append(r.text)
            val e = sb.length
            if (e == s) continue
            val style = (if (r.bold) Typeface.BOLD else 0) or (if (r.italic) Typeface.ITALIC else 0)
            if (style != 0) sb.setSpan(StyleSpan(style), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (r.underline) sb.setSpan(UnderlineSpan(), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (r.code) sb.setSpan(TypefaceSpan("monospace"), s, e, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return sb
    }

    fun layout(text: CharSequence, paint: TextPaint, width: Float, align: Layout.Alignment = Layout.Alignment.ALIGN_NORMAL): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, paint, max(1, width.toInt()))
            .setAlignment(align).setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_LTR)
            .setLineSpacing(0f, 1.15f).setIncludePad(false).build()

    fun paint(size: Float, bold: Boolean = false, color: Int = Color.BLACK) = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = size; this.color = color
        if (bold) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private class Writer(val out: File, landscape: Boolean, val cancel: (() -> Boolean)?) {
        val pdf = PdfDocument()
        var page: PdfDocument.Page? = null
        var landscape = landscape
        var y = 0f
        var n = 0
        val pw get() = if (landscape) H else W
        val ph get() = if (landscape) W else H
        val width get() = pw - 2 * M
        val canvas: Canvas get() = page!!.canvas

        fun newPage(land: Boolean = landscape) {
            if (cancel?.invoke() == true) throw com.pdftreasury.core.CancelledException()
            page?.let { pdf.finishPage(it) }
            landscape = land
            n++
            page = pdf.startPage(PdfDocument.PageInfo.Builder(pw.toInt(), ph.toInt(), n).create())
            y = M
        }

        fun room(h: Float) { if (page == null || (y + h > ph - M && y > M + 1)) newPage() }

        fun draw(l: StaticLayout, x: Float = M, gapAfter: Float = 6f) {
            // split long paragraphs across pages line by line
            var line = 0
            while (line < l.lineCount) {
                room(l.getLineBottom(line).toFloat() - l.getLineTop(line))
                val top = l.getLineTop(line).toFloat()
                var last = line
                while (last + 1 < l.lineCount && y + l.getLineBottom(last + 1) - top <= ph - M) last++
                canvas.save()
                canvas.clipRect(x - 2, y, x + l.width + 2, y + l.getLineBottom(last) - top)
                canvas.translate(x, y - top)
                l.draw(canvas)
                canvas.restore()
                y += l.getLineBottom(last) - top
                line = last + 1
                if (line < l.lineCount) newPage()
            }
            y += gapAfter
        }

        fun finish() {
            if (page == null) newPage()
            pdf.finishPage(page!!)
            out.outputStream().use { pdf.writeTo(it) }
            pdf.close()
        }
    }

    fun write(doc: Doc, out: File, cancel: (() -> Boolean)? = null) {
        val w = Writer(out, doc.landscape, cancel)
        val body = paint(11f)
        for (b in doc.blocks) block(w, b, body)
        w.finish()
    }

    private fun block(w: Writer, b: Block, body: TextPaint) {
        when (b) {
            is Heading -> {
                val size = when (b.level) { 1 -> 20f; 2 -> 16f; else -> 13.5f }
                val l = layout(spans(b.runs), paint(size, bold = true, color = 0xFF1F3A68.toInt()), w.width)
                w.room(l.height + size)               // keep heading with what follows
                w.y += if (w.y > M) size * 0.6f else 0f
                w.draw(l, gapAfter = size * 0.4f)
            }
            is Para -> if (b.text.isBlank()) w.y += 8f else w.draw(layout(spans(b.runs), body, w.width))
            is ListItem -> {
                val bullet = if (b.ordered) "${b.number}." else "•"
                val l = layout(spans(b.runs), body, w.width - 18f)
                w.room(l.getLineBottom(0).toFloat())
                w.canvas.drawText(bullet, M + 2f, w.y + l.getLineBaseline(0), body)
                w.draw(l, M + 18f, gapAfter = 3f)
            }
            is Table -> table(w, b)
            is Picture -> picture(w, b)
            is SectionBreak -> w.newPage(b.landscape)
        }
    }

    private fun table(w: Writer, t: Table) {
        val cols = t.cols
        if (cols == 0) return
        val rel = t.colWidths?.takeIf { it.size >= cols }?.take(cols) ?: List(cols) { 1.0 }
        val sum = rel.sum().takeIf { it > 0 } ?: cols.toDouble()
        val widths = rel.map { (it / sum * w.width).toFloat() }
        val size = when { cols <= 6 -> 10f; cols <= 10 -> 8.5f; cols <= 16 -> 7f; else -> 6f }
        val pad = 3f
        val normal = paint(size); val bold = paint(size, bold = true)
        val border = Paint().apply { style = Paint.Style.STROKE; strokeWidth = 0.6f; color = 0xFF8A93A6.toInt() }
        val shade = Paint().apply { color = 0xFFEFF3FA.toInt() }
        w.room(size * 3)
        for ((ri, row) in t.rows.withIndex()) {
            val cells = mutableListOf<Triple<Float, Float, StaticLayout?>>()   // x, width, layout
            var x = M; var c = 0
            for (cell in row) {
                if (c >= cols) break
                val span = min(max(1, cell.colSpan), cols - c)
                val cw = widths.subList(c, c + span).sum()
                val l = if (cell.merged || cell.text.isEmpty()) null else layout(spans(cell.runs.map { if (cell.bold) it.copy(bold = true) else it }),
                    if (cell.bold) bold else normal, cw - 2 * pad, if (cell.alignRight) Layout.Alignment.ALIGN_OPPOSITE else Layout.Alignment.ALIGN_NORMAL)
                cells += Triple(x, cw, l)
                x += cw; c += span
            }
            if (c < cols) cells += Triple(x, widths.subList(c, cols).sum(), null)
            val h = min((cells.maxOfOrNull { it.third?.height ?: 0 } ?: 0) + 2 * pad, w.ph - 2 * M)
            w.room(h)
            val header = ri == 0 && row.all { it.bold || it.text.isEmpty() }
            for ((cx, cw, l) in cells) {
                val r = RectF(cx, w.y, cx + cw, w.y + h)
                if (header) w.canvas.drawRect(r, shade)
                w.canvas.drawRect(r, border)
                if (l != null) {
                    w.canvas.save(); w.canvas.clipRect(r); w.canvas.translate(cx + pad, w.y + pad); l.draw(w.canvas); w.canvas.restore()
                }
            }
            w.y += h
        }
        w.y += 10f
    }

    private fun picture(w: Writer, p: Picture) {
        val bmp = runCatching { BitmapFactory.decodeByteArray(p.bytes, 0, p.bytes.size) }.getOrNull() ?: return
        val maxH = w.ph - 2 * M
        // 96 DPI pictures, never wider than the text column
        var dw = bmp.width * 0.75f; var dh = bmp.height * 0.75f
        val s = min(1f, min(w.width / dw, maxH / dh)); dw *= s; dh *= s
        w.room(dh)
        w.canvas.drawBitmap(bmp, null, RectF(M, w.y, M + dw, w.y + dh), Paint(Paint.FILTER_BITMAP_FLAG))
        w.y += dh + 8f
        bmp.recycle()
    }
}
