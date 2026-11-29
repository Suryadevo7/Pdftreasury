"""Book mode: an unlimited, disk-backed scan session.

A session is a project file  ``MyBook.scanpress``  (JSON) plus a folder
``MyBook.scanpress.d/`` next to it holding:

    sources/   copies of every photo / PDF the user added (re-scan source)
    pages/     the processed 300-DPI scan of each page (lossless PNG)
    thumbs/    small JPEG thumbnails for the page grid

Every change is saved immediately (atomic JSON write), so the app can be
closed at any time and the book continued later. Pages live on disk; only
the page currently being processed is held in memory, so 200+ page books
work in a small amount of RAM. Finishing compresses all pages into ONE PDF
with either a total size target or a per-page budget.
"""
from __future__ import annotations

import concurrent.futures as cf
import json
import multiprocessing
import os
import shutil
import threading
import time
import uuid
from dataclasses import asdict, dataclass, field
from typing import Callable

import cv2
import numpy as np

from . import bookspread, pdf_io
from .compressor import (KB, Cancelled, CompressSettings, _verify_bilevel, encode_ccitt_g4,
                         encode_jbig2, encode_jpeg, first_true, search_dpi_quality)
from .pdf_io import EncodedPage, build_pdf
from .scanner import (BASE_DPI, ScanMode, ScanResult, detect_document_corners, photo_to_page,
                      resize_max, rotate90, scan_page)

Progress = Callable[[float, str], None]
PROJECT_EXT = ".scanpress"
VERSION = 1
PAGE_OVERHEAD = 420      # bytes of PDF structure per page (page dict, content, image dict)


@dataclass
class BookPage:
    id: str
    source: str                    # path relative to the data folder
    kind: str                      # "pdf" | "image"
    index: int = 0                 # page index inside a PDF source
    half: str | None = None        # "L" / "R" for open-book spreads
    mode: str = ScanMode.BW.value
    rotation: int = 0              # clockwise quarter turns
    corners: list | None = None    # photo corners (full-res photo pixels)
    corners_auto: bool = True
    status: str = "pending"        # pending | scanned | error
    error: str = ""
    dpi: float = 0.0
    size_pt: list | None = None    # page size before rotation
    processed: str = ""            # pages/<id>.png
    thumb: str = ""                # thumbs/<id>.jpg
    key: str = ""                  # settings that produced `processed`

    def scan_key(self) -> str:
        c = None if self.corners is None else [round(v, 1) for p in self.corners for v in p]
        return json.dumps([self.mode, self.half, c])

    @property
    def stale(self) -> bool:
        return self.status != "scanned" or self.key != self.scan_key()

    def size_after_rotation(self) -> tuple[float, float]:
        w, h = self.size_pt or (612, 792)
        return (h, w) if self.rotation % 2 else (w, h)


@dataclass
class BookResult:
    status: str                    # "ok" | "too_large"
    data: bytes
    budget: str                    # "total" | "per_page"
    target_bytes: int
    bw_dpi: int | None = None
    lossy_dpi: int | None = None
    quality: int | None = None
    page_sizes: list[int] = field(default_factory=list)
    over_budget: list[int] = field(default_factory=list)   # page numbers (1-based)

    @property
    def size(self) -> int:
        return len(self.data)

    @property
    def ok(self) -> bool:
        return self.status == "ok"

    @property
    def min_size_kb(self) -> float:
        return self.size / KB

    def summary(self) -> str:
        if self.budget == "per_page":
            return f"{len(self.page_sizes)} pages, largest page {max(self.page_sizes) / KB:.0f} KB"
        parts = []
        if self.bw_dpi:
            parts.append(f"text {self.bw_dpi} DPI")
        if self.lossy_dpi:
            parts.append(f"images {self.lossy_dpi} DPI q{self.quality}")
        return ", ".join(parts)


