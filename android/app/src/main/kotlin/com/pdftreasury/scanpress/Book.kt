package com.pdftreasury.scanpress

import android.content.Context
import android.net.Uri
import com.pdftreasury.core.BookSpread
import com.pdftreasury.core.CancelledException
import com.pdftreasury.core.CompressResult
import com.pdftreasury.core.CompressSettings
import com.pdftreasury.core.CompressiblePage
import com.pdftreasury.core.Compressor
import com.pdftreasury.core.ScanMode
import com.pdftreasury.core.ScanResult
import com.pdftreasury.core.ScannedPage
import com.pdftreasury.core.Scanner
import org.json.JSONArray
import org.json.JSONObject
import org.opencv.core.Mat
import org.opencv.core.MatOfInt
import org.opencv.core.Point
import org.opencv.imgcodecs.Imgcodecs
import org.opencv.imgproc.Imgproc
import java.io.File
import java.util.UUID

class BookPage(
    val id: String,
    val source: String,            // path relative to the book folder
    val kind: String,              // pdf | image
    val index: Int = 0,
    val half: String? = null,      // L / R for open-book spreads
    var mode: String = ScanMode.BW.name,
    var rotation: Int = 0,
    var corners: List<Point>? = null,
    var status: String = "pending",
    var error: String = "",
    var dpi: Double = 0.0,
    var sizePt: Pair<Double, Double>? = null,
    var processed: String = "",
    var thumb: String = "",
    var key: String = "",
    /** already cropped by the document camera: never auto-cropped again */
    var cropped: Boolean = false,
    /** PDF page that is a photo/scan (no text layer): auto-crop applies. null = not checked yet */
    var photo: Boolean? = null,
    /** what auto-crop did, for the UI: "" | "cropped" | "full" */
    var crop: String = "",
) {
    fun scanKey(auto: Boolean = true): String = "$mode|$half|$auto|" + (corners?.joinToString(";") { "%.1f,%.1f".format(it.x, it.y) } ?: "-")
    var autoCrop = true                       // set by the book
    val stale: Boolean get() = status != "scanned" || key != scanKey(autoCrop)

    fun toJson() = JSONObject().apply {
        put("id", id); put("source", source); put("kind", kind); put("index", index); put("half", half ?: JSONObject.NULL)
        put("mode", mode); put("rotation", rotation); put("status", status); put("error", error); put("dpi", dpi)
        put("processed", processed); put("thumb", thumb); put("key", key); put("cropped", cropped); put("crop", crop)
        photo?.let { put("photo", it) }
        corners?.let { c -> put("corners", JSONArray(c.map { JSONArray(listOf(it.x, it.y)) })) }
        sizePt?.let { put("size", JSONArray(listOf(it.first, it.second))) }
    }

    companion object {
        fun fromJson(o: JSONObject) = BookPage(
            o.getString("id"), o.getString("source"), o.getString("kind"), o.optInt("index"),
            if (o.isNull("half")) null else o.optString("half"), o.optString("mode", ScanMode.BW.name), o.optInt("rotation"),
            o.optJSONArray("corners")?.let { a -> (0 until a.length()).map { val p = a.getJSONArray(it); Point(p.getDouble(0), p.getDouble(1)) } },
            o.optString("status", "pending"), o.optString("error"), o.optDouble("dpi", 0.0),
            o.optJSONArray("size")?.let { it.getDouble(0) to it.getDouble(1) },
            o.optString("processed"), o.optString("thumb"), o.optString("key"), o.optBoolean("cropped"),
            if (o.has("photo")) o.getBoolean("photo") else null, o.optString("crop"))
    }
}

/**
 * Book mode: an unlimited, disk-backed scan session. Saved after every change
 * (book.json + sources/ pages/ thumbs/), so the app can close at any time.
 * Only the page being processed is ever in memory.
 */
