"""ScanPress main window: Home + the five tool screens."""
from __future__ import annotations

import os
import sys

from PySide6.QtGui import QIcon
from PySide6.QtWidgets import QApplication, QMainWindow, QMessageBox, QStackedWidget

from ..config import APP_NAME, APP_VERSION, Settings
from .compress_screen import CompressScreen
from .convert_screen import ConvertScreen
from .dialogs import SettingsDialog
from .home import HomeScreen
from .pdftools_screen import PdfToolsScreen
from .qt_utils import TaskManager
from .scan_screen import ScanScreen
from .style import QSS
from .translate_screen import TranslateScreen


def resource_path(rel: str) -> str:
    base = getattr(sys, "_MEIPASS", os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..")))
    return os.path.join(base, rel)


class MainWindow(QMainWindow):
    def __init__(self):
        super().__init__()
        self.setWindowTitle(f"{APP_NAME} — PDF tools")
        icon = resource_path(os.path.join("assets", "scanpress.png"))
        if os.path.exists(icon):
            self.setWindowIcon(QIcon(icon))
        self.settings = Settings.load()
        self.settings.apply_paths()
        self.tasks = TaskManager(self)
        self.stack = QStackedWidget()
        self.setCentralWidget(self.stack)
        self.home = HomeScreen()
        self.home.open_tool.connect(self.show_tool)
        self.home.resume.connect(self.resume_session)
        self.home.open_recent.connect(self.open_recent)
        self.home.settings.connect(self.open_settings)
        self.stack.addWidget(self.home)
        self.screens = {}
        for cls in (CompressScreen, PdfToolsScreen, ScanScreen, ConvertScreen, TranslateScreen):
            scr = cls(self)
            scr.home.connect(self.show_home)
            self.screens[scr.key] = scr
            self.stack.addWidget(scr)
        self.setAcceptDrops(True)
        self.resize(1200, 860)
        self.show_home()

    # ---- navigation -----------------------------------------------------------
    def show_home(self):
        self.home.set_recent(self.settings.recent, bool(self.settings.last_session and
                                                         os.path.exists(self.settings.last_session)))
        self.stack.setCurrentWidget(self.home)
        self.home.search.clear()
        self.home.search.setFocus()

    def show_tool(self, key: str):
        self.stack.setCurrentWidget(self.screens[key])
        self.screens[key].setFocus()
        return self.screens[key]

    def current_tool(self):
        w = self.stack.currentWidget()
        return w if w is not self.home else None

    def resume_session(self):
        path = self.settings.last_session
        if not path or not os.path.exists(path):
            QMessageBox.information(self, APP_NAME, "There is no previous Scan & Compress session to resume.")
            return
        scr = self.show_tool("scan")
        if not scr.session or scr.session.path != path:
            scr.open_session(path)

    def open_recent(self, path: str, tool: str):
        if tool == "scan" and path.endswith(".scanpress"):
            self.show_tool("scan").open_session(path)
            return
        from .style import open_path
        open_path(path)

    def open_settings(self):
        dlg = SettingsDialog(self.settings, self)
        if dlg.exec():
            dlg.apply().save()
            self.screens["translate"].refresh_engine()
            self.screens["convert"]._lo_status()

    # ---- drag & drop anywhere ----------------------------------------------------
    def dragEnterEvent(self, e):
        if e.mimeData().hasUrls():
            e.acceptProposedAction()

    def dropEvent(self, e):
        files = [u.toLocalFile() for u in e.mimeData().urls() if u.toLocalFile()]
        tool = self.current_tool()
        if tool is None:            # dropped on Home: pick the obvious tool
            exts = {os.path.splitext(f)[1].lower() for f in files}
            key = "compress" if exts == {".pdf"} else ("scan" if exts <= {".jpg", ".jpeg", ".png", ".heic", ".heif",
                                                                           ".tif", ".tiff", ".webp", ".bmp"} else "convert")
            tool = self.show_tool(key)
        for f in files:
            tool.open_path(f)

    def closeEvent(self, e):
        for scr in self.screens.values():
            if scr.key == "scan":
                scr.stop_watch()
        self.tasks.cancel_all()
        self.tasks.wait(3000)
        self.settings.save()
        super().closeEvent(e)


def run_gui(argv: list[str]) -> int:
    QApplication.setApplicationName(APP_NAME)
    QApplication.setApplicationVersion(APP_VERSION)
    app = QApplication.instance() or QApplication(sys.argv[:1])
    app.setStyle("Fusion")
    app.setStyleSheet(QSS)
    w = MainWindow()
    w.show()
    w.raise_()
    w.activateWindow()          # keyboard shortcuts need an active window
    files = [a for a in argv if not a.startswith("-") and os.path.exists(a)]
    if files:
        exts = {os.path.splitext(f)[1].lower() for f in files}
        tool = w.show_tool("scan" if exts - {".pdf"} or any(f.endswith(".scanpress") for f in files) else "compress")
        for f in files:
            tool.open_path(f)
    return app.exec()
