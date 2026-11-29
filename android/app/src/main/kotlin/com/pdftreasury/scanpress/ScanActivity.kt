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
    private val thumbs = HashMap<String, Bitmap>()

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
        inp.addView(Ui.button(this, "📷 Camera") { continuous = true; launchCamera() })
        body.addView(inp)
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
        book = b; selected.clear(); thumbs.clear(); settings.lastBook = b.id; refresh()
    }

    fun reload(id: String) {
        val b = runCatching { Book.open(this, id) }.getOrElse { Ui.error(this, "Could not open the book: ${it.message}"); return }
        book = b; settings.lastBook = id; thumbs.clear()
        two.isChecked = b.twoPerPhoto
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
    fun addFiles(files: List<File>) {
        if (files.isEmpty()) return
        val b = book ?: newBook()
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { runCatching { b.addFiles(this@ScanActivity, files, two.isChecked, settings.defaultMode.name) }.onFailure { e -> runOnUiThread { Ui.error(this@ScanActivity, e.message ?: "Could not add") } } }
            refresh(); kick()
        }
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
        count.text = b?.let { "${it.pages.size} page(s) · ${it.pages.count { p -> !p.stale }} scanned · saved automatically" } ?: ""
        finishBtn.isEnabled = b != null && b.pages.isNotEmpty() && !finishing
        val modes = selected.mapNotNull { id -> b?.pages?.firstOrNull { it.id == id }?.mode }.toSet()
        for (i in 0 until modeChips.childCount) (modeChips.getChildAt(i) as Chip).isChecked = modes.size == 1 && ScanMode.entries[i].name in modes
        grid.adapter?.notifyDataSetChanged()
    }

    private fun thumb(p: BookPage): Bitmap? {
        if (p.thumb.isEmpty() || p.stale) return null
        val f = book!!.abs(p.thumb)
        val key = "${p.id}:${f.lastModified()}"
        return thumbs.getOrPut(key) { BitmapFactory.decodeFile(f.absolutePath) ?: return null }
    }

    inner class Adapter : RecyclerView.Adapter<Adapter.VH>() {
        inner class VH(val v: ItemPageBinding) : RecyclerView.ViewHolder(v.root)
        override fun onCreateViewHolder(p: ViewGroup, t: Int) = VH(ItemPageBinding.inflate(LayoutInflater.from(p.context), p, false))
        override fun getItemCount() = book?.pages?.size ?: 0
        override fun onBindViewHolder(h: VH, pos: Int) {
            val p = book!!.pages[pos]
            val t = thumb(p)
            h.v.thumb.setImageBitmap(if (t != null && p.rotation != 0) Bitmap.createBitmap(t, 0, 0, t.width, t.height, Matrix().apply { postRotate(90f * p.rotation) }, true) else t)
            val state = when { p.status == "error" -> "⚠ error"; p.stale -> "scanning…"; else -> ScanMode.fromName(p.mode).label }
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
        if (p == null || p.kind != "image") { Ui.toast(this, "Select one photo page to adjust its corners"); return }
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
            lastChecks = if (check && r.ok) b.readability(this, r.data, { f, m -> progress(0.85 + 0.15 * f, m) }, cancel) else emptyList()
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
        val out = Files.work(this, "${b.title}.pdf").apply { writeBytes(r.data) }
        val (uri, where) = saveOutput(out)
        setProgress(1.0, "✅ ${b.pages.size} pages → ${Ui.human(r.size.toLong())} (${r.summary()}). Saved to $where")
        MaterialAlertDialogBuilder(this).setTitle("Your book is ready")
            .setMessage("${b.pages.size} pages, ${Ui.human(r.size.toLong())}\n$where" + readabilityText())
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
        MaterialAlertDialogBuilder(this).setTitle("Smallest readable size is ${r.size / 1024} KB")
            .setMessage("Target ${r.targetBytes / 1024} KB ${if (r.perPageBudget) "per page" else "total"}. Going smaller would make the text hard to read.$over")
            .setItems(opts.toTypedArray()) { _, i ->
                when (opts[i].substringBefore(" (")) {
                    "Save anyway" -> finished(r, true)
                    "Switch to B&W" -> { b.setMode(b.pages.map { it.id }.toSet(), ScanMode.BW.name); refresh(); finish(null) }
                    "Switch to per-page budget" -> { budget.check(2); finish(true) }
                }
            }.setNegativeButton("Cancel", null).show()
    }

}
