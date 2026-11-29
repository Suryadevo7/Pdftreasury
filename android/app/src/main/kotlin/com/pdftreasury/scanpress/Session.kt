package com.pdftreasury.scanpress

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import com.pdftreasury.core.CancelledException
import com.pdftreasury.core.CompressResult
import com.pdftreasury.core.CompressSettings
import com.pdftreasury.core.Compressor
import com.pdftreasury.core.ScanMode
import com.pdftreasury.core.ScanResult
import com.pdftreasury.core.ScannedPage
import com.pdftreasury.core.Scanner
import com.pdftreasury.core.TextSimilarity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.opencv.android.OpenCVLoader
import org.opencv.core.Point
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.coroutineContext

class ScanPressApp : Application() {
    override fun onCreate() {
        super.onCreate()
        check(OpenCVLoader.initLocal()) { "OpenCV failed to load" }
        Session.init(this)
    }
}

private val ids = AtomicInteger(1)

/** One page of an input document. The raw 300-DPI image is always re-derived
 *  from the source file, never from a compressed image. */
class PageItem(
    val docUri: Uri,
    val isPdf: Boolean,
    val index: Int,
    var mode: ScanMode,
) {
    val id = ids.getAndIncrement()
    var rotation = 0                       // clockwise quarter turns
    var corners: List<Point>? = null       // photo corners, full-res pixels of the decoded photo
    var cornersFound = false
    /** Size of the decoded photo the corners refer to. */
    var photoSize: Pair<Int, Int>? = null
    var thumb: Bitmap? = null

    private var scan: ScanResult? = null
    private var scanKey: Any? = null
    private var sizePt: Pair<Double, Double>? = null

    private fun key() = Pair(mode, corners?.map { Pair(Math.round(it.x), Math.round(it.y)) })

    /** Raw page image (before rotation): (RGB, dpi, size pt). */
    fun raw(ctx: Context): Triple<org.opencv.core.Mat, Double, Pair<Double, Double>> {
        if (isPdf) return Inputs.renderPdfPage(ctx, docUri, index, Scanner.BASE_DPI)
        val photo = Inputs.bitmapToRgb(Inputs.loadBitmap(ctx, docUri))
        val (img, dpi) = Scanner.photoToPage(photo, corners)
        if (img !== photo) photo.release()
        return Triple(img, dpi, ScannedPage.sizeFor(img, dpi))
    }

    @Synchronized
    fun scan(ctx: Context): ScanResult {
        val k = key()
        scan?.let { if (scanKey == k) return it }
        scan?.base?.release()
        val (raw, dpi, size) = raw(ctx)
        val s = Scanner.scanPage(raw, mode, dpi)
        raw.release()
        scan = s; scanKey = k; sizePt = size
        return s
    }

    @Synchronized
    fun releaseScan() {
        scan?.base?.release(); scan = null; scanKey = null
    }

    fun asCompressible(ctx: Context): ScannedPage {
        val s = scan(ctx)
        return ScannedPage(s, rotation, sizePt!!)
    }

    fun autoDetectCorners(ctx: Context) {
        if (isPdf) return
        val photo = Inputs.bitmapToRgb(Inputs.loadBitmap(ctx, docUri))
        val (c, found) = Scanner.detectDocumentCorners(photo)
        photoSize = photo.cols() to photo.rows()
        photo.release()
        corners = c; cornersFound = found
    }

    fun makeThumb(ctx: Context) {
        thumb = if (isPdf) Inputs.pdfThumbnail(ctx, docUri, index) else {
            val bmp = Inputs.loadBitmap(ctx, docUri, 1600)
            val s = bmp.width.toDouble() / (photoSize?.first ?: bmp.width)
            val mat = Inputs.bitmapToRgb(bmp)
            val (flat, _) = Scanner.photoToPage(mat, corners?.map { Point(it.x * s, it.y * s) })
            Inputs.scaled(Inputs.matToBitmap(flat), 360)
        }
    }
}

class Document(val uri: Uri, val name: String, val originalSize: Long, val pages: MutableList<PageItem>) {
    val id = ids.getAndIncrement()
    val stem: String get() = name.substringBeforeLast('.', name)
}

class PageCheck(val index: Int, val similarity: Double?) {
    val warn: Boolean get() = similarity != null && similarity < TextSimilarity.WARN_BELOW
}

