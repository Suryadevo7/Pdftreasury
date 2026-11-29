package com.pdftreasury.core.office

import com.pdftreasury.core.office.Ooxml.A
import com.pdftreasury.core.office.Ooxml.R
import com.pdftreasury.core.office.Ooxml.W
import com.pdftreasury.core.office.Ooxml.attr
import com.pdftreasury.core.office.Ooxml.elements
import com.pdftreasury.core.office.Ooxml.esc
import com.pdftreasury.core.office.Ooxml.kid
import com.pdftreasury.core.office.Ooxml.kids
import org.w3c.dom.Element
import java.io.File

/** Word (.docx) reader and writer. */
object Docx {

    // ---------------------------------------------------------------- reading
    fun read(file: File, report: Report? = null): Doc {
        val zip = Ooxml.readZip(file)
        val docXml = zip["word/document.xml"] ?: error("Not a Word document (word/document.xml missing)")
        val rels = Ooxml.rels(zip, "word/document.xml")
        val styleNames = styleNames(zip)
        val body = Ooxml.parse(docXml).documentElement.kid(W, "body") ?: error("Empty Word document")
        val blocks = mutableListOf<Block>()
        var pictures = 0
        for (el in body.elements()) {
            when (el.localName) {
                "p" -> {
                    val (block, pics) = paragraph(el, styleNames, zip, rels)
                    pics.forEach { blocks += it; pictures++ }
                    if (block != null) blocks += block
                }
                "tbl" -> blocks += table(el)
                "sdt" -> el.kid(W, "sdtContent")?.kids(W, "p")?.forEach { p ->
                    paragraph(p, styleNames, zip, rels).first?.let { blocks += it }
                }
            }
        }
        if (pictures > 0) report?.note("$pictures picture(s) found")
        return Doc(blocks)
    }

    private fun styleNames(zip: Map<String, ByteArray>): Map<String, String> {
        val bytes = zip["word/styles.xml"] ?: return emptyMap()
        return Ooxml.parse(bytes).documentElement.kids(W, "style").associate { s ->
            s.getAttributeNS(W, "styleId") to (s.kid(W, "name")?.getAttributeNS(W, "val") ?: "")
        }
    }

    private fun on(e: Element?): Boolean {
        if (e == null) return false
        val v = e.attr(W, "val") ?: return true
        return v !in setOf("0", "false", "none", "off")
    }

    fun runs(p: Element): List<Run> {
        val out = mutableListOf<Run>()
        fun visit(parent: Element) {
            for (c in parent.elements()) when (c.localName) {
                "r" -> {
                    val rpr = c.kid(W, "rPr")
                    val b = on(rpr?.kid(W, "b")); val i = on(rpr?.kid(W, "i")); val u = on(rpr?.kid(W, "u"))
                    val text = StringBuilder()
                    for (t in c.elements()) when (t.localName) {
                        "t" -> text.append(t.textContent)
                        "tab" -> text.append('\t')
                        "br", "cr" -> text.append('\n')
                    }
                    if (text.isNotEmpty()) out += Run(text.toString(), b, i, u)
                }
                "hyperlink", "smartTag", "ins", "fldSimple" -> visit(c)
            }
        }
        visit(p)
        return merge(out)
    }

    /** Join consecutive runs with the same formatting. */
    fun merge(runs: List<Run>): List<Run> {
        val out = mutableListOf<Run>()
        for (r in runs) {
            val last = out.lastOrNull()
            if (last != null && last.bold == r.bold && last.italic == r.italic && last.underline == r.underline && last.code == r.code)
                out[out.size - 1] = last.copy(text = last.text + r.text)
            else out += r
        }
        return out
    }

    private fun paragraph(p: Element, styles: Map<String, String>, zip: Map<String, ByteArray>,
                          rels: Map<String, String>): Pair<Block?, List<Picture>> {
        val ppr = p.kid(W, "pPr")
        val styleId = ppr?.kid(W, "pStyle")?.attr(W, "val") ?: ""
        val styleName = (styles[styleId] ?: styleId).lowercase()
        val pics = p.getElementsByTagNameNS(A, "blip").let { nl ->
            (0 until nl.length).mapNotNull { k ->
                val id = (nl.item(k) as Element).attr(R, "embed") ?: return@mapNotNull null
                val target = rels[id] ?: return@mapNotNull null
                zip[target]?.let { Picture(it, target.substringAfterLast('.').lowercase(), 0, 0) }
            }
        }
        val rs = runs(p)
        if (rs.isEmpty() || rs.all { it.text.isBlank() }) return null to pics
        val level = Regex("""heading\s*(\d)""").find(styleName)?.groupValues?.get(1)?.toInt()
            ?: if (styleName == "title") 1 else null
        val block = when {
            level != null -> Heading(level, rs)
            ppr?.kid(W, "numPr") != null || styleName.startsWith("list") -> ListItem(rs, ordered = styleName.contains("number"))
            else -> Para(rs)
        }
        return block to pics
    }

