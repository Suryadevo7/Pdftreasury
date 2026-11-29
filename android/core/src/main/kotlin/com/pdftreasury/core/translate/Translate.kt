package com.pdftreasury.core.translate

import com.pdftreasury.core.CancelledException
import com.pdftreasury.core.office.Docx
import com.pdftreasury.core.office.Ooxml
import com.pdftreasury.core.office.Ooxml.A
import com.pdftreasury.core.office.Ooxml.S
import com.pdftreasury.core.office.Ooxml.W
import com.pdftreasury.core.office.Ooxml.all
import com.pdftreasury.core.office.Ooxml.elements
import com.pdftreasury.core.office.Ooxml.kid
import com.pdftreasury.core.office.Ooxml.kids
import com.pdftreasury.core.office.Para
import com.pdftreasury.core.office.Report
import com.pdftreasury.core.office.Run
import com.pdftreasury.core.office.TextFormats
import org.w3c.dom.Document
import org.w3c.dom.Element
import java.io.File
import java.security.MessageDigest

data class Lang(val code: String, val name: String, val native: String, val rtl: Boolean = false)

object Languages {
    /** Pinned at the top, in this order. */
    val PINNED = listOf("hi", "ta", "ml", "te", "kn", "bn", "mr", "gu", "pa", "ur", "en")

    val ALL = listOf(
        Lang("hi", "Hindi", "हिन्दी"), Lang("ta", "Tamil", "தமிழ்"), Lang("ml", "Malayalam", "മലയാളം"),
        Lang("te", "Telugu", "తెలుగు"), Lang("kn", "Kannada", "ಕನ್ನಡ"), Lang("bn", "Bengali", "বাংলা"),
        Lang("mr", "Marathi", "मराठी"), Lang("gu", "Gujarati", "ગુજરાતી"), Lang("pa", "Punjabi", "ਪੰਜਾਬੀ"),
        Lang("ur", "Urdu", "اردو", rtl = true), Lang("en", "English", "English"),
        Lang("ar", "Arabic", "العربية", rtl = true), Lang("zh", "Chinese", "中文"), Lang("ja", "Japanese", "日本語"),
        Lang("ko", "Korean", "한국어"), Lang("fr", "French", "Français"), Lang("de", "German", "Deutsch"),
        Lang("es", "Spanish", "Español"), Lang("pt", "Portuguese", "Português"), Lang("it", "Italian", "Italiano"),
        Lang("nl", "Dutch", "Nederlands"), Lang("ru", "Russian", "Русский"), Lang("uk", "Ukrainian", "Українська"),
        Lang("pl", "Polish", "Polski"), Lang("tr", "Turkish", "Türkçe"), Lang("fa", "Persian", "فارسی", rtl = true),
        Lang("he", "Hebrew", "עברית", rtl = true), Lang("th", "Thai", "ไทย"), Lang("vi", "Vietnamese", "Tiếng Việt"),
        Lang("id", "Indonesian", "Bahasa Indonesia"), Lang("ms", "Malay", "Bahasa Melayu"), Lang("sw", "Swahili", "Kiswahili"),
        Lang("el", "Greek", "Ελληνικά"), Lang("sv", "Swedish", "Svenska"), Lang("cs", "Czech", "Čeština"),
        Lang("ro", "Romanian", "Română"), Lang("hu", "Hungarian", "Magyar"), Lang("ne", "Nepali", "नेपाली"),
    )
    val BY_CODE = ALL.associateBy { it.code }

    fun ordered(): List<Lang> = PINNED.map { BY_CODE.getValue(it) } + ALL.filter { it.code !in PINNED }.sortedBy { it.name }

    fun name(code: String) = BY_CODE[code]?.name ?: code
    fun isRtl(code: String) = BY_CODE[code]?.rtl == true
}

data class Detection(val code: String, val confidence: Double) {
    val label: String get() = "${Languages.name(code)} (${(confidence * 100).toInt()}%)"
}

/** Language detector provided by the platform (ML Kit on Android). */
fun interface Detector { fun detect(text: String): Detection? }

