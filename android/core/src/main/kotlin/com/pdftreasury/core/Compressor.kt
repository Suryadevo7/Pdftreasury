package com.pdftreasury.core

import org.opencv.core.Mat
import org.opencv.core.MatOfByte
import org.opencv.core.MatOfInt
import org.opencv.imgcodecs.Imgcodecs
import org.opencv.imgproc.Imgproc
import kotlin.math.min

class CancelledException : Exception("cancelled")

typealias Progress = (Double, String) -> Unit
typealias CancelCheck = () -> Boolean

/** What the compressor needs from a page. */
interface CompressiblePage {
    val mode: ScanMode
    /** Base DPI of the scan (<= 300); encodings never exceed it. */
    val baseDpi: Double
    /** Physical page size in points, after rotation. */
    val pageSizePt: Pair<Double, Double>
    /** Final pixels at [dpi] incl. rotation: 0/255 1-channel for B&W, gray, or RGB. */
    fun pixels(dpi: Double): Mat
}

data class CompressSettings(
    val targetKb: Double = 100.0,
    val maxDpi: Int = 300,
    val minDpi: Int = 150,
    val maxQuality: Int = 95,
    val minQuality: Int = 40,
    val useJbig2: Boolean = true,
    /** false for big books: render each page from disk when needed instead of
     *  keeping its pixels in memory (only the small encodings are cached). */
    val cachePixels: Boolean = true,
    /** big documents: keep encoded pages in files here instead of memory */
    val spillDir: java.io.File? = null,
    /** strict size: when the readable floor (150 DPI / q40) is still too big, keep
     *  going below it (lower DPI and JPEG quality) until the target is met */
    val strict: Boolean = false,
) {
    val targetBytes: Int get() = (targetKb * 1024).toInt()

    fun dpiSteps(): List<Int> {
        val hi = maxDpi
        val lo = minDpi.coerceIn(150, hi)        // 150 DPI is the hard readability floor
        val steps = (hi downTo lo step 25).toMutableList()
        if (steps.last() != lo) steps += lo
        return steps
    }

    /** Below-readable steps for [strict] mode, best first: quality drops at the
     *  floor DPI, then the DPI drops, then quality again at the lowest DPI. */
    fun strictSteps(): List<Pair<Int, Int>> {
        val floor = dpiSteps().last()
        val out = ArrayList<Pair<Int, Int>>()
        for (q in listOf(35, 30, 25, 20)) if (q < minQuality) out += floor to q
        for (d in listOf(135, 120, 110, 100, 90, 80, 72, 64, 56, 50, 44, 38, 32, 27, 22, 18, 15, 12, 10, 8))
            if (d < floor) out += d to 20
        for (q in listOf(15, 10, 5)) out += 8 to q
        return out
    }
}

data class PageReport(val index: Int, val mode: ScanMode, val kind: EncodedPage.Kind,
                      val dpi: Double, val quality: Int?, val nbytes: Int)

class CompressResult(
    val ok: Boolean,
    /** the PDF in memory (small jobs) ... */
    private val bytes: ByteArray?,
    val targetBytes: Int,
    val bwDpi: Int?,
    val lossyDpi: Int?,
    val quality: Int?,
    val pages: List<PageReport>,
    val evaluations: Int,
    /** per-page budget mode: 1-based pages that could not get under the budget */
    val overBudget: List<Int> = emptyList(),
    val perPageBudget: Boolean = false,
    /** ... or streamed to this file (books of any length) */
    val file: java.io.File? = null,
    /** strict mode had to go below the readable floor to meet the target */
    val belowReadable: Boolean = false,
) {
    val data: ByteArray get() = bytes ?: file!!.readBytes()
    val size: Int get() = bytes?.size ?: file!!.length().toInt()
    val sizeKb: Double get() = size / 1024.0

    fun summary(): String {
        if (perPageBudget) return "${pages.size} pages, largest ${pages.maxOf { it.nbytes } / 1024} KB"
        val parts = mutableListOf<String>()
        if (bwDpi != null) parts += "text $bwDpi DPI"
        if (lossyDpi != null) parts += "images $lossyDpi DPI q$quality"
        return parts.joinToString(", ")
    }
}