    private fun table(tbl: Element): Table {
        data class Raw(val cell: Cell, val vMerge: String?)
        val grid = mutableListOf<MutableList<Raw>>()
        for (tr in tbl.kids(W, "tr")) {
            val row = mutableListOf<Raw>()
            for (tc in tr.kids(W, "tc")) {
                val pr = tc.kid(W, "tcPr")
                val span = pr?.kid(W, "gridSpan")?.attr(W, "val")?.toIntOrNull() ?: 1
                val vm = pr?.kid(W, "vMerge")?.let { it.attr(W, "val") ?: "continue" }
                val rs = mutableListOf<Run>()
                tc.kids(W, "p").forEachIndexed { k, p -> if (k > 0) rs += Run("\n"); rs += runs(p) }
                val runs = merge(rs).let { if (it.lastOrNull()?.text == "\n") it.dropLast(1) else it }
                val nonEmpty = runs.filter { it.text.isNotBlank() }
                val bold = nonEmpty.isNotEmpty() && nonEmpty.all { it.bold }
                row += Raw(Cell(runs, bold, colSpan = span), vm)
                repeat(span - 1) { row += Raw(Cell(emptyList(), merged = true), null) }
            }
            grid += row
        }
        // vertical merges: "restart" cell grows, "continue" cells become placeholders
        val rows = grid.map { r -> r.map { it.cell }.toMutableList() }
        for (c in 0 until (grid.maxOfOrNull { it.size } ?: 0)) {
            var start = -1
            for (r in grid.indices) {
                val raw = grid[r].getOrNull(c) ?: continue
                when (raw.vMerge) {
                    "restart" -> start = r
                    "continue" -> if (start >= 0) {
                        rows[start][c] = rows[start][c].copy(rowSpan = rows[start][c].rowSpan + 1)
                        rows[r][c] = Cell(emptyList(), merged = true)
                    }
                    else -> start = -1
                }
            }
        }
        val widths = tbl.kid(W, "tblGrid")?.kids(W, "gridCol")?.map { it.attr(W, "w")?.toDoubleOrNull() ?: 1.0 }
        return Table(rows, widths?.takeIf { it.size == rows.maxOfOrNull { r -> r.size } })
    }

    // ---------------------------------------------------------------- writing
    private const val PAGE_W = 12240; private const val PAGE_H = 15840   // Letter, twips

