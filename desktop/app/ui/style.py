"""One shared look for every screen + small reusable widgets."""
from __future__ import annotations

import os

from PySide6.QtCore import QSize, Qt, QUrl, Signal
from PySide6.QtGui import QDesktopServices
from PySide6.QtWidgets import (QAbstractItemView, QFrame, QHBoxLayout, QLabel, QListView,
                               QListWidget, QListWidgetItem, QProgressBar, QPushButton, QVBoxLayout,
                               QWidget)

from .. import pdf_io

BRAND = "#1F6FEB"
ACCENT = "#00B894"

QSS = f"""
QWidget {{ font-size: 13px; }}
QMainWindow, QStackedWidget > QWidget {{ background: #F5F7FB; }}
#ToolHeader {{ background: white; border-bottom: 1px solid #E1E6EF; }}
#ToolTitle {{ font-size: 20px; font-weight: 600; color: #1B2333; }}
#ToolSubtitle {{ color: #5B6577; }}
QPushButton {{ padding: 6px 14px; border-radius: 6px; border: 1px solid #C9D2E0; background: white; }}
QPushButton:hover {{ border-color: {BRAND}; }}
QPushButton:disabled {{ color: #A0A8B5; background: #F0F2F6; }}
QPushButton#Primary {{ background: {BRAND}; color: white; border: none; font-weight: 600; padding: 9px 22px; }}
QPushButton#Primary:hover {{ background: #1A5FCC; }}
QPushButton#Primary:disabled {{ background: #9DB9EE; }}
QPushButton#Home {{ border: none; color: {BRAND}; font-weight: 600; background: transparent; }}
QFrame#Card, QPushButton#ToolCard {{ background: white; border: 1px solid #E1E6EF; border-radius: 12px; }}
QPushButton#ToolCard {{ text-align: left; padding: 18px; }}
QPushButton#ToolCard:hover {{ border: 2px solid {BRAND}; }}
QLineEdit, QComboBox, QSpinBox, QDoubleSpinBox, QPlainTextEdit, QTextEdit {{
    padding: 5px; border: 1px solid #C9D2E0; border-radius: 6px; background: white; }}
QLineEdit#Search {{ font-size: 16px; padding: 10px 14px; border-radius: 22px; }}
QListWidget, QTableWidget {{ background: white; border: 1px solid #E1E6EF; border-radius: 8px; }}
QProgressBar {{ border: none; background: #E6EAF2; border-radius: 4px; height: 8px; }}
QProgressBar::chunk {{ background: {BRAND}; border-radius: 4px; }}
QTabBar::tab {{ padding: 8px 18px; }}
QTabBar::tab:selected {{ color: {BRAND}; font-weight: 600; border-bottom: 2px solid {BRAND}; }}
QLabel#Error {{ color: #C62828; }}
QLabel#Ok {{ color: #1A7F37; }}
QLabel#Muted {{ color: #6B7385; }}
"""


def primary(text: str) -> QPushButton:
    b = QPushButton(text)
    b.setObjectName("Primary")
    return b


def muted(text: str = "") -> QLabel:
    l = QLabel(text)
    l.setObjectName("Muted")
    l.setWordWrap(True)
    return l


def open_path(path: str) -> None:
    QDesktopServices.openUrl(QUrl.fromLocalFile(path))


def open_folder(path: str) -> None:
    open_path(path if os.path.isdir(path) else os.path.dirname(path))


class ToolHeader(QWidget):
    """'← Home' + title + subtitle, at the top of every tool screen."""
    home = Signal()

    def __init__(self, title: str, subtitle: str = ""):
        super().__init__()
        self.setObjectName("ToolHeader")
        self.setAttribute(Qt.WidgetAttribute.WA_StyledBackground, True)
        lay = QHBoxLayout(self)
        lay.setContentsMargins(12, 8, 16, 8)
        b = QPushButton("← Home")
        b.setObjectName("Home")
        b.setCursor(Qt.CursorShape.PointingHandCursor)
        b.clicked.connect(self.home.emit)
        lay.addWidget(b)
        col = QVBoxLayout()
        t = QLabel(title)
        t.setObjectName("ToolTitle")
        col.addWidget(t)
        if subtitle:
            s = QLabel(subtitle)
            s.setObjectName("ToolSubtitle")
            col.addWidget(s)
        lay.addLayout(col, 1)
        self.right = QHBoxLayout()
        lay.addLayout(self.right)


class TaskBar(QWidget):
    """Progress bar + status + Cancel, shared by all screens."""
    cancel = Signal()

    def __init__(self):
        super().__init__()
        lay = QHBoxLayout(self)
        lay.setContentsMargins(0, 0, 0, 0)
        col = QVBoxLayout()
        self.bar = QProgressBar()
        self.bar.setRange(0, 1000)
        self.bar.setTextVisible(False)
        self.label = muted("")
        col.addWidget(self.bar)
        col.addWidget(self.label)
        lay.addLayout(col, 1)
        self.cancel_btn = QPushButton("Cancel")
        self.cancel_btn.clicked.connect(self.cancel.emit)
        self.cancel_btn.setEnabled(False)
        lay.addWidget(self.cancel_btn)

    def progress(self, frac: float, msg: str) -> None:
        self.bar.setValue(int(max(0.0, min(1.0, frac)) * 1000))
        self.label.setText(msg)

    def busy(self, on: bool, msg: str | None = None) -> None:
        self.cancel_btn.setEnabled(on)
        if msg is not None:
            self.label.setText(msg)
        if not on:
            self.bar.setValue(1000 if self.bar.value() else 0)


