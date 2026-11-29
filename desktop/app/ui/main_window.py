"""ScanPress main window."""
from __future__ import annotations

import os
import sys

from PySide6.QtCore import QSize, Qt, QUrl, Signal
from PySide6.QtGui import QAction, QDesktopServices, QIcon, QKeySequence, QPixmap, QTransform
from PySide6.QtWidgets import (QAbstractItemView, QApplication, QComboBox, QFileDialog, QFrame,
                               QHBoxLayout, QLabel, QListView, QListWidget, QListWidgetItem,
                               QMainWindow, QMessageBox, QProgressBar, QPushButton, QSizePolicy, QSplitter,
                               QStackedWidget, QStyle, QToolBar, QVBoxLayout, QWidget)

from .. import pdf_io, pipeline
from ..config import APP_NAME, APP_VERSION, Settings
from ..models import Document, PageItem, open_document
from ..scanner import ScanMode
from .dialogs import (CornerEditorDialog, DropPagesDialog, FinalPreviewDialog, PagePreviewDialog,
                      SettingsDialog)
from .qt_utils import TaskManager, human_size, np_to_pixmap

ROLE_ID = Qt.ItemDataRole.UserRole


def resource_path(rel: str) -> str:
    base = getattr(sys, "_MEIPASS", os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..")))
    return os.path.join(base, rel)


def _file_filter() -> str:
    exts = " ".join(f"*{e}" for e in sorted(pdf_io.SUPPORTED_EXTS))
    return f"PDFs and images ({exts});;All files (*)"


def _urls_to_files(mime) -> list[str]:
    out = []
    for u in mime.urls():
        p = u.toLocalFile()
        if os.path.isdir(p):
            for name in sorted(os.listdir(p)):
                fp = os.path.join(p, name)
                if pdf_io.is_supported(fp):
                    out.append(fp)
        elif p and pdf_io.is_supported(p):
            out.append(p)
    return out


# --------------------------------------------------------------------------
class DropZone(QLabel):
    clicked = Signal()

    def __init__(self):
        super().__init__()
        self.setAlignment(Qt.AlignmentFlag.AlignCenter)
        self.setWordWrap(True)
        self.setText("<div style='font-size:20px'><b>Drop PDFs or photos here</b></div>"
                     "<div style='font-size:13px; color:#666'>JPG · PNG · HEIC · PDF — "
                     "or click to choose files</div>")
        self.setStyleSheet("QLabel { border: 3px dashed #9aa7b8; border-radius: 16px;"
                           " background: palette(base); padding: 40px; }")
        self.setCursor(Qt.CursorShape.PointingHandCursor)
        self.setMinimumHeight(220)

    def mousePressEvent(self, e):
        self.clicked.emit()


class PageGrid(QListWidget):
    """Thumbnail grid with drag-to-reorder and external file drops."""
    filesDropped = Signal(list)
    orderChanged = Signal()

    def __init__(self):
        super().__init__()
        self.setViewMode(QListView.ViewMode.IconMode)
        self.setIconSize(QSize(150, 195))
        self.setGridSize(QSize(176, 236))
        self.setResizeMode(QListView.ResizeMode.Adjust)
        self.setMovement(QListView.Movement.Snap)
        self.setSelectionMode(QAbstractItemView.SelectionMode.ExtendedSelection)
        self.setDragDropMode(QAbstractItemView.DragDropMode.DragDrop)
        self.setDefaultDropAction(Qt.DropAction.MoveAction)
        self.setAcceptDrops(True)
        self.setWordWrap(True)
        self.setSpacing(6)
        self.setUniformItemSizes(True)

    def dragEnterEvent(self, e):
        if e.mimeData().hasUrls() or e.source() is self:
            e.acceptProposedAction()
        else:
            e.ignore()

    def dragMoveEvent(self, e):
        if e.mimeData().hasUrls() or e.source() is self:
            e.acceptProposedAction()
        else:
            e.ignore()

    def dropEvent(self, e):
        if e.mimeData().hasUrls() and e.source() is not self:
            files = _urls_to_files(e.mimeData())
            if files:
                self.filesDropped.emit(files)
            e.acceptProposedAction()
            return
        if e.source() is not self:
            e.ignore()
            return
        pos = e.position().toPoint()
        idx = self.indexAt(pos)
        target = self.count() if not idx.isValid() else idx.row()
        if idx.isValid():  # drop on the right half of an item = after it
            rect = self.visualRect(idx)
            if pos.x() > rect.center().x():
                target += 1
        rows = sorted({i.row() for i in self.selectedIndexes()})
        if not rows:
            return
        items = [self.takeItem(r) for r in reversed(rows)][::-1]
        target -= sum(1 for r in rows if r < target)
        for k, it in enumerate(items):
            self.insertItem(target + k, it)
            it.setSelected(True)
        # CopyAction stops Qt from deleting the "moved" source rows itself
        e.setDropAction(Qt.DropAction.CopyAction)
        e.accept()
        self.orderChanged.emit()


class ResultCard(QFrame):
    """One document's outcome in the result panel."""

    def __init__(self, win: "MainWindow", job: pipeline.DocJob):
        super().__init__()
        self.win, self.job = win, job
        self.setFrameShape(QFrame.Shape.StyledPanel)
        lay = QVBoxLayout(self)
        lay.setContentsMargins(10, 8, 10, 8)
        r = job.result
        title = QLabel(f"<b>{job.doc.name}</b> &nbsp; <span style='color:#666'>{len(job.pages)} page(s)</span>")
        lay.addWidget(title)
        btns = QHBoxLayout()
        if job.saved:
            ok_icon = "✅" if r.ok else "⚠️"
            txt = (f"{ok_icon} {human_size(job.original_size)} → <b>{human_size(r.size)}</b>"
                   f" &nbsp;({r.summary()})<br><span style='color:#666'>Saved: {job.output_path}</span>")
            if not r.ok:
                txt += f"<br><span style='color:#a60'>Above the {r.target_bytes / 1024:.0f} KB target (saved at the smallest readable size).</span>"
            if job.original_size and r.size > job.original_size:
                txt += ("<br><span style='color:#666'>Note: bigger than the original - it was a digital "
                        "(text) PDF, and a scanned copy stores every page as an image.</span>")
            lbl = QLabel(txt)
            lbl.setTextInteractionFlags(Qt.TextInteractionFlag.TextSelectableByMouse)
            lbl.setWordWrap(True)
            lay.addWidget(lbl)
            for w in job.warnings:
                wl = QLabel(f"⚠️ {w}")
                wl.setStyleSheet("color:#b00")
                wl.setWordWrap(True)
                lay.addWidget(wl)
            if job.ocr_ran and not job.warnings:
                lay.addWidget(QLabel("<span style='color:#060'>OCR check: text is readable on every page.</span>"))
            elif not job.ocr_ran and win.settings.ocr_check:
                lay.addWidget(QLabel("<span style='color:#666'>OCR check skipped (Tesseract not installed).</span>"))
            b1 = QPushButton("Preview final file")
            b1.clicked.connect(self._preview)
            b2 = QPushButton("Open folder")
            b2.clicked.connect(self._open_folder)
            btns.addWidget(b1)
            btns.addWidget(b2)
        else:
            lbl = QLabel(f"⛔ <b>Smallest readable size is {r.min_size_kb:.0f} KB</b> "
                         f"(target {r.target_bytes / 1024:.0f} KB). Nothing was saved yet.")
            lbl.setWordWrap(True)
            lay.addWidget(lbl)
            b1 = QPushButton(f"Save at {r.min_size_kb:.0f} KB")
            b1.clicked.connect(lambda: win.save_smallest(job))
            b2 = QPushButton("Switch pages to B&&W")
            b2.clicked.connect(lambda: win.switch_to_bw(job))
            b2.setEnabled(any(p.mode != ScanMode.BW for p in job.pages))
            b3 = QPushButton("Let me pick pages to drop")
            b3.clicked.connect(lambda: win.pick_pages_to_drop(job))
            b3.setEnabled(len(job.pages) > 1)
            b4 = QPushButton("Preview smallest")
            b4.clicked.connect(self._preview)
            for b in (b1, b2, b3, b4):
                btns.addWidget(b)
        btns.addStretch(1)
        lay.addLayout(btns)

    def _preview(self):
        FinalPreviewDialog(self.job.doc.name, self.job.result.data, self.win.tasks, self.win).exec()

    def _open_folder(self):
        QDesktopServices.openUrl(QUrl.fromLocalFile(os.path.dirname(self.job.output_path)))


# --------------------------------------------------------------------------
class MainWindow(QMainWindow):
    def __init__(self):
        super().__init__()
        self.setWindowTitle(f"{APP_NAME} — PDF scanner & compressor")
        icon_path = resource_path(os.path.join("assets", "scanpress.png"))
        if os.path.exists(icon_path):
            self.setWindowIcon(QIcon(icon_path))
        self.settings = Settings.load()
        self.tasks = TaskManager(self)
        self.docs: list[Document] = []
        self.thumbs: dict[int, QPixmap] = {}
        self.cards: dict[int, ResultCard] = {}
        self.running = False
        self._queue: list[Document] = []
        self._current_task = None
        self._build_ui()
        self.setAcceptDrops(True)
        self.resize(1200, 860)
        self._refresh()

    # ---- UI construction -------------------------------------------------
    def _build_ui(self):
        st = self.style()
        tb = QToolBar("Main")
        tb.setMovable(False)
        tb.setToolButtonStyle(Qt.ToolButtonStyle.ToolButtonTextBesideIcon)
        self.addToolBar(tb)
        a_add = QAction(st.standardIcon(QStyle.StandardPixmap.SP_DialogOpenButton), "Add files…", self)
        a_add.setShortcut(QKeySequence.StandardKey.Open)
        a_add.triggered.connect(self.choose_files)
        tb.addAction(a_add)
        a_clear = QAction(st.standardIcon(QStyle.StandardPixmap.SP_DialogResetButton), "Clear all", self)
        a_clear.triggered.connect(self.clear_all)
        tb.addAction(a_clear)
        tb.addSeparator()
        a_set = QAction(st.standardIcon(QStyle.StandardPixmap.SP_FileDialogDetailedView), "Settings", self)
        a_set.triggered.connect(self.open_settings)
        tb.addAction(a_set)
        a_about = QAction("About", self)
        a_about.triggered.connect(self.about)
        tb.addAction(a_about)
        self.target_lbl = QLabel()
        spacer = QWidget()
        spacer.setSizePolicy(QSizePolicy.Policy.Expanding, QSizePolicy.Policy.Preferred)
        tb.addWidget(spacer)
        tb.addWidget(self.target_lbl)

        # left: documents
        self.doc_list = QListWidget()
        self.doc_list.currentRowChanged.connect(lambda _: self._show_pages())
        rm_doc = QPushButton("Remove file")
        rm_doc.clicked.connect(self.remove_doc)
        left = QWidget()
        lv = QVBoxLayout(left)
        lv.setContentsMargins(0, 0, 0, 0)
        lv.addWidget(QLabel("<b>Files</b> (each is saved separately)"))
        lv.addWidget(self.doc_list, 1)
        lv.addWidget(rm_doc)

        # center: drop zone / page grid
        self.drop = DropZone()
        self.drop.clicked.connect(self.choose_files)
        self.grid = PageGrid()
        self.grid.filesDropped.connect(self.add_files)
        self.grid.orderChanged.connect(self._sync_order)
        self.grid.itemDoubleClicked.connect(lambda _: self.preview_page())
        self.grid.itemSelectionChanged.connect(self._update_page_buttons)
        self.stack = QStackedWidget()
        self.stack.addWidget(self.drop)
        self.stack.addWidget(self.grid)

        self.btn_rl = QPushButton("⟲ Rotate left")
        self.btn_rr = QPushButton("⟳ Rotate right")
        self.btn_del = QPushButton("🗑 Delete")
        self.btn_rl.clicked.connect(lambda: self.rotate(-1))
        self.btn_rr.clicked.connect(lambda: self.rotate(1))
        self.btn_del.clicked.connect(self.delete_pages)
        self.mode_combo = QComboBox()
        for m in ScanMode:
            self.mode_combo.addItem(m.label, m.value)
        self.mode_combo.activated.connect(self.set_mode_selected)
        self.btn_corners = QPushButton("Adjust corners…")
        self.btn_corners.clicked.connect(self.adjust_corners)
        self.btn_prev = QPushButton("Before / after…")
        self.btn_prev.clicked.connect(self.preview_page)
        ptb = QHBoxLayout()
        for w in (self.btn_rl, self.btn_rr, self.btn_del):
            ptb.addWidget(w)
        ptb.addSpacing(12)
        ptb.addWidget(QLabel("Mode:"))
        ptb.addWidget(self.mode_combo)
        ptb.addWidget(self.btn_corners)
        ptb.addWidget(self.btn_prev)
        ptb.addStretch(1)
        self.page_hint = QLabel()
        self.page_hint.setStyleSheet("color:#666")
        center = QWidget()
        cv = QVBoxLayout(center)
        cv.setContentsMargins(0, 0, 0, 0)
        cv.addLayout(ptb)
        cv.addWidget(self.stack, 1)
        cv.addWidget(self.page_hint)

        top = QSplitter()
        top.addWidget(left)
        top.addWidget(center)
        top.setStretchFactor(1, 4)
        top.setSizes([240, 960])

        # run bar
        self.run_btn = QPushButton("Scan && Compress")
        self.run_btn.setMinimumHeight(40)
        self.run_btn.setStyleSheet("QPushButton { font-size: 15px; font-weight: bold; padding: 0 24px; }")
        self.run_btn.clicked.connect(self.run_all)
        self.cancel_btn = QPushButton("Cancel")
        self.cancel_btn.clicked.connect(self.cancel)
        self.progress = QProgressBar()
        self.progress.setRange(0, 1000)
        self.progress.setTextVisible(False)
        self.status = QLabel("Add files to begin.")
        runbar = QHBoxLayout()
        runbar.addWidget(self.run_btn)
        pv = QVBoxLayout()
        pv.addWidget(self.progress)
        pv.addWidget(self.status)
        runbar.addLayout(pv, 1)
        runbar.addWidget(self.cancel_btn)

        # results
        self.results = QListWidget()
        self.results.setSelectionMode(QAbstractItemView.SelectionMode.NoSelection)
        self.results.setVerticalScrollMode(QAbstractItemView.ScrollMode.ScrollPerPixel)
        res_box = QWidget()
        rv = QVBoxLayout(res_box)
        rv.setContentsMargins(0, 0, 0, 0)
        rv.addWidget(QLabel("<b>Results</b>"))
        rv.addWidget(self.results, 1)

        vsplit = QSplitter(Qt.Orientation.Vertical)
        vsplit.addWidget(top)
        bottom = QWidget()
        bv = QVBoxLayout(bottom)
        bv.setContentsMargins(0, 0, 0, 0)
        bv.addLayout(runbar)
        bv.addWidget(res_box, 1)
        vsplit.addWidget(bottom)
        vsplit.setStretchFactor(0, 3)
        vsplit.setStretchFactor(1, 2)
        vsplit.setSizes([520, 300])

        root = QWidget()
        rl = QVBoxLayout(root)
        rl.addWidget(vsplit)
        self.setCentralWidget(root)

    # ---- helpers ---------------------------------------------------------
    def current_doc(self) -> Document | None:
        r = self.doc_list.currentRow()
        return self.docs[r] if 0 <= r < len(self.docs) else None

    def selected_pages(self) -> list[PageItem]:
        doc = self.current_doc()
        if not doc:
            return []
        ids = {it.data(ROLE_ID) for it in self.grid.selectedItems()}
        return [p for p in doc.pages if p.id in ids]

    def _page_icon(self, p: PageItem) -> QIcon:
        pm = self.thumbs.get(p.id)
        if pm is None:
            return QIcon()
        if p.rotation % 4:
            pm = pm.transformed(QTransform().rotate(90 * (p.rotation % 4)),
                                Qt.TransformationMode.SmoothTransformation)
        return QIcon(pm)

    def _page_text(self, i: int, p: PageItem) -> str:
        return f"{i + 1} · {p.mode.label}"

    def _refresh(self):
        self.target_lbl.setText(f"Target: ≤ {self.settings.target_kb:.0f} KB per file · "
                                f"Default mode: {self.settings.mode.label}  ")
        cur = self.doc_list.currentRow()
        self.doc_list.blockSignals(True)
        self.doc_list.clear()
        for d in self.docs:
            self.doc_list.addItem(f"{d.name}\n{len(d.pages)} page(s) · {human_size(d.original_size())}")
        self.doc_list.blockSignals(False)
        if self.docs:
            self.doc_list.setCurrentRow(min(max(cur, 0), len(self.docs) - 1))
        self._show_pages()
        self.run_btn.setEnabled(bool(self.docs) and not self.running)
        self.cancel_btn.setEnabled(self.running)

    def _show_pages(self):
        doc = self.current_doc()
        self.grid.clear()
        if not doc:
            self.stack.setCurrentIndex(0)
            self.page_hint.setText("")
            self._update_page_buttons()
            return
        self.stack.setCurrentIndex(1)
        for i, p in enumerate(doc.pages):
            it = QListWidgetItem(self._page_icon(p), self._page_text(i, p))
            it.setData(ROLE_ID, p.id)
            it.setTextAlignment(Qt.AlignmentFlag.AlignHCenter)
            self.grid.addItem(it)
        self.page_hint.setText("Drag pages to reorder · double-click for before/after preview · "
                               "drop more files anywhere")
        self._update_page_buttons()

    def _update_page_buttons(self):
        sel = self.selected_pages()
        on = bool(sel) and not self.running
        for b in (self.btn_rl, self.btn_rr, self.btn_del, self.mode_combo, self.btn_prev):
            b.setEnabled(on)
        self.btn_corners.setEnabled(on and len(sel) == 1 and sel[0].kind == "image")
        if sel and all(p.mode == sel[0].mode for p in sel):
            self.mode_combo.setCurrentIndex(list(ScanMode).index(sel[0].mode))

    def _relabel(self):
        doc = self.current_doc()
        if not doc:
            return
        by_id = {p.id: (i, p) for i, p in enumerate(doc.pages)}
        for k in range(self.grid.count()):
            it = self.grid.item(k)
            i, p = by_id[it.data(ROLE_ID)]
            it.setText(self._page_text(i, p))
            it.setIcon(self._page_icon(p))

    def _sync_order(self):
        doc = self.current_doc()
        if not doc:
            return
        by_id = {p.id: p for p in doc.pages}
        doc.pages = [by_id[self.grid.item(k).data(ROLE_ID)] for k in range(self.grid.count())]
        self._relabel()

    def _error(self, msg: str):
        self.status.setText(f"Error: {msg}")
        QMessageBox.warning(self, APP_NAME, msg)

    # ---- drag & drop on the whole window ---------------------------------
    def dragEnterEvent(self, e):
        if e.mimeData().hasUrls():
            e.acceptProposedAction()

    def dropEvent(self, e):
        files = _urls_to_files(e.mimeData())
        if files:
            self.add_files(files)
            e.acceptProposedAction()

    # ---- adding files ----------------------------------------------------
    def choose_files(self):
        files, _ = QFileDialog.getOpenFileNames(self, "Add PDFs or photos", "", _file_filter())
        if files:
            self.add_files(files)

    def add_files(self, files: list[str]):
        files = [f for f in files if pdf_io.is_supported(f)]
        if not files:
            return
        mode = self.settings.mode
        self.status.setText(f"Loading {len(files)} file(s)…")
        self.progress.setValue(0)

        def load(progress, cancel):
            out, errors = [], []
            for i, f in enumerate(files):
                if cancel():
                    break
                progress(i / len(files), f"Loading {os.path.basename(f)}")
                try:
                    doc = open_document(f, mode)
                    thumbs = {p.id: p.thumbnail() for p in doc.pages}
                    out.append((doc, thumbs))
                except Exception as ex:
                    errors.append(f"{os.path.basename(f)}: {ex}")
            return out, errors

        self.tasks.start(load, on_done=self._files_loaded, on_failed=self._error,
                         on_progress=self._on_progress)

    def _files_loaded(self, res):
        loaded, errors = res
        photos = []
        for doc, thumbs in loaded:
            self.docs.append(doc)
            for pid, t in thumbs.items():
                self.thumbs[pid] = np_to_pixmap(t)
            photos += [p for p in doc.pages if p.kind == "image"]
        self.progress.setValue(0)
        self.status.setText(f"Added {len(loaded)} file(s). Pick scan modes, then press Scan & Compress.")
        if loaded:
            self.doc_list.setCurrentRow(len(self.docs) - 1)
        self._refresh()
        if errors:
            QMessageBox.warning(self, APP_NAME, "Some files could not be opened:\n\n" + "\n".join(errors))
        if photos and self.settings.confirm_corners:
            self._confirm_corners(photos)

    def _confirm_corners(self, photos: list[PageItem]):
        for i, p in enumerate(photos):
            info = f"({i + 1}/{len(photos)})" if len(photos) > 1 else ""
            dlg = CornerEditorDialog(p, self, info)
            dlg.exec()
            self._refresh_thumb(p)
            if dlg.skip_rest:
                break

    def _refresh_thumb(self, p: PageItem):
        def work(progress, cancel):
            return p.id, p.thumbnail()

        def done(res):
            pid, t = res
            self.thumbs[pid] = np_to_pixmap(t)
            self._relabel()
        self.tasks.start(work, on_done=done)

    # ---- page operations -------------------------------------------------
    def rotate(self, d: int):
        for p in self.selected_pages():
            p.rotation = (p.rotation + d) % 4
        self._relabel()

    def delete_pages(self):
        doc = self.current_doc()
        sel = self.selected_pages()
        if not doc or not sel:
            return
        ids = {p.id for p in sel}
        doc.pages = [p for p in doc.pages if p.id not in ids]
        if not doc.pages:
            self.docs.remove(doc)
        self._refresh()

    def set_mode_selected(self):
        mode = ScanMode(self.mode_combo.currentData())
        for p in self.selected_pages():
            p.mode = mode
        self._relabel()

    def adjust_corners(self):
        sel = self.selected_pages()
        if len(sel) == 1 and sel[0].kind == "image":
            if CornerEditorDialog(sel[0], self).exec():
                self._refresh_thumb(sel[0])

    def preview_page(self):
        sel = self.selected_pages()
        if not sel:
            return
        PagePreviewDialog(sel[0], self.tasks, self, on_mode_changed=lambda _: self._relabel()).exec()

    def remove_doc(self):
        doc = self.current_doc()
        if doc and not self.running:
            self.docs.remove(doc)
            self._refresh()

    def clear_all(self):
        if self.running:
            return
        self.docs.clear()
        self.thumbs.clear()
        self.results.clear()
        self.cards.clear()
        self._refresh()
        self.status.setText("Add files to begin.")

    # ---- settings / about ------------------------------------------------
    def open_settings(self):
        dlg = SettingsDialog(self.settings, self)
        if dlg.exec():
            dlg.apply().save()
            self._refresh()

    def about(self):
        from ..quality import tesseract_available
        QMessageBox.about(self, f"About {APP_NAME}",
                          f"<b>{APP_NAME} {APP_VERSION}</b><br>Scan PDFs and photos into clean, "
                          f"tiny PDFs.<br><br>B&W pages: lossless JBIG2 / CCITT G4<br>"
                          f"Gray/colour pages: JPEG / JPEG2000<br>OCR check: "
                          f"{'available' if tesseract_available() else 'Tesseract not found'}")

    # ---- processing ------------------------------------------------------
    def _on_progress(self, frac: float, msg: str):
        self.progress.setValue(int(frac * 1000))
        self.status.setText(msg)

    def _set_running(self, on: bool):
        self.running = on
        self.run_btn.setEnabled(not on and bool(self.docs))
        self.cancel_btn.setEnabled(on)
        self._update_page_buttons()

    def run_all(self):
        if self.running or not self.docs:
            return
        self._queue = list(self.docs)
        self._total = len(self._queue)
        self._set_running(True)
        self._run_next()

    def _run_doc(self, doc: Document, pages=None, save_anyway=False):
        """Start processing one document in a worker thread."""
        s = self.settings
        cs = s.compress_settings()
        idx = self._total - len(self._queue) - 1
        total = self._total

        def on_prog(frac, msg):
            self._on_progress((idx + frac) / total, f"[{idx + 1}/{total}] {doc.name}: {msg}")

        def work(progress, cancel):
            return pipeline.process_document(doc, cs, s.output_folder or None, s.ocr_check,
                                             pages=pages, progress=progress, cancel=cancel,
                                             save_if_too_large=save_anyway)

        self._current_task = self.tasks.start(work, on_done=self._doc_done, on_failed=self._doc_failed,
                                              on_progress=on_prog, on_cancelled=self._cancelled)

    def _run_next(self):
        if not self._queue:
            self._set_running(False)
            self.progress.setValue(1000)
            ok = sum(1 for c in self.cards.values() if c.job.saved)
            self.status.setText(f"Finished: {ok} of {len(self.cards)} file(s) saved.")
            return
        self._run_doc(self._queue.pop(0))

    def _doc_done(self, job: pipeline.DocJob):
        self._show_result(job)
        self._run_next()

    def _doc_failed(self, msg: str):
        QMessageBox.warning(self, APP_NAME, msg)
        self._run_next()

    def _cancelled(self):
        self._queue.clear()
        self._set_running(False)
        self.progress.setValue(0)
        self.status.setText("Cancelled.")

    def cancel(self):
        if self._current_task:
            self._current_task.cancel()
        self._queue.clear()

    def _show_result(self, job: pipeline.DocJob):
        old = self.cards.pop(job.doc.id, None)
        if old is not None:
            for i in range(self.results.count()):
                if self.results.itemWidget(self.results.item(i)) is old:
                    self.results.takeItem(i)
                    break
        card = ResultCard(self, job)
        it = QListWidgetItem()
        it.setSizeHint(card.sizeHint())
        self.results.insertItem(0, it)
        self.results.setItemWidget(it, card)
        self.cards[job.doc.id] = card

    # ---- "smallest readable size" options ----------------------------------
    def _single(self, fn, *args):
        """Run one follow-up job (save / retry) for a single document."""
        if self.running:
            return
        self._queue = []
        self._total = 1
        self._set_running(True)
        fn(*args)

    def save_smallest(self, job: pipeline.DocJob):
        s = self.settings

        def work(progress, cancel):
            return pipeline.save_job(job, s.ocr_check, progress, cancel)

        def start():
            self._current_task = self.tasks.start(work, on_done=self._doc_done, on_failed=self._doc_failed,
                                                  on_progress=self._on_progress, on_cancelled=self._cancelled)
        self._single(start)

    def switch_to_bw(self, job: pipeline.DocJob):
        for p in job.pages:
            p.mode = ScanMode.BW
        self._relabel()
        self._single(self._run_doc, job.doc, job.pages)

    def pick_pages_to_drop(self, job: pipeline.DocJob):
        sizes = [pr.nbytes for pr in job.result.pages]
        dlg = DropPagesDialog(job.pages, sizes, {p.id: QIcon(self.thumbs[p.id]) for p in job.pages
                                                 if p.id in self.thumbs}, self)
        if not dlg.exec():
            return
        drop = {job.pages[i].id for i in dlg.dropped()}
        job.doc.pages = [p for p in job.doc.pages if p.id not in drop]
        self._refresh()
        self._single(self._run_doc, job.doc)

    def closeEvent(self, e):
        self.tasks.cancel_all()
        self.tasks.wait(3000)
        super().closeEvent(e)


def run_gui(argv: list[str]) -> int:
    QApplication.setApplicationName(APP_NAME)
    app = QApplication.instance() or QApplication(sys.argv[:1])
    app.setStyle("Fusion")
    w = MainWindow()
    w.show()
    files = [a for a in argv if not a.startswith("-") and os.path.exists(a)]
    if files:
        w.add_files(files)
    return app.exec()