    fun write(doc: Doc, file: File) {
        val media = linkedMapOf<String, ByteArray>()
        val body = StringBuilder()
        var landscape = doc.landscape
        fun sectPr(land: Boolean) = buildString {
            val (w, h) = if (land) PAGE_H to PAGE_W else PAGE_W to PAGE_H
            val m = 864
            append("<w:sectPr><w:pgSz w:w=\"$w\" w:h=\"$h\"${if (land) " w:orient=\"landscape\"" else ""}/>")
            append("<w:pgMar w:top=\"$m\" w:right=\"$m\" w:bottom=\"$m\" w:left=\"$m\" w:header=\"720\" w:footer=\"720\" w:gutter=\"0\"/></w:sectPr>")
        }
        for (b in doc.blocks) {
            when (b) {
                is Heading -> body.append(para(b.runs, "Heading${b.level.coerceIn(1, 3)}"))
                is Para -> body.append(para(b.runs, null))
                is ListItem -> body.append(para(listOf(Run(if (b.ordered) "${b.number}. " else "• ")) + b.runs, "ListParagraph"))
                is Table -> body.append(table(b, (if (landscape) PAGE_H else PAGE_W) - 2 * 864))
                is Picture -> {
                    val name = "image${media.size + 1}.${b.ext}"
                    media[name] = b.bytes
                    body.append(picture("rIdImg${media.size}", b, media.size))
                }
                is SectionBreak -> {
                    body.append("<w:p><w:pPr>${sectPr(landscape)}</w:pPr></w:p>")
                    landscape = b.landscape
                }
            }
        }
        val document = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:document xmlns:w="$W" xmlns:r="$R" xmlns:wp="http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing" xmlns:a="$A" xmlns:pic="http://schemas.openxmlformats.org/drawingml/2006/picture"><w:body>$body${sectPr(landscape)}</w:body></w:document>"""
        val rels = StringBuilder("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="${Ooxml.REL}">""")
        rels.append("""<Relationship Id="rIdStyles" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>""")
        media.keys.forEachIndexed { i, n -> rels.append("""<Relationship Id="rIdImg${i + 1}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/image" Target="media/$n"/>""") }
        rels.append("</Relationships>")
        val exts = media.keys.map { it.substringAfterLast('.') }.toSet()
        val entries = linkedMapOf(
            "[Content_Types].xml" to contentTypes(exts).toByteArray(),
            "_rels/.rels" to """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="${Ooxml.REL}"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>""".toByteArray(),
            "word/document.xml" to document.toByteArray(),
            "word/styles.xml" to STYLES.toByteArray(),
            "word/_rels/document.xml.rels" to rels.toString().toByteArray(),
        )
        media.forEach { (n, d) -> entries["word/media/$n"] = d }
        Ooxml.writeZip(entries, file)
    }

    private fun runXml(r: Run): String {
        val pr = buildString {
            if (r.bold) append("<w:b/>"); if (r.italic) append("<w:i/>"); if (r.underline) append("<w:u w:val=\"single\"/>")
            if (r.code) append("<w:rFonts w:ascii=\"Consolas\" w:hAnsi=\"Consolas\"/>")
        }
        val parts = r.text.split('\n')
        return parts.mapIndexed { i, t ->
            (if (i > 0) "<w:r><w:br/></w:r>" else "") +
                "<w:r>${if (pr.isNotEmpty()) "<w:rPr>$pr</w:rPr>" else ""}<w:t xml:space=\"preserve\">${esc(t)}</w:t></w:r>"
        }.joinToString("")
    }

    private fun para(runs: List<Run>, style: String?, right: Boolean = false): String {
        val ppr = buildString {
            if (style != null) append("<w:pStyle w:val=\"$style\"/>")
            if (right) append("<w:jc w:val=\"right\"/>")
        }
        return "<w:p>${if (ppr.isNotEmpty()) "<w:pPr>$ppr</w:pPr>" else ""}${runs.joinToString("") { runXml(it) }}</w:p>"
    }

    private fun table(t: Table, usable: Int): String {
        val cols = t.cols.coerceAtLeast(1)
        val rel = t.colWidths ?: List(cols) { 1.0 }
        val total = rel.sum().takeIf { it > 0 } ?: 1.0
        val tw = rel.map { (usable * it / total).toInt().coerceAtLeast(200) }
        val sb = StringBuilder("<w:tbl><w:tblPr><w:tblStyle w:val=\"TableGrid\"/><w:tblW w:w=\"0\" w:type=\"auto\"/>")
        sb.append("<w:tblBorders>")
        for (side in listOf("top", "left", "bottom", "right", "insideH", "insideV")) sb.append("<w:$side w:val=\"single\" w:sz=\"4\" w:space=\"0\" w:color=\"808080\"/>")
        sb.append("</w:tblBorders></w:tblPr><w:tblGrid>")
        tw.forEach { sb.append("<w:gridCol w:w=\"$it\"/>") }
        sb.append("</w:tblGrid>")
        // which grid cells continue a vertical merge
        val vCont = HashSet<Pair<Int, Int>>()
        t.rows.forEachIndexed { r, row -> row.forEachIndexed { c, cell -> for (k in 1 until cell.rowSpan) vCont += (r + k) to c } }
        t.rows.forEachIndexed { r, row ->
            sb.append("<w:tr>")
            var c = 0
            while (c < cols) {
                val cell = row.getOrNull(c) ?: Cell(emptyList())
                val cont = (r to c) in vCont
                if (cell.merged && !cont) { c++; continue }          // covered by a gridSpan
                val src = if (cont) t.rows.withIndex().last { (rr, rw) -> rr < r && rw.getOrNull(c)?.rowSpan?.let { it > r - rr } == true }.value[c] else cell
                val span = src.colSpan.coerceAtLeast(1)
                val w = (c until minOf(cols, c + span)).sumOf { tw[it] }
                sb.append("<w:tc><w:tcPr><w:tcW w:w=\"$w\" w:type=\"dxa\"/>")
                if (span > 1) sb.append("<w:gridSpan w:val=\"$span\"/>")
                if (cell.rowSpan > 1 && !cont) sb.append("<w:vMerge w:val=\"restart\"/>")
                if (cont) sb.append("<w:vMerge/>")
                sb.append("</w:tcPr>")
                val runs = if (cont) emptyList() else cell.runs.map { if (cell.bold) it.copy(bold = true) else it }
                sb.append(para(runs, null, cell.alignRight))
                sb.append("</w:tc>")
                c += span
            }
            sb.append("</w:tr>")
        }
        sb.append("</w:tbl><w:p/>")
        return sb.toString()
    }

    private fun picture(rid: String, p: Picture, id: Int): String {
        val maxW = 5.5 * 914400
        val (pw, ph) = if (p.widthPx > 0 && p.heightPx > 0) p.widthPx.toDouble() to p.heightPx.toDouble() else 4.0 to 3.0
        val cx = maxW.toLong(); val cy = (maxW * ph / pw).toLong()
        return """<w:p><w:r><w:drawing><wp:inline><wp:extent cx="$cx" cy="$cy"/><wp:docPr id="$id" name="Picture $id"/><a:graphic><a:graphicData uri="http://schemas.openxmlformats.org/drawingml/2006/picture"><pic:pic><pic:nvPicPr><pic:cNvPr id="$id" name="image$id"/><pic:cNvPicPr/></pic:nvPicPr><pic:blipFill><a:blip r:embed="$rid"/><a:stretch><a:fillRect/></a:stretch></pic:blipFill><pic:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="$cx" cy="$cy"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom></pic:spPr></pic:pic></a:graphicData></a:graphic></wp:inline></w:drawing></w:r></w:p>"""
    }

    private fun contentTypes(imageExts: Set<String>): String {
        val img = imageExts.joinToString("") { e ->
            val mime = when (e) { "jpg", "jpeg" -> "image/jpeg"; "png" -> "image/png"; "gif" -> "image/gif"; else -> "image/$e" }
            """<Default Extension="$e" ContentType="$mime"/>"""
        }
        return """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/>$img<Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/><Override PartName="/word/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml"/></Types>"""
    }

    private val STYLES = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:styles xmlns:w="$W"><w:docDefaults><w:rPrDefault><w:rPr><w:rFonts w:ascii="Calibri" w:hAnsi="Calibri" w:cs="Nirmala UI"/><w:sz w:val="22"/></w:rPr></w:rPrDefault><w:pPrDefault><w:pPr><w:spacing w:after="120"/></w:pPr></w:pPrDefault></w:docDefaults>