class DocumentDetection(val overall: Detection?, val perSegment: List<Detection?>, val shares: Map<String, Double>) {
    val mixed: Boolean get() = shares.values.count { it >= 0.15 } > 1
}

object Detect {
    const val MIN_RELIABLE = 20       // letters needed before a paragraph's own detection is trusted

    private fun letters(s: String) = s.count { it.isLetter() }

    /** Detect each paragraph; overall = language with most characters. Short
     *  pieces ("Item", "Product 1") don't vote and follow the document. */
    fun segments(segs: List<String>, d: Detector): DocumentDetection {
        val longOnes = segs.any { letters(it) >= MIN_RELIABLE }
        val chars = HashMap<String, Double>(); val conf = HashMap<String, Double>()
        val per = segs.map { s ->
            val det = if (letters(s) >= 2) d.detect(s) else null
            val votes = det != null && (!longOnes || letters(s) >= MIN_RELIABLE)
            if (votes) {
                val n = letters(s).toDouble()
                chars.merge(det!!.code, n, Double::plus); conf.merge(det.code, n * det.confidence, Double::plus)
            }
            det?.takeIf { letters(s) >= MIN_RELIABLE && it.confidence >= 0.6 }
        }
        if (chars.isEmpty()) return DocumentDetection(null, per, emptyMap())
        val best = chars.maxBy { it.value }.key
        val total = chars.values.sum()
        return DocumentDetection(Detection(best, conf.getValue(best) / chars.getValue(best)), per,
            chars.entries.sortedByDescending { it.value }.associate { it.key to it.value / total })
    }
}

/** A translation engine. Implementations: ML Kit on-device, Google, DeepL. */
interface Engine {
    val key: String
    val batchSize: Int get() = 32
    fun supports(src: String, tgt: String): Boolean = true
    fun missingReason(src: String, tgt: String): String = "This engine can't translate ${Languages.name(src)} → ${Languages.name(tgt)}"
    /** Called once before translating (e.g. download a language model). */
    fun prepare(src: String, tgt: String, progress: ((Double, String) -> Unit)?) {}
    fun translateBatch(texts: List<String>, src: String, tgt: String): List<String>
}

/** Persistent translation cache (one small file per entry, keyed by hash). */
class Cache(private val dir: File?) {
    private val mem = HashMap<String, String>()
    fun key(engine: String, src: String, tgt: String, text: String): String =
        MessageDigest.getInstance("SHA-1").digest("$engine|$src|$tgt|$text".toByteArray()).joinToString("") { "%02x".format(it) }
    fun get(k: String): String? = mem[k] ?: dir?.let { File(it, k).takeIf { f -> f.exists() }?.readText() }?.also { mem[k] = it }
    fun put(k: String, v: String) { mem[k] = v; dir?.let { it.mkdirs(); File(it, k).writeText(v) } }
}

object Translator {
    fun needsTranslation(t: String) = t.isNotBlank() && t.any { it.isLetter() }

    fun keepSpaces(src: String, out: String): String =
        src.takeWhile { it.isWhitespace() } + out.trim() + src.takeLastWhile { it.isWhitespace() }

    /** Deduplicated, cached, batched translation with progress and cancel. */
    fun translate(engine: Engine, texts: List<String>, src: String, tgt: String, cache: Cache = Cache(null),
                  progress: ((Double, String) -> Unit)? = null, cancel: (() -> Boolean)? = null): List<String> {
        if (src == tgt) return texts
        val todo = texts.filter { needsTranslation(it) }.distinct().sorted()
        val result = HashMap<String, String>()
        val rest = todo.filter { t -> cache.get(cache.key(engine.key, src, tgt, t))?.also { result[t] = it } == null }
        var i = 0
        while (i < rest.size) {
            if (cancel?.invoke() == true) throw CancelledException()
            val batch = rest.subList(i, minOf(i + engine.batchSize, rest.size))
            progress?.invoke(i.toDouble() / rest.size, "Translating ${i + 1}-${i + batch.size} of ${rest.size}")
            val out = engine.translateBatch(batch, src, tgt)
            batch.zip(out).forEach { (s, t) -> val v = keepSpaces(s, t); result[s] = v; cache.put(cache.key(engine.key, src, tgt, s), v) }
            i += batch.size
        }
        progress?.invoke(1.0, "Translated")
        return texts.map { result[it] ?: it }
    }
}

