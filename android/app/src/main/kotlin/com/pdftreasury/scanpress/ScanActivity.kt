@file:Suppress("ResourceType")   // RadioButtons get small fixed ids in code

package com.pdftreasury.scanpress

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.RadioButton
import android.widget.RadioGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.pdftreasury.core.CompressResult
import com.pdftreasury.core.ScanMode
import com.pdftreasury.scanpress.databinding.ItemPageBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Collections

/** Scan & Compress in BOOK MODE: keep adding pages, finish into ONE PDF. */
class ScanActivity : ToolActivity() {
    companion object { const val EXTRA_BOOK = "book" }

    override val toolTitle = "Scan & Compress"
    override val toolSubtitle = "Book mode - keep adding pages, then finish into ONE PDF"
    override val toolKey = "scan"
    override val scrollBody = false

    var book: Book? = null
    private val selected = LinkedHashSet<String>()
    private lateinit var title: android.widget.TextView
    private lateinit var grid: RecyclerView
    private lateinit var count: android.widget.TextView
    private lateinit var two: MaterialSwitch
    private lateinit var budget: RadioGroup
    private lateinit var kb: EditText
    private lateinit var modeChips: ChipGroup
    private lateinit var finishBtn: View
    private var finishing = false
    private var cameraFile: File? = null
    private var continuous = false
    // thumbnails for books of any length: a bounded cache (decoded again when scrolled back to)
    private val thumbs = object : android.util.LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private lateinit var autoCrop: MaterialSwitch

