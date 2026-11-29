@file:Suppress("ResourceType")   // RadioButtons get small fixed ids in code

package com.pdftreasury.scanpress

import android.content.Intent
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Spinner
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.material.button.MaterialButton
import com.pdftreasury.core.convert.ConvertRegistry
import com.pdftreasury.core.convert.Fmt
import com.pdftreasury.core.office.TextFormats
import com.pdftreasury.core.translate.Cache
import com.pdftreasury.core.translate.DocTranslator
import com.pdftreasury.core.translate.Languages
import com.pdftreasury.core.translate.TranslateSession
import java.io.File

/** Translate a document and keep its layout (PDF, Word, Excel, PowerPoint, text, photos). */
class TranslateActivity : ToolActivity() {
    override val toolTitle = "Translate"
    override val toolSubtitle = "Keeps the layout - Hindi, Tamil, Malayalam and 35+ more"
    override val toolKey = "translate"

    private val langs = Languages.ordered()
    private var file: File? = null
    private lateinit var fileLabel: android.widget.TextView
    private lateinit var source: Spinner
    private lateinit var target: Spinner
    private lateinit var mode: RadioGroup
    private lateinit var engineLabel: android.widget.TextView
    private lateinit var results: LinearLayout
    private lateinit var go: MaterialButton