/** Shared context: detect per segment (mixed documents), then translate. */
class TranslateSession(
    val engine: Engine, val detector: Detector, val target: String, val source: String?,
    val cache: Cache, val progress: ((Double, String) -> Unit)?, val cancel: (() -> Boolean)?,
) {
    val report = Report()
    var detection: DocumentDetection? = null
    var sourceUsed: String = source ?: "en"
    val pairs = mutableListOf<Pair<String, String>>()

    fun translateAll(segments: List<String>): List<String> {
        if (cancel?.invoke() == true) throw CancelledException()
        val groups = LinkedHashMap<String, MutableList<Int>>()
        if (source != null) {
            groups[source] = segments.indices.toMutableList()
        } else {
            progress?.invoke(0.05, "Detecting the language")
            val det = Detect.segments(segments, detector)
            detection = det
            sourceUsed = det.overall?.code ?: throw IllegalArgumentException("No translatable text found")
            segments.indices.forEach { i ->
                val d = det.perSegment[i]
                val code = if (det.mixed && d != null) d.code else sourceUsed
                groups.getOrPut(code) { mutableListOf() } += i
            }
        }
        val out = segments.toMutableList()
        var k = 0
        for ((src, idx) in groups) {
            k++
            if (src == target) continue
            if (!engine.supports(src, target)) {
                if (groups.size > 1) { report.note("${Languages.name(src)} parts left untranslated: ${engine.missingReason(src, target)}"); continue }
                throw IllegalStateException(engine.missingReason(src, target))
            }
            engine.prepare(src, target, progress)
            val res = Translator.translate(engine, idx.map { segments[it] }, src, target, cache,
                progress?.let { p -> { f: Double, m: String -> p((k - 1 + f) / groups.size, m) } }, cancel)
            idx.zip(res).forEach { (i, r) -> out[i] = r }
        }
        if (detection?.mixed == true) report.note("mixed-language document: each paragraph translated from its own language (" +
            detection!!.shares.keys.joinToString { Languages.name(it) } + ")")
        pairs += segments.zip(out)
        return out
    }
}

/** Layout-keeping translation of DOCX / XLSX / PPTX / TXT (DOM edits, repacked). */
object DocTranslator {

    /** Formatting signature of an element tree (tag names + attributes). */
    private fun sig(e: Element): String = buildString {
        append(e.localName)
        val a = e.attributes
        (0 until a.length).map { a.item(it) }.sortedBy { it.nodeName }.forEach { append(' ').append(it.nodeName).append('=').append(it.nodeValue) }
        e.elements().forEach { append('(').append(sig(it)).append(')') }
    }

    private fun rprKey(r: Element): String = r.kid(W, "rPr")?.let { sig(it) } ?: ""

    private fun wText(run: Element): String = run.elements().joinToString("") { when (it.localName) { "t" -> it.textContent; "tab" -> "\t"; else -> "" } }

    private fun setWText(doc: Document, run: Element, text: String) {
        run.elements().filter { it.localName in setOf("t", "tab", "br", "cr") }.forEach { run.removeChild(it) }
        val t = doc.createElementNS(W, "w:t")
        t.setAttributeNS("http://www.w3.org/XML/1998/namespace", "xml:space", "preserve")
        t.textContent = text
        run.appendChild(t)
    }

    /** Groups of consecutive runs with identical formatting in one paragraph. */
    private fun groups(p: Element, runTag: String, ns: String, key: (Element) -> String): List<List<Element>> {
        val runs = p.elements().flatMap { c -> if (c.localName == runTag && c.namespaceURI == ns) listOf(c) else if (c.localName == "hyperlink") c.kids(ns, runTag) else emptyList() }
        val out = mutableListOf<MutableList<Element>>()
        var last: String? = null
        for (r in runs) {
            val k = key(r)
            if (out.isEmpty() || k != last) out += mutableListOf(r) else out.last() += r
            last = k
        }
        return out
    }

