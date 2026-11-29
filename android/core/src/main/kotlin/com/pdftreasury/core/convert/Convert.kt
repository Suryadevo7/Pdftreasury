package com.pdftreasury.core.convert

import com.pdftreasury.core.CancelledException
import com.pdftreasury.core.office.Report
import java.io.File

enum class Fmt(val label: String, val exts: List<String>) {
    PDF("PDF", listOf("pdf")),
    DOCX("Word (DOCX)", listOf("docx")),
    XLSX("Excel (XLSX)", listOf("xlsx")),
    CSV("CSV", listOf("csv")),
    PPTX("PowerPoint (PPTX)", listOf("pptx")),
    TXT("Plain text (TXT)", listOf("txt")),
    MD("Markdown (MD)", listOf("md", "markdown")),
    HTML("Web page (HTML)", listOf("html", "htm")),
    JPG("JPEG image", listOf("jpg", "jpeg")),
    PNG("PNG image", listOf("png")),
    WEBP("WebP image", listOf("webp")),
    HEIC("HEIC image", listOf("heic", "heif"));

    val ext: String get() = exts[0]
    val isImage: Boolean get() = this in IMAGES

    companion object {
        val IMAGES = setOf(JPG, PNG, WEBP, HEIC)
        /** Formats that need a desktop office suite; recognised so we can say so. */
        val UNSUPPORTED = mapOf("doc" to "Word 97 (DOC)", "xls" to "Excel 97 (XLS)", "ppt" to "PowerPoint 97 (PPT)",
            "odt" to "OpenDocument Text", "ods" to "OpenDocument Sheet", "odp" to "OpenDocument Slides", "rtf" to "Rich Text (RTF)")

        fun detect(name: String): Fmt? {
            val ext = name.substringAfterLast('.', "").lowercase()
            return entries.firstOrNull { ext in it.exts }
        }
    }
}

enum class Quality(val rank: Int) { Exact(0), Good(1), Approximate(2) }

data class ConvertOptions(
    val imageDpi: Int = 150,
    val scanImages: Boolean = false,       // images -> PDF through the Scan step
    val landscape: String = "auto",        // XLSX -> DOCX: auto | yes | no
    val compressPdf: Boolean = false,
)

class ConvertContext(
    val options: ConvertOptions,
    val report: Report = Report(),
    val progress: ((Double, String) -> Unit)? = null,
    val cancel: (() -> Boolean)? = null,
) {
    /** A converter that produced several files writes them as a ZIP and sets this. */
    var zipped = false

    fun note(s: String) = report.note(s)
    fun check() { if (cancel?.invoke() == true) throw CancelledException() }
}

fun interface ConvertFn { fun run(src: File, out: File, ctx: ConvertContext) }

class Converter(val src: Fmt, val dst: Fmt, val quality: Quality, val fn: ConvertFn)

class Route(val src: Fmt, val dst: Fmt, val steps: List<Converter>) {
    val quality: Quality get() = steps.maxBy { it.quality.rank }.quality
    val label: String get() {
        val via = if (steps.size > 1) " via " + steps.dropLast(1).joinToString(" → ") { it.dst.name } else ""
        return "${dst.label}  —  ${quality.name}$via"
    }
}

class ConvertResult(val output: File, val route: Route, val notes: List<String>)

/** Every direct converter; pairs without one are chained (direct always wins). */
object ConvertRegistry {
    private val direct = LinkedHashMap<Pair<Fmt, Fmt>, Converter>()

    @Synchronized
    fun register(src: Fmt, dst: Fmt, quality: Quality, fn: ConvertFn) {
        if (src == dst) return
        val old = direct[src to dst]
        if (old == null || quality.rank < old.quality.rank) direct[src to dst] = Converter(src, dst, quality, fn)
    }

    fun register(srcs: Collection<Fmt>, dst: Fmt, quality: Quality, fn: ConvertFn) = srcs.forEach { register(it, dst, quality, fn) }

    fun routes(src: Fmt): Map<Fmt, Route> {
        data class Cost(val direct: Int, val q: Int, val steps: Int) : Comparable<Cost> {
            override fun compareTo(other: Cost) = compareValuesBy(this, other, { it.direct }, { it.q }, { it.steps })
        }
        val best = HashMap<Fmt, Pair<Cost, List<Converter>>>()
        best[src] = Cost(0, 0, 0) to emptyList()
        val queue = ArrayDeque(listOf(src))
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            val (cost, path) = best.getValue(node)
            for (c in direct.values.filter { it.src == node }) {
                if (c.dst == src) continue
                val n = cost.steps + 1
                val nc = Cost(minOf(n, 2), maxOf(cost.q, c.quality.rank), n)
                if (n <= 3 && (best[c.dst] == null || nc < best.getValue(c.dst).first)) {
                    best[c.dst] = nc to (path + c)
                    queue.addLast(c.dst)
                }
            }
        }
        return best.filterKeys { it != src }.mapValues { (dst, v) -> Route(src, dst, v.second) }
    }

    fun targets(src: Fmt): List<Route> = routes(src).values.sortedBy { it.dst.ordinal }

    fun outputFile(src: File, dst: Fmt, outDir: File, zip: Boolean): File {
        val stem = src.nameWithoutExtension
        val ext = if (zip) "zip" else dst.ext
        var f = File(outDir, "$stem.$ext")
        var k = 1
        while (f.exists() || f.absolutePath == src.absolutePath) {
            f = File(outDir, "${stem}_converted${if (k == 1) "" else k}.$ext"); k++
        }
        return f
    }

    fun convert(src: File, dst: Fmt, outDir: File, options: ConvertOptions = ConvertOptions(),
                progress: ((Double, String) -> Unit)? = null, cancel: (() -> Boolean)? = null,
                workDir: File = outDir, postPdf: ((File, ConvertContext) -> Unit)? = null): ConvertResult {
        val ext = src.extension.lowercase()
        Fmt.UNSUPPORTED[ext]?.let { throw IllegalArgumentException("$it files need LibreOffice, which isn't available on Android - use ScanPress for Windows") }
        val from = Fmt.detect(src.name) ?: throw IllegalArgumentException("Unsupported file type: ${src.name}")
        val route = routes(from)[dst] ?: throw IllegalArgumentException("No way to convert ${from.name} to ${dst.name}")
        val ctx = ConvertContext(options, Report(), progress, cancel)
        val tmp = File(workDir, ".convert-${System.nanoTime()}").apply { mkdirs() }
        try {
            var cur = src
            route.steps.forEachIndexed { i, step ->
                ctx.check()
                progress?.invoke(i.toDouble() / route.steps.size, "${step.src.name} → ${step.dst.name}")
                val next = File(tmp, "step$i.${step.dst.ext}")
                ctx.zipped = false
                step.fn.run(cur, next, ctx)
                if (ctx.zipped && i < route.steps.size - 1)
                    throw IllegalStateException("${step.dst.name} with several files can't be converted further")
                cur = next
            }
            if (dst == Fmt.PDF && options.compressPdf && postPdf != null) postPdf(cur, ctx)
            outDir.mkdirs()
            val out = outputFile(src, dst, outDir, ctx.zipped)
            if (!cur.renameTo(out)) { cur.copyTo(out, overwrite = true) }
            progress?.invoke(1.0, "Done")
            if (ctx.report.notes.isEmpty()) ctx.note("everything converted")
            return ConvertResult(out, route, ctx.report.notes.toList())
        } finally {
            tmp.deleteRecursively()
        }
    }
}
