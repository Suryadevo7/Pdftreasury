package com.pdftreasury.core.office

import com.pdftreasury.core.office.Ooxml.R
import com.pdftreasury.core.office.Ooxml.S
import com.pdftreasury.core.office.Ooxml.all
import com.pdftreasury.core.office.Ooxml.attr
import com.pdftreasury.core.office.Ooxml.esc
import com.pdftreasury.core.office.Ooxml.kid
import com.pdftreasury.core.office.Ooxml.kids
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

/** One spreadsheet cell. `display` is the text Excel would show. */
data class XCell(
    val value: Any?,              // String, Double, Boolean or null
    val display: String,
    val bold: Boolean = false,
    val formula: String? = null,
    val numFmt: String? = null,
)

data class Sheet(
    val name: String,
    val rows: List<List<XCell>>,
    val merges: List<IntArray> = emptyList(),   // [r0, c0, r1, c1] 0-based inclusive
    val colWidths: Map<Int, Double> = emptyMap(),
) {
    val cols: Int get() = rows.maxOfOrNull { it.size } ?: 0
}

/** Excel (.xlsx) reader and writer. */
object Xlsx {
    private val BUILTIN = mapOf(
        0 to "General", 1 to "0", 2 to "0.00", 3 to "#,##0", 4 to "#,##0.00", 9 to "0%", 10 to "0.00%",
        11 to "0.00E+00", 14 to "mm-dd-yy", 15 to "d-mmm-yy", 16 to "d-mmm", 17 to "mmm-yy", 18 to "h:mm AM/PM",
        19 to "h:mm:ss AM/PM", 20 to "h:mm", 21 to "h:mm:ss", 22 to "m/d/yy h:mm", 49 to "@",
    )

    fun cellRef(ref: String): Pair<Int, Int> {
        var col = 0; var i = 0
        while (i < ref.length && ref[i].isLetter()) { col = col * 26 + (ref[i].uppercaseChar() - 'A' + 1); i++ }
        return (ref.substring(i).toInt() - 1) to (col - 1)
    }

    fun colName(c: Int): String { var n = c + 1; val sb = StringBuilder(); while (n > 0) { val r = (n - 1) % 26; sb.insert(0, 'A' + r); n = (n - 1) / 26 }; return sb.toString() }

    // ---------------------------------------------------------------- reading
    fun read(file: File): List<Sheet> {
        val zip = Ooxml.readZip(file)
        val wb = Ooxml.parse(zip["xl/workbook.xml"] ?: error("Not an Excel workbook")).documentElement
        val rels = Ooxml.rels(zip, "xl/workbook.xml")
        val shared = zip["xl/sharedStrings.xml"]?.let { b ->
            Ooxml.parse(b).documentElement.kids(S, "si").map { si -> si.all(S, "t").joinToString("") { it.textContent } }
        } ?: emptyList()
        // styles: per cellXfs index -> (number format, bold)
        val xf = mutableListOf<Pair<String, Boolean>>()
        zip["xl/styles.xml"]?.let { b ->
            val st = Ooxml.parse(b).documentElement
            val custom = st.kid(S, "numFmts")?.kids(S, "numFmt")?.associate { it.getAttribute("numFmtId").toInt() to it.getAttribute("formatCode") } ?: emptyMap()
            val fonts = st.kid(S, "fonts")?.kids(S, "font")?.map { f -> f.kid(S, "b")?.let { (it.getAttribute("val") ?: "1") !in setOf("0", "false") } ?: false } ?: emptyList()
            st.kid(S, "cellXfs")?.kids(S, "xf")?.forEach { x ->
                val id = x.getAttribute("numFmtId").toIntOrNull() ?: 0
                val fontId = x.getAttribute("fontId").toIntOrNull() ?: 0
                xf += (custom[id] ?: BUILTIN[id] ?: "General") to (fonts.getOrNull(fontId) ?: false)
            }
        }
        val sheets = mutableListOf<Sheet>()
        for (s in wb.kid(S, "sheets")?.kids(S, "sheet") ?: emptyList()) {
            val path = rels[s.attr(R, "id")] ?: continue
            val root = Ooxml.parse(zip[path] ?: continue).documentElement
            val grid = HashMap<Pair<Int, Int>, XCell>()
            var maxR = -1; var maxC = -1
            for (row in root.kid(S, "sheetData")?.kids(S, "row") ?: emptyList()) {
                for (c in row.kids(S, "c")) {
                    val (r, col) = cellRef(c.getAttribute("r"))
                    val t = c.getAttribute("t")
                    val styleIdx = c.getAttribute("s").toIntOrNull() ?: 0
                    val (fmt, bold) = xf.getOrNull(styleIdx) ?: ("General" to false)
                    val f = c.kid(S, "f")?.textContent
                    val v = c.kid(S, "v")?.textContent
                    val value: Any? = when (t) {
                        "s" -> v?.toIntOrNull()?.let { shared.getOrNull(it) }
                        "inlineStr" -> c.kid(S, "is")?.all(S, "t")?.joinToString("") { it.textContent }
                        "str", "e" -> v
                        "b" -> v == "1"
                        else -> v?.toDoubleOrNull()
                    }
                    if (value == null && f == null) continue
                    grid[r to col] = XCell(value, display(value, fmt), bold, f?.let { "=$it" }, fmt)
                    if (r > maxR) maxR = r; if (col > maxC) maxC = col
                }
            }
            val rows = (0..maxR).map { r -> (0..maxC).map { c -> grid[r to c] ?: XCell(null, "") } }
            val merges = root.kid(S, "mergeCells")?.kids(S, "mergeCell")?.map { m ->
                val parts = m.getAttribute("ref").split(":")
                val a = parts[0]; val b = parts.getOrElse(1) { parts[0] }
                val (r0, c0) = cellRef(a); val (r1, c1) = cellRef(b)
                intArrayOf(r0, c0, r1, c1)
            } ?: emptyList()
            val widths = HashMap<Int, Double>()
            root.kid(S, "cols")?.kids(S, "col")?.forEach { col ->
                val w = col.getAttribute("width").toDoubleOrNull() ?: return@forEach
                for (i in col.getAttribute("min").toInt()..col.getAttribute("max").toInt().coerceAtMost(maxC + 1)) widths[i - 1] = w
            }
            sheets += Sheet(s.getAttribute("name"), rows, merges, widths)
        }
        return sheets
    }

