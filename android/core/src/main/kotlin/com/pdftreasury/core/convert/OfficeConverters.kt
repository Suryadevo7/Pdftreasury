package com.pdftreasury.core.convert

import com.pdftreasury.core.office.Block
import com.pdftreasury.core.office.Cell
import com.pdftreasury.core.office.Doc
import com.pdftreasury.core.office.Docx
import com.pdftreasury.core.office.Heading
import com.pdftreasury.core.office.Para
import com.pdftreasury.core.office.Pptx
import com.pdftreasury.core.office.Report
import com.pdftreasury.core.office.Run
import com.pdftreasury.core.office.SectionBreak
import com.pdftreasury.core.office.Sheet
import com.pdftreasury.core.office.Table
import com.pdftreasury.core.office.TextFormats
import com.pdftreasury.core.office.XCell
import com.pdftreasury.core.office.Xlsx
import com.pdftreasury.core.office.parseNumber
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** Pure-JVM converters between Office / text formats (no Android APIs). */
object OfficeConverters {
    private var done = false

    /** Read any office/text format into the block model. */
    fun readDoc(file: File, report: Report? = null): Doc = when (Fmt.detect(file.name)) {
        Fmt.DOCX -> Docx.read(file, report)
        Fmt.XLSX -> xlsxDoc(file, ConvertContext(ConvertOptions(), report ?: Report()))
        Fmt.PPTX -> Pptx.read(file, report)
        Fmt.MD -> TextFormats.fromMarkdown(TextFormats.readText(file))
        Fmt.HTML -> TextFormats.fromHtml(TextFormats.readText(file), report)
        Fmt.TXT -> TextFormats.fromText(TextFormats.readText(file))
        Fmt.CSV -> Doc(listOf(Table(TextFormats.parseCsv(TextFormats.readText(file)).map { r -> r.map { Cell.of(it, alignRight = parseNumber(it) != null) } })))
        else -> throw IllegalArgumentException("Can't read ${file.name} as a document")
    }

    private fun xlsxDoc(src: File, ctx: ConvertContext): Doc {
        val sheets = Xlsx.read(src)
        val blocks = mutableListOf<Block>()
        var formulas = 0; var uncached = 0
        val wide = mutableListOf<String>()
        var firstLandscape = false
        sheets.forEachIndexed { i, sh ->
            sh.rows.forEach { r -> r.forEach { c -> if (c.formula != null) { formulas++; if (c.value == null) uncached++ } } }
            val landscape = ctx.options.landscape == "yes" || (ctx.options.landscape == "auto" && sh.cols > 20)
            if (sh.cols > 20) wide += sh.name
            if (i == 0) firstLandscape = landscape else blocks += SectionBreak(landscape)
            blocks += Heading(1, listOf(Run(sh.name)))
            val rows = sh.rows.map { r -> r.map { if (it.value == null && it.formula != null) it.copy(display = it.formula) else it } }
            blocks += Xlsx.toTable(sh.copy(rows = rows))
        }
        ctx.note("${sheets.size} sheet(s) → heading + table each (column widths, bold, merged cells, displayed number formats kept)")
        if (formulas > 0) ctx.note("$formulas formula(s) saved as values" + if (uncached > 0) " ($uncached had no saved result and are shown as formulas)" else "")
        if (wide.isNotEmpty()) ctx.note("sheet(s) wider than 20 columns (${wide.joinToString()}): " +
            if (ctx.options.landscape != "no") "put on landscape pages" else "may be cramped - try landscape")
        ZipInputStream(src.inputStream()).use { z ->
            var charts = 0; var pics = 0
            while (true) { val e = z.nextEntry ?: break; if (e.name.startsWith("xl/charts/chart")) charts++; if (e.name.startsWith("xl/media/")) pics++ }
            if (charts > 0) ctx.note("$charts chart(s) not converted")
            if (pics > 0) ctx.note("$pics picture(s) not included")
        }
        return Doc(blocks, firstLandscape)
    }

    private fun tableToSheet(t: Table, name: String): Sheet {
        val merges = mutableListOf<IntArray>()
        val rows = t.rows.mapIndexed { r, row ->
            row.mapIndexed { c, cell ->
                if (cell.colSpan > 1 || cell.rowSpan > 1) merges += intArrayOf(r, c, r + cell.rowSpan - 1, c + cell.colSpan - 1)
                if (cell.merged) XCell(null, "") else {
                    val num = parseNumber(cell.text)
                    XCell(num?.toDouble() ?: cell.text.ifEmpty { null }, cell.text, cell.bold)
                }
            }
        }
        val widths = (0 until t.cols).associateWith { c ->
            (rows.maxOfOrNull { it.getOrNull(c)?.display?.length ?: 0 } ?: 8).coerceIn(8, 58) + 2.0
        }
        return Sheet(name, rows, merges, widths)
    }

