"""Dialogs: settings, corner editor, before/after preview, final preview,
page-drop picker."""
from __future__ import annotations

import numpy as np
from PySide6.QtCore import QPointF, QRectF, QSize, Qt
from PySide6.QtGui import QBrush, QColor, QPainter, QPen, QPixmap, QPolygonF
from PySide6.QtWidgets import (QCheckBox, QComboBox, QDialog, QDialogButtonBox, QDoubleSpinBox,
                               QFileDialog, QFormLayout, QGraphicsEllipseItem, QGraphicsItem,
                               QGraphicsPixmapItem, QGraphicsPolygonItem, QGraphicsScene,
                               QGraphicsView, QHBoxLayout, QLabel, QLineEdit, QListWidget,
                               QListWidgetItem, QMessageBox, QPushButton, QScrollArea, QSpinBox,
                               QSplitter, QVBoxLayout, QWidget)

from .. import pdf_io
from ..config import Settings
from ..models import PageItem
from ..scanner import (ScanMode, detect_document_corners, full_image_corners, resize_max,
                       rotate90)
from .qt_utils import TaskManager, human_size, np_to_pixmap


# --------------------------------------------------------------------------
class SettingsDialog(QDialog):
    """One settings screen for every tool."""

    def __init__(self, settings: Settings, parent=None):
        super().__init__(parent)
        from PySide6.QtWidgets import QTabWidget
        self.setWindowTitle("ScanPress Settings")
        self.s = settings
        tabs = QTabWidget()

        # ---- general ----
        g = QWidget()
        form = QFormLayout(g)
        self.target = QDoubleSpinBox()
        self.target.setRange(10, 100000)
        self.target.setDecimals(0)
        self.target.setSuffix(" KB")
        self.target.setValue(settings.target_kb)
        form.addRow("Default target size:", self.target)
        self.mode = QComboBox()
        for m in ScanMode:
            self.mode.addItem(m.label, m.value)
        self.mode.setCurrentIndex(list(ScanMode).index(settings.mode))
        form.addRow("Default scan mode:", self.mode)
        self.min_dpi = QSpinBox()
        self.min_dpi.setRange(150, 300)
        self.min_dpi.setSingleStep(25)
        self.min_dpi.setSuffix(" DPI")
        self.min_dpi.setValue(settings.min_dpi)
        self.min_dpi.setToolTip("Never goes below 150 DPI - that is the readability floor.")
        form.addRow("Minimum DPI:", self.min_dpi)
        self.out = self._path_row(form, "Output folder:", settings.output_folder,
                                  "Same folder as the original file", folder=True)
        self.ocr = QCheckBox("Check readability with OCR after scanning (needs Tesseract)")
        self.ocr.setChecked(settings.ocr_check)
        form.addRow("", self.ocr)
        self.corners = QCheckBox("Let me adjust document corners when adding photos")
        self.corners.setChecked(settings.confirm_corners)
        form.addRow("", self.corners)
        self.jbig2 = QCheckBox("Use JBIG2 for B&&W pages (lossless, smaller than CCITT G4)")
        self.jbig2.setChecked(settings.use_jbig2)
        form.addRow("", self.jbig2)
        self.jpx = QCheckBox("Try JPEG2000 for gray/color pages when smaller")
        self.jpx.setChecked(settings.use_jpeg2000)
        form.addRow("", self.jpx)
        tabs.addTab(g, "General")

        # ---- translation ----
        t = QWidget()
        tf = QFormLayout(t)
        self.engine = QComboBox()
        for key, label in (("argos", "Offline - Argos Translate (free, default)"),
                           ("google", "Online - Google Cloud Translation (API key)"),
                           ("deepl", "Online - DeepL (API key)")):
            self.engine.addItem(label, key)
        self.engine.setCurrentIndex(max(0, self.engine.findData(settings.translate_engine)))
        tf.addRow("Engine:", self.engine)
        from ..core.translate import engines
        ok, why = engines.secure_keyring_available()
        self.keys = {}
        for key, label in (("google", "Google API key:"), ("deepl", "DeepL API key:")):
            e = QLineEdit()
            e.setEchoMode(QLineEdit.EchoMode.Password)
            e.setPlaceholderText("saved in your system's credential store" if engines.load_api_key(key)
                                 else "paste your key")
            e.setEnabled(ok)
            self.keys[key] = e
            tf.addRow(label, e)
        note = QLabel("Keys are stored in the operating system's credential store (Windows Credential Manager / "
                      "macOS Keychain / Secret Service), never in a plain-text file." if ok else
                      f"⚠ {why} - API keys can't be saved securely, so online engines are unavailable.")
        note.setWordWrap(True)
        tf.addRow("", note)
        tabs.addTab(t, "Translation")

        # ---- programs ----
        pth = QWidget()
        pf = QFormLayout(pth)
        from ..core.convert import office
        from ..core.quality import tesseract_available
        self.lo = self._path_row(pf, "LibreOffice (soffice):", settings.libreoffice_path,
                                 "auto-detected" if office.available() else "not found - install it or browse to soffice")
        self.tess = self._path_row(pf, "Tesseract OCR:", settings.tesseract_path,
                                   "auto-detected" if tesseract_available() else "not found - install it or browse to tesseract")
        links = QLabel(f"<a href='{office.INSTALL_URL}'>Get LibreOffice</a> · "
                       "<a href='https://github.com/UB-Mannheim/tesseract/wiki'>Get Tesseract</a> "
                       "(tick the Hindi/Tamil/... language data when installing)")
        links.setOpenExternalLinks(True)
        pf.addRow("", links)
        tabs.addTab(pth, "Programs")

        bb = QDialogButtonBox(QDialogButtonBox.StandardButton.Ok | QDialogButtonBox.StandardButton.Cancel)
        bb.accepted.connect(self.accept)
        bb.rejected.connect(self.reject)
        lay = QVBoxLayout(self)
        lay.addWidget(tabs)
        lay.addWidget(bb)
        self.resize(620, 460)

    def _path_row(self, form, label, value, placeholder, folder=False) -> QLineEdit:
        row = QHBoxLayout()
        e = QLineEdit(value)
        e.setPlaceholderText(placeholder)
        b = QPushButton("Browse…")

        def browse():
            if folder:
                d = QFileDialog.getExistingDirectory(self, label, e.text())
            else:
                d, _ = QFileDialog.getOpenFileName(self, label, e.text())
            if d:
                e.setText(d)
        b.clicked.connect(browse)
        row.addWidget(e, 1)
        row.addWidget(b)
        row.setContentsMargins(0, 0, 0, 0)
        w = QWidget()
        w.setLayout(row)
        form.addRow(label, w)
        return e

    def apply(self) -> Settings:
        s = self.s
        s.target_kb = float(self.target.value())
        s.default_mode = self.mode.currentData()
        s.min_dpi = int(self.min_dpi.value())
        s.output_folder = self.out.text().strip()
        s.ocr_check = self.ocr.isChecked()
        s.confirm_corners = self.corners.isChecked()
        s.use_jbig2 = self.jbig2.isChecked()
        s.use_jpeg2000 = self.jpx.isChecked()
        s.translate_engine = self.engine.currentData()
        s.libreoffice_path = self.lo.text().strip()
        s.tesseract_path = self.tess.text().strip()
        from ..core.translate import engines
        for key, e in self.keys.items():
            if e.text().strip():
                try:
                    engines.save_api_key(key, e.text().strip())
                except Exception as ex:
                    QMessageBox.warning(self, "API key", str(ex))
        s.apply_paths()
        return s