class DocJob(val doc: Document, val pages: List<PageItem>, val result: CompressResult) {
    var savedUri: Uri? = null
    var savedLocation: String? = null
    var checks: List<PageCheck> = emptyList()
    var ocrRan = false
    val saved: Boolean get() = savedUri != null
    val outputName: String get() = "${doc.stem}_scanned.pdf"
    val warnings: List<String>
        get() = checks.filter { it.warn }.map {
            "Page ${it.index + 1}: text similarity ${(it.similarity!! * 100).toInt()}% (below 90%) - check readability"
        }
}

data class RunState(val running: Boolean = false, val progress: Double = 0.0, val message: String = "")

/** App-wide state: documents, results and the background worker. */
object Session {
    lateinit var app: Application
        private set
    lateinit var settings: AppSettings
        private set

    val docs = mutableListOf<Document>()
    val jobs = linkedMapOf<Int, DocJob>()            // doc id -> latest job
    val version = MutableStateFlow(0)                // bump to refresh UI lists
    private val _run = MutableStateFlow(RunState())
    val run: StateFlow<RunState> = _run
    val errors = MutableStateFlow<String?>(null)
    /** Photos waiting for the corner editor. */
    val cornerQueue = ArrayDeque<PageItem>()

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var worker: Job? = null

    fun init(a: Application) {
        app = a
        settings = AppSettings(a)
    }

    fun changed() { version.value = version.value + 1 }

    fun page(id: Int): PageItem? = docs.flatMap { it.pages }.firstOrNull { it.id == id }
    fun docOf(page: PageItem): Document? = docs.firstOrNull { d -> d.pages.any { it.id == page.id } }

    private fun setRun(running: Boolean, p: Double, msg: String) { _run.value = RunState(running, p, msg) }

    // ---- adding inputs ------------------------------------------------------
    fun addFiles(uris: List<Uri>, onPhotos: (List<PageItem>) -> Unit) {
        if (uris.isEmpty()) return
        val mode = settings.defaultMode
        scope.launch {
            val photos = mutableListOf<PageItem>()
            val failed = mutableListOf<String>()
            uris.forEachIndexed { i, uri ->
                val name = runCatching { Inputs.displayName(app, uri) }.getOrDefault("file")
                setRun(true, i.toDouble() / uris.size, "Loading $name")
                try {
                    val doc = if (Inputs.isPdf(app, uri)) {
                        val n = Inputs.pdfPageCount(app, uri)
                        Document(uri, name, Inputs.size(app, uri), MutableList(n) { PageItem(uri, true, it, mode) })
                    } else {
                        val p = PageItem(uri, false, 0, mode)
                        p.autoDetectCorners(app)
                        photos += p
                        Document(uri, name, Inputs.size(app, uri), mutableListOf(p))
                    }
                    doc.pages.forEach { it.makeThumb(app) }
                    withContext(Dispatchers.Main) { docs += doc; changed() }
                } catch (e: Throwable) {
                    failed += "$name: ${e.message ?: e.javaClass.simpleName}"
                }
            }
            setRun(false, 0.0, "Added ${uris.size - failed.size} file(s). Choose scan modes, then tap Scan & Compress.")
            withContext(Dispatchers.Main) {
                if (failed.isNotEmpty()) errors.value = "Some files could not be opened:\n" + failed.joinToString("\n")
                if (photos.isNotEmpty()) onPhotos(photos)
            }
        }
    }

    fun refreshThumb(p: PageItem) = scope.launch { runCatching { p.makeThumb(app) }; withContext(Dispatchers.Main) { changed() } }

    // ---- processing --------------------------------------------------------
    fun runAll() = startWorker(docs.toList(), null)

    fun runOne(doc: Document) = startWorker(listOf(doc), null)

    fun saveSmallest(job: DocJob) {
        if (_run.value.running) return
        worker = scope.launch {
            try {
                setRun(true, 0.0, "Saving ${job.outputName}")
                save(job) { f, m -> setRun(true, f, m) }
                finish(job)
                setRun(false, 1.0, "Saved ${job.outputName}")
            } catch (e: Throwable) {
                setRun(false, 0.0, "Error: ${e.message}")
            }
        }
    }

    fun cancel() { worker?.cancel() }

