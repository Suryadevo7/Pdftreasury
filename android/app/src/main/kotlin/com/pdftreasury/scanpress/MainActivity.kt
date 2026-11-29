package com.pdftreasury.scanpress

import android.content.Intent
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.tabs.TabLayout
import com.pdftreasury.core.ScanMode
import com.pdftreasury.scanpress.databinding.ActivityMainBinding
import com.pdftreasury.scanpress.databinding.ItemPageBinding
import com.pdftreasury.scanpress.databinding.ItemResultBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Collections
import kotlin.math.max

fun humanSize(n: Long): String = when {
    n < 1024 -> "$n B"
    n < 1024 * 1024 -> "%.1f KB".format(n / 1024.0)
    else -> "%.2f MB".format(n / 1024.0 / 1024.0)
}

class MainActivity : AppCompatActivity() {
    private lateinit var b: ActivityMainBinding
    private var currentDocId: Int? = null
    private val pagesAdapter = PagesAdapter()
    private val resultsAdapter = ResultsAdapter()
    private var cameraFile: File? = null
    private var showResults = false

    private val pickFiles = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        uris.forEach { runCatching { contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) } }
        addFiles(uris)
    }
    private val takePhoto = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val f = cameraFile
        if (ok && f != null && f.length() > 0) addFiles(listOf(Uri.fromFile(f)))
    }
    private val cornerEditor = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == CornerActivity.RESULT_SKIP_REST) Session.cornerQueue.clear()
        nextCorner()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.toolbar.inflateMenu(R.menu.main)
        b.toolbar.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_add -> pickFiles.launch(arrayOf("application/pdf", "image/*"))
                R.id.action_camera -> launchCamera()
                R.id.action_settings -> startActivity(Intent(this, SettingsActivity::class.java))
                R.id.action_clear -> Session.clear()
                R.id.action_about -> about()
            }
            true
        }
        b.emptyCard.setOnClickListener { pickFiles.launch(arrayOf("application/pdf", "image/*")) }

        b.pagesList.layoutManager = GridLayoutManager(this, max(2, resources.configuration.screenWidthDp / 130))
        b.pagesList.adapter = pagesAdapter
        ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN or ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT, 0) {
            override fun onMove(rv: RecyclerView, vh: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder): Boolean {
                val doc = currentDoc() ?: return false
                if (Session.run.value.running) return false
                val from = vh.bindingAdapterPosition; val to = target.bindingAdapterPosition
                Collections.swap(doc.pages, from, to)
                pagesAdapter.notifyItemMoved(from, to)
                return true
            }
            override fun onSwiped(vh: RecyclerView.ViewHolder, direction: Int) = Unit
            override fun clearView(rv: RecyclerView, vh: RecyclerView.ViewHolder) {
                super.clearView(rv, vh)
                pagesAdapter.notifyItemRangeChanged(0, pagesAdapter.itemCount)   // renumber
            }
        }).attachToRecyclerView(b.pagesList)

        b.resultsList.layoutManager = LinearLayoutManager(this)
        b.resultsList.adapter = resultsAdapter

        b.tabs.addTab(b.tabs.newTab().setText("Pages"))
        b.tabs.addTab(b.tabs.newTab().setText("Results"))
        b.tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) { showResults = tab.position == 1; refresh() }
            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) = Unit
        })

        b.runBtn.setOnClickListener {
            Session.runAll()
            showResultsTab()
        }
        b.cancelBtn.setOnClickListener { Session.cancel() }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { Session.version.collect { refresh() } }
                launch {
                    Session.run.collect { s ->
                        b.progress.setProgressCompat((s.progress * 1000).toInt(), true)
                        b.status.text = s.message
                        b.runBtn.isEnabled = !s.running && Session.docs.isNotEmpty()
                        b.cancelBtn.isEnabled = s.running
                    }
                }
                launch {
                    Session.errors.collect { msg ->
                        if (msg != null) {
                            MaterialAlertDialogBuilder(this@MainActivity).setTitle("ScanPress").setMessage(msg)
                                .setPositiveButton("OK", null).show()
                            Session.errors.value = null
                        }
                    }
                }
            }
        }
        if (savedInstanceState == null) handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    /** Files shared from other apps: copy them first, the grant can expire. */
    private fun handleIntent(intent: Intent?) {
        intent ?: return
        val uris: List<Uri> = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(
                if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM))
            Intent.ACTION_SEND_MULTIPLE ->
                (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)) ?: emptyList()
            Intent.ACTION_VIEW -> listOfNotNull(intent.data)
            else -> emptyList()
        }
        if (uris.isEmpty()) return
        lifecycleScope.launch {
            val copies = withContext(Dispatchers.IO) {
                uris.mapNotNull { uri ->
                    runCatching {
                        val name = Inputs.displayName(this@MainActivity, uri).replace('/', '_')
                        val dir = File(cacheDir, "inbox/${System.nanoTime()}").apply { mkdirs() }
                        val f = File(dir, name)
                        contentResolver.openInputStream(uri)!!.use { inp -> f.outputStream().use { inp.copyTo(it) } }
                        Uri.fromFile(f)
                    }.getOrNull()
                }
            }
            addFiles(copies)
        }
    }

    private fun addFiles(uris: List<Uri>) {
        if (uris.isEmpty()) return
        Session.addFiles(uris) { photos ->
            if (Session.settings.confirmCorners) {
                Session.cornerQueue.addAll(photos)
                nextCorner()
            }
        }
    }

    private fun nextCorner() {
        val p = Session.cornerQueue.removeFirstOrNull() ?: return
        cornerEditor.launch(Intent(this, CornerActivity::class.java)
            .putExtra(CornerActivity.EXTRA_PAGE, p.id)
            .putExtra(CornerActivity.EXTRA_MORE, Session.cornerQueue.isNotEmpty()))
    }

    private fun launchCamera() {
        val dir = File(cacheDir, "camera").apply { mkdirs() }
        val f = File(dir, "photo_${System.currentTimeMillis()}.jpg")
        cameraFile = f
        val uri = FileProvider.getUriForFile(this, "$packageName.files", f)
        runCatching { takePhoto.launch(uri) }.onFailure {
            Toast.makeText(this, "No camera app available", Toast.LENGTH_LONG).show()
        }
    }

    private fun about() {
        MaterialAlertDialogBuilder(this).setTitle("ScanPress ${BuildConfigCompat.versionName(this)}")
            .setMessage("Scan PDFs and photos into clean, tiny PDFs.\n\n" +
                "B&W pages: lossless JBIG2\nGray/colour pages: JPEG\n" +
                "Readability check: on-device OCR (ML Kit)\n\nPart of github.com/Suryadevo7/Pdftreasury")
            .setPositiveButton("OK", null).show()
    }

    private fun showResultsTab() { b.tabs.getTabAt(1)?.select() }

    private fun currentDoc(): Document? =
        Session.docs.firstOrNull { it.id == currentDocId } ?: Session.docs.lastOrNull()?.also { currentDocId = it.id }

    private fun refresh() {
        val docs = Session.docs
        val s = Session.settings
        b.toolbar.subtitle = "Target ≤ ${s.targetKb} KB per file · ${s.defaultMode.label}"
        // document chips
        b.docChips.removeAllViews()
        val cur = currentDoc()
        docs.forEach { d ->
            val chip = Chip(this).apply {
                text = "${d.name} (${d.pages.size})"
                isCheckable = true
                isChecked = d.id == cur?.id
                isCloseIconVisible = true
                setOnClickListener { currentDocId = d.id; refresh() }
                setOnCloseIconClickListener {
                    if (!Session.run.value.running) {
                        d.pages.forEach { it.releaseScan() }
                        Session.docs.remove(d); Session.jobs.remove(d.id); Session.changed()
                    }
                }
            }
            b.docChips.addView(chip)
        }
        b.docScroll.visibility = if (docs.isEmpty()) View.GONE else View.VISIBLE
        val empty = docs.isEmpty() && Session.jobs.isEmpty()
        b.emptyCard.visibility = if (empty) View.VISIBLE else View.GONE
        b.pagesList.visibility = if (!empty && !showResults) View.VISIBLE else View.GONE
        b.resultsList.visibility = if (!empty && showResults) View.VISIBLE else View.GONE
        b.hint.visibility = if (!showResults && docs.isNotEmpty()) View.VISIBLE else View.GONE
        b.tabs.getTabAt(1)?.text = if (Session.jobs.isEmpty()) "Results" else "Results (${Session.jobs.size})"
        b.runBtn.isEnabled = !Session.run.value.running && docs.isNotEmpty()
        pagesAdapter.submit(cur?.pages ?: emptyList())
        resultsAdapter.submit(Session.jobs.values.reversed())
    }

    // ---- page grid ------------------------------------------------------------
    inner class PagesAdapter : RecyclerView.Adapter<PagesAdapter.VH>() {
        private var items: List<PageItem> = emptyList()

        fun submit(list: List<PageItem>) { items = list; notifyDataSetChanged() }

        inner class VH(val v: ItemPageBinding) : RecyclerView.ViewHolder(v.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(ItemPageBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun getItemCount() = items.size

        override fun onBindViewHolder(h: VH, position: Int) {
            val p = items[position]
            val t = p.thumb
            if (t != null && p.rotation % 4 != 0) {
                val m = Matrix().apply { postRotate(90f * (p.rotation % 4)) }
                h.v.thumb.setImageBitmap(android.graphics.Bitmap.createBitmap(t, 0, 0, t.width, t.height, m, true))
            } else h.v.thumb.setImageBitmap(t)
            h.v.label.text = "${position + 1} · ${p.mode.label}"
            h.v.root.setOnClickListener { pageSheet(p) }
        }
    }

    private fun pageSheet(p: PageItem) {
        if (Session.run.value.running) return
        val sheet = BottomSheetDialog(this)
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(32, 24, 32, 32)
        }
        fun button(text: String, action: () -> Unit) = MaterialButton(this, null,
            com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            this.text = text
            setOnClickListener { action(); sheet.dismiss() }
            box.addView(this)
        }
        box.addView(android.widget.TextView(this).apply {
            text = "Scan mode for this page"; setPadding(0, 0, 0, 8)
        })
        val modes = com.google.android.material.chip.ChipGroup(this).apply { isSingleSelection = true }
        ScanMode.entries.forEach { m ->
            modes.addView(Chip(this).apply {
                text = m.label; isCheckable = true; isChecked = p.mode == m
                setOnClickListener { p.mode = m; Session.changed(); sheet.dismiss() }
            })
        }
        box.addView(modes)
        button("Before / after preview") {
            startActivity(Intent(this, PagePreviewActivity::class.java).putExtra(PagePreviewActivity.EXTRA_PAGE, p.id))
        }
        button("⟲ Rotate left") { p.rotation = (p.rotation + 3) % 4; Session.changed() }
        button("⟳ Rotate right") { p.rotation = (p.rotation + 1) % 4; Session.changed() }
        if (!p.isPdf) button("Adjust corners") {
            cornerEditor.launch(Intent(this, CornerActivity::class.java).putExtra(CornerActivity.EXTRA_PAGE, p.id))
        }
        button("🗑 Delete page") {
            val d = Session.docOf(p) ?: return@button
            d.pages.remove(p); p.releaseScan()
            if (d.pages.isEmpty()) Session.docs.remove(d)
            Session.changed()
        }
        sheet.setContentView(box)
        sheet.show()
    }

    // ---- results ---------------------------------------------------------------
    inner class ResultsAdapter : RecyclerView.Adapter<ResultsAdapter.VH>() {
        private var items: List<DocJob> = emptyList()

        fun submit(list: List<DocJob>) { items = list; notifyDataSetChanged() }

        inner class VH(val v: ItemResultBinding) : RecyclerView.ViewHolder(v.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(ItemResultBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun getItemCount() = items.size

        override fun onBindViewHolder(h: VH, position: Int) {
            val job = items[position]
            val r = job.result
            h.v.title.text = "${job.doc.name} · ${job.pages.size} page(s)"
            h.v.actions.removeAllViews()
            fun action(text: String, enabled: Boolean = true, f: () -> Unit) {
                h.v.actions.addView(Chip(this@MainActivity).apply {
                    this.text = text; isEnabled = enabled; setOnClickListener { f() }
                })
            }
            if (job.saved) {
                val sb = StringBuilder()
                sb.append(if (r.ok) "✅ " else "⚠️ ")
                sb.append("${humanSize(job.doc.originalSize)} → ${humanSize(r.size.toLong())}  (${r.summary()})\n")
                sb.append("Saved: ${job.savedLocation}")
                if (!r.ok) sb.append("\nAbove the ${r.targetBytes / 1024} KB target (saved at the smallest readable size).")
                if (job.doc.originalSize in 1 until r.size)
                    sb.append("\nNote: bigger than the original - it was a digital (text) PDF, and a scanned copy stores every page as an image.")
                h.v.body.text = sb
                val w = job.warnings
                h.v.checks.text = when {
                    w.isNotEmpty() -> "⚠️ " + w.joinToString("\n⚠️ ")
                    job.ocrRan -> "OCR check: text is readable on every page."
                    else -> "OCR check is off (Settings)."
                }
                h.v.checks.setTextColor(ContextCompat.getColor(this@MainActivity, if (w.isNotEmpty()) R.color.bad else R.color.ok))
                action("Open") { open(job) }
                action("Share") { share(job) }
                action("Preview final file") { preview(job) }
            } else {
                h.v.body.text = "⛔ Smallest readable size is ${r.sizeKb.toInt()} KB (target ${r.targetBytes / 1024} KB). Nothing was saved yet."
                h.v.checks.text = ""
                action("Save at ${r.sizeKb.toInt()} KB") { Session.saveSmallest(job) }
                action("Switch pages to B&W", job.pages.any { it.mode != ScanMode.BW }) { Session.switchToBw(job) }
                action("Let me pick pages to drop", job.pages.size > 1) { pickDrop(job) }
                action("Preview smallest") { preview(job) }
            }
        }
    }

    private fun open(job: DocJob) {
        val uri = job.savedUri ?: return
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/pdf")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { startActivity(i) }.onFailure {
            Toast.makeText(this, "No PDF viewer installed - use Preview or Share", Toast.LENGTH_LONG).show()
        }
    }

    private fun share(job: DocJob) {
        val uri = Output.shareUri(this, job.outputName, job.result.data)
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("application/pdf")
            .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Share PDF"))
    }

    private fun preview(job: DocJob) {
        startActivity(Intent(this, FinalPreviewActivity::class.java).putExtra(FinalPreviewActivity.EXTRA_DOC, job.doc.id))
    }

    private fun pickDrop(job: DocJob) {
        val labels = job.pages.mapIndexed { i, p ->
            "Page ${i + 1} · ${p.mode.label} · ~${humanSize(job.result.pages[i].nbytes.toLong())}"
        }.toTypedArray()
        val checked = BooleanArray(labels.size)
        MaterialAlertDialogBuilder(this).setTitle("Pages to drop")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked -> checked[which] = isChecked }
            .setPositiveButton("Drop & retry") { _, _ ->
                val drop = job.pages.filterIndexed { i, _ -> checked[i] }.map { it.id }.toSet()
                when {
                    drop.isEmpty() -> Unit
                    drop.size >= job.pages.size -> Toast.makeText(this, "At least one page must remain", Toast.LENGTH_LONG).show()
                    else -> Session.dropPagesAndRetry(job, drop)
                }
            }
            .setNegativeButton("Cancel", null).show()
    }
}

object BuildConfigCompat {
    fun versionName(ctx: android.content.Context): String =
        runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: ""
}