# --------------------------------------------------------------------------
# Image producing helpers (module level: also used in worker processes)
# --------------------------------------------------------------------------
def raw_page(data_dir: str, p: BookPage) -> tuple[np.ndarray, float, tuple[float, float]]:
    """The unprocessed page image (RGB) at <= 300 DPI, before rotation."""
    src = os.path.join(data_dir, p.source)
    if p.kind == "pdf":
        return pdf_io.render_pdf_page(src, p.index, BASE_DPI)
    photo = pdf_io.load_image(src)
    if p.corners is not None:
        corners = np.array(p.corners, np.float32)
    elif p.corners_auto:
        corners, found = detect_document_corners(photo)
        corners = corners if found else None
    else:
        corners = None
    if p.half:
        # open book: flatten the whole spread first, then split at the spine
        from .scanner import warp_document
        spread = warp_document(photo, corners) if corners is not None else photo
        left, right, _ = bookspread.split_spread(spread)
        img = left if p.half == "L" else right
        img = bookspread.lighten_gutter(bookspread.dewarp(img), p.half)
        img, dpi = photo_to_page(img, None)
    else:
        img, dpi = photo_to_page(photo, corners)
    h, w = img.shape[:2]
    return img, dpi, pdf_io.photo_page_size_pt(w, h, dpi)


def load_scan(data_dir: str, p: BookPage) -> ScanResult:
    img = cv2.imread(os.path.join(data_dir, p.processed), cv2.IMREAD_UNCHANGED)
    if img is None:
        raise FileNotFoundError(p.processed)
    if img.ndim == 3:
        img = cv2.cvtColor(img, cv2.COLOR_BGR2RGB)
    return ScanResult(img, ScanMode(p.mode), p.dpi)


@dataclass
class _Job:
    """Everything a worker process needs to encode one page."""
    png: str
    mode: str
    dpi: float
    rotation: int
    size_pt: tuple[float, float]
    use_jbig2: bool


def _render(job: _Job, dpi: float) -> np.ndarray:
    img = cv2.imread(job.png, cv2.IMREAD_UNCHANGED)
    if img.ndim == 3:
        img = cv2.cvtColor(img, cv2.COLOR_BGR2RGB)
    return rotate90(ScanResult(img, ScanMode(job.mode), job.dpi).render(min(dpi, job.dpi)), job.rotation)


def _encode(job: _Job, dpi: float, q: int | None, verify: bool = False, img=None) -> EncodedPage:
    d = min(dpi, job.dpi)
    img = _render(job, d) if img is None else img
    h, w = img.shape[:2]
    pw, ph = job.size_pt
    if job.mode == ScanMode.BW.value:
        ep = EncodedPage("ccitt", encode_ccitt_g4(img), w, h, "gray", pw, ph, d)
        if job.use_jbig2:
            jb = encode_jbig2(img)
            if jb and len(jb) < len(ep.data):
                cand = EncodedPage("jbig2", jb, w, h, "gray", pw, ph, d)
                if not verify or _verify_bilevel(cand, img):
                    ep = cand
        return ep
    return EncodedPage("jpeg", encode_jpeg(img, q), w, h, "rgb" if img.ndim == 3 else "gray",
                       pw, ph, d, q)


def _encode_task(args):
    job, dpi, q, verify = args
    return _encode(job, dpi, q, verify)


def _best_page_task(args):
    """Per-page budget: highest DPI (and quality) for this page that fits."""
    job, budget, dpis, qmin, qmax = args
    cache = {}

    def enc(d, q):
        k = (min(d, job.dpi), q)
        if k not in cache:
            cache[k] = _encode(job, d, q)
        return cache[k]

    if job.mode == ScanMode.BW.value:
        i = first_true(lambda k: enc(dpis[k], None).nbytes <= budget, len(dpis))
        d, q = (dpis[i], None) if i is not None else (dpis[-1], None)
    else:
        found = search_dpi_quality(lambda d, q: enc(d, q).nbytes <= budget, dpis, qmin, qmax)
        d, q = found if found else (dpis[-1], qmin)
    ep = _encode(job, d, q, verify=True)
    return ep, ep.nbytes <= budget