class Book private constructor(val dir: File) {
    val id: String get() = dir.name
    var title = "Book"
    var twoPerPhoto = false
    var budgetPerPage = false
    var targetKb = 100.0
    var defaultMode = ScanMode.BW.name
    /** document-mode auto-crop of photos and photographed PDF pages */
    var autoCrop = true
        set(v) { field = v; pages.forEach { it.autoCrop = v } }
    val pages = object : ArrayList<BookPage>() {
        override fun add(element: BookPage): Boolean { element.autoCrop = autoCrop; return super.add(element) }
        override fun addAll(elements: Collection<BookPage>): Boolean { elements.forEach { it.autoCrop = autoCrop }; return super.addAll(elements) }
    }

    companion object {
        fun root(ctx: Context) = File(ctx.filesDir, "books").apply { mkdirs() }
        fun exists(ctx: Context, id: String) = File(File(root(ctx), id), "book.json").exists()

        fun create(ctx: Context, title: String? = null): Book {
            val b = Book(File(root(ctx), "book_" + System.currentTimeMillis()))
            listOf("sources", "pages", "thumbs").forEach { File(b.dir, it).mkdirs() }
            b.title = title ?: java.text.SimpleDateFormat("'Book' yyyy-MM-dd HHmm", java.util.Locale.US).format(java.util.Date())
            b.save()
            return b
        }

        fun open(ctx: Context, id: String): Book {
            val b = Book(File(root(ctx), id))
            val o = JSONObject(File(b.dir, "book.json").readText())
            b.title = o.optString("title", "Book"); b.twoPerPhoto = o.optBoolean("two"); b.budgetPerPage = o.optBoolean("per_page")
            b.targetKb = o.optDouble("target_kb", 100.0); b.defaultMode = o.optString("mode", ScanMode.BW.name)
            b.autoCrop = o.optBoolean("auto_crop", true)
            val a = o.getJSONArray("pages")
            for (i in 0 until a.length()) b.pages += BookPage.fromJson(a.getJSONObject(i))
            // a page interrupted mid-scan is simply scanned again
            b.pages.filter { it.status == "scanned" && !File(b.dir, it.processed).exists() }.forEach { it.status = "pending" }
            return b
        }

        fun list(ctx: Context): List<Pair<String, String>> = root(ctx).listFiles()?.filter { File(it, "book.json").exists() }
            ?.sortedByDescending { it.name }
            ?.map { d -> d.name to runCatching { JSONObject(File(d, "book.json").readText()).let { "${it.optString("title")} (${it.getJSONArray("pages").length()} pages)" } }.getOrDefault(d.name) }
            ?: emptyList()
    }

    @Synchronized
    fun save() {
        val o = JSONObject().put("app", "ScanPress").put("version", 1).put("title", title).put("two", twoPerPhoto)
            .put("per_page", budgetPerPage).put("target_kb", targetKb).put("mode", defaultMode)
            .put("auto_crop", autoCrop).put("pages", JSONArray(pages.map { it.toJson() }))
        val tmp = File(dir, "book.json.tmp")
        tmp.writeText(o.toString(1))
        tmp.renameTo(File(dir, "book.json"))
    }

    fun abs(rel: String) = File(dir, rel)

    // ---- adding pages (always appended) -----------------------------------
    @Synchronized
    fun addFiles(ctx: Context, files: List<File>, two: Boolean = twoPerPhoto, mode: String = defaultMode, cropped: Boolean = false): List<BookPage> {
        val new = mutableListOf<BookPage>()
        for (f in files) {
            val ext = f.extension.lowercase()
            val rel = "sources/${UUID.randomUUID().toString().take(12)}.$ext"
            // files the app itself just received (picked, shared, camera) are moved, not copied:
            // a 1 GB PDF needs 1 GB of space, not 2
            val temp = f.absolutePath.startsWith(ctx.cacheDir.absolutePath) && (f.path.contains("/inbox/") || f.path.contains("/camera/"))
            if (!(temp && f.renameTo(abs(rel)))) f.copyTo(abs(rel), overwrite = true)
            if (ext == "pdf") {
                val n = Inputs.pdfPageCount(ctx, Uri.fromFile(abs(rel)))
                repeat(n) { new += BookPage(UUID.randomUUID().toString().take(12), rel, "pdf", it, mode = mode) }
            } else if (two) {
                for (h in listOf("L", "R")) new += BookPage(UUID.randomUUID().toString().take(12), rel, "image", 0, h, mode, cropped = cropped)
            } else new += BookPage(UUID.randomUUID().toString().take(12), rel, "image", 0, mode = mode, cropped = cropped)
        }
        pages += new
        save()
        return new
    }

