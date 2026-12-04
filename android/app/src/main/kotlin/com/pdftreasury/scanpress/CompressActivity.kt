package com.pdftreasury.scanpress

import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.Spinner
import androidx.activity.result.contract.ActivityResultContracts
import java.io.File

/** Compress PDF: no scan step, pages keep their look; batch = each file separately. */
class CompressActivity : ToolActivity() {
    override val toolTitle = "Compress PDF"
    override val toolSubtitle = "Text and fonts untouched - only images are recompressed"
    override val toolKey = "compress"

    private val files = mutableListOf<File>()
    private lateinit var list: LinearLayout
    private lateinit var results: LinearLayout
    private lateinit var preset: Spinner
    private lateinit var kb: android.widget.EditText
    private lateinit var hint: android.widget.TextView
    private lateinit var go: com.google.android.material.button.MaterialButton

    private val pick = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        files += uris.map { Files.copyToCache(this, it) }; refresh()
    }

    override fun buildBody() {
        body.addView(Ui.text(this, "PDF files (each is compressed separately)", 15f, bold = true))
        list = Ui.column(this); body.addView(list)
        val r = Ui.row(this)
        r.addView(Ui.button(this, "＋ Add PDFs") { pick.launch(arrayOf("application/pdf")) })
        r.addView(Ui.button(this, "Clear") { files.clear(); refresh() })
        body.addView(r)
        val pr = Ui.row(this)
        pr.addView(Ui.text(this, "Preset:  "))
        preset = Spinner(this).apply {
            adapter = ArrayAdapter(this@CompressActivity, android.R.layout.simple_spinner_dropdown_item, PdfKit.Preset.entries.map { it.label })
            onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: android.widget.AdapterView<*>?, v: android.view.View?, pos: Int, id: Long) = presetChanged()
                override fun onNothingSelected(p: android.widget.AdapterView<*>?) = Unit
            }
        }
        pr.addView(preset, Ui.lp(w = 0, weight = 1f))
        kb = Ui.number(this, settings.targetKb, "KB")
        pr.addView(kb); pr.addView(Ui.text(this, " KB"))
        body.addView(pr)
        hint = Ui.text(this, "", 13f, muted = true); body.addView(hint)
        go = Ui.button(this, "Compress", primary = true) { start() }
        body.addView(go, Ui.lp())
        body.addView(Ui.text(this, "Results", 15f, bold = true))
        results = Ui.column(this); body.addView(results)
        intent.getStringArrayListExtra(HomeActivity.EXTRA_FILES)?.let { fs -> files += fs.map(::File).filter { it.extension.lowercase() == "pdf" } }
        refresh()
    }

    private fun presetChanged() {
        val p = PdfKit.Preset.entries[preset.selectedItemPosition]
        kb.visibility = if (p == PdfKit.Preset.CUSTOM) android.view.View.VISIBLE else android.view.View.GONE
        hint.text = when (p) {
            PdfKit.Preset.MAX -> "Highest image quality that fits in 100 KB (never below 150 DPI / JPEG 40)."
            PdfKit.Preset.BALANCED -> "Images at 150 DPI, JPEG quality 65 - good for email and screens."
            PdfKit.Preset.HIGH -> "Images at 220 DPI, JPEG quality 85 - good for printing."
            PdfKit.Preset.CUSTOM -> "Highest image quality that fits in the size you choose."
        }
    }

    private fun refresh() {
        list.removeAllViews()
        if (files.isEmpty()) list.addView(Ui.text(this, "No PDFs yet - tap Add PDFs (or share PDFs to ScanPress).", muted = true))
        files.forEach { f -> list.addView(Ui.text(this, "• ${f.name}  (${Ui.human(f.length())})")) }
        go.isEnabled = files.isNotEmpty() && !running
    }

    override fun onBusy(busy: Boolean) { go.isEnabled = !busy && files.isNotEmpty() }

    private fun start() {
        val p = PdfKit.Preset.entries[preset.selectedItemPosition]
        val target = if (p == PdfKit.Preset.CUSTOM) kb.text.toString().toDoubleOrNull() ?: 100.0 else p.targetKb
        val todo = files.toList()
        run("Compressing…", { progress, cancel ->
            todo.mapIndexed { i, f ->
                val out = Files.work(this, "${f.nameWithoutExtension}_compressed.pdf")
                runCatching {
                    PdfKit.compress(f, out, target, p.dpi, p.quality, settings.minDpi, 40,
                        { x, m -> progress((i + x) / todo.size, "[${i + 1}/${todo.size}] ${f.name}: $m") }, cancel, settings.strictSize)
                }.fold({ f to it }, { e -> if (e is com.pdftreasury.core.CancelledException) throw e; f to e })
            }
        }) { done -> show(done) }
    }

    private fun show(done: List<Pair<File, Any>>) {
        results.removeAllViews()
        var saved = 0
        for ((src, r) in done) {
            if (r is Throwable) { results.addView(resultCard(src.name, "⛔ ${r.message}")); continue }
            val res = r as PdfKit.CompressResult
            if (res.ok) {
                val (uri, where) = saveOutput(res.file); saved++
                val pct = 100 - 100 * res.size / maxOf(1, res.originalSize)
                results.addView(resultCard(src.name,
                    "✅ ${Ui.human(res.originalSize)} → ${Ui.human(res.size)} ($pct% smaller) · ${res.summary()}\nSaved: $where\n" + res.notes.joinToString(" · "),
                    "Preview" to { previewPdf(res.file) }, "Open" to { Ui.open(this, uri, "application/pdf") },
                    "Share" to { Ui.share(this, res.file) }))
            } else {
                results.addView(resultCard(src.name,
                    "⛔ Smallest ${if (settings.strictSize) "possible" else "readable"} size is ${res.size / 1024} KB (target ${res.targetBytes!! / 1024} KB). Nothing was saved yet.\n" + res.notes.joinToString(" · "),
                    "Save at ${res.size / 1024} KB" to { val (u, w) = saveOutput(res.file); Ui.toast(this, "Saved to $w"); Ui.open(this, u, "application/pdf") },
                    "Preview" to { previewPdf(res.file) }))
            }
        }
        setProgress(1.0, "Done: $saved of ${done.size} file(s) saved to Downloads/ScanPress.")
    }
}
