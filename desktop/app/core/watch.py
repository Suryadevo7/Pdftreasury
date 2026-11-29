"""Continuous capture: watch a folder (e.g. a phone-sync folder) and report
every new image once it has finished being written."""
from __future__ import annotations

import os
import threading
import time
from typing import Callable

from watchdog.events import FileSystemEventHandler
from watchdog.observers import Observer
from watchdog.observers.polling import PollingObserver

from .pdf_io import IMAGE_EXTS


class FolderWatcher:
    """Calls on_new(path) for each new image file in `folder`, in creation order.

    Files are reported only after their size has stopped changing (sync apps
    write files gradually). Images already in the folder when watching starts
    are ignored."""

    def __init__(self, folder: str, on_new: Callable[[str], None], settle: float = 0.6,
                 polling: bool = False):
        self.folder = os.path.abspath(folder)
        self.on_new = on_new
        self.settle = settle
        self._seen = {os.path.join(self.folder, f) for f in os.listdir(self.folder)}
        self._queue: list[str] = []
        self._cv = threading.Condition()
        self._stop = threading.Event()
        handler = _Handler(self._enqueue)
        # network / synced folders don't always deliver native events
        self._observer = PollingObserver(timeout=1) if polling else Observer()
        self._observer.schedule(handler, self.folder, recursive=False)
        self._worker = threading.Thread(target=self._run, daemon=True, name="folder-watch")

    def start(self) -> "FolderWatcher":
        self._observer.start()
        self._worker.start()
        return self

    def stop(self) -> None:
        self._stop.set()
        with self._cv:
            self._cv.notify_all()
        self._observer.stop()
        self._observer.join(timeout=3)

    def _enqueue(self, path: str) -> None:
        path = os.path.abspath(path)
        if os.path.splitext(path)[1].lower() not in IMAGE_EXTS:
            return
        if os.path.basename(path).startswith((".", "~")):
            return
        with self._cv:
            if path in self._seen:
                return
            self._seen.add(path)
            self._queue.append(path)
            self._cv.notify()

    def _stable(self, path: str) -> bool:
        try:
            last = -1
            for _ in range(40):
                size = os.path.getsize(path)
                if size > 0 and size == last:
                    return True
                last = size
                time.sleep(self.settle / 2)
        except OSError:
            return False
        return False

    def _run(self) -> None:
        while not self._stop.is_set():
            with self._cv:
                while not self._queue and not self._stop.is_set():
                    self._cv.wait(0.5)
                if self._stop.is_set():
                    return
                path = self._queue.pop(0)
            if self._stable(path):
                try:
                    self.on_new(path)
                except Exception:
                    pass


class _Handler(FileSystemEventHandler):
    def __init__(self, cb):
        self.cb = cb

    def on_created(self, event):
        if not event.is_directory:
            self.cb(event.src_path)

    def on_moved(self, event):        # "save as tmp, then rename" writers
        if not event.is_directory:
            self.cb(event.dest_path)