# --------------------------------------------------------------------------
class _Handle(QGraphicsEllipseItem):
    def __init__(self, r: float, on_move):
        super().__init__(-r, -r, 2 * r, 2 * r)
        self.on_move = on_move
        self.setBrush(QBrush(QColor(0, 150, 255, 160)))
        self.setPen(QPen(QColor("white"), r / 4))
        self.setFlags(QGraphicsItem.GraphicsItemFlag.ItemIsMovable
                      | QGraphicsItem.GraphicsItemFlag.ItemSendsGeometryChanges)
        self.setCursor(Qt.CursorShape.SizeAllCursor)
        self.setZValue(10)

    def itemChange(self, change, value):
        if change == QGraphicsItem.GraphicsItemChange.ItemPositionChange and self.scene():
            r = self.scene().sceneRect()
            p = value
            value = QPointF(min(max(p.x(), r.left()), r.right()), min(max(p.y(), r.top()), r.bottom()))
            return value
        if change == QGraphicsItem.GraphicsItemChange.ItemPositionHasChanged:
            self.on_move()
        return super().itemChange(change, value)


class _FitView(QGraphicsView):
    def resizeEvent(self, e):
        super().resizeEvent(e)
        if self.scene():
            self.fitInView(self.scene().sceneRect(), Qt.AspectRatioMode.KeepAspectRatio)


