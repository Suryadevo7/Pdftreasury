"""Qt helpers: NumPy <-> QImage and a background-task runner."""
from __future__ import annotations

import threading
import traceback

import numpy as np
from PySide6.QtCore import QObject, Signal
from PySide6.QtGui import QImage, QPixmap

from ..scanner import to_display


def np_to_qimage(img: np.ndarray) -> QImage:
    """uint8 gray/RGB or bool array -> deep-copied QImage (safe in any thread)."""
    rgb = to_display(img)
    h, w = rgb.shape[:2]
    q = QImage(rgb.data, w, h, 3 * w, QImage.Format.Format_RGB888)
    return q.copy()


def np_to_pixmap(img: np.ndarray) -> QPixmap:
    return QPixmap.fromImage(np_to_qimage(img))


class _Bridge(QObject):
    """Lives in the GUI thread; worker threads emit through it, so every
    callback is delivered (queued) on the GUI thread."""
    progress = Signal(int, float, str)
    done = Signal(int, object)
    failed = Signal(int, str)
    cancelled = Signal(int)


class Task:
    """Handle for a background job started by TaskManager.start()."""

    def __init__(self, tid: int, fn, args, kwargs):
        self.id, self.fn, self.args, self.kwargs = tid, fn, args, kwargs
        self._cancel = threading.Event()
        self.callbacks: dict[str, object] = {}

    def cancel(self):
        self._cancel.set()

    def is_cancelled(self) -> bool:
        return self._cancel.is_set()


class TaskManager(QObject):
    """Runs fn(*args, progress=cb, cancel=cb, **kw) in a worker thread.

    on_progress(frac, msg) / on_done(result) / on_failed(msg) / on_cancelled()
    are always called on the GUI thread.
    """

    def __init__(self, parent=None):
        super().__init__(parent)
        self._bridge = _Bridge(self)
        self._bridge.progress.connect(self._on_progress)
        self._bridge.done.connect(self._on_done)
        self._bridge.failed.connect(self._on_failed)
        self._bridge.cancelled.connect(self._on_cancelled)
        self._tasks: dict[int, Task] = {}
        self._threads: dict[int, threading.Thread] = {}
        self._next = 1

    def start(self, fn, *args, on_done=None, on_failed=None, on_progress=None,
              on_cancelled=None, **kwargs) -> Task:
        tid = self._next
        self._next += 1
        t = Task(tid, fn, args, kwargs)
        t.callbacks = {"done": on_done, "failed": on_failed, "progress": on_progress,
                       "cancelled": on_cancelled}
        self._tasks[tid] = t
        th = threading.Thread(target=self._run, args=(t,), daemon=True, name=f"task-{tid}")
        self._threads[tid] = th
        th.start()
        return t

    def _run(self, t: Task):
        from ..compressor import Cancelled
        b = self._bridge
        try:
            res = t.fn(*t.args, progress=lambda f, m: b.progress.emit(t.id, float(f), str(m)),
                       cancel=t._cancel.is_set, **t.kwargs)
        except Cancelled:
            b.cancelled.emit(t.id)
        except Exception as e:  # report to the GUI instead of crashing
            traceback.print_exc()
            b.failed.emit(t.id, f"{type(e).__name__}: {e}")
        else:
            if t._cancel.is_set():
                b.cancelled.emit(t.id)
            else:
                b.done.emit(t.id, res)

    def _cb(self, tid, name, *args, final=False):
        t = self._tasks.get(tid)
        if final:
            self._tasks.pop(tid, None)
            self._threads.pop(tid, None)
        if t and t.callbacks.get(name):
            t.callbacks[name](*args)

    def _on_progress(self, tid, frac, msg):
        self._cb(tid, "progress", frac, msg)

    def _on_done(self, tid, res):
        self._cb(tid, "done", res, final=True)

    def _on_failed(self, tid, msg):
        self._cb(tid, "failed", msg, final=True)

    def _on_cancelled(self, tid):
        self._cb(tid, "cancelled", final=True)

    def busy(self) -> bool:
        return bool(self._tasks)

    def cancel_all(self):
        for t in list(self._tasks.values()):
            t.cancel()

    def wait(self, ms: int = 5000):
        import time
        end = time.time() + ms / 1000
        for th in list(self._threads.values()):
            th.join(max(0.0, end - time.time()))


def human_size(n: int | float) -> str:
    n = float(n)
    if n < 1024:
        return f"{n:.0f} B"
    if n < 1024 * 1024:
        return f"{n / 1024:.1f} KB"
    return f"{n / 1024 / 1024:.2f} MB"