object Encoders {
    fun bilevelOf(img: Mat): Bilevel {
        val px = ByteArray(img.total().toInt())
        val c = if (img.isContinuous) img else img.clone()
        c.get(0, 0, px)
        return Bilevel.fromGrayBytes(img.cols(), img.rows(), px)
    }

    /** JPEG via OpenCV (expects gray or RGB; converts RGB to OpenCV's BGR). */
    fun jpeg(img: Mat, quality: Int): ByteArray {
        val src = if (img.channels() == 3) Mat().also { Imgproc.cvtColor(img, it, Imgproc.COLOR_RGB2BGR) } else img
        val buf = MatOfByte()
        val params = MatOfInt(Imgcodecs.IMWRITE_JPEG_QUALITY, quality,
            Imgcodecs.IMWRITE_JPEG_OPTIMIZE, 1, Imgcodecs.IMWRITE_JPEG_PROGRESSIVE, 1)
        check(Imgcodecs.imencode(".jpg", src, buf, params)) { "JPEG encoding failed" }
        return buf.toArray()
    }
}

private class PageCache(val page: CompressiblePage, val settings: CompressSettings) {
    val lossy = page.mode != ScanMode.BW
    private val pix = HashMap<Double, Mat>()
    private val enc = HashMap<Pair<Double, Int?>, EncodedPage>()

    fun effDpi(dpi: Double) = min(dpi, page.baseDpi)   // never upscale

    fun pixels(dpi: Double): Mat =
        if (settings.cachePixels) pix.getOrPut(effDpi(dpi)) { page.pixels(effDpi(dpi)) }
        else page.pixels(effDpi(dpi))

    fun encode(dpi: Double, quality: Int?): EncodedPage {
        val d = effDpi(dpi)
        val key = d to (if (lossy) quality else null)
        enc[key]?.let { return it }
        val img = pixels(d)
        val owned = !settings.cachePixels
        val (pw, ph) = page.pageSizePt
        val ep = if (!lossy) {
            val bl = Encoders.bilevelOf(img)
            val jb = if (settings.useJbig2) runCatching { Jbig2.encodePdfStream(bl) }.getOrNull() else null
            if (jb != null) EncodedPage(EncodedPage.Kind.JBIG2, jb, img.cols(), img.rows(), false, pw, ph, d)
            else EncodedPage(EncodedPage.Kind.FLATE_1BIT, PdfWriter.flate1bit(bl), img.cols(), img.rows(), false, pw, ph, d)
        } else {
            EncodedPage(EncodedPage.Kind.JPEG, Encoders.jpeg(img, quality!!), img.cols(), img.rows(),
                img.channels() == 3, pw, ph, d, quality)
        }
        if (owned) img.release()
        val kept = settings.spillDir?.let { ep.spilled(it) } ?: ep
        enc[key] = kept
        return kept
    }

    fun release() { pix.values.forEach { it.release() }; pix.clear() }
}

/**
 * Find the highest-quality encoding of [pages] that fits the target size.
 *  1. B&W pages keep the highest DPI that fits with photo pages at their floor.
 *  2. Photo pages: lower JPEG quality first; lower DPI only when q40 is not
 *     enough; then search quality again at that DPI.
 *  3. Floors 150 DPI / q40: if the target still can't be met, ok=false and the
 *     data is the smallest readable PDF.
 */
object Compressor {
    /** Smallest i in [0, n) with pred(i) true, assuming False..True ordering. */
    fun firstTrue(n: Int, pred: (Int) -> Boolean): Int? {
        if (pred(0)) return 0
        if (!pred(n - 1)) return null
        var lo = 0; var hi = n - 1
        while (hi - lo > 1) {
            val mid = (lo + hi) / 2
            if (pred(mid)) hi = mid else lo = mid
        }
        return hi
    }

