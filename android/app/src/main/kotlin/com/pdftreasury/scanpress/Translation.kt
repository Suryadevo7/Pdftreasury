package com.pdftreasury.scanpress

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.languageid.LanguageIdentificationOptions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslatorOptions
import com.pdftreasury.core.CancelledException
import com.pdftreasury.core.translate.Detection
import com.pdftreasury.core.translate.Detector
import com.pdftreasury.core.translate.Engine
import com.pdftreasury.core.translate.Languages
import com.pdftreasury.core.translate.TranslateSession
import com.tom_roush.pdfbox.contentstream.operator.Operator
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdfparser.PDFStreamParser
import com.tom_roush.pdfbox.pdfwriter.ContentStreamWriter
import com.tom_roush.pdfbox.pdmodel.common.PDStream
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.max
import kotlin.math.min

/** API keys, encrypted with the Android Keystore. */
object Keys {
    private fun prefs(ctx: Context) = EncryptedSharedPreferences.create(ctx, "keys",
        MasterKey.Builder(ctx).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM)

    fun get(ctx: Context, name: String): String = runCatching { prefs(ctx).getString(name, "") ?: "" }.getOrDefault("")
    fun put(ctx: Context, name: String, value: String) { runCatching { prefs(ctx).edit().putString(name, value).apply() } }
}

/** ML Kit language identification (on device, no download). */
object MlKitDetector : Detector {
    private val client by lazy { LanguageIdentification.getClient(LanguageIdentificationOptions.Builder().setConfidenceThreshold(0.3f).build()) }

    override fun detect(text: String): Detection? {
        val res = runCatching { Tasks.await(client.identifyPossibleLanguages(text.take(1000))) }.getOrNull() ?: return null
        val best = res.filter { it.languageTag != "und" }.maxByOrNull { it.confidence } ?: return null
        return Detection(best.languageTag.substringBefore('-'), best.confidence.toDouble())
    }
}

/** Google ML Kit on-device translation (free; one ~30 MB model per language, downloaded once). */
class MlKitEngine : Engine {
    override val key = "mlkit"
    override val batchSize = 16
    private val translators = HashMap<Pair<String, String>, com.google.mlkit.nl.translate.Translator>()

    private fun tag(code: String) = TranslateLanguage.fromLanguageTag(code)

    override fun supports(src: String, tgt: String) = tag(src) != null && tag(tgt) != null
    override fun missingReason(src: String, tgt: String): String {
        val missing = listOf(src, tgt).filter { tag(it) == null }.joinToString(" and ") { Languages.name(it) }
        return "The on-device translator has no $missing model. Choose an online engine (Google or DeepL) in Settings."
    }

    private fun translator(src: String, tgt: String) = translators.getOrPut(src to tgt) {
        com.google.mlkit.nl.translate.Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(tag(src)!!).setTargetLanguage(tag(tgt)!!).build())
    }

    override fun prepare(src: String, tgt: String, progress: ((Double, String) -> Unit)?) {
        progress?.invoke(0.1, "Getting the ${Languages.name(src)} → ${Languages.name(tgt)} model (about 30 MB per language, only the first time)…")
        try {
            Tasks.await(translator(src, tgt).downloadModelIfNeeded(DownloadConditions.Builder().build()))
        } catch (e: Exception) {
            throw IllegalStateException("Couldn't download the translation model - connect to the internet once and try again. (${e.cause?.message ?: e.message})")
        }
    }

    override fun translateBatch(texts: List<String>, src: String, tgt: String): List<String> {
        val t = translator(src, tgt)
        return texts.map { Tasks.await(t.translate(it)) }
    }
}