    fun docx(src: File, out: File, s: TranslateSession) {
        val zip = Ooxml.readZip(src)
        val parts = zip.keys.filter { it == "word/document.xml" || Regex("word/(header|footer)\\d*\\.xml").matches(it) || it == "word/footnotes.xml" }
        val docs = parts.associateWith { Ooxml.parse(zip.getValue(it)) }
        val plan = mutableListOf<Triple<Document, Element, List<List<Element>>>>()
        val segs = mutableListOf<String>()
        for ((_, d) in docs) for (p in d.all(W, "p")) {
            val gs = groups(p, "r", W) { rprKey(it) }.filter { g -> g.joinToString("") { wText(it) }.isNotEmpty() }
            if (gs.none { g -> g.joinToString("") { wText(it) }.isNotBlank() }) continue
            plan += Triple(d, p, gs); gs.forEach { g -> segs += g.joinToString("") { wText(it) } }
        }
        require(segs.isNotEmpty()) { "The document has no text to translate" }
        val tr = s.translateAll(segs)
        val rtl = Languages.isRtl(s.target)
        var k = 0
        for ((d, p, gs) in plan) {
            for (g in gs) { setWText(d, g[0], tr[k++]); g.drop(1).forEach { setWText(d, it, "") } }
            if (rtl) {
                val ppr = p.kid(W, "pPr") ?: d.createElementNS(W, "w:pPr").also { p.insertBefore(it, p.firstChild) }
                if (ppr.kid(W, "bidi") == null) ppr.appendChild(d.createElementNS(W, "w:bidi"))
            }
        }
        docs.forEach { (n, d) -> zip[n] = Ooxml.serialize(d) }
        Ooxml.writeZip(zip, out)
        val mixedFmt = plan.count { it.third.size > 1 }
        s.report.note("styles, tables, headers and footers kept" + if (mixedFmt > 0)
            "; $mixedFmt paragraph(s) with mixed formatting translated piece by piece so bold/italic stay on the right words" else "")
    }

    private val NUMLIKE = Regex("""^[\s\d.,:%/+\-()$€£₹¥]*$""")

    fun xlsx(src: File, out: File, s: TranslateSession) {
        val zip = Ooxml.readZip(src)
        val texts = mutableListOf<Pair<Element, Document>>()
        val docs = LinkedHashMap<String, Document>()
        zip["xl/sharedStrings.xml"]?.let { b ->
            val d = Ooxml.parse(b); docs["xl/sharedStrings.xml"] = d
            d.documentElement.kids(S, "si").forEach { si -> si.all(S, "t").forEach { texts += it to d } }
        }
        zip.keys.filter { it.startsWith("xl/worksheets/sheet") && it.endsWith(".xml") }.forEach { n ->
            val d = Ooxml.parse(zip.getValue(n)); docs[n] = d
            d.all(S, "c").filter { it.getAttribute("t") == "inlineStr" }.forEach { c -> c.all(S, "t").forEach { texts += it to d } }
        }
        val cells = texts.filter { (t, _) -> t.textContent.isNotBlank() && !NUMLIKE.matches(t.textContent) }
        require(cells.isNotEmpty()) { "No text cells to translate" }
        val tr = s.translateAll(cells.map { it.first.textContent })
        cells.zip(tr).forEach { (c, t) -> c.first.textContent = t; c.first.setAttributeNS("http://www.w3.org/XML/1998/namespace", "xml:space", "preserve") }
        docs.forEach { (n, d) -> zip[n] = Ooxml.serialize(d) }
        Ooxml.writeZip(zip, out)
        s.report.note("${cells.size} text cell(s) translated; numbers, dates and formulas untouched")
    }