class FileList(QListWidget):
    """A list of input files that accepts drops and can be reordered."""
    changed = Signal()

    def __init__(self, exts: set[str] | None = None, placeholder: str = "Drop files here or click Add"):
        super().__init__()
        self.exts = exts
        self.placeholder = placeholder
        self.setAcceptDrops(True)
        self.setDragDropMode(QAbstractItemView.DragDropMode.InternalMove)
        self.setSelectionMode(QAbstractItemView.SelectionMode.ExtendedSelection)
        self.model().rowsMoved.connect(lambda *_: self.changed.emit())

    def accepts(self, path: str) -> bool:
        return os.path.isfile(path) and (self.exts is None or os.path.splitext(path)[1].lower() in self.exts)

    def add(self, paths: list[str]) -> int:
        have = set(self.paths())
        n = 0
        for p in paths:
            if self.accepts(p) and p not in have:
                it = QListWidgetItem(f"{os.path.basename(p)}    ({_human(os.path.getsize(p))})")
                it.setData(Qt.ItemDataRole.UserRole, p)
                it.setToolTip(p)
                self.addItem(it)
                n += 1
        if n:
            self.changed.emit()
        return n

    def paths(self) -> list[str]:
        return [self.item(i).data(Qt.ItemDataRole.UserRole) for i in range(self.count())]

    def remove_selected(self) -> None:
        for it in self.selectedItems():
            self.takeItem(self.row(it))
        self.changed.emit()

    def dragEnterEvent(self, e):
        if e.mimeData().hasUrls() or e.source() is self:
            e.acceptProposedAction()

    def dragMoveEvent(self, e):
        if e.mimeData().hasUrls() or e.source() is self:
            e.acceptProposedAction()

    def dropEvent(self, e):
        if e.mimeData().hasUrls() and e.source() is not self:
            files = []
            for u in e.mimeData().urls():
                p = u.toLocalFile()
                if os.path.isdir(p):
                    files += [os.path.join(p, f) for f in sorted(os.listdir(p))]
                else:
                    files.append(p)
            self.add(files)
            e.acceptProposedAction()
        else:
            super().dropEvent(e)

    def paintEvent(self, e):
        super().paintEvent(e)
        if self.count() == 0:
            from PySide6.QtGui import QPainter
            p = QPainter(self.viewport())
            p.setPen(Qt.GlobalColor.gray)
            p.drawText(self.viewport().rect(), Qt.AlignmentFlag.AlignCenter, self.placeholder)


class ThumbGrid(QListWidget):
    """Numbered page thumbnails; drag to reorder."""
    reordered = Signal()

    def __init__(self, icon=QSize(120, 156)):
        super().__init__()
        self.setViewMode(QListView.ViewMode.IconMode)
        self.setIconSize(icon)
        self.setGridSize(QSize(icon.width() + 26, icon.height() + 44))
        self.setResizeMode(QListView.ResizeMode.Adjust)
        self.setMovement(QListView.Movement.Snap)
        self.setSelectionMode(QAbstractItemView.SelectionMode.ExtendedSelection)
        self.setDragDropMode(QAbstractItemView.DragDropMode.InternalMove)
        self.setDefaultDropAction(Qt.DropAction.MoveAction)
        self.setWordWrap(True)
        self.setUniformItemSizes(False)
        self.model().rowsInserted.connect(self._size_new)

    def _size_new(self, parent, first, last):
        """Every item gets the full cell size (an empty first item must not
        shrink the rest)."""
        g = self.gridSize()
        for r in range(first, last + 1):
            it = self.item(r)
            if it is not None:
                it.setSizeHint(QSize(g.width() - 6, g.height() - 6))

    def dropEvent(self, e):
        if e.source() is not self:
            e.ignore()
            return
        pos = e.position().toPoint()
        idx = self.indexAt(pos)
        target = self.count() if not idx.isValid() else idx.row()
        if idx.isValid() and pos.x() > self.visualRect(idx).center().x():
            target += 1
        rows = sorted({i.row() for i in self.selectedIndexes()})
        if not rows:
            return
        items = [self.takeItem(r) for r in reversed(rows)][::-1]
        target -= sum(1 for r in rows if r < target)
        for k, it in enumerate(items):
            self.insertItem(target + k, it)
            it.setSelected(True)
        e.setDropAction(Qt.DropAction.CopyAction)
        e.accept()
        self.reordered.emit()

    def keys(self) -> list:
        return [self.item(i).data(Qt.ItemDataRole.UserRole) for i in range(self.count())]

    def selected_keys(self) -> list:
        return [it.data(Qt.ItemDataRole.UserRole) for it in self.selectedItems()]


class Card(QFrame):
    def __init__(self):
        super().__init__()
        self.setObjectName("Card")
        self.lay = QVBoxLayout(self)
        self.lay.setContentsMargins(14, 10, 14, 10)


def _human(n: float) -> str:
    n = float(n)
    if n < 1024:
        return f"{n:.0f} B"
    if n < 1024 * 1024:
        return f"{n / 1024:.1f} KB"
    return f"{n / 1024 / 1024:.2f} MB"


human = _human
PDF_EXTS = {".pdf"}
IMAGE_EXTS = set(pdf_io.IMAGE_EXTS)