# --------------------------------------------------------------------------
# The session
# --------------------------------------------------------------------------
def _atomic_write(path: str, text: str) -> None:
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        f.write(text)
    os.replace(tmp, path)


class BookSession:
    def __init__(self, path: str):
        if not path.endswith(PROJECT_EXT):
            path += PROJECT_EXT
        self.path = os.path.abspath(path)
        self.data_dir = self.path + ".d"
        self.pages: list[BookPage] = []
        self.title = os.path.splitext(os.path.basename(self.path))[0]
        self.default_mode = ScanMode.BW.value
        self.two_per_photo = False
        self.budget = "total"          # or "per_page"
        self.target_kb = 100.0
        self.created = time.time()
        self.modified = self.created
        self._lock = threading.RLock()

    # ---- persistence ------------------------------------------------------
    @classmethod
    def create(cls, path: str, **settings) -> "BookSession":
        s = cls(path)
        for k, v in settings.items():
            setattr(s, k, v)
        for sub in ("sources", "pages", "thumbs"):
            os.makedirs(os.path.join(s.data_dir, sub), exist_ok=True)
        s.save()
        return s

    @classmethod
    def open(cls, path: str) -> "BookSession":
        with open(path, encoding="utf-8") as f:
            d = json.load(f)
        s = cls(path)
        for k in ("title", "default_mode", "two_per_photo", "budget", "target_kb", "created", "modified"):
            if k in d:
                setattr(s, k, d[k])
        names = {f.name for f in BookPage.__dataclass_fields__.values()}
        s.pages = [BookPage(**{k: v for k, v in p.items() if k in names}) for p in d.get("pages", [])]
        for sub in ("sources", "pages", "thumbs"):
            os.makedirs(os.path.join(s.data_dir, sub), exist_ok=True)
        # a page interrupted mid-scan is simply scanned again
        for p in s.pages:
            if p.status == "scanned" and not os.path.exists(os.path.join(s.data_dir, p.processed)):
                p.status = "pending"
        return s

    def save(self) -> None:
        with self._lock:
            self.modified = time.time()
            d = {"app": "ScanPress", "version": VERSION, "title": self.title,
                 "default_mode": self.default_mode, "two_per_photo": self.two_per_photo,
                 "budget": self.budget, "target_kb": self.target_kb, "created": self.created,
                 "modified": self.modified, "pages": [asdict(p) for p in self.pages]}
            _atomic_write(self.path, json.dumps(d, indent=1))

    def abs(self, rel: str) -> str:
        return os.path.join(self.data_dir, rel)

    # ---- adding pages (always appended) -------------------------------------
    def _copy_source(self, path: str) -> str:
        ext = os.path.splitext(path)[1].lower()
        rel = os.path.join("sources", f"{uuid.uuid4().hex[:12]}{ext}")
        shutil.copy2(path, self.abs(rel))
        return rel

    def add_files(self, paths: list[str], two_per_photo: bool | None = None,
                  mode: str | None = None) -> list[BookPage]:
        """Append every page of these PDFs / photos to the end of the book."""
        two = self.two_per_photo if two_per_photo is None else two_per_photo
        mode = mode or self.default_mode
        new = []
        for path in paths:
            if not pdf_io.is_supported(path):
                continue
            rel = self._copy_source(path)
            if pdf_io.is_pdf(path):
                n = pdf_io.pdf_page_count(self.abs(rel))
                new += [BookPage(uuid.uuid4().hex[:12], rel, "pdf", i, mode=mode) for i in range(n)]
            elif two:
                new += [BookPage(uuid.uuid4().hex[:12], rel, "image", 0, half=h, mode=mode) for h in "LR"]
            else:
                new.append(BookPage(uuid.uuid4().hex[:12], rel, "image", 0, mode=mode))
        with self._lock:
            self.pages.extend(new)
            self.save()
        return new

    def add_image(self, rgb: np.ndarray, two_per_photo: bool | None = None) -> list[BookPage]:
        """Append a captured frame (webcam). Stored losslessly as PNG."""
        tmp = os.path.join(self.data_dir, f"capture_{uuid.uuid4().hex[:8]}.png")
        cv2.imwrite(tmp, cv2.cvtColor(rgb, cv2.COLOR_RGB2BGR))
        try:
            return self.add_files([tmp], two_per_photo)
        finally:
            os.remove(tmp)

    # ---- editing ----------------------------------------------------------------
    def page(self, pid: str) -> BookPage:
        return next(p for p in self.pages if p.id == pid)

    def reorder(self, ids: list[str]) -> None:
        with self._lock:
            by = {p.id: p for p in self.pages}
            self.pages = [by[i] for i in ids if i in by] + [p for p in self.pages if p.id not in ids]
            self.save()

    def move(self, src: int, dst: int) -> None:
        with self._lock:
            p = self.pages.pop(src)
            self.pages.insert(dst, p)
            self.save()

    def delete(self, ids: set[str]) -> None:
        with self._lock:
            for p in [p for p in self.pages if p.id in ids]:
                for rel in (p.processed, p.thumb):
                    if rel and os.path.exists(self.abs(rel)):
                        os.remove(self.abs(rel))
            self.pages = [p for p in self.pages if p.id not in ids]
            self.save()

    def rotate(self, ids: set[str], quarter_turns: int) -> None:
        with self._lock:
            for p in self.pages:
                if p.id in ids:
                    p.rotation = (p.rotation + quarter_turns) % 4
            self.save()

    def set_mode(self, ids: set[str], mode: str) -> None:
        with self._lock:
            for p in self.pages:
                if p.id in ids and p.mode != mode:
                    p.mode = mode
                    p.status = "pending"
            self.save()

    def set_corners(self, pid: str, corners) -> None:
        with self._lock:
            p = self.page(pid)
            p.corners = None if corners is None else [list(map(float, c)) for c in corners]
            p.corners_auto = corners is None
            p.status = "pending"
            self.save()

    def rescan(self, ids: set[str]) -> None:
        with self._lock:
            for p in self.pages:
                if p.id in ids:
                    p.status = "pending"
            self.save()

    # ---- scanning (pages are processed straight to disk) -------------------------
    def scan_one(self, p: BookPage) -> BookPage:
        try:
            raw, dpi, size = raw_page(self.data_dir, p)
            res = scan_page(raw, ScanMode(p.mode), dpi)
            del raw
            p.processed = os.path.join("pages", f"{p.id}.png")
            base = res.base if res.base.ndim == 2 else cv2.cvtColor(res.base, cv2.COLOR_RGB2BGR)
            cv2.imwrite(self.abs(p.processed), base, [cv2.IMWRITE_PNG_COMPRESSION, 3])
            disp = res.render(min(dpi, 60))
            disp = disp.astype(np.uint8) * 255 if disp.dtype == bool else disp
            if disp.ndim == 3:
                disp = cv2.cvtColor(disp, cv2.COLOR_RGB2BGR)
            p.thumb = os.path.join("thumbs", f"{p.id}.jpg")
            cv2.imwrite(self.abs(p.thumb), resize_max(disp, 300)[0], [cv2.IMWRITE_JPEG_QUALITY, 85])
            p.dpi, p.size_pt = float(dpi), [float(size[0]), float(size[1])]
            p.key, p.status, p.error = p.scan_key(), "scanned", ""
        except Exception as e:  # keep going with the rest of the book
            p.status, p.error = "error", f"{type(e).__name__}: {e}"
        return p

    def pending(self) -> list[BookPage]:
        return [p for p in self.pages if p.stale]

    def scan_pending(self, progress: Progress | None = None, cancel: Callable[[], bool] | None = None,
                     workers: int | None = None, on_page: Callable[[BookPage], None] | None = None) -> int:
        """Scan every page that needs it, a few at a time, saving as we go."""
        todo = self.pending()
        if not todo:
            return 0
        workers = workers or max(1, min(4, (os.cpu_count() or 2)))
        done = 0
        with cf.ThreadPoolExecutor(workers) as ex:
            futures = {}
            it = iter(todo)
            for p in it:                       # bounded queue keeps memory flat
                futures[ex.submit(self.scan_one, p)] = p
                if len(futures) >= workers * 2:
                    break
            while futures:
                fin, _ = cf.wait(futures, return_when=cf.FIRST_COMPLETED)
                for f in fin:
                    p = futures.pop(f)
                    done += 1
                    with self._lock:
                        self.save()
                    if on_page:
                        on_page(p)
                    if progress:
                        n = self.pages.index(p) + 1 if p in self.pages else done
                        progress(done / len(todo), f"Scanned page {n} ({done}/{len(todo)})")
                if cancel and cancel():
                    for f in futures:
                        f.cancel()
                    raise Cancelled()
                for p in it:                   # refill the queue
                    futures[ex.submit(self.scan_one, p)] = p
                    if len(futures) >= workers * 2:
                        break
        return done

    # ---- finishing ----------------------------------------------------------------
    def _jobs(self, use_jbig2: bool) -> list[_Job]:
        return [_Job(self.abs(p.processed), p.mode, p.dpi, p.rotation, p.size_after_rotation(), use_jbig2)
                for p in self.pages]

    def finish(self, target_kb: float | None = None, budget: str | None = None,
               settings: CompressSettings | None = None, progress: Progress | None = None,
               cancel: Callable[[], bool] | None = None, processes: int | None = None) -> BookResult:
        """Build ONE PDF from all pages and compress it automatically.

        budget='total': the whole file <= target. budget='per_page': every
        page <= target. Above the quality floor only; otherwise the result
        is the smallest readable PDF with status 'too_large'."""
        def report(f, m):
            if progress:
                progress(min(1.0, f), m)

        def check():
            if cancel and cancel():
                raise Cancelled()

        budget = budget or self.budget
        target_kb = target_kb or self.target_kb
        if not self.pages:
            raise ValueError("The book has no pages yet")
        if self.pending():
            self.scan_pending(lambda f, m: report(0.3 * f, m), cancel)
        bad = [i + 1 for i, p in enumerate(self.pages) if p.status != "scanned"]
        if bad:
            raise ValueError(f"Page(s) {bad} could not be scanned - rescan or delete them")
        settings = settings or CompressSettings(target_kb=target_kb)
        dpis = settings.dpi_steps()
        qmin, qmax = settings.min_quality, settings.max_quality
        jobs = self._jobs(settings.try_jbig2)
        n = len(jobs)
        target = int(target_kb * KB)
        executor = _executor(n, processes)
        try:
            return self._finish(executor, jobs, budget, target, dpis, qmin, qmax, report, check)
        except cf.process.BrokenProcessPool:
            # worker processes unavailable (locked-down PC, antivirus...): use threads
            executor.shutdown(cancel_futures=True)
            executor = cf.ThreadPoolExecutor(max(1, min(4, os.cpu_count() or 2)))
            return self._finish(executor, jobs, budget, target, dpis, qmin, qmax, report, check)
        finally:
            executor.shutdown(cancel_futures=True)

    def _finish(self, executor, jobs, budget, target, dpis, qmin, qmax, report, check) -> BookResult:
        n = len(jobs)
        if True:
            if budget == "per_page":
                per = target - PAGE_OVERHEAD
                results: list = [None] * n
                futs = {executor.submit(_best_page_task, (j, per, dpis, qmin, qmax)): i
                        for i, j in enumerate(jobs)}
                for k, f in enumerate(cf.as_completed(futs)):
                    check()
                    results[futs[f]] = f.result()
                    report(0.3 + 0.65 * (k + 1) / n, f"Compressed page {k + 1}/{n}")
                encoded = [r[0] for r in results]
                over = [i + 1 for i, r in enumerate(results) if not r[1]]
                data = build_pdf(encoded)
                sizes = [e.nbytes + PAGE_OVERHEAD for e in encoded]
                report(1.0, "Done")
                return BookResult("ok" if not over else "too_large", data, "per_page", target,
                                  page_sizes=sizes, over_budget=over)

            # total size: one setting for all text pages, one for all image pages
            cache: dict[tuple, EncodedPage] = {}
            has_bw = any(j.mode == ScanMode.BW.value for j in jobs)
            has_lossy = any(j.mode != ScanMode.BW.value for j in jobs)
            evals = [0]

            def encodings(bw, ld, q, verify=False) -> list[EncodedPage]:
                keys = []
                for i, j in enumerate(jobs):
                    lossy = j.mode != ScanMode.BW.value
                    d = min(ld if lossy else bw, j.dpi)
                    keys.append((i, d, q if lossy else None, verify))
                missing = [k for k in keys if k not in cache]
                futs = {executor.submit(_encode_task, (jobs[k[0]], k[1], k[2], k[3])): k for k in missing}
                for f in cf.as_completed(futs):
                    check()
                    cache[futs[f]] = f.result()
                return [cache[k] for k in keys]

            def size(bw, ld, q) -> int:
                evals[0] += 1
                report(0.3 + min(0.6, evals[0] * 0.06),
                       f"Trying {'text ' + str(bw) + ' DPI ' if has_bw else ''}"
                       f"{'images ' + str(ld) + ' DPI q' + str(q) if has_lossy else ''}")
                return sum(e.nbytes for e in encodings(bw, ld, q)) + PAGE_OVERHEAD * n + 600

            def fits(bw, ld, q):
                return size(bw, ld, q) <= target

            floor = dpis[-1]
            bw_dpi = dpis[0] if has_bw else None
            if has_bw:
                i = first_true(lambda k: fits(dpis[k], floor, qmin), len(dpis))
                too_large = i is None
                bw_dpi = dpis[-1] if too_large else dpis[i]
            else:
                too_large = not fits(None, floor, qmin)
            lossy_dpi = q = None
            if has_lossy:
                if too_large:
                    lossy_dpi, q = floor, qmin
                else:
                    lossy_dpi, q = search_dpi_quality(lambda d, qq: fits(bw_dpi, d, qq), dpis, qmin, qmax)
            report(0.92, "Writing the PDF")
            encoded = encodings(bw_dpi or floor, lossy_dpi or floor, q, verify=True)
            data = build_pdf(encoded)
            status = "ok" if len(data) <= target else "too_large"
            report(1.0, "Done")
            return BookResult(status, data, "total", target, bw_dpi if has_bw else None,
                              lossy_dpi, q, [e.nbytes + PAGE_OVERHEAD for e in encoded])


def _executor(n_pages: int, processes: int | None):
    """Process pool for real parallel encoding (the JBIG2 coder is Python);
    a thread pool for tiny jobs. 'spawn' is safe next to Qt threads."""
    if processes == 0 or n_pages < 3:
        return cf.ThreadPoolExecutor(1)
    workers = processes or max(1, min(6, (os.cpu_count() or 2)))
    try:
        return cf.ProcessPoolExecutor(workers, mp_context=multiprocessing.get_context("spawn"))
    except Exception:
        return cf.ThreadPoolExecutor(workers)


def default_project_dir() -> str:
    d = os.path.join(os.path.expanduser("~"), "Documents", "ScanPress Projects")
    os.makedirs(d, exist_ok=True)
    return d


def new_project_path(title: str | None = None) -> str:
    title = title or time.strftime("Book %Y-%m-%d %H%M")
    base = os.path.join(default_project_dir(), title)
    path, k = base + PROJECT_EXT, 2
    while os.path.exists(path):
        path, k = f"{base} ({k}){PROJECT_EXT}", k + 1
    return path