    /** Approximate Excel's displayed text for a value + number format. */
    fun display(v: Any?, format: String?): String {
        val fmt = (format ?: "General").split(';')[0]
        return when (v) {
            null -> ""
            is Boolean -> if (v) "TRUE" else "FALSE"
            is String -> v
            is Double -> {
                val f = fmt.lowercase().replace("\\", "").replace("\"", "")
                val isDate = Regex("[dmyhs]").containsMatchIn(f.replace(Regex("\\[[^]]*]"), "")) && !f.contains("0") && f != "general" && f != "@"
                if (isDate) return date(v, f)
                if (fmt == "General" || fmt == "@") {
                    if (v == Math.floor(v) && abs(v) < 1e15) v.roundToLong().toString()
                    else String.format(Locale.US, "%.10g", v).trimEnd('0').trimEnd('.').let { if (it.contains('e')) v.toString() else it }
                } else {
                    val prefix = Regex("[$€£₹¥]").find(fmt)?.value ?: ""
                    val pct = fmt.contains('%')
                    val x = if (pct) v * 100 else v
                    val dec = Regex("""0\.(0+)""").find(fmt)?.groupValues?.get(1)?.length ?: 0
                    val body = if (fmt.contains(',')) String.format(Locale.US, "%,.${dec}f", x) else String.format(Locale.US, "%.${dec}f", x)
                    prefix + body + (if (pct) "%" else "")
                }
            }
            else -> v.toString()
        }
    }

    private fun date(serial: Double, f: String): String {
        val dt = LocalDateTime.of(1899, 12, 30, 0, 0).plusSeconds((serial * 86400).roundToLong())
        return runCatching { dt.format(DateTimeFormatter.ofPattern(javaPattern(f), Locale.US)) }
            .getOrElse { dt.toLocalDate().toString() }
    }

