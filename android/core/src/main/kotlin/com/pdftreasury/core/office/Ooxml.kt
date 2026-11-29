package com.pdftreasury.core.office

import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

/** Zip + XML helpers for Office Open XML (DOCX / XLSX / PPTX) packages. */
object Ooxml {
    const val W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
    const val S = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
    const val A = "http://schemas.openxmlformats.org/drawingml/2006/main"
    const val P = "http://schemas.openxmlformats.org/presentationml/2006/main"
    const val R = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
    const val REL = "http://schemas.openxmlformats.org/package/2006/relationships"

    fun readZip(file: File): LinkedHashMap<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        ZipInputStream(file.inputStream().buffered()).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                if (!e.isDirectory) out[e.name] = z.readBytes()
            }
        }
        require(out.isNotEmpty()) { "Not a valid Office file (empty or not a ZIP package)" }
        return out
    }

    fun writeZip(entries: Map<String, ByteArray>, file: File) {
        ZipOutputStream(file.outputStream().buffered()).use { z ->
            // [Content_Types].xml first, as Office expects
            val order = entries.keys.sortedBy { if (it == "[Content_Types].xml") 0 else 1 }
            for (name in order) {
                val data = entries.getValue(name)
                val e = ZipEntry(name)
                if (name == "mimetype") {     // ODF style: stored
                    e.method = ZipEntry.STORED; e.size = data.size.toLong()
                    e.crc = CRC32().apply { update(data) }.value
                }
                z.putNextEntry(e); z.write(data); z.closeEntry()
            }
        }
    }

    private val dbf by lazy {
        DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { isExpandEntityReferences = false }
        }
    }

    fun parse(bytes: ByteArray): Document = synchronized(dbf) { dbf.newDocumentBuilder() }.parse(ByteArrayInputStream(bytes))

    fun serialize(doc: Document): ByteArray {
        val t = TransformerFactory.newInstance().newTransformer()
        t.setOutputProperty(OutputKeys.ENCODING, "UTF-8")
        t.setOutputProperty(OutputKeys.STANDALONE, "yes")
        val out = ByteArrayOutputStream()
        t.transform(DOMSource(doc), StreamResult(out))
        return out.toByteArray()
    }

    fun esc(s: String): String = buildString(s.length) {
        for (c in s) when (c) {
            '&' -> append("&amp;"); '<' -> append("&lt;"); '>' -> append("&gt;"); '"' -> append("&quot;")
            else -> if (c.code < 0x20 && c != '\t' && c != '\n' && c != '\r') append(' ') else append(c)
        }
    }

    // ---- DOM helpers ---------------------------------------------------------
    fun Element.kids(ns: String, local: String): List<Element> {
        val out = mutableListOf<Element>()
        var n = firstChild
        while (n != null) {
            if (n is Element && n.namespaceURI == ns && n.localName == local) out += n
            n = n.nextSibling
        }
        return out
    }

    fun Element.kid(ns: String, local: String): Element? = kids(ns, local).firstOrNull()

    fun Element.all(ns: String, local: String): List<Element> {
        val nl = getElementsByTagNameNS(ns, local)
        return (0 until nl.length).map { nl.item(it) as Element }
    }

    fun Document.all(ns: String, local: String): List<Element> = documentElement.all(ns, local)

    fun Element.attr(ns: String, local: String): String? =
        if (hasAttributeNS(ns, local)) getAttributeNS(ns, local) else null

    fun Element.elements(): List<Element> {
        val out = mutableListOf<Element>()
        var n: Node? = firstChild
        while (n != null) { if (n is Element) out += n; n = n.nextSibling }
        return out
    }

    /** Relationship id -> target, for a part's .rels file. */
    fun rels(zip: Map<String, ByteArray>, part: String): Map<String, String> {
        val dir = part.substringBeforeLast('/', "")
        val name = part.substringAfterLast('/')
        val relPath = (if (dir.isEmpty()) "" else "$dir/") + "_rels/$name.rels"
        val bytes = zip[relPath] ?: return emptyMap()
        return parse(bytes).all(REL, "Relationship").associate { e ->
            val target = e.getAttribute("Target")
            val resolved = if (target.startsWith("/")) target.removePrefix("/") else normalize(if (dir.isEmpty()) target else "$dir/$target")
            e.getAttribute("Id") to resolved
        }
    }

    private fun normalize(path: String): String {
        val out = ArrayDeque<String>()
        for (p in path.split('/')) when (p) { ".." -> out.removeLastOrNull(); ".", "" -> {}; else -> out.addLast(p) }
        return out.joinToString("/")
    }
}
