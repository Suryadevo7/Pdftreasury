package com.pdftreasury.scanpress

import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.Spinner
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.pdftreasury.core.CancelledException
import com.pdftreasury.core.convert.ConvertOptions
import com.pdftreasury.core.convert.ConvertRegistry
import com.pdftreasury.core.convert.ConvertResult
import com.pdftreasury.core.convert.Fmt
import com.pdftreasury.core.convert.Route
import java.io.File

/** Convert: pick files, see only the targets that make sense, with honest quality labels. */
class ConvertActivity : ToolActivity() {
    override val toolTitle = "Convert"
    override val toolSubtitle = "PDF ⇄ Word, Excel, PowerPoint, images, text"
    override val toolKey = "convert"

    private val files = mutableListOf<File>()
    private var routes: List<Route> = emptyList()
    private lateinit var list: LinearLayout
    private lateinit var target: Spinner
    private lateinit var dpi: Spinner
    private lateinit var compress: MaterialSwitch
    private lateinit var results: LinearLayout
    private lateinit var go: MaterialButton
    private val dpis = listOf(96, 150, 200, 300)

    private val pick = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        files += uris.map { Files.copyToCache(this, it) }; refresh()
    }

    override fun buildBody() {
        body.addView(Ui.text(this, "Files", 15f, bold = true))
        list = Ui.column(this); body.addView(list)
        val r = Ui.row(this)
        r.addView(Ui.button(this, "＋ Add files") { pick.launch(arrayOf("*/*")) })
        r.addView(Ui.button(this, "Clear") { files.clear(); refresh() })
        body.addView(r)
        body.addView(Ui.text(this, "Convert to", 15f, bold = true))
        target = Spinner(this); body.addView(target, Ui.lp())
        val dr = Ui.row(this)
        dr.addView(Ui.text(this, "Image resolution:  "))
        dpi = Spinner(this).apply {
            adapter = ArrayAdapter(this@ConvertActivity, android.R.layout.simple_spinner_dropdown_item, dpis.map { "$it DPI" })
            setSelection(1)
        }
        dr.addView(dpi); body.addView(dr)
        compress = MaterialSwitch(this).apply { text = "Compress PDF results to the default size (${settings.targetKb} KB)" }
        body.addView(compress)
        body.addView(Ui.text(this, "Exact = nothing lost · Good = small differences · Approximate = content kept, layout changes. " +
            "Old DOC/XLS/PPT, OpenDocument and RTF files need ScanPress for Windows.", 12f, muted = true))
        go = Ui.button(this, "Convert", primary = true) { start() }
        body.addView(go, Ui.lp())
        body.addView(Ui.text(this, "Results", 15f, bold = true))
        results = Ui.column(this); body.addView(results)
        intent.getStringArrayListExtra(HomeActivity.EXTRA_FILES)?.let { fs -> files += fs.map(::File) }
        refresh()
    }

    private fun refresh() {
        list.removeAllViews()
        if (files.isEmpty()) list.addView(Ui.text(this, "No files yet - tap Add files.", muted = true))
        val formats = mutableSetOf<Fmt>()
        val problems = mutableListOf<String>()
        for (f in files) {
            val ext = f.extension.lowercase()
            val fmt = Fmt.detect(f.name)
            val label = when {
                Fmt.UNSUPPORTED.containsKey(ext) -> "⛔ ${Fmt.UNSUPPORTED[ext]} - needs LibreOffice (use ScanPress for Windows)".also { problems += f.name }
                fmt == null -> "⛔ unsupported file type".also { problems += f.name }
                else -> fmt.label.also { formats += fmt }
            }
            list.addView(Ui.text(this, "• ${f.name}  (${Ui.human(f.length())}) - $label"))
        }
        // targets every chosen file can reach, keeping the weakest quality for the label
        routes = if (formats.isEmpty()) emptyList() else {
            val per = formats.map { ConvertRegistry.routes(it) }
            val common = per.map { it.keys }.reduce { a, b -> a intersect b }
            common.sortedBy { it.ordinal }.map { dst -> per.map { it.getValue(dst) }.maxBy { it.quality.rank } }
        }
        target.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
            routes.map { it.label }.ifEmpty { listOf(if (formats.size > 1) "These files have no common target - convert them separately" else "Add a file first") })
        go.isEnabled = routes.isNotEmpty() && !running && problems.size < files.size
    }

    override fun onBusy(busy: Boolean) { go.isEnabled = !busy && routes.isNotEmpty() }

    private fun start() {
        val route = routes.getOrNull(target.selectedItemPosition) ?: return
        val todo = files.filter { Fmt.detect(it.name) != null && !Fmt.UNSUPPORTED.containsKey(it.extension.lowercase()) }
        val options = ConvertOptions(imageDpi = dpis[dpi.selectedItemPosition], compressPdf = compress.isChecked)
        val outDir = File(cacheDir, "converted/${System.nanoTime()}").apply { mkdirs() }
        val targetKb = settings.targetKb.toDouble()
        val minDpi = settings.minDpi
        val strict = settings.strictSize
        run("Converting…", { progress, cancel ->
            todo.mapIndexed { i, f ->
                runCatching {
                    ConvertRegistry.convert(f, route.dst, outDir, options,
                        { x, m -> progress((i + x) / todo.size, "[${i + 1}/${todo.size}] ${f.name}: $m") }, cancel,
                        postPdf = { pdf, c ->
                            val tmp = File(pdf.parentFile, "small.pdf")
                            val res = PdfKit.compress(pdf, tmp, targetKb, null, null, minDpi, 40, null, cancel, strict)
                            if (tmp.exists() && tmp.length() < pdf.length()) { tmp.copyTo(pdf, overwrite = true); c.note("compressed to ${Ui.human(pdf.length())}" + if (!res.ok) " (over the target)" else "") }
                            tmp.delete()
                        })
                }.fold({ f to it as Any }, { e -> if (e is CancelledException) throw e; f to e })
            }
        }) { show(it) }
    }

    private fun show(done: List<Pair<File, Any>>) {
        results.removeAllViews()
        var ok = 0
        for ((src, r) in done) {
            if (r is Throwable) { results.addView(resultCard(src.name, "⛔ ${r.message ?: r.javaClass.simpleName}")); continue }
            val res = r as ConvertResult
            val (uri, where) = saveOutput(res.output); ok++
            val mime = Files.mime(res.output.name)
            val actions = mutableListOf<Pair<String, () -> Unit>>()
            if (res.output.extension == "pdf") actions += "Preview" to { previewPdf(res.output) }
            actions += "Open" to { Ui.open(this, uri, mime) }
            actions += "Share" to { Ui.share(this, res.output) }
            results.addView(resultCard("${src.name} → ${res.output.name}",
                "✅ ${res.route.quality.name} · ${Ui.human(res.output.length())}\nSaved: $where\n" + res.notes.joinToString("\n") { "• $it" },
                *actions.toTypedArray()))
        }
        setProgress(1.0, "Done: $ok of ${done.size} file(s) converted.")
    }
}
