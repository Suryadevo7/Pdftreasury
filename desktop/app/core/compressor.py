"""Compression: encode scanned pages and search for the best settings that fit
the target size.

Encoders
  * 1-bit (B&W) pages  -> lossless JBIG2 (built-in generic-region encoder,
    see jbig2.py), with CCITT Group 4 as the fallback whenever JBIG2 is
    disabled, fails, is not smaller, or does not decode back bit-exactly.
  * gray / colour pages -> JPEG; JPEG2000 replaces a page's JPEG when it is
    smaller at the same measured quality (PSNR).

Search (always starting from the 300-DPI scan, never from a compressed image)
  1. Text (B&W) pages keep the highest DPI possible: they only lose DPI if the
     document cannot fit even with every photo page at its quality floor.
  2. For gray/colour pages JPEG quality is lowered first (binary search 95..40),
     and DPI is lowered only when quality 40 is not enough (binary search over
     300 -> 150 in 25-DPI steps). Once the DPI is fixed, quality is searched
     again so the result is the HIGHEST quality that fits.
  3. Never below min DPI (150) or JPEG quality 40. If the target still cannot
     be met the result has status "too_large" and carries the smallest
     readable PDF.
"""
from __future__ import annotations

import io
import os
from dataclasses import dataclass, field
from typing import Callable

import numpy as np
from PIL import Image

from . import jbig2
from .models import PageItem
from .pdf_io import EncodedPage, build_pdf
from .scanner import ScanMode

DPI_STEP = 25
KB = 1024


class Cancelled(Exception):
    pass


@dataclass
class CompressSettings:
    target_kb: float = 100.0
    max_dpi: int = 300
    min_dpi: int = 150
    max_quality: int = 95
    min_quality: int = 40
    try_jpeg2000: bool = True
    try_jbig2: bool = True

    @property
    def target_bytes(self) -> int:
        return int(self.target_kb * KB)

    def dpi_steps(self) -> list[int]:
        hi, lo = int(self.max_dpi), int(max(self.min_dpi, 1))
        steps = list(range(hi, lo - 1, -DPI_STEP))
        if steps[-1] != lo:
            steps.append(lo)
        return steps


@dataclass
class PageReport:
    index: int
    mode: ScanMode
    kind: str
    dpi: float
    quality: int | None
    nbytes: int


@dataclass
class CompressResult:
    status: str                 # "ok" | "too_large"
    data: bytes                 # the PDF (for too_large: the smallest readable one)
    target_bytes: int
    bw_dpi: int | None
    lossy_dpi: int | None
    quality: int | None
    pages: list[PageReport] = field(default_factory=list)
    evaluations: int = 0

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
        parts = []
        if self.bw_dpi:
            parts.append(f"text {self.bw_dpi} DPI")
        if self.lossy_dpi:
            parts.append(f"images {self.lossy_dpi} DPI q{self.quality}")
        return ", ".join(parts)


# --------------------------------------------------------------------------
# Encoders
# --------------------------------------------------------------------------
def encode_ccitt_g4(white: np.ndarray) -> bytes:
    """bool image (True = white) -> raw CCITT G4 data (single strip)."""
    im = Image.fromarray(np.ascontiguousarray(white)).convert("1")
    buf = io.BytesIO()
    h = white.shape[0]
    im.save(buf, "TIFF", compression="group4", tiffinfo={278: h})
    tif = Image.open(io.BytesIO(buf.getvalue()))
    offsets = tif.tag_v2[273]
    counts = tif.tag_v2[279]
    if len(offsets) != 1:
        raise RuntimeError("expected a single TIFF strip")
    raw = buf.getvalue()
    return raw[offsets[0]: offsets[0] + counts[0]]


def encode_jbig2(white: np.ndarray) -> bytes | None:
    """Lossless JBIG2 (built-in generic-region encoder), or None on failure."""
    try:
        return jbig2.encode_pdf_stream(white)
    except Exception:
        return None


def _verify_bilevel(ep: EncodedPage, white: np.ndarray) -> bool:
    """Decode an encoded 1-bit page through MuPDF and check it is bit-exact."""
    import pymupdf
    try:
        data = build_pdf([ep])
        with pymupdf.open(stream=data, filetype="pdf") as d:
            imgs = d[0].get_images(full=True)
            pix = pymupdf.Pixmap(d, imgs[0][0])
            if pix.n != 1:
                pix = pymupdf.Pixmap(pymupdf.csGRAY, pix)
            arr = np.frombuffer(pix.samples, np.uint8).reshape(pix.height, pix.width)
            return arr.shape == white.shape and np.array_equal(arr > 127, white)
    except Exception:
        return False