    /** Excel date/time format -> java.time pattern ('m' means minutes next to h or s). */
    fun javaPattern(excel: String): String {
        val f = excel.replace(Regex("\\[[^]]*]"), "")
        val tokens = mutableListOf<String>()
        var i = 0
        while (i < f.length) {
            val c = f[i].lowercaseChar()
            if (f.regionMatches(i, "am/pm", 0, 5, true)) { tokens += "a"; i += 5; continue }
            if (c in "ymdhs") {
                var j = i
                while (j < f.length && f[j].lowercaseChar() == c) j++
                tokens += c.toString().repeat(j - i); i = j; continue
            }
            tokens += if (f[i] == '\'') "''" else "'" + f[i] + "'"
            i++
        }
        val out = StringBuilder()
        tokens.forEachIndexed { k, t ->
            val prev = tokens.subList(0, k).lastOrNull { it.first() in "ymdhs" }
            val next = tokens.subList(k + 1, tokens.size).firstOrNull { it.first() in "ymdhs" }
            out.append(when {
                t.startsWith("y") -> if (t.length <= 2) "yy" else "yyyy"
                t.startsWith("m") && t.length <= 2 && (prev?.startsWith("h") == true || next?.startsWith("s") == true) -> "mm"
                t.startsWith("m") -> when (t.length) { 1 -> "M"; 2 -> "MM"; 3 -> "MMM"; else -> "MMMM" }
                t.startsWith("d") -> when (t.length) { 1 -> "d"; 2 -> "dd"; 3 -> "EEE"; else -> "EEEE" }
                t.startsWith("h") -> if ("a" in tokens) (if (t.length == 1) "h" else "hh") else (if (t.length == 1) "H" else "HH")
                t.startsWith("s") -> "ss"
                else -> t
            })
        }
        return out.toString()
    }