    /** The shared rule: keep the DPI as high as possible (lower JPEG quality
     *  first), then the highest quality that fits at that DPI. null = even the
     *  floor (lowest DPI, lowest quality) doesn't fit. */
    fun searchDpiQuality(dpis: List<Int>, qmin: Int, qmax: Int, fits: (Int, Int) -> Boolean): Pair<Int, Int>? {
        val j = firstTrue(dpis.size) { fits(dpis[it], qmin) } ?: return null
        val qs = (qmax downTo qmin).toList()
        val i = firstTrue(qs.size) { fits(dpis[j], qs[it]) }!!
        return dpis[j] to qs[i]
    }

    /** Per-page budget: every page gets its own highest DPI/quality under
     *  `budgetBytes` (pages that can't are listed in overBudget). */
    fun compressPerPage(pages: List<CompressiblePage>, budgetBytes: Int, settings: CompressSettings = CompressSettings(),
                        progress: Progress? = null, cancel: CancelCheck? = null, out: java.io.File? = null): CompressResult {
        require(pages.isNotEmpty()) { "no pages" }
        val dpis = settings.dpiSteps()
        val per = budgetBytes - PAGE_OVERHEAD
        val encoded = ArrayList<EncodedPage>()
        val over = ArrayList<Int>()
        val below = ArrayList<Int>()
        pages.forEachIndexed { i, p ->
            if (cancel?.invoke() == true) throw CancelledException()
            progress?.invoke(i.toDouble() / pages.size, "Compressing page ${i + 1}/${pages.size}")
            val c = PageCache(p, settings)
            var ep = if (!c.lossy) {
                val k = firstTrue(dpis.size) { c.encode(dpis[it].toDouble(), null).nbytes <= per }
                c.encode(dpis[k ?: (dpis.size - 1)].toDouble(), null).also { if (k == null) over += i + 1 }
            } else {
                val found = searchDpiQuality(dpis, settings.minQuality, settings.maxQuality) { d, q ->
                    c.encode(d.toDouble(), q).nbytes <= per
                }
                if (found == null) over += i + 1
                val (d, q) = found ?: (dpis.last() to settings.minQuality)
                c.encode(d.toDouble(), q)
            }
            if (settings.strict && over.lastOrNull() == i + 1) {
                val steps = settings.strictSteps()
                val enc = { k: Int -> c.encode(steps[k].first.toDouble(), if (c.lossy) steps[k].second else null) }
                val k = firstTrue(steps.size) { enc(it).nbytes <= per }
                ep = enc(k ?: (steps.size - 1))
                below += i + 1
                if (k != null) over.removeAt(over.size - 1)
            }
            c.release()
            encoded += ep
        }
        progress?.invoke(0.99, "Writing the PDF")
        val data = emit(encoded, out)
        progress?.invoke(1.0, "Done")
        val reports = encoded.mapIndexed { k, ep -> PageReport(k, pages[k].mode, ep.kind, ep.dpi, ep.quality, ep.nbytes) }
        return CompressResult(over.isEmpty(), data, budgetBytes, null, null, null, reports, 0, over, true, out, below.isNotEmpty())
    }

    const val PAGE_OVERHEAD = 420

    /** In memory, or streamed into [out] (then null is returned). */
    private fun emit(pages: List<EncodedPage>, out: java.io.File?): ByteArray? {
        if (out == null) return PdfWriter.build(pages)
        out.parentFile?.mkdirs()
        out.outputStream().use { PdfWriter.write(pages, it) }
        return null
    }