private fun http(url: String, body: String, headers: Map<String, String>): JSONObject {
    val c = URL(url).openConnection() as HttpURLConnection
    c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 20000; c.readTimeout = 60000
    headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
    c.outputStream.use { it.write(body.toByteArray()) }
    val code = c.responseCode
    val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.readText() ?: ""
    if (code !in 200..299) {
        val msg = runCatching { JSONObject(text).let { it.optJSONObject("error")?.optString("message") ?: it.optString("message") } }.getOrNull()
        throw IllegalStateException(when (code) {
            401, 403 -> "The API key was refused - check it in Settings"
            429, 456 -> "The translation service quota is used up"
            else -> "Translation service error $code"
        } + (msg?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""))
    }
    return JSONObject(text)
}

class GoogleEngine(private val apiKey: String) : Engine {
    override val key = "google"
    override val batchSize = 64
    override fun translateBatch(texts: List<String>, src: String, tgt: String): List<String> {
        val body = JSONObject().put("q", JSONArray(texts)).put("source", src).put("target", tgt).put("format", "text")
        val r = http("https://translation.googleapis.com/language/translate/v2?key=" + URLEncoder.encode(apiKey, "UTF-8"),
            body.toString(), mapOf("Content-Type" to "application/json; charset=utf-8"))
        val arr = r.getJSONObject("data").getJSONArray("translations")
        return (0 until arr.length()).map { arr.getJSONObject(it).getString("translatedText") }
    }
}

class DeepLEngine(private val apiKey: String) : Engine {
    override val key = "deepl"
    override val batchSize = 40
    private fun tgtCode(c: String) = when (c) { "en" -> "EN-US"; "pt" -> "PT-BR"; "zh" -> "ZH-HANS"; else -> c.uppercase() }
    override fun translateBatch(texts: List<String>, src: String, tgt: String): List<String> {
        val host = if (apiKey.endsWith(":fx")) "api-free.deepl.com" else "api.deepl.com"
        val body = JSONObject().put("text", JSONArray(texts)).put("source_lang", src.uppercase()).put("target_lang", tgtCode(tgt))
        val r = http("https://$host/v2/translate", body.toString(),
            mapOf("Content-Type" to "application/json", "Authorization" to "DeepL-Auth-Key $apiKey"))
        val arr = r.getJSONArray("translations")
        return (0 until arr.length()).map { arr.getJSONObject(it).getString("text") }
    }
}

object Engines {
    fun current(ctx: Context): Engine = when (Session.settings.translateEngine) {
        "google" -> Keys.get(ctx, "google").takeIf { it.isNotEmpty() }?.let { GoogleEngine(it) }
            ?: throw IllegalStateException("Add your Google Cloud Translation API key in Settings, or choose the on-device engine")
        "deepl" -> Keys.get(ctx, "deepl").takeIf { it.isNotEmpty() }?.let { DeepLEngine(it) }
            ?: throw IllegalStateException("Add your DeepL API key in Settings, or choose the on-device engine")
        else -> MlKitEngine()
    }

    fun label(key: String) = when (key) { "google" -> "Google Cloud (online)"; "deepl" -> "DeepL (online)"; else -> "On-device (ML Kit)" }
}

/**
 * Layout-keeping PDF translation: the page is kept as a picture with its text
 * removed, and each translated paragraph is drawn back in the same box
 * (shrunk to fit). Scanned pages are read with OCR and their text boxes cleaned.
 */
object PdfTranslator {
    class Box(val rect: RectF, val text: String, val size: Float, val color: Int)

    /** Paragraph boxes from positioned lines. */
    fun boxes(lines: List<PdfLine>): List<Box> {
        val out = mutableListOf<Box>()
        var cur = mutableListOf<PdfLine>()
        fun flush() {
            if (cur.isEmpty()) return
            val r = RectF(cur.minOf { it.x }, cur.minOf { it.top }, cur.maxOf { it.right }, cur.maxOf { it.bottom })
            val text = cur.joinToString(" ") { it.text }.replace(Regex("-\\s+(?=\\p{Ll})"), "")
            out += Box(r, text, cur.map { it.size }.sorted()[cur.size / 2], cur[0].color)
            cur = mutableListOf()
        }
        for (l in lines) {
            val p = cur.lastOrNull()
            val h = l.bottom - l.top
            val same = p != null && l.top - p.bottom < max(h, p.bottom - p.top) * 0.9f && l.top >= p.top &&
                kotlin.math.abs(l.size - p.size) < 1.5f && l.x < p.right && l.right > cur.minOf { it.x }
            if (!same) flush()
            cur += l
        }
        flush()
        return out
    }