class CornerEditorDialog(QDialog):
    """Drag the 4 document corners on a photo before it is flattened."""

    MAX_SIDE = 1600

    def __init__(self, page: PageItem, parent=None, batch_info: str = ""):
        super().__init__(parent)
        self.setWindowTitle(f"Adjust document corners {batch_info}".strip())
        self.page = page
        self.skip_rest = False
        photo = page.original_photo()
        self.full_shape = photo.shape[:2]
        small, self.scale = resize_max(photo, self.MAX_SIDE)
        self.small = small
        scene = QGraphicsScene(self)
        pm = np_to_pixmap(small)
        scene.addItem(QGraphicsPixmapItem(pm))
        scene.setSceneRect(QRectF(0, 0, pm.width(), pm.height()))
        self.poly = QGraphicsPolygonItem()
        self.poly.setPen(QPen(QColor(0, 150, 255), max(2.0, pm.width() / 400)))
        self.poly.setBrush(QBrush(QColor(0, 150, 255, 40)))
        scene.addItem(self.poly)
        r = max(8.0, pm.width() / 60)
        self.handles = [_Handle(r, self._update_poly) for _ in range(4)]
        for h in self.handles:
            scene.addItem(h)
        corners = page.corners if page.corners is not None else full_image_corners(photo)
        self._set_corners(corners * self.scale)

        self.view = _FitView(scene)
        self.view.setRenderHint(QPainter.RenderHint.Antialiasing)
        self.view.setMinimumSize(500, 500)

        found = page.corners_found
        msg = QLabel("Document edges detected automatically - drag the blue corners to adjust."
                     if found else "Couldn't find the page edges - drag the corners onto the "
                                   "document's corners (or keep the whole image).")
        msg.setWordWrap(True)

        auto = QPushButton("Auto-detect")
        auto.clicked.connect(self._auto)
        full = QPushButton("Whole image")
        full.clicked.connect(lambda: self._set_corners(full_image_corners(self.small)))
        bb = QDialogButtonBox(QDialogButtonBox.StandardButton.Ok | QDialogButtonBox.StandardButton.Cancel)
        bb.button(QDialogButtonBox.StandardButton.Ok).setText("Use these corners")
        bb.accepted.connect(self._accept)
        bb.rejected.connect(self.reject)
        btns = QHBoxLayout()
        btns.addWidget(auto)
        btns.addWidget(full)
        if batch_info:
            skip = QPushButton("Accept auto for the rest")
            skip.clicked.connect(self._skip_rest)
            btns.addWidget(skip)
        btns.addStretch(1)
        btns.addWidget(bb)
        lay = QVBoxLayout(self)
        lay.addWidget(msg)
        lay.addWidget(self.view, 1)
        lay.addLayout(btns)
        self.resize(800, 900)

    def _set_corners(self, pts: np.ndarray):
        for h, (x, y) in zip(self.handles, np.asarray(pts, np.float32).reshape(4, 2)):
            h.setPos(float(x), float(y))
        self._update_poly()

    def _update_poly(self):
        if hasattr(self, "poly"):
            self.poly.setPolygon(QPolygonF([h.pos() for h in self.handles]))

    def _auto(self):
        c, ok = detect_document_corners(self.small)
        self._set_corners(c)
        if not ok:
            QMessageBox.information(self, "Auto-detect", "No clear document edges found.")

    def corners_full(self) -> np.ndarray:
        pts = np.array([[h.pos().x(), h.pos().y()] for h in self.handles], np.float32)
        return pts / self.scale

    def _accept(self):
        self.page.corners = self.corners_full()
        self.page.corners_found = True
        self.page.invalidate()
        self.accept()

    def _skip_rest(self):
        self.skip_rest = True
        self._accept()