def encode_jpeg(img: np.ndarray, quality: int) -> bytes:
    im = Image.fromarray(img)
    buf = io.BytesIO()
    kw = {"subsampling": 2} if img.ndim == 3 else {}
    im.save(buf, "JPEG", quality=int(quality), optimize=True, progressive=True, **kw)
    return buf.getvalue()


def encode_jpx(img: np.ndarray, psnr_db: float) -> bytes | None:
    try:
        im = Image.fromarray(img)
        buf = io.BytesIO()
        im.save(buf, "JPEG2000", quality_mode="dB", quality_layers=[float(psnr_db)],
                irreversible=True, no_jp2=False)
        return buf.getvalue()
    except Exception:
        return None


def psnr(a: np.ndarray, b: np.ndarray) -> float:
    mse = np.mean((a.astype(np.float32) - b.astype(np.float32)) ** 2)
    if mse <= 1e-10:
        return 99.0
    return float(10 * np.log10(255.0 ** 2 / mse))


def decode_image(data: bytes) -> np.ndarray:
    return np.asarray(Image.open(io.BytesIO(data)))


# --------------------------------------------------------------------------
# Search
# --------------------------------------------------------------------------
class _PageCache:
    """Caches rendered pixels and encodings for one page."""

    def __init__(self, page: PageItem, settings: CompressSettings):
        self.page = page
        self.settings = settings
        self.scan = page.scan()
        self.mode = page.mode
        self.size_pt = page.page_size_pt()
        self._pix: dict[float, np.ndarray] = {}
        self._enc: dict[tuple, EncodedPage] = {}

    @property
    def lossy(self) -> bool:
        return self.mode != ScanMode.BW

    def eff_dpi(self, dpi: float) -> float:
        return float(min(dpi, self.scan.dpi))    # never upscale

    def pixels(self, dpi: float) -> np.ndarray:
        d = self.eff_dpi(dpi)
        if d not in self._pix:
            self._pix[d] = self.page.final_image(d)[0]
        return self._pix[d]

    def encode(self, dpi: float, quality: int | None) -> EncodedPage:
        d = self.eff_dpi(dpi)
        key = (d, quality if self.lossy else None)
        if key in self._enc:
            return self._enc[key]
        img = self.pixels(d)
        h, w = img.shape[:2]
        pw, ph = self.size_pt
        if not self.lossy:
            ep = EncodedPage("ccitt", encode_ccitt_g4(img), w, h, "gray", pw, ph, d)
            if self.settings.try_jbig2:
                jb = encode_jbig2(img)
                if jb and len(jb) < len(ep.data):
                    ep = EncodedPage("jbig2", jb, w, h, "gray", pw, ph, d)
        else:
            color = "rgb" if img.ndim == 3 else "gray"
            ep = EncodedPage("jpeg", encode_jpeg(img, quality), w, h, color, pw, ph, d, quality)
        self._enc[key] = ep
        return ep

    def verified(self, ep: EncodedPage) -> EncodedPage:
        """Safety net: a JBIG2 page must decode bit-exactly, else use G4."""
        if ep.kind != "jbig2":
            return ep
        img = self.pixels(ep.dpi)
        if _verify_bilevel(ep, img):
            return ep
        return EncodedPage("ccitt", encode_ccitt_g4(img), ep.width, ep.height, "gray",
                           ep.page_w_pt, ep.page_h_pt, ep.dpi)

    def jpx_alternative(self, ep: EncodedPage) -> EncodedPage | None:
        """Same-quality JPEG2000 version of a JPEG page if it is smaller."""
        if ep.kind != "jpeg":
            return None
        img = self.pixels(ep.dpi)
        target = psnr(img, decode_image(ep.data))
        jp = encode_jpx(img, target)
        if jp is None or len(jp) >= len(ep.data):
            return None
        # double-check the measured quality really matches
        try:
            if psnr(img, decode_image(jp)) < target - 0.25:
                return None
        except Exception:
            return None
        return EncodedPage("jpx", jp, ep.width, ep.height, ep.color, ep.page_w_pt,
                           ep.page_h_pt, ep.dpi, ep.quality)


def first_true(pred: Callable[[int], bool], n: int) -> int | None:
    """Smallest i in [0, n) with pred(i) True, assuming a monotone
    False...True ordering (index 0 = highest quality). Binary search."""
    if pred(0):
        return 0
    if not pred(n - 1):
        return None
    lo, hi = 0, n - 1  # pred(lo) False, pred(hi) True
    while hi - lo > 1:
        mid = (lo + hi) // 2
        if pred(mid):
            hi = mid
        else:
            lo = mid
    return hi


def search_dpi_quality(fits: Callable[[int, int], bool], dpis: list[int], qmin: int,
                       qmax: int) -> tuple[int, int] | None:
    """The shared search rule: keep DPI as high as possible (lower JPEG
    quality first), then take the highest quality that fits at that DPI.
    Returns (dpi, quality) or None when even the floor doesn't fit."""
    j = first_true(lambda k: fits(dpis[k], qmin), len(dpis))
    if j is None:
        return None
    qs = list(range(qmax, qmin - 1, -1))
    i = first_true(lambda k: fits(dpis[j], qs[k]), len(qs))
    return dpis[j], qs[i]