    /** Copy of the PDF with every text-showing operator removed (images and drawings stay). */
    fun withoutText(src: File, out: File) {
        PdfKit.load(src).use { doc ->
            for (page in doc.pages) {
                val parser = PDFStreamParser(page)
                parser.parse()
                val kept = ArrayList<Any>()
                val pending = ArrayList<Any>()
                for (t in parser.tokens) {
                    if (t is Operator) {
                        when (t.name) {
                            "Tj", "TJ", "'", "\"" -> pending.clear()          // drop the text and its operands
                            else -> { kept.addAll(pending); kept.add(t); pending.clear() }
                        }
                    } else pending += t
                }
                kept.addAll(pending)
                val stream = PDStream(doc)
                stream.createOutputStream(COSName.FLATE_DECODE).use { ContentStreamWriter(it).writeTokens(kept) }
                page.setContents(stream)
            }
            doc.save(out)
        }
    }

    private fun fitLayout(text: String, box: RectF, size: Float, rtl: Boolean, color: Int): Pair<StaticLayout, Boolean> {
        var s = size
        val w = max(box.width(), 12f)
        while (true) {
            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = s; this.color = color }
            val l = StaticLayout.Builder.obtain(text, 0, text.length, paint, w.toInt().coerceAtLeast(1))
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setTextDirection(if (rtl) TextDirectionHeuristics.RTL else TextDirectionHeuristics.FIRSTSTRONG_LTR)
                .setLineSpacing(0f, 1.0f).setIncludePad(false).build()
            if (l.height <= box.height() * 1.08f + 1 || s <= 4.5f) return l to (s < size)
            s *= 0.92f
        }
    }

    /** Median colour of a box's border pixels (the paper behind the text). */
    private fun paper(bmp: Bitmap, r: RectF, scale: Float): Int {
        val x0 = (r.left * scale).toInt().coerceIn(0, bmp.width - 1); val x1 = (r.right * scale).toInt().coerceIn(0, bmp.width - 1)
        val y0 = (r.top * scale).toInt().coerceIn(0, bmp.height - 1); val y1 = (r.bottom * scale).toInt().coerceIn(0, bmp.height - 1)
        val px = ArrayList<Int>()
        for (x in x0..x1 step max(1, (x1 - x0) / 20)) { px += bmp.getPixel(x, y0); px += bmp.getPixel(x, y1) }
        for (y in y0..y1 step max(1, (y1 - y0) / 10)) { px += bmp.getPixel(x0, y); px += bmp.getPixel(x1, y) }
        val lum = px.sortedBy { Color.red(it) + Color.green(it) + Color.blue(it) }
        return lum[lum.size * 3 / 4]
    }

    /**
     * Translate [src] (a PDF) into [out]. bilingual = original left, translation right.
     * Returns notes for the report.
     */
    fun translate(ctx: Context, src: File, out: File, s: TranslateSession, bilingual: Boolean, work: File): List<String> {
        val notes = mutableListOf<String>()
        val pages = PdfText.pages(src, s.cancel)
        val noText = File(work, "notext.pdf").also { withoutText(src, it) }
        val dpi = 150.0
        val scale = (dpi / 72).toFloat()
        PdfBytesRenderer(src).use { orig ->
            PdfBytesRenderer(noText).use { bare ->
                // collect boxes of every page first so the whole document is detected and translated together
                val ocrPages = HashSet<Int>()
                val perPage = pages.mapIndexed { i, lines ->
                    if (s.cancel?.invoke() == true) throw CancelledException()
                    s.progress?.invoke(0.1 * i / pages.size, "Reading page ${i + 1} of ${pages.size}")
                    if (lines.sumOf { it.text.length } >= 10) boxes(lines)
                    else {
                        ocrPages += i
                        val bmp = orig.render(i, 300.0)
                        val k = 72f / 300f
                        val res = runCatching { OcrBlocking.read(bmp) }.getOrNull()
                        bmp.recycle()
                        res?.textBlocks?.mapNotNull { b ->
                            val r = b.boundingBox ?: return@mapNotNull null
                            val lh = b.lines.map { it.boundingBox?.height() ?: 0 }.sorted().getOrElse(b.lines.size / 2) { 0 }
                            Box(RectF(r.left * k, r.top * k, r.right * k, r.bottom * k), b.lines.joinToString(" ") { it.text }, max(6f, lh * k * 0.8f), Color.BLACK)
                        } ?: emptyList()
                    }
                }
                val all = perPage.flatten()
                if (all.isEmpty()) throw IllegalArgumentException("No text found in this PDF (and OCR found none either)")
                val wrapped = s.progress
                val sub = TranslateSession(s.engine, s.detector, s.target, s.source, s.cache,
                    wrapped?.let { p -> { f: Double, m: String -> p(0.1 + 0.75 * f, m) } }, s.cancel)
                val translated = sub.translateAll(all.map { it.text })
                s.pairs += sub.pairs; s.detection = sub.detection; s.sourceUsed = sub.sourceUsed
                sub.report.notes.forEach { s.report.note(it) }
                val rtl = Languages.isRtl(s.target)

                val pdf = PdfDocument()
                var k = 0; var shrunk = 0
                try {
                    for (i in pages.indices) {
                        if (s.cancel?.invoke() == true) throw CancelledException()
                        s.progress?.invoke(0.85 + 0.15 * i / pages.size, "Writing page ${i + 1} of ${pages.size}")
                        val bg = (if (i in ocrPages) orig else bare).render(i, dpi)
                        val wPt = bg.width / scale; val hPt = bg.height / scale
                        val page = pdf.startPage(PdfDocument.PageInfo.Builder(((if (bilingual) 2 * wPt else wPt)).toInt(), hPt.toInt(), i + 1).create())
                        val c: Canvas = page.canvas
                        val ox = if (bilingual) wPt else 0f
                        if (bilingual) {
                            val o = orig.render(i, dpi)
                            c.drawBitmap(o, null, RectF(0f, 0f, wPt, hPt), Paint(Paint.FILTER_BITMAP_FLAG)); o.recycle()
                            c.drawLine(wPt, 0f, wPt, hPt, Paint().apply { color = 0xFFB0B8C8.toInt(); strokeWidth = 0.8f })
                        }
                        c.drawBitmap(bg, null, RectF(ox, 0f, ox + wPt, hPt), Paint(Paint.FILTER_BITMAP_FLAG))
                        for (b in perPage[i]) {
                            val t = translated[k++]
                            val r = RectF(b.rect).apply { offset(ox, 0f) }
                            if (i in ocrPages) {
                                val fill = Paint().apply { color = paper(bg, b.rect, scale) }
                                c.drawRect(RectF(r.left - 1, r.top - 1, r.right + 1, r.bottom + 1), fill)
                            }
                            val (l, small) = fitLayout(t, r, b.size, rtl, b.color)
                            if (small) shrunk++
                            c.save(); c.translate(r.left, r.top); l.draw(c); c.restore()
                        }
                        bg.recycle()
                        pdf.finishPage(page)
                    }
                    out.outputStream().use { pdf.writeTo(it) }
                } finally { pdf.close() }
                if (ocrPages.isNotEmpty()) notes += "${ocrPages.size} scanned page(s) read with OCR; the original text there was painted over"
                if (shrunk > 0) notes += "text made smaller in $shrunk box(es) so the translation fits"
                notes += "page backgrounds, pictures and drawings kept as 150 DPI images; the translated text is real, selectable text"
            }
        }
        return notes
    }
}