    private val pick = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) { file = Files.copyToCache(this, uri); refresh() }
    }

    override fun buildBody() {
        body.addView(Ui.text(this, "Document", 15f, bold = true))
        fileLabel = Ui.text(this, ""); body.addView(fileLabel)
        body.addView(Ui.button(this, "Choose a file") { pick.launch(arrayOf("*/*")) })
        body.addView(Ui.text(this, "From", 15f, bold = true))
        source = Spinner(this).apply {
            adapter = ArrayAdapter(this@TranslateActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf("Detect automatically (per paragraph)") + langs.map { "${it.name} - ${it.native}" })
        }
        body.addView(source, Ui.lp())
        body.addView(Ui.text(this, "To", 15f, bold = true))
        target = Spinner(this).apply {
            adapter = ArrayAdapter(this@TranslateActivity, android.R.layout.simple_spinner_dropdown_item, langs.map { "${it.name} - ${it.native}" })
            val last = getSharedPreferences("translate", MODE_PRIVATE).getString("target", "hi")
            setSelection(langs.indexOfFirst { it.code == last }.coerceAtLeast(0))
        }
        body.addView(target, Ui.lp())
        body.addView(Ui.text(this, "Output", 15f, bold = true))
        mode = RadioGroup(this)
        listOf("Same format, layout kept", "Bilingual PDF (original | translation side by side)", "Translated text only (Word)", "Translated text only (TXT)")
            .forEachIndexed { i, t -> mode.addView(RadioButton(this).apply { id = 300 + i; text = t; isChecked = i == 0 }) }
        body.addView(mode)
        engineLabel = Ui.text(this, "", 13f, muted = true); body.addView(engineLabel)
        body.addView(Ui.button(this, "Change engine / API keys") { startActivity(Intent(this, SettingsActivity::class.java)) })
        go = Ui.button(this, "Translate", primary = true) { start() }
        body.addView(go, Ui.lp())
        body.addView(Ui.text(this, "Results", 15f, bold = true))
        results = Ui.column(this); body.addView(results)
        intent.getStringArrayListExtra(HomeActivity.EXTRA_FILES)?.firstOrNull()?.let { file = File(it) }
        refresh()
    }

    override fun onResume() {
        super.onResume()
        engineLabel.text = "Engine: ${Engines.label(settings.translateEngine)}" +
            if (settings.translateEngine == "mlkit") " - free and private; Malayalam, Punjabi and Nepali need an online engine" else " - text is sent to the service"
    }

    private fun kind(f: File): String? {
        val ext = f.extension.lowercase()
        return when {
            ext == "pdf" -> "pdf"
            PdfKit.isImage(f) -> "image"
            ext in setOf("docx", "xlsx", "pptx", "txt", "md", "markdown", "html", "htm", "csv") -> ext
            else -> null
        }
    }

    private fun refresh() {
        val f = file
        fileLabel.text = when {
            f == null -> "No file yet."
            kind(f) == null -> "⛔ ${f.name}: " + (Fmt.UNSUPPORTED[f.extension.lowercase()]?.let { "$it needs ScanPress for Windows" } ?: "can't translate this file type")
            else -> "${f.name}  (${Ui.human(f.length())})"
        }
        val k = f?.let { kind(it) }
        (mode.getChildAt(1) as RadioButton).isEnabled = k == "pdf" || k == "image"
        if (!(mode.getChildAt(1) as RadioButton).isEnabled && mode.checkedRadioButtonId == 301) mode.check(300)
        go.isEnabled = k != null && !running
    }

    override fun onBusy(busy: Boolean) { go.isEnabled = !busy && file?.let { kind(it) } != null }

    private fun start() {
        val f = file ?: return
        val k = kind(f) ?: return
        val tgt = langs[target.selectedItemPosition].code
        getSharedPreferences("translate", MODE_PRIVATE).edit().putString("target", tgt).apply()
        val src = source.selectedItemPosition.takeIf { it > 0 }?.let { langs[it - 1].code }
        val m = mode.checkedRadioButtonId - 300
        val engine = runCatching { Engines.current(this) }.getOrElse { Ui.error(this, it.message ?: "No engine"); return }
        val work = File(cacheDir, "translate/${System.nanoTime()}").apply { mkdirs() }
        val cache = Cache(File(filesDir, "translation-cache/${engine.key}"))
        run("Translating…", { progress, cancel ->
            val s = TranslateSession(engine, MlKitDetector, tgt, src, cache, progress, cancel)
            val suffix = "_$tgt"
            val notes = mutableListOf<String>()
            // inputs without a layout-keeping translator are first converted
            var input = f
            var kk = k
            when (k) {
                "image" -> { input = File(work, f.nameWithoutExtension + ".pdf"); PdfKit.imageDoc(this, f).use { it.save(input) }; kk = "pdf" }
                "html", "htm" -> { input = ConvertRegistry.convert(f, Fmt.DOCX, work).output; kk = "docx"; notes += "web page translated as a Word document" }
                "csv" -> { input = ConvertRegistry.convert(f, Fmt.XLSX, work).output; kk = "xlsx"; notes += "CSV translated as an Excel sheet" }
                "markdown" -> kk = "md"
            }
            val out: File = when {
                m >= 2 -> {
                    // text only: translate, then write the pairs
                    when (kk) {
                        "pdf" -> PdfTranslator.translate(this, input, File(work, "tmp.pdf"), s, false, work)
                        "docx" -> DocTranslator.docx(input, File(work, "tmp.docx"), s)
                        "xlsx" -> DocTranslator.xlsx(input, File(work, "tmp.xlsx"), s)
                        "pptx" -> DocTranslator.pptx(input, File(work, "tmp.pptx"), s)
                        else -> DocTranslator.text(TextFormats.readText(input), s)
                    }
                    File(work, "${f.nameWithoutExtension}$suffix.${if (m == 2) "docx" else "txt"}").also { DocTranslator.textOnly(s.pairs, it, m == 2) }
                }
                kk == "pdf" -> File(work, "${f.nameWithoutExtension}$suffix${if (m == 1) "_bilingual" else ""}.pdf").also {
                    notes += PdfTranslator.translate(this, input, it, s, m == 1, work)
                }
                kk == "docx" -> File(work, "${f.nameWithoutExtension}$suffix.docx").also { DocTranslator.docx(input, it, s) }
                kk == "xlsx" -> File(work, "${f.nameWithoutExtension}$suffix.xlsx").also { DocTranslator.xlsx(input, it, s) }
                kk == "pptx" -> File(work, "${f.nameWithoutExtension}$suffix.pptx").also { DocTranslator.pptx(input, it, s) }
                else -> File(work, "${f.nameWithoutExtension}$suffix.${f.extension.lowercase()}").also { DocTranslator.txt(input, it, s) }
            }
            Triple(out, s, notes)
        }) { (out, s, notes) ->
            val (uri, where) = saveOutput(out)
            val det = s.detection?.overall?.let { "Detected: ${it.label}\n" } ?: ""
            val all = notes + s.report.notes
            results.removeAllViews()
            val actions = mutableListOf<Pair<String, () -> Unit>>()
            if (out.extension == "pdf") actions += "Preview" to { previewPdf(out) }
            actions += "Open" to { Ui.open(this, uri, Files.mime(out.name)) }
            actions += "Share" to { Ui.share(this, out) }
            results.addView(resultCard(out.name,
                "✅ ${Languages.name(s.sourceUsed)} → ${Languages.name(tgt)} · ${s.pairs.size} piece(s) of text · ${Ui.human(out.length())}\n$det" +
                    "Saved: $where\n" + all.joinToString("\n") { "• $it" }, *actions.toTypedArray()))
            setProgress(1.0, "Translated.")
        }
    }
}