    fun pptx(src: File, out: File, s: TranslateSession) {
        val zip = Ooxml.readZip(src)
        val parts = zip.keys.filter { Regex("ppt/(slides/slide|notesSlides/notesSlide)\\d+\\.xml").matches(it) }
        val docs = parts.associateWith { Ooxml.parse(zip.getValue(it)) }
        data class Frame(val d: Document, val body: Element, val groups: List<List<Element>>)
        val frames = mutableListOf<Frame>(); val segs = mutableListOf<String>()
        for ((_, d) in docs) for (body in d.all(A, "txBody") + d.all(Ooxml.P, "txBody")) {
            val gs = body.kids(A, "p").flatMap { p ->
                groups(p, "r", A) { r -> r.kid(A, "rPr")?.let { pr -> listOf("b", "i", "u", "sz").joinToString("|") { pr.getAttribute(it) } } ?: "" }
                    .filter { g -> g.joinToString("") { it.kid(A, "t")?.textContent ?: "" }.isNotBlank() }
            }
            if (gs.isEmpty() || frames.any { it.body === body }) continue
            frames += Frame(d, body, gs); gs.forEach { g -> segs += g.joinToString("") { it.kid(A, "t")?.textContent ?: "" } }
        }
        require(segs.isNotEmpty()) { "The presentation has no text to translate" }
        val tr = s.translateAll(segs)
        var k = 0; var shrunk = 0
        for (f in frames) {
            var before = 0; var after = 0
            for (g in f.groups) {
                before += g.sumOf { it.kid(A, "t")?.textContent?.length ?: 0 }
                g[0].kid(A, "t")?.textContent = tr[k]; after += tr[k].length; k++
                g.drop(1).forEach { it.kid(A, "t")?.textContent = "" }
            }
            if (before > 0 && after > before * 1.1) {
                // the text got longer: shrink so it still fits its box
                val factor = maxOf(0.55, Math.sqrt(before.toDouble() / after))
                f.groups.forEach { g ->
                    val pr = g[0].kid(A, "rPr") ?: f.d.createElementNS(A, "a:rPr").also { g[0].insertBefore(it, g[0].firstChild) }
                    val sz = pr.getAttribute("sz").toIntOrNull() ?: 1800
                    pr.setAttribute("sz", maxOf(700, (sz * factor).toInt()).toString())
                }
                val bodyPr = f.body.kid(A, "bodyPr")
                if (bodyPr != null && bodyPr.kid(A, "normAutofit") == null && bodyPr.kid(A, "spAutoFit") == null)
                    bodyPr.appendChild(f.d.createElementNS(A, "a:normAutofit"))
                shrunk++
            }
        }
        docs.forEach { (n, d) -> zip[n] = Ooxml.serialize(d) }
        Ooxml.writeZip(zip, out)
        s.report.note("text frames, tables and speaker notes translated")
        if (shrunk > 0) s.report.note("font shrunk in $shrunk text box(es) where the translation was longer")
    }

    fun text(text: String, s: TranslateSession): String {
        val t = text.replace("\r\n", "\n")
        val parts = mutableListOf<String>()
        var last = 0
        for (m in Regex("\\n[ \\t]*\\n\\s*").findAll(t)) { parts += t.substring(last, m.range.first); parts += m.value; last = m.range.last + 1 }
        parts += t.substring(last)
        val idx = parts.indices.filter { parts[it].isNotBlank() }
        val tr = s.translateAll(idx.map { parts[it] })
        idx.zip(tr).forEach { (i, x) -> parts[i] = x }
        return parts.joinToString("")
    }

    fun txt(src: File, out: File, s: TranslateSession) = out.writeText(text(TextFormats.readText(src), s))

    /** "Translated text only" outputs. */
    fun textOnly(pairs: List<Pair<String, String>>, out: File, docx: Boolean) {
        if (docx) Docx.write(com.pdftreasury.core.office.Doc(pairs.map { Para(listOf(Run(it.second))) }), out)
        else out.writeText(pairs.joinToString("\n\n") { it.second } + "\n")
    }
}
