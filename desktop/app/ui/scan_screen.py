"""Scan & Compress with BOOK MODE: an unlimited, continuously growing,
auto-saved scan session."""
from __future__ import annotations

import os

import cv2
import numpy as np
from PySide6.QtCore import QSize, Qt, QTimer, Signal
from PySide6.QtGui import QIcon, QKeySequence, QPixmap, QShortcut, QTransform
from PySide6.QtWidgets import (QButtonGroup, QCheckBox, QComboBox, QDialog, QDialogButtonBox,
                               QFileDialog, QHBoxLayout, QLabel, QListWidgetItem, QMessageBox,
                               QPushButton, QRadioButton, QSpinBox, QVBoxLayout)

from ..core import book as bk
from ..core import pdf_io
from ..core.scanner import ScanMode, detect_document_corners, rotate90
from ..core.watch import FolderWatcher
from .base import ToolScreen
from .dialogs import CornerEditorDialog, FinalPreviewDialog, ZoomImage
from .qt_utils import np_to_pixmap
from .style import ThumbGrid, human, muted, open_folder, primary

ROLE = Qt.ItemDataRole.UserRole
MODE_SHORT = {"bw": "B&W", "gray": "Gray", "color": "Color"}


class ScanScreen(ToolScreen):
    key = "scan"
    title = "Scan & Compress"
    subtitle = "Book mode: keep adding pages - photos, PDFs, webcam or a watched folder - then finish into ONE PDF"
    new_file = Signal(str)            # from the folder-watcher thread

    def __init__(self, win):
        super().__init__(win)
        self.session: bk.BookSession | None = None
        self.watcher: FolderWatcher | None = None
        self.finishing = False
        self._pix_cache: dict[str, QPixmap] = {}
        self.new_file.connect(self._watched_file)
        self._refresh_timer = QTimer(self, singleShot=True, interval=250, timeout=self.refresh)

        # project row
        proj = QHBoxLayout()
        nb = QPushButton("New book")
        nb.clicked.connect(lambda: self.new_session())
        ob = QPushButton("Open book…")
        ob.clicked.connect(self.open_dialog)
        proj.addWidget(nb)
        proj.addWidget(ob)
        self.proj_label = muted("No book open - add pages to start one")
        proj.addWidget(self.proj_label, 1)
        self.lay.addLayout(proj)

        # input row (always available)
        inp = QHBoxLayout()
        self.add_btn = primary("＋ Add pages…")
        self.add_btn.clicked.connect(self.choose_files)
        self.cam_btn = QPushButton("📷 Webcam…")
        self.cam_btn.clicked.connect(self.webcam)
        self.watch_btn = QPushButton("👁 Watch folder")
        self.watch_btn.setCheckable(True)
        self.watch_btn.toggled.connect(self.toggle_watch)
        self.two = QCheckBox("Two pages per photo (open book)")
        self.two.toggled.connect(self._two_changed)
        for w in (self.add_btn, self.cam_btn, self.watch_btn, self.two):
            inp.addWidget(w)
        inp.addStretch(1)
        self.lay.addLayout(inp)

        # page grid + page actions
        self.grid = ThumbGrid(QSize(110, 146))
        self.grid.reordered.connect(self._reordered)
        self.grid.itemDoubleClicked.connect(lambda _: self.preview_page())
        self.grid.setAcceptDrops(True)
        self.lay.addWidget(self.grid, 1)
        acts = QHBoxLayout()
        self.page_buttons = []
        for text, fn in (("⟲", lambda: self.rotate(-1)), ("⟳", lambda: self.rotate(1)), ("🗑 Delete", self.delete),
                         ("↻ Rescan", self.rescan), ("Corners…", self.corners), ("Before / after…", self.preview_page)):
            b = QPushButton(text)
            b.clicked.connect(fn)
            acts.addWidget(b)
            self.page_buttons.append(b)
        acts.addWidget(QLabel("Mode:"))
        self.mode = QComboBox()
        for m in ScanMode:
            self.mode.addItem(m.label, m.value)
        self.mode.activated.connect(self.set_mode)
        acts.addWidget(self.mode)
        acts.addStretch(1)
        self.count_label = muted("")
        acts.addWidget(self.count_label)
        self.lay.addLayout(acts)

        # finish row
        fin = QHBoxLayout()
        self.budget = QButtonGroup(self)
        self.b_total = QRadioButton("Whole file ≤")
        self.b_page = QRadioButton("Each page ≤")
        self.budget.addButton(self.b_total, 0)
        self.budget.addButton(self.b_page, 1)
        (self.b_page if self.settings.budget == "per_page" else self.b_total).setChecked(True)
        self.kb = QSpinBox()
        self.kb.setRange(10, 1000000)
        self.kb.setSuffix(" KB")
        self.kb.setValue(int(self.settings.target_kb))
        fin.addWidget(QLabel("Size target:"))
        fin.addWidget(self.b_total)
        fin.addWidget(self.b_page)
        fin.addWidget(self.kb)
        fin.addStretch(1)
        self.result_label = muted("")
        fin.addWidget(self.result_label)
        self.finish_btn = primary("Finish && Compress")
        self.finish_btn.clicked.connect(self.finish)
        fin.addWidget(self.finish_btn)
        self.lay.addLayout(fin)
        self._update_buttons()
        self.grid.itemSelectionChanged.connect(self._update_buttons)

    # ---- sessions ----------------------------------------------------------------
    def new_session(self, path: str | None = None) -> bk.BookSession:
        self.stop_watch()
        self.session = bk.BookSession.create(path or bk.new_project_path(),
                                             default_mode=self.settings.default_mode,
                                             two_per_photo=self.two.isChecked())
        self._remember()
        self.refresh()
        return self.session

    def open_session(self, path: str) -> None:
        try:
            self.session = bk.BookSession.open(path)
        except Exception as e:
            QMessageBox.warning(self, self.title, f"Could not open the book: {e}")
            return
        self.two.blockSignals(True)
        self.two.setChecked(self.session.two_per_photo)
        self.two.blockSignals(False)
        (self.b_page if self.session.budget == "per_page" else self.b_total).setChecked(True)
        self.kb.setValue(int(self.session.target_kb))
        self._remember()
        self.refresh()
        self.kick()

    def open_dialog(self):
        f, _ = QFileDialog.getOpenFileName(self, "Open book", bk.default_project_dir(), "ScanPress book (*.scanpress)")
        if f:
            self.open_session(f)

    def open_path(self, path):
        if path.endswith(bk.PROJECT_EXT):
            self.open_session(path)
        elif pdf_io.is_supported(path):
            self.add_files([path])

    def _remember(self):
        self.settings.last_session = self.session.path
        self.settings.add_recent(self.session.path, self.key)

    def ensure_session(self) -> bk.BookSession:
        return self.session or self.new_session()

    # ---- adding pages (appended, never replaced) --------------------------------
    def choose_files(self):
        files, _ = QFileDialog.getOpenFileNames(self, "Add pages (photos or PDFs)", "",
                                                "Photos and PDFs (*.jpg *.jpeg *.png *.heic *.heif *.tif *.tiff *.webp *.bmp *.pdf)")
        if files:
            self.add_files(files)

    def add_files(self, files: list[str]) -> int:
        s = self.ensure_session()
        new = s.add_files(files, self.two.isChecked(), self.settings.default_mode)
        self.refresh()
        self.kick()
        return len(new)

    def _two_changed(self, on):
        if self.session:
            self.session.two_per_photo = on
            self.session.save()

    def dragEnterEvent(self, e):
        if e.mimeData().hasUrls():
            e.acceptProposedAction()

    def dropEvent(self, e):
        self.add_files([u.toLocalFile() for u in e.mimeData().urls()])

    # continuous capture: folder ---------------------------------------------------
    def toggle_watch(self, on: bool):
        if not on:
            self.stop_watch()
            return
        folder = QFileDialog.getExistingDirectory(self, "Watch which folder? (e.g. your phone's sync folder)")
        if not folder:
            self.watch_btn.setChecked(False)
            return
        self.ensure_session()
        self.watcher = FolderWatcher(folder, self.new_file.emit).start()
        self.watch_btn.setText(f"👁 Watching {os.path.basename(folder)}")
        self.taskbar.progress(0, f"Watching {folder} - new photos are added automatically")

    def stop_watch(self):
        if self.watcher:
            self.watcher.stop()
            self.watcher = None
        self.watch_btn.blockSignals(True)
        self.watch_btn.setChecked(False)
        self.watch_btn.blockSignals(False)
        self.watch_btn.setText("👁 Watch folder")

    def _watched_file(self, path: str):
        if self.session is not None:
            self.add_files([path])

    # continuous capture: webcam ----------------------------------------------------
    def webcam(self):
        dlg = WebcamDialog(self)
        dlg.captured.connect(self._captured)
        dlg.exec()

    def _captured(self, rgb: np.ndarray):
        s = self.ensure_session()
        s.add_image(rgb, self.two.isChecked())
        self.refresh()
        self.kick()

    # ---- background scanning --------------------------------------------------------
    def kick(self):
        """Scan every pending page in the background (new pages are picked up)."""
        if self.session is None or self.running or not self.session.pending():
            return
        s = self.session
        self.run(lambda progress, cancel: s.scan_pending(progress, cancel), on_done=lambda _: self._scanned(),
                 busy_msg="Scanning pages…", on_progress=lambda f, m: self._refresh_timer.start())

    def _scanned(self):
        self.refresh()
        if self.session and self.session.pending() and not self.finishing:
            QTimer.singleShot(50, self.kick)
        elif self.session:
            n = len(self.session.pages)
            self.taskbar.progress(1.0, f"All {n} page(s) scanned and saved. Add more, or Finish & Compress.")

    # ---- grid ------------------------------------------------------------------------
    def _pix(self, p: bk.BookPage) -> QPixmap | None:
        if not p.thumb or p.stale:
            return None
        path = self.session.abs(p.thumb)
        key = f"{path}:{os.path.getmtime(path) if os.path.exists(path) else 0}"
        if key not in self._pix_cache:
            if not os.path.exists(path):
                return None
            self._pix_cache[key] = QPixmap(path)
        pm = self._pix_cache[key]
        return pm.transformed(QTransform().rotate(90 * p.rotation)) if p.rotation else pm

    def refresh(self):
        s = self.session
        if s is None:
            self.grid.clear()
            self.proj_label.setText("No book open - add pages to start one")
            self.count_label.setText("")
            self._update_buttons()
            return
        self.proj_label.setText(f"<b>{s.title}</b> · saved automatically to {s.path}")
        sel = set(self.grid.selected_keys())
        keys = self.grid.keys()
        ids = [p.id for p in s.pages]
        if keys != ids:
            self.grid.clear()
            for p in s.pages:
                it = QListWidgetItem()
                it.setData(ROLE, p.id)
                self.grid.addItem(it)
        for i, p in enumerate(s.pages):
            it = self.grid.item(i)
            pm = self._pix(p)
            it.setIcon(QIcon(pm) if pm else QIcon())
            state = {"error": "⚠ error", "pending": "scanning…"}.get(p.status, "")
            if p.status == "scanned" and p.stale:
                state = "scanning…"
            half = {"L": " (left)", "R": " (right)"}.get(p.half or "", "")
            it.setText(f"{i + 1}{half}\n{state or MODE_SHORT.get(p.mode, p.mode)}")
            it.setToolTip(p.error or "")
            it.setSelected(p.id in sel)
        done = sum(1 for p in s.pages if not p.stale)
        self.count_label.setText(f"{len(s.pages)} page(s) · {done} scanned")
        self._update_buttons()

    def _reordered(self):
        if self.session:
            self.session.reorder(self.grid.keys())
            self.refresh()

    def selected(self) -> set[str]:
        return set(self.grid.selected_keys())

    def _update_buttons(self):
        sel = self.selected()
        for b in self.page_buttons:
            b.setEnabled(bool(sel) and not self.finishing)
        self.mode.setEnabled(bool(sel) and not self.finishing)
        self.finish_btn.setEnabled(bool(self.session and self.session.pages) and not self.finishing)
        if self.session and len(sel) >= 1:
            modes = {self.session.page(i).mode for i in sel}
            if len(modes) == 1:
                self.mode.setCurrentIndex([m.value for m in ScanMode].index(modes.pop()))

    def rotate(self, d):
        self.session.rotate(self.selected(), d)
        self.refresh()

    def delete(self):
        if QMessageBox.question(self, self.title, f"Delete {len(self.selected())} page(s)?") == QMessageBox.StandardButton.Yes:
            self.session.delete(self.selected())
            self.refresh()

    def rescan(self):
        self.session.rescan(self.selected())
        self.refresh()
        self.kick()

    def set_mode(self):
        self.session.set_mode(self.selected(), self.mode.currentData())
        self.refresh()
        self.kick()

    def corners(self):
        ids = list(self.selected())
        if len(ids) != 1:
            QMessageBox.information(self, self.title, "Select one photo page to adjust its corners.")
            return
        p = self.session.page(ids[0])
        if p.kind != "image":
            QMessageBox.information(self, self.title, "Corners can only be adjusted on photos.")
            return
        adapter = _CornerAdapter(self.session, p)
        if CornerEditorDialog(adapter, self).exec():
            self.refresh()
            self.kick()

    def preview_page(self):
        ids = list(self.selected())
        if ids:
            BookPageDialog(self, self.session.page(ids[0])).exec()
            self.refresh()
            self.kick()

    # ---- finish -------------------------------------------------------------------------
    def set_busy(self, on):
        pass                      # adding pages stays possible while scanning

    def finish(self, budget: str | None = None, save_anyway: bool = False):
        s = self.session
        if not s or not s.pages:
            return
        if self.running:          # wait for background scanning, then finish
            self.task.cancel()
            QTimer.singleShot(300, lambda: self.finish(budget, save_anyway))
            return
        budget = budget or ("per_page" if self.b_page.isChecked() else "total")
        s.budget, s.target_kb = budget, float(self.kb.value())
        s.save()
        self.settings.budget = budget
        self.finishing = True
        self._update_buttons()
        target = float(self.kb.value())
        cs = self.settings.compress_settings()
        cs.target_kb = target

        def work(progress, cancel):
            return s.finish(target, budget, cs, progress, cancel)

        def done(r):
            self.finishing = False
            self._update_buttons()
            self.refresh()
            self._finished(r)
        self.run(work, on_done=done, busy_msg="Building the PDF…")
        if self.task is None:
            self.finishing = False

    def output_path(self) -> str:
        folder = self.settings.output_folder or os.path.dirname(self.session.path)
        return os.path.join(folder, f"{self.session.title}.pdf")

    def _finished(self, r: bk.BookResult, force_save=False):
        if not r.ok and not force_save:
            self._too_large(r)
            return
        out = self.output_path()
        with open(out, "wb") as f:
            f.write(r.data)
        self.settings.add_recent(out, self.key)
        n = len(self.session.pages)
        self.result_label.setText(f"✅ {n} pages → <b>{human(r.size)}</b> ({r.summary()})")
        self.taskbar.progress(1.0, f"Saved {out}")
        box = QMessageBox(self)
        box.setWindowTitle(self.title)
        box.setText(f"Your book is ready: {n} pages, {human(r.size)}.\n\n{out}")
        prev = box.addButton("Preview", QMessageBox.ButtonRole.ActionRole)
        fol = box.addButton("Open folder", QMessageBox.ButtonRole.ActionRole)
        box.addButton(QMessageBox.StandardButton.Close)
        box.exec()
        if box.clickedButton() is prev:
            FinalPreviewDialog(os.path.basename(out), r.data, self.win.tasks, self).exec()
        elif box.clickedButton() is fol:
            open_folder(out)

    def _too_large(self, r: bk.BookResult):
        box = QMessageBox(self)
        box.setWindowTitle("Smallest readable size")
        extra = ""
        if r.budget == "per_page" and r.over_budget:
            extra = f"\nPages over the per-page budget: {', '.join(map(str, r.over_budget[:20]))}"
        box.setText(f"Smallest readable size is {r.min_size_kb:.0f} KB "
                    f"(target {r.target_bytes // 1024} KB {'per page' if r.budget == 'per_page' else 'total'})."
                    f"\nGoing smaller would make the text hard to read.{extra}")
        save = box.addButton(f"Save anyway ({r.min_size_kb:.0f} KB)", QMessageBox.ButtonRole.AcceptRole)
        bw = box.addButton("Switch to B&&W", QMessageBox.ButtonRole.ActionRole)
        per = None
        if r.budget == "total":
            per = box.addButton("Switch to per-page budget", QMessageBox.ButtonRole.ActionRole)
        box.addButton(QMessageBox.StandardButton.Cancel)
        has_color = any(p.mode != "bw" for p in self.session.pages)
        bw.setEnabled(has_color)
        box.exec()
        c = box.clickedButton()
        if c is save:
            self._finished(r, force_save=True)
        elif c is bw:
            self.session.set_mode({p.id for p in self.session.pages}, "bw")
            self.refresh()
            self.finish()
        elif per is not None and c is per:
            self.b_page.setChecked(True)
            self.finish("per_page")

    def go_home(self):
        super().go_home()