    fun page(id: String) = pages.first { it.id == id }

    @Synchronized fun reorder(ids: List<String>) { val by = pages.associateBy { it.id }; val n = ids.mapNotNull { by[it] }; pages.clear(); pages += n; save() }
    @Synchronized fun delete(ids: Set<String>) {
        pages.filter { it.id in ids }.forEach { p -> listOf(p.processed, p.thumb).filter { it.isNotEmpty() }.forEach { abs(it).delete() } }
        pages.removeAll { it.id in ids }; save()
    }
    @Synchronized fun rotate(ids: Set<String>, d: Int) { pages.filter { it.id in ids }.forEach { it.rotation = ((it.rotation + d) % 4 + 4) % 4 }; save() }
    @Synchronized fun setMode(ids: Set<String>, m: String) { pages.filter { it.id in ids && it.mode != m }.forEach { it.mode = m; it.status = "pending" }; save() }
    @Synchronized fun rescan(ids: Set<String>) { pages.filter { it.id in ids }.forEach { it.status = "pending" }; save() }
    /** Manual corners (in [sourceImage] pixels) for a photo (both halves) or one PDF page. null = automatic. */
    @Synchronized fun setCorners(p: BookPage, c: List<Point>?) {
        pages.filter { it.source == p.source && (it.kind == "image" || it.index == p.index) }.forEach { it.corners = c; it.status = "pending" }; save()
    }

    @Synchronized fun changeAutoCrop(on: Boolean) { autoCrop = on; save() }

    fun pending() = synchronized(this) { pages.filter { it.stale } }

    // ---- auto-crop ---------------------------------------------------------------------------
    private val photoPages = HashMap<String, BooleanArray>()

    /** Is this PDF page a photo or scan of paper (no text layer)? Checked once per PDF. */
    fun isPhotoPage(p: BookPage): Boolean {
        p.photo?.let { return it }
        val flags = synchronized(photoPages) { photoPages.getOrPut(p.source) { PdfKit.photoPages(abs(p.source)) } }
        synchronized(this) { pages.filter { it.source == p.source && it.kind == "pdf" }.forEach { it.photo = flags.getOrElse(it.index) { false } } }
        save()
        return p.photo == true
    }

    /** The page's picture before cropping (photo, or PDF page at 300 DPI); corners are in its pixels. */
    fun sourceImage(ctx: Context, p: BookPage): Mat =
        if (p.kind == "pdf") Inputs.renderPdfPage(ctx, Uri.fromFile(abs(p.source)), p.index, Scanner.BASE_DPI).first
        else Inputs.bitmapToRgb(Inputs.loadBitmap(ctx, Uri.fromFile(abs(p.source))))

    /** Corners to flatten with: manual ones, else auto-detected (when on and it applies), else null. */
    fun cropCorners(p: BookPage, img: Mat): List<Point>? {
        p.corners?.let { return it }
        if (!autoCrop || p.cropped || (p.kind == "pdf" && !isPhotoPage(p))) { p.crop = ""; return null }
        val r = com.pdftreasury.core.DocDetect.detect(img)
        val area = org.opencv.imgproc.Imgproc.contourArea(org.opencv.core.MatOfPoint2f(*r.corners.toTypedArray())) / (img.cols().toDouble() * img.rows())
        // a PDF page that is already just the paper (flatbed scan) stays as it is
        val use = r.found && (p.kind == "image" || (r.confidence >= 0.35 && area < 0.93))
        p.crop = if (use) "cropped" else "full"
        return if (use) r.warpCorners else null
    }