<w:style w:type="paragraph" w:default="1" w:styleId="Normal"><w:name w:val="Normal"/></w:style>
<w:style w:type="paragraph" w:styleId="Heading1"><w:name w:val="heading 1"/><w:basedOn w:val="Normal"/><w:pPr><w:keepNext/><w:spacing w:before="240"/><w:outlineLvl w:val="0"/></w:pPr><w:rPr><w:b/><w:sz w:val="32"/><w:color w:val="1F3864"/></w:rPr></w:style>
<w:style w:type="paragraph" w:styleId="Heading2"><w:name w:val="heading 2"/><w:basedOn w:val="Normal"/><w:pPr><w:keepNext/><w:spacing w:before="200"/><w:outlineLvl w:val="1"/></w:pPr><w:rPr><w:b/><w:sz w:val="28"/><w:color w:val="1F3864"/></w:rPr></w:style>
<w:style w:type="paragraph" w:styleId="Heading3"><w:name w:val="heading 3"/><w:basedOn w:val="Normal"/><w:pPr><w:keepNext/><w:outlineLvl w:val="2"/></w:pPr><w:rPr><w:b/><w:sz w:val="24"/></w:rPr></w:style>
<w:style w:type="paragraph" w:styleId="ListParagraph"><w:name w:val="List Paragraph"/><w:basedOn w:val="Normal"/><w:pPr><w:ind w:left="720" w:hanging="360"/></w:pPr></w:style>
<w:style w:type="table" w:styleId="TableGrid"><w:name w:val="Table Grid"/><w:tblPr><w:tblCellMar><w:left w:w="80" w:type="dxa"/><w:right w:w="80" w:type="dxa"/></w:tblCellMar></w:tblPr></w:style>
</w:styles>"""
}