# --------------------------------------------------------------------------
class ZoomImage(QScrollArea):
    """Image viewer with fit-to-window or fixed zoom."""

    def __init__(self, parent=None):
        super().__init__(parent)
        self.label = QLabel("…")
        self.label.setAlignment(Qt.AlignmentFlag.AlignCenter)
        self.setWidget(self.label)
        self.setWidgetResizable(True)
        self.setAlignment(Qt.AlignmentFlag.AlignCenter)
        self._pm: QPixmap | None = None
        self.fit = True

    def set_pixmap(self, pm: QPixmap | None, text: str = ""):
        self._pm = pm
        if pm is None:
            self.label.setPixmap(QPixmap())
            self.label.setText(text)
        self._refresh()

    def set_fit(self, fit: bool):
        self.fit = fit
        self.setWidgetResizable(fit)
        self._refresh()

    def _refresh(self):
        if self._pm is None:
            return
        if self.fit:
            vp = self.viewport().size()
            self.label.setPixmap(self._pm.scaled(vp - QSize(4, 4), Qt.AspectRatioMode.KeepAspectRatio,
                                                 Qt.TransformationMode.SmoothTransformation))
        else:
            self.label.setPixmap(self._pm)
            self.label.adjustSize()

    def resizeEvent(self, e):
        super().resizeEvent(e)
        if self.fit:
            self._refresh()


class PagePreviewDialog(QDialog):
    """Before / after view of one page, with the per-page scan mode."""

    def __init__(self, page: PageItem, tasks: TaskManager, parent=None, on_mode_changed=None):
        super().__init__(parent)
        self.setWindowTitle("Page preview - before / after")
        self.page, self.tasks, self.on_mode_changed = page, tasks, on_mode_changed
        self.before = ZoomImage()
        self.after = ZoomImage()
        split = QSplitter()
        for title, w in (("Before (original)", self.before), ("After (scanned)", self.after)):
            box = QWidget()
            v = QVBoxLayout(box)
            v.setContentsMargins(0, 0, 0, 0)
            v.addWidget(QLabel(f"<b>{title}</b>"))
            v.addWidget(w, 1)
            split.addWidget(box)
        self.mode = QComboBox()
        for m in ScanMode:
            self.mode.addItem(m.label, m.value)
        self.mode.setCurrentIndex(list(ScanMode).index(page.mode))
        self.mode.currentIndexChanged.connect(self._mode_changed)
        self.zoom = QCheckBox("Actual pixels")
        self.zoom.toggled.connect(lambda on: (self.before.set_fit(not on), self.after.set_fit(not on)))
        self.info = QLabel("")
        top = QHBoxLayout()
        top.addWidget(QLabel("Scan mode for this page:"))
        top.addWidget(self.mode)
        top.addWidget(self.zoom)
        top.addStretch(1)
        top.addWidget(self.info)
        close = QDialogButtonBox(QDialogButtonBox.StandardButton.Close)
        close.rejected.connect(self.reject)
        lay = QVBoxLayout(self)
        lay.addLayout(top)
        lay.addWidget(split, 1)
        lay.addWidget(close)
        self.resize(1200, 850)
        self._load()

    def _load(self):
        self.after.set_pixmap(None, "Scanning…")
        self.info.setText("Scanning…")
        page = self.page

        def work(progress, cancel):
            raw, dpi, _ = page.raw()
            before = rotate90(resize_max(raw, 1800)[0], page.rotation)
            after, d = page.final_image()
            return before, resize_max(after.astype(np.uint8) * 255 if after.dtype == bool else after, 2600)[0], d

        self.tasks.start(work, on_done=self._loaded, on_failed=lambda m: self.info.setText(m))

    def _loaded(self, res):
        before, after, dpi = res
        self.before.set_pixmap(np_to_pixmap(before))
        self.after.set_pixmap(np_to_pixmap(after))
        s = self.page.scan()
        self.info.setText(f"{self.page.mode.label} · {dpi:.0f} DPI · deskew {s.skew_angle:+.1f}°")

    def _mode_changed(self):
        self.page.mode = ScanMode(self.mode.currentData())
        if self.on_mode_changed:
            self.on_mode_changed(self.page)
        self._load()