    fun compress(pages: List<CompressiblePage>, settings: CompressSettings = CompressSettings(),
                 progress: Progress? = null, cancel: CancelCheck? = null, out: java.io.File? = null): CompressResult {
        require(pages.isNotEmpty()) { "no pages" }
        fun check() { if (cancel?.invoke() == true) throw CancelledException() }
        val caches = pages.map { PageCache(it, settings) }
        val hasBw = caches.any { !it.lossy }
        val hasLossy = caches.any { it.lossy }
        val dpis = settings.dpiSteps()
        val qmin = settings.minQuality
        val qmax = settings.maxQuality
        val target = settings.targetBytes
        var evals = 0
        val sizes = HashMap<Triple<Int?, Int?, Int?>, Int>()

        fun assemble(bw: Int?, ld: Int?, q: Int?): List<EncodedPage> = caches.map {
            check()
            if (it.lossy) it.encode(ld!!.toDouble(), q) else it.encode(bw!!.toDouble(), null)
        }

        fun size(bw: Int?, ld: Int?, q: Int?): Int {
            val key = Triple(if (hasBw) bw else null, if (hasLossy) ld else null, if (hasLossy) q else null)
            return sizes.getOrPut(key) {
                evals++
                progress?.invoke(min(0.95, 0.1 + evals * 0.06), buildString {
                    append("Trying ")
                    if (hasBw) append("text $bw DPI ")
                    if (hasLossy) append("images $ld DPI q$q")
                }.trim())
                PdfWriter.size(assemble(bw, ld, q)).toInt()
            }
        }

        fun fits(bw: Int?, ld: Int?, q: Int?) = size(bw, ld, q) <= target

        /** smallest index i with pred(i) true, assuming False..True ordering. */
        fun firstTrue(n: Int, pred: (Int) -> Boolean): Int? {
            if (pred(0)) return 0
            if (!pred(n - 1)) return null
            var lo = 0; var hi = n - 1
            while (hi - lo > 1) {
                val mid = (lo + hi) / 2
                if (pred(mid)) hi = mid else lo = mid
            }
            return hi
        }

        val floorLd = dpis.last()
        var bwDpi: Int? = if (hasBw) dpis[0] else null
        val tooLarge: Boolean
        if (hasBw) {
            val i = firstTrue(dpis.size) { fits(dpis[it], floorLd, qmin) }
            bwDpi = dpis[i ?: 0]
            tooLarge = i == null
        } else {
            tooLarge = !fits(null, floorLd, qmin)
        }

        var lossyDpi: Int? = null
        var quality: Int? = null
        if (hasLossy) {
            if (!tooLarge) {
                val j = firstTrue(dpis.size) { fits(bwDpi, dpis[it], qmin) }!!
                lossyDpi = dpis[j]
                val qs = (qmax downTo qmin).toList()
                quality = qs[firstTrue(qs.size) { fits(bwDpi, lossyDpi, qs[it]) }!!]
            } else {
                lossyDpi = floorLd; quality = qmin
            }
        }
        if (tooLarge && hasBw) bwDpi = dpis.last()
        var below = false
        if (tooLarge && settings.strict) {
            // B&W pages follow the DPI of each step; photo pages take its DPI and quality
            val steps = settings.strictSteps()
            val k = firstTrue(steps.size) { fits(steps[it].first, steps[it].first, steps[it].second) } ?: (steps.size - 1)
            val (d, q) = steps[k]
            if (hasBw) bwDpi = d
            if (hasLossy) { lossyDpi = d; quality = q }
            below = true
        }

        check()
        val encoded = assemble(bwDpi, lossyDpi, quality)
        progress?.invoke(0.98, "Writing the PDF")
        val data = emit(encoded, out)
        caches.forEach { it.release() }
        progress?.invoke(1.0, "Done")
        val reports = encoded.mapIndexed { k, ep -> PageReport(k, pages[k].mode, ep.kind, ep.dpi, ep.quality, ep.nbytes) }
        val total = data?.size?.toLong() ?: out!!.length()
        return CompressResult(total <= target, data, target, bwDpi, lossyDpi, quality, reports, evals, file = out, belowReadable = below)
    }
}

/** A scanned page with a user rotation (clockwise quarter turns). */
class ScannedPage(
    val scan: ScanResult,
    val rotation: Int,
    /** Physical size in points *before* rotation. */
    private val sizeUnrotatedPt: Pair<Double, Double>,
) : CompressiblePage {
    override val mode: ScanMode get() = scan.mode
    override val baseDpi: Double get() = scan.dpi
    override val pageSizePt: Pair<Double, Double>
        get() = if (rotation % 2 != 0) sizeUnrotatedPt.second to sizeUnrotatedPt.first else sizeUnrotatedPt
    override fun pixels(dpi: Double): Mat = Scanner.rotate90(scan.render(dpi), rotation)

    companion object {
        /** Size in points for an image of the given pixels at [dpi]. */
        fun sizeFor(img: Mat, dpi: Double) = img.cols() / dpi * 72.0 to img.rows() / dpi * 72.0
    }
}
