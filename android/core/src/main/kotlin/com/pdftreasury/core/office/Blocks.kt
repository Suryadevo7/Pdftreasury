package com.pdftreasury.core.office

/**
 * A small document model every format converts to and from: Word, Excel,
 * PowerPoint, Markdown, HTML and text all go through it, and the Android app
 * renders it to PDF.
 */
data class Run(
    val text: String,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
    val code: Boolean = false,
)

data class Cell(
    val runs: List<Run>,
    val bold: Boolean = false,
    val colSpan: Int = 1,
    val rowSpan: Int = 1,
    val alignRight: Boolean = false,
    /** covered by a merge from another cell (kept so the grid stays rectangular) */
    val merged: Boolean = false,
) {
    val text: String get() = runs.joinToString("") { it.text }

    companion object {
        fun of(text: String, bold: Boolean = false, alignRight: Boolean = false) =
            Cell(listOf(Run(text, bold = bold)), bold, alignRight = alignRight)
    }
}

sealed class Block

data class Heading(val level: Int, val runs: List<Run>) : Block() {
    val text: String get() = runs.joinToString("") { it.text }
}

data class Para(val runs: List<Run>) : Block() {
    val text: String get() = runs.joinToString("") { it.text }
}

data class ListItem(val runs: List<Run>, val ordered: Boolean = false, val number: Int = 1) : Block() {
    val text: String get() = runs.joinToString("") { it.text }
}

data class Table(
    val rows: List<List<Cell>>,
    /** relative column widths (any unit), or null for equal widths */
    val colWidths: List<Double>? = null,
    val name: String? = null,
) : Block() {
    val cols: Int get() = rows.maxOfOrNull { it.size } ?: 0
}

data class Picture(val bytes: ByteArray, val ext: String, val widthPx: Int, val heightPx: Int) : Block()

/** Starts a new page; landscape for wide content (e.g. sheets over 20 columns). */
data class SectionBreak(val landscape: Boolean = false) : Block()

data class Doc(val blocks: List<Block>, val landscape: Boolean = false) {
    val tables: List<Table> get() = blocks.filterIsInstance<Table>()

    fun plainText(): String = buildString {
        for (b in blocks) when (b) {
            is Heading -> appendLine(b.text).also { appendLine() }
            is Para -> appendLine(b.text).also { appendLine() }
            is ListItem -> appendLine((if (b.ordered) "${b.number}. " else "• ") + b.text)
            is Table -> { b.rows.forEach { r -> appendLine(r.filter { !it.merged }.joinToString("\t") { it.text }) }; appendLine() }
            is SectionBreak -> appendLine("\u000c")
            is Picture -> {}
        }
    }.trimEnd() + "\n"
}

/** Conversion notes ("what was kept and what was lost"). */
class Report {
    val notes = mutableListOf<String>()
    fun note(s: String) { if (s !in notes) notes += s }
}

/** "1,234.50" -> 1234.5 ; null when not a plain number. */
fun parseNumber(text: String): Number? {
    val s = text.trim()
    if (!Regex("""[-+]?\d{1,3}(,\d{3})+(\.\d+)?|[-+]?\d+\.\d+|[-+]?\d+""").matches(s)) return null
    val clean = s.replace(",", "")
    return if (clean.contains('.')) clean.toDouble() else clean.toLongOrNull() ?: clean.toDouble()
}