    private fun startWorker(list: List<Document>, pagesOverride: List<PageItem>?) {
        if (_run.value.running || list.isEmpty()) return
        worker = scope.launch {
            var saved = 0
            try {
                list.forEachIndexed { i, doc ->
                    val base = i.toDouble() / list.size
                    val span = 1.0 / list.size
                    val prefix = "[${i + 1}/${list.size}] ${doc.name}: "
                    val job = process(doc, pagesOverride ?: doc.pages.toList()) { f, m ->
                        setRun(true, base + f * span, prefix + m)
                    }
                    if (job.saved) saved++
                    finish(job)
                }
                setRun(false, 1.0, "Finished: $saved of ${list.size} file(s) saved.")
            } catch (e: CancelledException) {
                setRun(false, 0.0, "Cancelled.")
            } catch (e: kotlinx.coroutines.CancellationException) {
                setRun(false, 0.0, "Cancelled.")
            } catch (e: Throwable) {
                setRun(false, 0.0, "Error: ${e.message ?: e.javaClass.simpleName}")
                errors.value = "Processing failed: ${e.message ?: e.javaClass.simpleName}"
            }
        }
    }

    private suspend fun finish(job: DocJob) = withContext(Dispatchers.Main) {
        jobs.remove(job.doc.id)
        jobs[job.doc.id] = job
        changed()
    }

    /** Scan every page, then compress automatically; save if the target is met. */
    private suspend fun process(doc: Document, pages: List<PageItem>, progress: (Double, String) -> Unit): DocJob {
        val ctx = coroutineContext
        require(pages.isNotEmpty()) { "${doc.name}: no pages left" }
        val cancel = { !ctx.isActive }
        pages.forEachIndexed { i, p ->
            if (cancel()) throw CancelledException()
            progress(0.45 * i / pages.size, "Scanning page ${i + 1}/${pages.size}")
            p.scan(app)
        }
        val cs: CompressSettings = settings.compressSettings()
        val result = Compressor.compress(pages.map { it.asCompressible(app) }, cs,
            { f, m -> progress(0.45 + 0.4 * f, m) }, cancel)
        val job = DocJob(doc, pages, result)
        if (result.ok) save(job) { f, m -> progress(0.85 + 0.15 * f, m) }
        else progress(1.0, "smallest readable size is ${result.sizeKb.toInt()} KB")
        return job
    }

    private suspend fun save(job: DocJob, progress: (Double, String) -> Unit) {
        val (uri, where) = Output.save(app, job.outputName, job.result.data)
        job.savedUri = uri
        job.savedLocation = where
        if (settings.ocrCheck) {
            job.checks = checkReadability(job, progress)
            job.ocrRan = true
        }
        job.pages.forEach { it.releaseScan() }
    }

    /** OCR each final page and compare with OCR of the full-quality scan. */
    private suspend fun checkReadability(job: DocJob, progress: (Double, String) -> Unit): List<PageCheck> {
        val out = mutableListOf<PageCheck>()
        PdfBytesRenderer(app, job.result.data).use { r ->
            job.pages.forEachIndexed { i, p ->
                progress(i.toDouble() / job.pages.size, "Checking readability ${i + 1}/${job.pages.size}")
                val check = runCatching {
                    val refBmp = Inputs.matToBitmap(Scanner.rotate90(Scanner.toGray(p.scan(app).render()), p.rotation))
                    val ref = Ocr.read(Inputs.scaled(refBmp, 3000))
                    if (!TextSimilarity.hasEnoughText(ref)) return@runCatching PageCheck(i, null)
                    val got = Ocr.read(Inputs.scaled(r.render(i, dpi = 300.0), 3000))
                    PageCheck(i, TextSimilarity.similarity(ref, got))
                }.getOrElse { PageCheck(i, null) }
                out += check
            }
        }
        return out
    }

    // ---- "smallest readable size" options ------------------------------------
    fun switchToBw(job: DocJob) {
        job.pages.forEach { it.mode = ScanMode.BW }
        changed()
        startWorker(listOf(job.doc), job.pages)
    }

    fun dropPagesAndRetry(job: DocJob, dropIds: Set<Int>) {
        job.doc.pages.removeAll { it.id in dropIds }
        changed()
        startWorker(listOf(job.doc), null)
    }

    fun clear() {
        if (_run.value.running) return
        docs.forEach { d -> d.pages.forEach { it.releaseScan() } }
        docs.clear(); jobs.clear(); changed()
        setRun(false, 0.0, "")
    }
}