def compress_pages(pages: list[PageItem], settings: CompressSettings | None = None,
                   progress: Callable[[float, str], None] | None = None,
                   cancel: Callable[[], bool] | None = None) -> CompressResult:
    """Find the highest-quality encoding of `pages` that fits the target."""
    settings = settings or CompressSettings()
    if not pages:
        raise ValueError("no pages to compress")

    def check():
        if cancel and cancel():
            raise Cancelled()

    def report(frac, msg):
        if progress:
            progress(min(1.0, max(0.0, frac)), msg)

    caches = []
    for i, p in enumerate(pages):
        check()
        report(i / len(pages) * 0.3, f"Preparing page {i + 1}/{len(pages)}")
        caches.append(_PageCache(p, settings))

    has_bw = any(not c.lossy for c in caches)
    has_lossy = any(c.lossy for c in caches)
    dpis = settings.dpi_steps()
    qmin, qmax = settings.min_quality, settings.max_quality
    target = settings.target_bytes
    evals = 0
    sizes: dict[tuple, int] = {}

    def assemble(bw_dpi, lossy_dpi, q) -> list[EncodedPage]:
        out = []
        for c in caches:
            check()
            out.append(c.encode(lossy_dpi, q) if c.lossy else c.encode(bw_dpi, None))
        return out

    def size(bw_dpi, lossy_dpi, q) -> int:
        nonlocal evals
        key = (bw_dpi if has_bw else None, lossy_dpi if has_lossy else None,
               q if has_lossy else None)
        if key not in sizes:
            evals += 1
            report(0.3 + min(0.6, evals * 0.03),
                   f"Trying {'text ' + str(bw_dpi) + ' DPI ' if has_bw else ''}"
                   f"{'images ' + str(lossy_dpi) + ' DPI q' + str(q) if has_lossy else ''}".strip())
            sizes[key] = len(build_pdf(assemble(bw_dpi, lossy_dpi, q)))
        return sizes[key]

    def fits(bw, ld, q) -> bool:
        return size(bw, ld, q) <= target

    highest_index = first_true

    def best_quality(bw, ld) -> int | None:
        """Highest JPEG quality in [qmin, qmax] that fits, or None."""
        qs = list(range(qmax, qmin - 1, -1))
        i = highest_index(lambda k: fits(bw, ld, qs[k]), len(qs))
        return None if i is None else qs[i]

    floor_ld = dpis[-1]
    # 1) text pages: highest DPI that can fit with images at their floor
    bw_dpi = dpis[0] if has_bw else None
    if has_bw:
        i = highest_index(lambda k: fits(dpis[k], floor_ld, qmin), len(dpis))
        bw_dpi = dpis[0 if i is None else i]
        too_large = i is None
    else:
        too_large = not fits(None, floor_ld, qmin)

    lossy_dpi = q = None
    if not too_large and has_lossy:
        # 2) images: keep DPI high, lower quality first
        j = highest_index(lambda k: fits(bw_dpi, dpis[k], qmin), len(dpis))
        lossy_dpi = dpis[j]
        q = best_quality(bw_dpi, lossy_dpi)
    elif has_lossy:
        lossy_dpi, q = floor_ld, qmin
    if too_large:
        bw_dpi = dpis[-1] if has_bw else None

    check()
    encoded = assemble(bw_dpi, lossy_dpi, q)

    # 3) JPEG2000 pass: swap in a JP2 when it is smaller at equal quality
    if has_lossy and settings.try_jpeg2000:
        for k, (c, ep) in enumerate(zip(caches, encoded)):
            check()
            report(0.9 + 0.08 * k / len(caches), f"Trying JPEG2000 for page {k + 1}")
            alt = c.jpx_alternative(ep)
            if alt is not None:
                encoded[k] = alt

    encoded = [c.verified(ep) for c, ep in zip(caches, encoded)]
    data = build_pdf(encoded)
    status = "ok" if len(data) <= target else "too_large"
    reports = [PageReport(k, c.mode, ep.kind, ep.dpi, ep.quality, ep.nbytes)
               for k, (c, ep) in enumerate(zip(caches, encoded))]
    report(1.0, "Done")
    return CompressResult(status, data, target, bw_dpi, lossy_dpi, q, reports, evals)


def write_output(result: CompressResult, path: str) -> str:
    os.makedirs(os.path.dirname(os.path.abspath(path)) or ".", exist_ok=True)
    tmp = path + ".part"
    with open(tmp, "wb") as f:
        f.write(result.data)
    os.replace(tmp, path)
    return path
