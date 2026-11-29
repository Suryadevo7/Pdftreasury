package com.pdftreasury.core.office

import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.parser.Parser
import org.commonmark.renderer.html.HtmlRenderer
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import java.io.File
import java.nio.charset.Charset

/** Plain text, Markdown, HTML and CSV <-> the block model. */
object TextFormats {

    fun readText(file: File): String {
        val raw = file.readBytes()
        if (raw.size >= 2 && raw[0] == 0xFF.toByte() && raw[1] == 0xFE.toByte()) return String(raw, Charsets.UTF_16LE).drop(1)
        if (raw.size >= 2 && raw[0] == 0xFE.toByte() && raw[1] == 0xFF.toByte()) return String(raw, Charsets.UTF_16BE).drop(1)
        val utf8 = Charsets.UTF_8.newDecoder()
        return runCatching { utf8.decode(java.nio.ByteBuffer.wrap(raw)).toString() }.getOrElse { String(raw, Charset.forName("windows-1252")) }
            .removePrefix("﻿")
    }

    // ---- text -------------------------------------------------------------------
    fun fromText(text: String): Doc = Doc(text.replace("\r\n", "\n").split(Regex("\n\\s*\n"))
        .filter { it.isNotBlank() }.map { Para(listOf(Run(it.trimEnd('\n')))) })

    // ---- markdown ------------------------------------------------------------------
    private val mdExt = listOf(TablesExtension.create())

    fun markdownToHtml(md: String): String =
        HtmlRenderer.builder().extensions(mdExt).build().render(Parser.builder().extensions(mdExt).build().parse(md))

    fun fromMarkdown(md: String): Doc = fromHtml(markdownToHtml(md))

    // ---- html ------------------------------------------------------------------------
    fun fromHtml(html: String, report: Report? = null): Doc {
        val body = Jsoup.parse(html).body()
        val blocks = mutableListOf<Block>()
        var images = 0
        fun inline(el: Node, b: Boolean = false, i: Boolean = false, u: Boolean = false, code: Boolean = false, out: MutableList<Run>) {
            when (el) {
                is TextNode -> { val t = el.wholeText.replace(Regex("\\s+"), " "); if (t.isNotEmpty()) out += Run(t, b, i, u, code) }
                is Element -> {
                    val tag = el.tagName()
                    if (tag == "br") { out += Run("\n", b, i, u, code); return }
                    if (tag == "img") { images++; return }
                    val nb = b || tag in setOf("b", "strong", "th"); val ni = i || tag in setOf("i", "em")
                    val nu = u || tag == "u"; val nc = code || tag == "code"
                    for (c in el.childNodes()) inline(c, nb, ni, nu, nc, out)
                }
            }
        }
        fun runsOf(el: Element): List<Run> {
            val out = mutableListOf<Run>()
            for (c in el.childNodes()) inline(c, out = out)
            val merged = Docx.merge(out)
            // trim leading/trailing whitespace of the paragraph
            return merged.mapIndexed { k, r ->
                var t = r.text
                if (k == 0) t = t.trimStart(); if (k == merged.size - 1) t = t.trimEnd()
                r.copy(text = t)
            }.filter { it.text.isNotEmpty() }
        }
        fun walk(el: Element) {
            for (c in el.children()) {
                when (val tag = c.tagName()) {
                    "h1", "h2", "h3", "h4", "h5", "h6" -> blocks += Heading(tag[1].digitToInt(), runsOf(c))
                    "p", "blockquote", "address" -> runsOf(c).takeIf { it.isNotEmpty() }?.let { blocks += Para(it) }
                    "pre" -> blocks += Para(listOf(Run(c.wholeText().trimEnd(), code = true)))
                    "ul", "ol" -> c.children().filter { it.tagName() == "li" }.forEachIndexed { k, li ->
                        blocks += ListItem(runsOf(li), tag == "ol", k + 1)
                    }
                    "table" -> {
                        val rows = c.select("tr").filter { it.closest("table") == c }.map { tr ->
                            tr.children().filter { it.tagName() in setOf("td", "th") }.map { td ->
                                val rs = runsOf(td)
                                Cell(rs, td.tagName() == "th" || (rs.isNotEmpty() && rs.all { it.bold }),
                                    colSpan = td.attr("colspan").toIntOrNull() ?: 1)
                            }
                        }.filter { it.isNotEmpty() }
                        if (rows.isNotEmpty()) blocks += Table(rows)
                    }
                    "hr" -> {}
                    "img" -> images++
                    "script", "style", "head", "noscript" -> {}
                    "div", "section", "article", "main", "header", "footer", "body", "span", "center", "form", "nav" -> {
                        if (c.children().any { it.isBlock }) walk(c) else runsOf(c).takeIf { it.isNotEmpty() }?.let { blocks += Para(it) }
                    }
                    else -> runsOf(c).takeIf { it.isNotEmpty() }?.let { blocks += Para(it) }
                }
            }
        }
        walk(body)
        if (images > 0) report?.note("$images image(s) not included")
        return Doc(blocks)
    }