# ---------------------------------------------------------------------------
class _CornerAdapter:
    """Lets the existing corner editor edit a book page."""

    def __init__(self, session: bk.BookSession, page: bk.BookPage):
        self.s, self.p = session, page
        photo = self.original_photo()
        if page.corners is not None:
            self.corners = np.array(page.corners, np.float32)
            self.corners_found = True
        else:
            self.corners, self.corners_found = detect_document_corners(photo)

    def original_photo(self):
        return pdf_io.load_image(self.s.abs(self.p.source))

    def invalidate(self):
        # corners apply to both halves of an open-book photo
        for q in self.s.pages:
            if q.source == self.p.source:
                self.s.set_corners(q.id, self.corners.tolist())


class BookPageDialog(QDialog):
    """Before / after for one book page, with its scan mode."""

    def __init__(self, screen: ScanScreen, page: bk.BookPage):
        super().__init__(screen)
        self.s, self.p = screen.session, page
        self.screen = screen
        self.setWindowTitle("Page - before / after")
        lay = QVBoxLayout(self)
        top = QHBoxLayout()
        top.addWidget(QLabel("Scan mode for this page:"))
        self.mode = QComboBox()
        for m in ScanMode:
            self.mode.addItem(m.label, m.value)
        self.mode.setCurrentIndex([m.value for m in ScanMode].index(page.mode))
        self.mode.currentIndexChanged.connect(self._mode)
        top.addWidget(self.mode)
        top.addStretch(1)
        self.info = muted("")
        top.addWidget(self.info)
        lay.addLayout(top)
        row = QHBoxLayout()
        self.before, self.after = ZoomImage(), ZoomImage()
        for t, w in (("Before", self.before), ("After (scanned)", self.after)):
            col = QVBoxLayout()
            col.addWidget(QLabel(f"<b>{t}</b>"))
            col.addWidget(w, 1)
            row.addLayout(col, 1)
        lay.addLayout(row, 1)
        bb = QDialogButtonBox(QDialogButtonBox.StandardButton.Close)
        bb.rejected.connect(self.reject)
        lay.addWidget(bb)
        self.resize(1100, 800)
        self._load()

    def _load(self):
        p, s = self.p, self.s
        self.info.setText("Scanning…")

        def work(progress, cancel):
            raw, _, _ = bk.raw_page(s.data_dir, p)
            before = rotate90(cv2.resize(raw, None, fx=0.4, fy=0.4, interpolation=cv2.INTER_AREA), p.rotation)
            if p.stale:
                s.scan_one(p)
                s.save()
            after = rotate90(bk.load_scan(s.data_dir, p).render(), p.rotation)
            after = after.astype(np.uint8) * 255 if after.dtype == bool else after
            return before, after
        self.screen.win.tasks.start(work, on_done=self._loaded, on_failed=lambda m: self.info.setText(m))

    def _loaded(self, res):
        b, a = res
        self.before.set_pixmap(np_to_pixmap(b))
        self.after.set_pixmap(np_to_pixmap(a))
        self.info.setText(f"{ScanMode(self.p.mode).label} · {self.p.dpi:.0f} DPI")

    def _mode(self):
        self.s.set_mode({self.p.id}, self.mode.currentData())
        self.p = self.s.page(self.p.id)
        self._load()