    fun register() {
        if (done) return
        done = true
        val R = ConvertRegistry

        R.register(Fmt.DOCX, Fmt.XLSX, Quality.Good) { src, out, ctx ->
            val doc = Docx.read(src, ctx.report)
            val sheets = doc.tables.mapIndexed { i, t -> tableToSheet(t, "Table ${i + 1}") }.toMutableList()
            val paras = doc.blocks.filter { it is Para || it is Heading }
            if (paras.isNotEmpty() || sheets.isEmpty()) {
                sheets += Sheet("Text", paras.map { b ->
                    val (text, bold) = when (b) { is Heading -> b.text to true; is Para -> b.text to false; else -> "" to false }
                    listOf(XCell(text, text, bold))
                }, colWidths = mapOf(0 to 100.0))
            }
            Xlsx.write(sheets, out)
            val merged = doc.tables.sumOf { t -> t.rows.sumOf { r -> r.count { it.colSpan > 1 || it.rowSpan > 1 } } }
            ctx.note("${doc.tables.size} table(s) → ${doc.tables.size} sheet(s)" +
                (if (merged > 0) ", $merged merged cell range(s) kept" else "") + ", bold kept, numbers stored as numbers")
            if (paras.isNotEmpty()) ctx.note("${paras.size} paragraph(s) → the 'Text' sheet, one per row")
        }
        R.register(Fmt.XLSX, Fmt.DOCX, Quality.Good) { src, out, ctx -> Docx.write(xlsxDoc(src, ctx), out) }

        R.register(Fmt.CSV, Fmt.XLSX, Quality.Exact) { src, out, ctx ->
            val rows = TextFormats.parseCsv(TextFormats.readText(src)).map { r -> r.map { v -> XCell(parseNumber(v)?.toDouble() ?: v.ifEmpty { null }, v) } }
            Xlsx.write(listOf(Sheet("Sheet1", rows)), out)
            ctx.note("numbers stored as numbers")
        }
        R.register(Fmt.XLSX, Fmt.CSV, Quality.Good) { src, out, ctx ->
            val sheets = Xlsx.read(src)
            fun csv(sh: Sheet) = "﻿" + TextFormats.toCsv(sh.rows.map { r -> r.map { c -> when (val v = c.value) {
                is Double -> if (v == Math.floor(v) && Math.abs(v) < 1e15) v.toLong().toString() else v.toString()
                null -> ""; else -> v.toString() } } })
            if (sheets.size == 1) out.writeText(csv(sheets[0]))
            else {
                ZipOutputStream(out.outputStream()).use { z ->
                    sheets.forEach { sh -> z.putNextEntry(ZipEntry(sh.name.replace(Regex("""[\\/:*?"<>|]"""), "_") + ".csv")); z.write(csv(sh).toByteArray()); z.closeEntry() }
                }
                ctx.zipped = true
                ctx.note("${sheets.size} sheets → ${sheets.size} CSV files in a ZIP")
            }
            ctx.note("values only (formatting and formulas are not part of CSV)")
        }

        // documents <-> text formats
        R.register(Fmt.DOCX, Fmt.TXT, Quality.Good) { src, out, ctx ->
            out.writeText(Docx.read(src, ctx.report).plainText()); ctx.note("text only; tables written as tab-separated lines")
        }
        R.register(Fmt.DOCX, Fmt.HTML, Quality.Good) { src, out, ctx ->
            out.writeText(TextFormats.toHtml(Docx.read(src, ctx.report)))
            ctx.note("structure kept (headings, lists, tables, bold/italic); page layout and fonts not kept")
        }
        R.register(Fmt.DOCX, Fmt.MD, Quality.Good) { src, out, ctx ->
            out.writeText(TextFormats.toMarkdown(Docx.read(src, ctx.report))); ctx.note("headings, emphasis, lists and tables kept")
        }
        R.register(Fmt.TXT, Fmt.DOCX, Quality.Exact) { src, out, _ -> Docx.write(TextFormats.fromText(TextFormats.readText(src)), out) }
        R.register(Fmt.MD, Fmt.DOCX, Quality.Good) { src, out, ctx ->
            Docx.write(TextFormats.fromMarkdown(TextFormats.readText(src)), out)
            ctx.note("Markdown headings, emphasis, lists, code and tables converted to Word styles")
        }
        R.register(Fmt.HTML, Fmt.DOCX, Quality.Good) { src, out, ctx ->
            Docx.write(TextFormats.fromHtml(TextFormats.readText(src), ctx.report), out)
            ctx.note("headings, paragraphs, bold/italic, lists and tables kept; CSS styling and scripts dropped")
        }
        R.register(Fmt.MD, Fmt.HTML, Quality.Exact) { src, out, _ ->
            out.writeText("<!doctype html><html><head><meta charset=\"utf-8\"></head><body>" + TextFormats.markdownToHtml(TextFormats.readText(src)) + "</body></html>")
        }
        R.register(Fmt.TXT, Fmt.MD, Quality.Exact) { src, out, _ ->
            out.writeText(TextFormats.readText(src).replace(Regex("([\\\\`*_#\\[\\]])"), "\\\\$1"))
        }
        R.register(Fmt.MD, Fmt.TXT, Quality.Approximate) { src, out, ctx ->
            out.writeText(TextFormats.fromMarkdown(TextFormats.readText(src)).plainText()); ctx.note("Markdown formatting removed")
        }
        R.register(Fmt.HTML, Fmt.TXT, Quality.Good) { src, out, ctx ->
            out.writeText(TextFormats.fromHtml(TextFormats.readText(src), ctx.report).plainText()); ctx.note("text only")
        }
        R.register(Fmt.PPTX, Fmt.DOCX, Quality.Approximate) { src, out, ctx -> Docx.write(Pptx.read(src, ctx.report), out) }
        R.register(Fmt.PPTX, Fmt.TXT, Quality.Good) { src, out, ctx -> out.writeText(Pptx.read(src, ctx.report).plainText()) }
    }
}