    // ---- writers -------------------------------------------------------------------------
    private fun esc(s: String) = org.jsoup.nodes.Entities.escape(s)

    private fun runsHtml(runs: List<Run>) = runs.joinToString("") { r ->
        var t = esc(r.text).replace("\n", "<br/>")
        if (r.code) t = "<code>$t</code>"; if (r.underline) t = "<u>$t</u>"
        if (r.italic) t = "<em>$t</em>"; if (r.bold) t = "<strong>$t</strong>"; t
    }

    fun toHtml(doc: Doc): String = buildString {
        append("<!doctype html><html><head><meta charset=\"utf-8\"></head><body>\n")
        var list: String? = null
        for (b in doc.blocks) {
            val wantList = (b as? ListItem)?.let { if (it.ordered) "ol" else "ul" }
            if (list != null && list != wantList) { append("</$list>\n"); list = null }
            when (b) {
                is Heading -> append("<h${b.level}>${runsHtml(b.runs)}</h${b.level}>\n")
                is Para -> append("<p>${runsHtml(b.runs)}</p>\n")
                is ListItem -> { if (list == null) { list = wantList; append("<$list>") }; append("<li>${runsHtml(b.runs)}</li>") }
                is Table -> {
                    append("<table border=\"1\">")
                    b.rows.forEach { row ->
                        append("<tr>")
                        row.filter { !it.merged }.forEach { c ->
                            val tag = if (c.bold) "th" else "td"
                            append("<$tag${if (c.colSpan > 1) " colspan=\"${c.colSpan}\"" else ""}${if (c.rowSpan > 1) " rowspan=\"${c.rowSpan}\"" else ""}>${runsHtml(c.runs)}</$tag>")
                        }
                        append("</tr>")
                    }
                    append("</table>\n")
                }
                is Picture -> {}
                is SectionBreak -> append("<hr/>\n")
            }
        }
        if (list != null) append("</$list>")
        append("</body></html>\n")
    }

    private fun runsMd(runs: List<Run>) = runs.joinToString("") { r ->
        var t = r.text.replace(Regex("([\\\\`*_\\[\\]#|])"), "\\\\$1")
        if (t.isBlank()) return@joinToString t
        if (r.code) t = "`${r.text}`"; if (r.italic) t = "*$t*"; if (r.bold) t = "**$t**"; t
    }

    fun toMarkdown(doc: Doc): String = buildString {
        for (b in doc.blocks) when (b) {
            is Heading -> append("#".repeat(b.level.coerceIn(1, 6))).append(' ').append(runsMd(b.runs)).append("\n\n")
            is Para -> append(runsMd(b.runs)).append("\n\n")
            is ListItem -> append(if (b.ordered) "${b.number}. " else "- ").append(runsMd(b.runs)).append('\n')
            is Table -> {
                val rows = b.rows.map { r -> r.map { c -> if (c.merged) "" else runsMd(c.runs).replace("\n", " ") } }
                if (rows.isNotEmpty()) {
                    val n = rows.maxOf { it.size }
                    fun line(r: List<String>) = "| " + (0 until n).joinToString(" | ") { r.getOrElse(it) { "" } } + " |\n"
                    append(line(rows[0])); append("|" + " --- |".repeat(n) + "\n"); rows.drop(1).forEach { append(line(it)) }; append('\n')
                }
            }
            is SectionBreak -> append("---\n\n")
            is Picture -> {}
        }
    }.trimEnd() + "\n"

    // ---- CSV ------------------------------------------------------------------------------------
    fun parseCsv(text: String): List<List<String>> {
        val first = text.lineSequence().firstOrNull { it.isNotBlank() } ?: return emptyList()
        val delim = listOf(',', ';', '\t', '|').maxBy { d -> first.count { it == d } }
        val rows = mutableListOf<List<String>>()
        var row = mutableListOf<String>(); val f = StringBuilder(); var q = false; var i = 0
        while (i < text.length) {
            val c = text[i]
            if (q) {
                if (c == '"') { if (i + 1 < text.length && text[i + 1] == '"') { f.append('"'); i++ } else q = false } else f.append(c)
            } else when (c) {
                '"' -> q = true
                delim -> { row += f.toString(); f.clear() }
                '\r' -> {}
                '\n' -> { row += f.toString(); f.clear(); rows += row; row = mutableListOf() }
                else -> f.append(c)
            }
            i++
        }
        if (f.isNotEmpty() || row.isNotEmpty()) { row += f.toString(); rows += row }
        return rows.filter { r -> r.any { it.isNotEmpty() } }
    }

    fun toCsv(rows: List<List<String>>): String = rows.joinToString("\r\n") { r ->
        r.joinToString(",") { v -> if (v.any { it in ",\"\n\r" }) "\"" + v.replace("\"", "\"\"") + "\"" else v }
    } + "\r\n"
}