    // ---------------------------------------------------------------- writing
    fun write(sheets: List<Sheet>, file: File) {
        val names = mutableSetOf<String>()
        fun safeName(n: String): String {
            var b = n.replace(Regex("""[\\/?*\[\]:]"""), "_").take(31).ifBlank { "Sheet" }
            var k = 2; val base = b
            while (!names.add(b.lowercase().let { b })) { b = "${base.take(28)} ($k)"; k++ }
            return b
        }
        val entries = linkedMapOf<String, ByteArray>()
        val wbSheets = StringBuilder(); val wbRels = StringBuilder(); val ctSheets = StringBuilder()
        // number formats used -> custom ids from 164
        val fmtIds = linkedMapOf<String, Int>()
        val styles = linkedMapOf<Pair<Int, Boolean>, Int>(Pair(0, false) to 0)   // (numFmtId, bold) -> xf index
        fun styleFor(fmt: String?, bold: Boolean): Int {
            val id = when (fmt) {
                null, "", "General" -> 0
                else -> BUILTIN.entries.firstOrNull { it.value == fmt }?.key ?: fmtIds.getOrPut(fmt) { 164 + fmtIds.size }
            }
            return styles.getOrPut(id to bold) { styles.size }
        }
        sheets.forEachIndexed { i, sh ->
            val n = i + 1
            val sb = StringBuilder("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?><worksheet xmlns="$S" xmlns:r="$R">""")
            if (sh.colWidths.isNotEmpty()) {
                sb.append("<cols>")
                sh.colWidths.toSortedMap().forEach { (c, w) -> sb.append("<col min=\"${c + 1}\" max=\"${c + 1}\" width=\"${"%.1f".format(Locale.US, w)}\" customWidth=\"1\"/>") }
                sb.append("</cols>")
            }
            sb.append("<sheetData>")
            sh.rows.forEachIndexed { r, row ->
                sb.append("<row r=\"${r + 1}\">")
                row.forEachIndexed { c, cell ->
                    if (cell.value == null && cell.formula == null && !cell.bold) return@forEachIndexed
                    val ref = "${colName(c)}${r + 1}"
                    val s = styleFor(cell.numFmt, cell.bold)
                    val sAttr = if (s != 0) " s=\"$s\"" else ""
                    when {
                        cell.formula != null -> sb.append("<c r=\"$ref\"$sAttr><f>${esc(cell.formula.removePrefix("="))}</f>${(cell.value as? Double)?.let { "<v>$it</v>" } ?: ""}</c>")
                        cell.value is Double -> sb.append("<c r=\"$ref\"$sAttr><v>${cell.value}</v></c>")
                        cell.value is Number -> sb.append("<c r=\"$ref\"$sAttr><v>${cell.value}</v></c>")
                        cell.value is Boolean -> sb.append("<c r=\"$ref\"$sAttr t=\"b\"><v>${if (cell.value) 1 else 0}</v></c>")
                        cell.value != null -> sb.append("<c r=\"$ref\"$sAttr t=\"inlineStr\"><is><t xml:space=\"preserve\">${esc(cell.value.toString())}</t></is></c>")
                        else -> sb.append("<c r=\"$ref\"$sAttr/>")
                    }
                }
                sb.append("</row>")
            }
            sb.append("</sheetData>")
            if (sh.merges.isNotEmpty()) {
                sb.append("<mergeCells count=\"${sh.merges.size}\">")
                sh.merges.forEach { m -> sb.append("<mergeCell ref=\"${colName(m[1])}${m[0] + 1}:${colName(m[3])}${m[2] + 1}\"/>") }
                sb.append("</mergeCells>")
            }
            sb.append("</worksheet>")
            entries["xl/worksheets/sheet$n.xml"] = sb.toString().toByteArray()
            wbSheets.append("<sheet name=\"${esc(safeName(sh.name))}\" sheetId=\"$n\" r:id=\"rId$n\"/>")
            wbRels.append("<Relationship Id=\"rId$n\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet$n.xml\"/>")
            ctSheets.append("<Override PartName=\"/xl/worksheets/sheet$n.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>")
        }
        val stylesXml = buildString {
            append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?><styleSheet xmlns="$S">""")
            if (fmtIds.isNotEmpty()) {
                append("<numFmts count=\"${fmtIds.size}\">")
                fmtIds.forEach { (code, id) -> append("<numFmt numFmtId=\"$id\" formatCode=\"${esc(code)}\"/>") }
                append("</numFmts>")
            }
            append("""<fonts count="2"><font><sz val="11"/><name val="Calibri"/></font><font><b/><sz val="11"/><name val="Calibri"/></font></fonts>""")
            append("""<fills count="2"><fill><patternFill patternType="none"/></fill><fill><patternFill patternType="gray125"/></fill></fills>""")
            append("""<borders count="1"><border><left/><right/><top/><bottom/><diagonal/></border></borders>""")
            append("""<cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs>""")
            append("<cellXfs count=\"${styles.size}\">")
            styles.keys.forEach { (id, bold) -> append("<xf numFmtId=\"$id\" fontId=\"${if (bold) 1 else 0}\" fillId=\"0\" borderId=\"0\" xfId=\"0\"${if (id != 0) " applyNumberFormat=\"1\"" else ""}${if (bold) " applyFont=\"1\"" else ""}/>") }
            append("</cellXfs><cellStyles count=\"1\"><cellStyle name=\"Normal\" xfId=\"0\" builtinId=\"0\"/></cellStyles></styleSheet>")
        }
        entries["[Content_Types].xml"] = ("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/><Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>$ctSheets</Types>""").toByteArray()
        entries["_rels/.rels"] = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="${Ooxml.REL}"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/></Relationships>""".toByteArray()
        entries["xl/workbook.xml"] = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><workbook xmlns="$S" xmlns:r="$R"><sheets>$wbSheets</sheets></workbook>""".toByteArray()
        entries["xl/_rels/workbook.xml.rels"] = ("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="${Ooxml.REL}">$wbRels<Relationship Id="rIdStyles" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/></Relationships>""").toByteArray()
        entries["xl/styles.xml"] = stylesXml.toByteArray()
        Ooxml.writeZip(entries, file)
    }

    /** Sheet -> Word table block (merges, bold, right-aligned numbers, widths). */
    fun toTable(sh: Sheet): Table {
        val covered = HashSet<Pair<Int, Int>>()
        val starts = HashMap<Pair<Int, Int>, IntArray>()
        for (m in sh.merges) {
            starts[m[0] to m[1]] = m
            for (r in m[0]..m[2]) for (c in m[1]..m[3]) if (r != m[0] || c != m[1]) covered += r to c
        }
        val rows = sh.rows.mapIndexed { r, row ->
            (0 until sh.cols).map { c ->
                val x = row.getOrNull(c) ?: XCell(null, "")
                when {
                    (r to c) in covered -> Cell(emptyList(), merged = true)
                    else -> {
                        val m = starts[r to c]
                        Cell(listOf(Run(x.display, bold = x.bold)), x.bold,
                            colSpan = m?.let { it[3] - it[1] + 1 } ?: 1, rowSpan = m?.let { it[2] - it[0] + 1 } ?: 1,
                            alignRight = x.value is Double)
                    }
                }
            }
        }
        val widths = (0 until sh.cols).map { sh.colWidths[it] ?: 10.0 }
        return Table(rows, widths, sh.name)
    }
}