    // ---- scanning: straight to disk ------------------------------------------------------
    /** The unprocessed page image (RGB) at <= 300 DPI, before rotation. */
    fun raw(ctx: Context, p: BookPage): Triple<Mat, Double, Pair<Double, Double>> {
        val src = abs(p.source)
        if (p.kind == "pdf") {
            val r = Inputs.renderPdfPage(ctx, Uri.fromFile(src), p.index, Scanner.BASE_DPI)
            val corners = cropCorners(p, r.first) ?: return r
            val (flat, dpi) = Scanner.photoToPage(r.first, corners)
            if (flat !== r.first) r.first.release()
            return Triple(flat, dpi, ScannedPage.sizeFor(flat, dpi))
        }
        val photo = Inputs.bitmapToRgb(Inputs.loadBitmap(ctx, Uri.fromFile(src)))
        val corners = cropCorners(p, photo)
        val img: Mat
        val dpi: Double
        if (p.half != null) {
            val spread = if (corners != null) Scanner.warpDocument(photo, corners) else photo
            val (l, r, _) = BookSpread.splitSpread(spread)
            val half = if (p.half == "L") l else r
            val flat = BookSpread.lightenGutter(BookSpread.dewarp(half), p.half[0])
            val res = Scanner.photoToPage(flat, null); img = res.first; dpi = res.second
        } else {
            val res = Scanner.photoToPage(photo, corners); img = res.first; dpi = res.second
        }
        if (img !== photo) photo.release()
        return Triple(img, dpi, ScannedPage.sizeFor(img, dpi))
    }

    fun scanOne(ctx: Context, p: BookPage) {
        try {
            val (raw, dpi, size) = raw(ctx, p)
            val res = Scanner.scanPage(raw, ScanMode.fromName(p.mode), dpi)
            raw.release()
            p.processed = "pages/${p.id}.png"
            val bgr = if (res.base.channels() == 3) Mat().also { Imgproc.cvtColor(res.base, it, Imgproc.COLOR_RGB2BGR) } else res.base
            Imgcodecs.imwrite(abs(p.processed).absolutePath, bgr, MatOfInt(Imgcodecs.IMWRITE_PNG_COMPRESSION, 3))
            val disp = Scanner.resizeMax(res.render(60.0), 300).first
            val dispBgr = if (disp.channels() == 3) Mat().also { Imgproc.cvtColor(disp, it, Imgproc.COLOR_RGB2BGR) } else disp
            p.thumb = "thumbs/${p.id}.jpg"
            Imgcodecs.imwrite(abs(p.thumb).absolutePath, dispBgr, MatOfInt(Imgcodecs.IMWRITE_JPEG_QUALITY, 85))
            res.base.release()
            p.dpi = dpi; p.sizePt = size; p.key = p.scanKey(autoCrop); p.status = "scanned"; p.error = ""
        } catch (e: Throwable) {
            p.status = "error"; p.error = e.message ?: e.javaClass.simpleName
        }
    }

    fun scanPending(ctx: Context, progress: ((Double, String) -> Unit)?, cancel: (() -> Boolean)?, onPage: ((BookPage) -> Unit)? = null): Int {
        val todo = pending()
        todo.forEachIndexed { i, p ->
            if (cancel?.invoke() == true) throw CancelledException()
            progress?.invoke(i.toDouble() / todo.size, "Scanning page ${pages.indexOf(p) + 1} (${i + 1}/${todo.size})")
            scanOne(ctx, p)
            save()
            onPage?.invoke(p)
        }
        return todo.size
    }

