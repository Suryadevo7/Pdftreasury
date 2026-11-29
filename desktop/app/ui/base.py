"""Base class for the tool screens."""
from __future__ import annotations

from PySide6.QtCore import Qt, Signal
from PySide6.QtGui import QKeySequence, QShortcut
from PySide6.QtWidgets import QMessageBox, QVBoxLayout, QWidget

from .style import TaskBar, ToolHeader


class ToolScreen(QWidget):
    """Header with '← Home', a body, and a shared progress/cancel bar.

    run(fn, ...) executes fn(progress=, cancel=) in a worker thread and calls
    on_done(result) on the GUI thread; only one job per screen at a time."""
    home = Signal()
    key = ""
    title = ""
    subtitle = ""

    def __init__(self, win):
        super().__init__()
        self.win = win
        self.task = None
        outer = QVBoxLayout(self)
        outer.setContentsMargins(0, 0, 0, 0)
        outer.setSpacing(0)
        self.header = ToolHeader(self.title, self.subtitle)
        self.header.home.connect(self.go_home)
        self.setFocusPolicy(Qt.FocusPolicy.StrongFocus)
        for keys in ("Alt+Home", "Alt+Left"):        # keyboard "← Home", scoped to this screen
            sc = QShortcut(QKeySequence(keys), self, activated=self.go_home)
            sc.setContext(Qt.ShortcutContext.WidgetWithChildrenShortcut)
        outer.addWidget(self.header)
        self.body = QWidget()
        self.lay = QVBoxLayout(self.body)
        self.lay.setContentsMargins(20, 14, 20, 10)
        outer.addWidget(self.body, 1)
        self.taskbar = TaskBar()
        self.taskbar.cancel.connect(self.cancel)
        wrap = QWidget()
        wl = QVBoxLayout(wrap)
        wl.setContentsMargins(20, 0, 20, 12)
        wl.addWidget(self.taskbar)
        outer.addWidget(wrap)

    @property
    def settings(self):
        return self.win.settings

    @property
    def running(self) -> bool:
        return self.task is not None

    def go_home(self):
        self.home.emit()

    def run(self, fn, *args, on_done=None, busy_msg="Working…", on_progress=None, **kwargs):
        if self.task is not None:
            return None
        self.set_busy(True)
        self.taskbar.busy(True, busy_msg)
        self.taskbar.progress(0, busy_msg)

        def done(res):
            self.task = None
            self.taskbar.busy(False)
            self.set_busy(False)
            if on_done:
                on_done(res)

        def failed(msg):
            self.task = None
            self.taskbar.busy(False, f"Error: {msg}")
            self.set_busy(False)
            QMessageBox.warning(self, self.title, msg)

        def cancelled():
            self.task = None
            self.taskbar.busy(False, "Cancelled.")
            self.taskbar.progress(0, "Cancelled.")
            self.set_busy(False)

        def prog(f, m):
            self.taskbar.progress(f, m)
            if on_progress:
                on_progress(f, m)

        self.task = self.win.tasks.start(fn, *args, on_done=done, on_failed=failed,
                                         on_progress=prog, on_cancelled=cancelled, **kwargs)
        return self.task

    def cancel(self):
        if self.task is not None:
            self.task.cancel()

    def set_busy(self, on: bool) -> None:
        """Override to disable inputs while a job runs."""

    def open_path(self, path: str) -> None:
        """Called when a recent file of this tool is opened from Home."""