class WebcamDialog(QDialog):
    """Live camera view; 'Capture next page' or Space adds a page."""
    captured = Signal(object)

    def __init__(self, parent=None, camera_index: int = 0):
        super().__init__(parent)
        self.setWindowTitle("Webcam - capture pages")
        lay = QVBoxLayout(self)
        self.view = QLabel("Starting camera…")
        self.view.setAlignment(Qt.AlignmentFlag.AlignCenter)
        self.view.setMinimumSize(640, 480)
        lay.addWidget(self.view, 1)
        row = QHBoxLayout()
        self.count = muted("Pages captured: 0")
        row.addWidget(self.count, 1)
        self.cap_btn = primary("Capture next page  (Space)")
        self.cap_btn.clicked.connect(self.capture)
        row.addWidget(self.cap_btn)
        done = QPushButton("Done")
        done.clicked.connect(self.accept)
        row.addWidget(done)
        lay.addLayout(row)
        QShortcut(QKeySequence(Qt.Key.Key_Space), self, activated=self.capture)
        self.n = 0
        self.frame = None
        self.cap = cv2.VideoCapture(camera_index)
        if not self.cap.isOpened():
            self.view.setText("No camera found.\nConnect a webcam (or use 'Watch folder' with your phone's sync folder).")
            self.cap_btn.setEnabled(False)
            self.timer = None
        else:
            self.cap.set(cv2.CAP_PROP_FRAME_WIDTH, 1920)
            self.cap.set(cv2.CAP_PROP_FRAME_HEIGHT, 1080)
            self.timer = QTimer(self, interval=40, timeout=self._tick)
            self.timer.start()

    def _tick(self):
        ok, frame = self.cap.read()
        if not ok:
            return
        self.frame = cv2.cvtColor(frame, cv2.COLOR_BGR2RGB)
        pm = np_to_pixmap(self.frame).scaled(self.view.size(), Qt.AspectRatioMode.KeepAspectRatio,
                                            Qt.TransformationMode.FastTransformation)
        self.view.setPixmap(pm)

    def capture(self):
        if self.frame is None:
            return
        self.captured.emit(self.frame.copy())
        self.n += 1
        self.count.setText(f"Pages captured: {self.n}")

    def done(self, r):
        if self.timer:
            self.timer.stop()
        if self.cap is not None:
            self.cap.release()
        super().done(r)