# --------------------------------------------------------------------------
class FinalPreviewDialog(QDialog):
    """Page-by-page view of the final PDF at real zoom levels."""

    def __init__(self, title: str, pdf_data: bytes, tasks: TaskManager, parent=None):
        super().__init__(parent)
        self.setWindowTitle(f"Final file - {title}")
        self.data, self.tasks = pdf_data, tasks
        self.n = pdf_io.pdf_bytes_page_count(pdf_data)
        self.page = 0
        self.view = ZoomImage()
        self.view.set_fit(False)
        self.zoom = QComboBox()
        for z in (50, 75, 100, 125, 150, 200):
            self.zoom.addItem(f"{z}%", z)
        self.zoom.setCurrentIndex(2)
        self.zoom.currentIndexChanged.connect(self._render)
        self.prev = QPushButton("◀ Prev")
        self.next = QPushButton("Next ▶")
        self.prev.clicked.connect(lambda: self._go(-1))
        self.next.clicked.connect(lambda: self._go(1))
        self.lbl = QLabel()
        top = QHBoxLayout()
        top.addWidget(self.prev)
        top.addWidget(self.lbl)
        top.addWidget(self.next)
        top.addStretch(1)
        top.addWidget(QLabel(f"{human_size(len(pdf_data))} · Zoom:"))
        top.addWidget(self.zoom)
        close = QDialogButtonBox(QDialogButtonBox.StandardButton.Close)
        close.rejected.connect(self.reject)
        lay = QVBoxLayout(self)
        lay.addLayout(top)
        lay.addWidget(self.view, 1)
        lay.addWidget(close)
        self.resize(1000, 900)
        self._render()

    def _go(self, d):
        self.page = min(max(0, self.page + d), self.n - 1)
        self._render()

    def _render(self):
        self.lbl.setText(f"Page {self.page + 1} / {self.n}")
        self.prev.setEnabled(self.page > 0)
        self.next.setEnabled(self.page < self.n - 1)
        # 100% zoom = how a PDF viewer shows it on a 96-DPI screen
        dpi = 96 * self.zoom.currentData() / 100
        img = pdf_io.render_pdf_bytes_page(self.data, self.page, dpi)
        self.view.set_pixmap(np_to_pixmap(img))


# --------------------------------------------------------------------------
class DropPagesDialog(QDialog):
    """Let the user choose pages to drop when the target can't be reached."""

    def __init__(self, pages: list[PageItem], page_sizes: list[int], thumbs: dict, parent=None):
        super().__init__(parent)
        self.setWindowTitle("Choose pages to drop")
        self.list = QListWidget()
        self.list.setIconSize(QSize(90, 120))
        for i, (p, sz) in enumerate(zip(pages, page_sizes)):
            it = QListWidgetItem(f"Page {i + 1}  ·  {p.mode.label}  ·  ~{human_size(sz)}")
            it.setFlags(it.flags() | Qt.ItemFlag.ItemIsUserCheckable)
            it.setCheckState(Qt.CheckState.Unchecked)
            if p.id in thumbs:
                it.setIcon(thumbs[p.id])
            it.setData(Qt.ItemDataRole.UserRole, i)
            self.list.addItem(it)
        bb = QDialogButtonBox(QDialogButtonBox.StandardButton.Ok | QDialogButtonBox.StandardButton.Cancel)
        bb.button(QDialogButtonBox.StandardButton.Ok).setText("Drop checked pages && retry")
        bb.accepted.connect(self._ok)
        bb.rejected.connect(self.reject)
        lay = QVBoxLayout(self)
        lay.addWidget(QLabel("Tick the pages to leave out (sizes are at the smallest readable settings):"))
        lay.addWidget(self.list, 1)
        lay.addWidget(bb)
        self.resize(480, 600)

    def dropped(self) -> list[int]:
        return [self.list.item(i).data(Qt.ItemDataRole.UserRole) for i in range(self.list.count())
                if self.list.item(i).checkState() == Qt.CheckState.Checked]

    def _ok(self):
        if len(self.dropped()) >= self.list.count():
            QMessageBox.warning(self, "Drop pages", "At least one page must remain.")
            return
        self.accept()