    fun loadScan(p: BookPage): ScanResult {
        val img = Imgcodecs.imread(abs(p.processed).absolutePath, Imgcodecs.IMREAD_UNCHANGED)
        require(!img.empty()) { "Page image missing: ${p.processed}" }
        val base = if (img.channels() == 3) Mat().also { Imgproc.cvtColor(img, it, Imgproc.COLOR_BGR2RGB); img.release() } else img
        return ScanResult(base, ScanMode.fromName(p.mode), p.dpi, 0.0)
    }

    /** A page read from disk only while it is being encoded. */
    private inner class DiskPage(val p: BookPage) : CompressiblePage {
        override val mode get() = ScanMode.fromName(p.mode)
        override val baseDpi get() = p.dpi
        override val pageSizePt: Pair<Double, Double>
            get() = (p.sizePt ?: (612.0 to 792.0)).let { if (p.rotation % 2 != 0) it.second to it.first else it }
        override fun pixels(dpi: Double): Mat {
            val s = loadScan(p)
            val out = Scanner.rotate90(s.render(dpi), p.rotation)
            if (out !== s.base) s.base.release()
            return out
        }
    }

    /** ONE PDF from all pages, compressed to a total or per-page budget. */
    fun finish(ctx: Context, targetKb: Double, perPage: Boolean, base: CompressSettings,
               progress: ((Double, String) -> Unit)?, cancel: (() -> Boolean)?): CompressResult {
        require(pages.isNotEmpty()) { "The book has no pages yet" }
        this.targetKb = targetKb; budgetPerPage = perPage; save()
        if (pending().isNotEmpty()) scanPending(ctx, { f, m -> progress?.invoke(0.3 * f, m) }, cancel)
        val bad = pages.withIndex().filter { it.value.status != "scanned" }.map { it.index + 1 }
        require(bad.isEmpty()) { "Page(s) $bad could not be scanned - rescan or delete them" }
        // any number of pages: pixels come from disk one page at a time, encodings
        // wait in a temp folder, and the PDF is streamed straight into a file
        val spill = File(ctx.cacheDir, "spill/$id").apply { deleteRecursively(); mkdirs() }
        val out = File(File(ctx.cacheDir, "books-out").apply { mkdirs() }, "${title.replace(Regex("[\\\\/:*?\"<>|]"), "_")}.pdf")
        val settings = base.copy(targetKb = targetKb, cachePixels = false, spillDir = spill)
        val sub: (Double, String) -> Unit = { f, m -> progress?.invoke(0.3 + 0.7 * f, m) }
        val disk = pages.map { DiskPage(it) }
        try {
            return if (perPage) Compressor.compressPerPage(disk, (targetKb * 1024).toInt(), settings, sub, cancel, out)
            else Compressor.compress(disk, settings, sub, cancel, out)
        } finally { spill.deleteRecursively() }
    }

    /** On-device OCR of each scan vs. the same page of the finished PDF (null = too little text to judge). */
    fun readability(ctx: Context, pdf: File, progress: ((Double, String) -> Unit)?, cancel: (() -> Boolean)?, maxPages: Int = 40): List<Double?> =
        PdfBytesRenderer(pdf).use { r ->
            (0 until minOf(r.pageCount, pages.size, maxPages)).map { i ->
                if (cancel?.invoke() == true) throw com.pdftreasury.core.CancelledException()
                progress?.invoke(i.toDouble() / minOf(r.pageCount, maxPages), "Checking readability of page ${i + 1}")
                val p = pages[i]
                val s = loadScan(p)
                val ref = Inputs.matToBitmap(com.pdftreasury.core.Scanner.rotate90(s.render(), p.rotation)); s.base.release()
                val a = runCatching { OcrBlocking.read(ref).text }.getOrDefault(""); ref.recycle()
                if (!com.pdftreasury.core.TextSimilarity.hasEnoughText(a)) null
                else {
                    val out = r.render(i, 200.0)
                    val b = runCatching { OcrBlocking.read(out).text }.getOrDefault(""); out.recycle()
                    com.pdftreasury.core.TextSimilarity.similarity(a, b)
                }
            }
        }
}