    /** Google's document scanner (Play services): live edge detection, auto-capture,
     *  crop and rotate - the same "document mode" as phone cameras. Unlimited pages. */
    private val docScan = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        val res = com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult.fromActivityResultIntent(r.data)
        if (r.resultCode == RESULT_OK && res != null) {
            val uris = res.pages?.map { it.imageUri } ?: emptyList()
            lifecycleScope.launch {
                val files = withContext(Dispatchers.IO) { uris.mapNotNull { runCatching { Files.copyToCache(this@ScanActivity, it, "camera") }.getOrNull() } }
                addFiles(files, cropped = true)
            }
        }
    }

    private val pick = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        uris.forEach { runCatching { contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) } }
        addFiles(uris.map { Files.copyToCache(this, it) })
    }
    private val takePhoto = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val f = cameraFile
        if (ok && f != null && f.length() > 0) {
            addFiles(listOf(f))
            if (continuous) launchCamera()          // continuous capture: straight to the next page
        } else continuous = false
    }
    private val corners = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { book?.let { b -> reload(b.id) }; kick() }

    override fun buildBody() {
        val top = Ui.row(this)
        title = Ui.text(this, "No book open - add pages to start one", 14f, bold = true)
        top.addView(title, Ui.lp(w = 0, weight = 1f))
        top.addView(Ui.button(this, "New") { newBook() })
        top.addView(Ui.button(this, "Open") { openDialog() })
        body.addView(top)
        val inp = Ui.row(this)
        inp.addView(Ui.button(this, "＋ Add pages", primary = true) { pick.launch(arrayOf("image/*", "application/pdf")) })
        inp.addView(Ui.button(this, "📷 Scan with camera") { launchDocumentCamera() })
        body.addView(inp)
        autoCrop = MaterialSwitch(this).apply {
            text = "Auto-crop pages (document mode)"; isChecked = true
            setOnCheckedChangeListener { _, on -> book?.let { if (it.autoCrop != on) { it.changeAutoCrop(on); refresh(); kick() } } }
        }
        body.addView(autoCrop)
        two = MaterialSwitch(this).apply { text = "Two pages per photo (open book)"; setOnCheckedChangeListener { _, on -> book?.let { it.twoPerPhoto = on; it.save() } } }
        body.addView(two)
        grid = RecyclerView(this).apply { layoutManager = GridLayoutManager(this@ScanActivity, maxOf(3, resources.configuration.screenWidthDp / 120)); adapter = Adapter() }
        ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(ItemTouchHelper.UP or ItemTouchHelper.DOWN or ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT, 0) {
            override fun onMove(r: RecyclerView, vh: RecyclerView.ViewHolder, t: RecyclerView.ViewHolder): Boolean {
                val b = book ?: return false
                if (finishing) return false
                synchronized(b) { Collections.swap(b.pages, vh.bindingAdapterPosition, t.bindingAdapterPosition) }
                r.adapter?.notifyItemMoved(vh.bindingAdapterPosition, t.bindingAdapterPosition); return true
            }
            override fun onSwiped(vh: RecyclerView.ViewHolder, d: Int) = Unit
            override fun clearView(r: RecyclerView, vh: RecyclerView.ViewHolder) { super.clearView(r, vh); book?.save(); refresh() }
        }).attachToRecyclerView(grid)
        body.addView(grid, Ui.lp(h = 0, weight = 1f))
        val acts = Ui.row(this)
        acts.addView(Ui.button(this, "⟲") { book?.rotate(selected, -1); refresh() })
        acts.addView(Ui.button(this, "⟳") { book?.rotate(selected, 1); refresh() })
        acts.addView(Ui.button(this, "🗑") { delete() })
        acts.addView(Ui.button(this, "↻") { book?.rescan(selected); refresh(); kick() })
        acts.addView(Ui.button(this, "⌗") { editCorners() })
        acts.addView(Ui.button(this, "👁") { previewSelected() })
        body.addView(android.widget.HorizontalScrollView(this).apply { addView(acts) })
        modeChips = ChipGroup(this).apply { isSingleSelection = true }
        ScanMode.entries.forEach { m -> modeChips.addView(Chip(this).apply { text = m.label; isCheckable = true; setOnClickListener { setMode(m) } }) }
        body.addView(modeChips)
        count = Ui.text(this, "", 13f, muted = true); body.addView(count)
        val fin = Ui.row(this)
        budget = RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL
            addView(RadioButton(context).apply { id = 1; text = "Whole file ≤" }); addView(RadioButton(context).apply { id = 2; text = "Each page ≤" })
            check(if (settings.budgetPerPage) 2 else 1)
        }
        fin.addView(budget); kb = Ui.number(this, settings.targetKb, "KB"); fin.addView(kb); fin.addView(Ui.text(this, " KB"))
        body.addView(fin)
        finishBtn = Ui.button(this, "Finish & Compress", primary = true) { finish(null) }
        body.addView(finishBtn, Ui.lp())

        intent.getStringExtra(EXTRA_BOOK)?.let { reload(it) }
        intent.getStringArrayListExtra(HomeActivity.EXTRA_FILES)?.let { if (it.isNotEmpty()) addFiles(it.map(::File)) }
        refresh()
        kick()
    }

    // ---- books ---------------------------------------------------------------------------
    private fun newBook(): Book = Book.create(this).also { b ->
        b.defaultMode = settings.defaultMode.name; b.twoPerPhoto = two.isChecked; b.save()
        b.autoCrop = autoCrop.isChecked
        book = b; selected.clear(); thumbs.evictAll(); settings.lastBook = b.id; refresh()
    }

    fun reload(id: String) {
        val b = runCatching { Book.open(this, id) }.getOrElse { Ui.error(this, "Could not open the book: ${it.message}"); return }
        book = b; settings.lastBook = id; thumbs.evictAll()
        two.isChecked = b.twoPerPhoto; autoCrop.isChecked = b.autoCrop
        budget.check(if (b.budgetPerPage) 2 else 1); kb.setText(b.targetKb.toInt().toString())
        refresh()
    }

    private fun openDialog() {
        val books = Book.list(this)
        if (books.isEmpty()) { Ui.toast(this, "No books yet"); return }
        MaterialAlertDialogBuilder(this).setTitle("Open book")
            .setItems(books.map { it.second }.toTypedArray()) { _, i -> reload(books[i].first); kick() }.show()
    }

    // ---- adding pages ------------------------------------------------------------------------
    fun addFiles(files: List<File>, cropped: Boolean = false) {
        if (files.isEmpty()) return
        val b = book ?: newBook()
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { runCatching { b.addFiles(this@ScanActivity, files, two.isChecked, settings.defaultMode.name, cropped) }.onFailure { e -> runOnUiThread { Ui.error(this@ScanActivity, e.message ?: "Could not add") } } }
            refresh(); kick()
        }
    }

    private fun launchDocumentCamera() {
        val opts = com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.Builder()
            .setGalleryImportAllowed(true)
            .setResultFormats(com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
            .setScannerMode(com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.SCANNER_MODE_BASE)   // our own clean-up runs after
            .build()
        runCatching {
            com.google.mlkit.vision.documentscanner.GmsDocumentScanning.getClient(opts).getStartScanIntent(this)
                .addOnSuccessListener { docScan.launch(androidx.activity.result.IntentSenderRequest.Builder(it).build()) }
                .addOnFailureListener { cameraFallback() }
        }.onFailure { cameraFallback() }
    }

    /** No Play services document scanner: the phone's camera app, auto-cropped by ScanPress. */
    private fun cameraFallback() {
        Ui.toast(this, "Document camera not available - using the camera app; pages are auto-cropped")
        continuous = true; launchCamera()
    }

    private fun launchCamera() {
        val f = File(File(cacheDir, "camera").apply { mkdirs() }, "page_${System.currentTimeMillis()}.jpg")
        cameraFile = f
        runCatching { takePhoto.launch(FileProvider.getUriForFile(this, "$packageName.files", f)) }
            .onFailure { continuous = false; Ui.toast(this, "No camera app available") }
    }

    // ---- background scanning -------------------------------------------------------------------
    fun kick() {
        val b = book ?: return
        if (running || b.pending().isEmpty()) return
        run("Scanning pages…", { progress, cancel ->
            b.scanPending(this, progress, cancel) { runOnUiThread { refresh() } }
        }) {
            refresh()
            if (b.pending().isNotEmpty() && !finishing) kick()
            else setProgress(1.0, "All ${b.pages.size} page(s) scanned and saved. Add more, or Finish & Compress.")
        }
    }

    // ---- grid ----------------------------------------------------------------------------------------
    fun refresh() {
        val b = book
        title.text = b?.title ?: "No book open - add pages to start one"
        selected.retainAll(b?.pages?.map { it.id }?.toSet() ?: emptySet())
        count.text = b?.let { bk ->
            val cropped = bk.pages.count { p -> !p.stale && (p.crop == "cropped" || p.cropped) }
            "${bk.pages.size} page(s) · ${bk.pages.count { p -> !p.stale }} scanned · $cropped auto-cropped (✂) · saved automatically"
        } ?: ""
        finishBtn.isEnabled = b != null && b.pages.isNotEmpty() && !finishing
        val modes = selected.mapNotNull { id -> b?.pages?.firstOrNull { it.id == id }?.mode }.toSet()
        for (i in 0 until modeChips.childCount) (modeChips.getChildAt(i) as Chip).isChecked = modes.size == 1 && ScanMode.entries[i].name in modes
        grid.adapter?.notifyDataSetChanged()
    }

    private fun thumb(p: BookPage): Bitmap? {
        if (p.thumb.isEmpty() || p.stale) return null
        val f = book!!.abs(p.thumb)
        val key = "${p.id}:${f.lastModified()}"
        thumbs.get(key)?.let { return it }
        return (BitmapFactory.decodeFile(f.absolutePath) ?: return null).also { thumbs.put(key, it) }
    }

    inner class Adapter : RecyclerView.Adapter<Adapter.VH>() {
        inner class VH(val v: ItemPageBinding) : RecyclerView.ViewHolder(v.root)
        override fun onCreateViewHolder(p: ViewGroup, t: Int) = VH(ItemPageBinding.inflate(LayoutInflater.from(p.context), p, false))
        override fun getItemCount() = book?.pages?.size ?: 0
        override fun onBindViewHolder(h: VH, pos: Int) {
            val p = book!!.pages[pos]
            val t = thumb(p)
            h.v.thumb.setImageBitmap(if (t != null && p.rotation != 0) Bitmap.createBitmap(t, 0, 0, t.width, t.height, Matrix().apply { postRotate(90f * p.rotation) }, true) else t)
            val state = when {
                p.status == "error" -> "⚠ error"; p.stale -> "scanning…"
                else -> ScanMode.fromName(p.mode).label + when { p.corners != null -> " · ⌗"; p.crop == "cropped" || p.cropped -> " · ✂"; else -> "" }
            }
            h.v.label.text = "${pos + 1}${when (p.half) { "L" -> " (left)"; "R" -> " (right)"; else -> "" }} · $state"
            val sel = p.id in selected
            h.v.root.strokeWidth = if (sel) Ui.dp(h.v.root.context, 3) else 0
            h.v.root.strokeColor = 0xFF1F6FEB.toInt()
            h.v.root.setOnClickListener { if (!selected.add(p.id)) selected.remove(p.id); refresh() }
        }
    }

    private fun setMode(m: ScanMode) {
        val b = book ?: return
        if (selected.isEmpty()) { Ui.toast(this, "Tap pages to select them first"); return }
        b.setMode(selected, m.name); refresh(); kick()
    }

    private fun delete() {
        val b = book ?: return
        if (selected.isEmpty()) return
        MaterialAlertDialogBuilder(this).setMessage("Delete ${selected.size} page(s)?")
            .setPositiveButton("Delete") { _, _ -> b.delete(selected.toSet()); selected.clear(); refresh() }
            .setNegativeButton("Cancel", null).show()
    }

    private fun editCorners() {
        val b = book ?: return
        val p = selected.singleOrNull()?.let { b.page(it) }
        if (p == null) { Ui.toast(this, "Select one page to adjust its crop corners"); return }
        corners.launch(Intent(this, CornerActivity::class.java).putExtra(CornerActivity.EXTRA_BOOK, b.id).putExtra(CornerActivity.EXTRA_PAGE, p.id))
    }

    private fun previewSelected() {
        val b = book ?: return
        val id = selected.firstOrNull() ?: run { Ui.toast(this, "Select a page first"); return }
        corners.launch(Intent(this, PagePreviewActivity::class.java).putExtra(PagePreviewActivity.EXTRA_BOOK, b.id).putExtra(PagePreviewActivity.EXTRA_PAGE, id))
    }

    // ---- finish -----------------------------------------------------------------------------------------
    override fun onBusy(busy: Boolean) { finishBtn.isEnabled = !busy && book?.pages?.isNotEmpty() == true && !finishing }

    fun finish(forceBudget: Boolean?) {
        val b = book ?: return
        if (running) { cancelJob(); grid.postDelayed({ finish(forceBudget) }, 400); return }
        val perPage = forceBudget ?: (budget.checkedRadioButtonId == 2)
        val target = kb.text.toString().toDoubleOrNull() ?: 100.0
        settings.budgetPerPage = perPage
        finishing = true
        val check = settings.ocrCheck
        run("Building the PDF…", { progress, cancel ->
            val r = b.finish(this, target, perPage, settings.compressSettings(), { f, m -> progress(if (check) f * 0.85 else f, m) }, cancel)
            lastChecks = if (check && r.ok) b.readability(this, r.file!!, { f, m -> progress(0.85 + 0.15 * f, m) }, cancel) else emptyList()
            r
        }) { r ->
            finishing = false; refresh(); finished(r, false)
        }
        if (!running) finishing = false
    }

    @Volatile private var lastChecks: List<Double?> = emptyList()

    private fun readabilityText(): String {
        val weak = lastChecks.withIndex().filter { (_, v) -> v != null && v < com.pdftreasury.core.TextSimilarity.WARN_BELOW }
        if (lastChecks.isEmpty()) return ""
        return if (weak.isEmpty()) "\nReadability check: OK (${lastChecks.count { it != null }} page(s) compared by OCR)"
        else "\n⚠ Text may be hard to read on page(s) ${weak.joinToString { "${it.index + 1} (${(it.value!! * 100).toInt()}%)" }} - try Grayscale or a larger size"
    }

    private fun finished(r: CompressResult, force: Boolean) {
        val b = book ?: return
        if (!r.ok && !force) { tooLarge(r); return }
        val out = r.file!!
        val (uri, where) = saveOutput(out)
        setProgress(1.0, "✅ ${b.pages.size} pages → ${Ui.human(r.size.toLong())} (${r.summary()}). Saved to $where")
        MaterialAlertDialogBuilder(this).setTitle("Your book is ready")
            .setMessage("${b.pages.size} pages, ${Ui.human(r.size.toLong())}\n$where" + readabilityText() +
                (if (r.belowReadable) "\n⚠ Strict size: quality was lowered below the readable level to reach ${r.targetBytes / 1024} KB" +
                    (if (r.perPageBudget) " per page" else "") + ". Turn off \"Strict size\" in Settings to keep text readable instead." else ""))
            .setPositiveButton("Preview") { _, _ -> previewPdf(out) }
            .setNeutralButton("Share") { _, _ -> Ui.share(this, out) }
            .setNegativeButton("Open") { _, _ -> Ui.open(this, uri, "application/pdf") }.show()
    }

    private fun tooLarge(r: CompressResult) {
        val b = book ?: return
        val over = if (r.perPageBudget && r.overBudget.isNotEmpty()) "\nPages over the budget: ${r.overBudget.take(20).joinToString()}" else ""
        val opts = mutableListOf("Save anyway (${r.size / 1024} KB)")
        if (b.pages.any { it.mode != ScanMode.BW.name }) opts += "Switch to B&W"
        if (!r.perPageBudget) opts += "Switch to per-page budget"
        val strict = settings.strictSize
        MaterialAlertDialogBuilder(this).setTitle(if (strict) "Smallest possible size is ${r.size / 1024} KB" else "Smallest readable size is ${r.size / 1024} KB")
            .setMessage("Target ${r.targetBytes / 1024} KB ${if (r.perPageBudget) "per page" else "total"}. " +
                (if (strict) "Even at the lowest quality the pages can't get smaller (too many pages for the total)." else "Going smaller would make the text hard to read. Turn on \"Strict size\" in Settings to always reach the target.") + over)
            .setItems(opts.toTypedArray()) { _, i ->
                when (opts[i].substringBefore(" (")) {
                    "Save anyway" -> finished(r, true)
                    "Switch to B&W" -> { b.setMode(b.pages.map { it.id }.toSet(), ScanMode.BW.name); refresh(); finish(null) }
                    "Switch to per-page budget" -> { budget.check(2); finish(true) }
                }
            }.setNegativeButton("Cancel", null).show()
    }

}
