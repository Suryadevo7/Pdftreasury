"""Compress an existing PDF *without* scanning it.

Pages keep their original look: text, vector graphics and fonts are kept as
they are (fonts are subset). Only embedded raster images are recompressed:
downsampled to the chosen DPI (measured from how large each image is drawn on
the page) and JPEG-encoded, using the same DPI/quality search, quality floor
and "smallest readable size" rule as the scan compressor.
"""
from __future__ import annotations

import io
import os
from dataclasses import dataclass, field
from typing import Callable

import cv2
import numpy as np
import pikepdf
import pymupdf

from .compressor import DPI_STEP, KB, Cancelled, encode_jpeg, search_dpi_quality
from .pdf_io import finalize_pdf

Progress = Callable[[float, str], None]


@dataclass(frozen=True)
class Preset:
    key: str
    label: str
    target_kb: float | None = None   # search mode (binary search to a size)
    dpi: int | None = None           # fixed mode
    quality: int | None = None


PRESETS = {
    "max": Preset("max", "Max (≤100 KB)", target_kb=100),
    "balanced": Preset("balanced", "Balanced", dpi=150, quality=65),
    "high": Preset("high", "High quality", dpi=220, quality=85),
    "custom": Preset("custom", "Custom size (KB)", target_kb=100),
}


@dataclass
class ImageInfo:
    xref: int
    width: int
    height: int
    eff_dpi: float            # pixels per inch at the largest size it's drawn
    orig_len: int             # bytes of the original stream
    smask: int = 0
    gray: bool = False
    skip_reason: str = ""


@dataclass
class PdfCompressResult:
    status: str               # "ok" | "too_large"
    data: bytes
    original_size: int
    target_bytes: int | None
    dpi: int | None
    quality: int | None
    images_total: int
    images_recompressed: int
    notes: list[str] = field(default_factory=list)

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
        if self.dpi is None:
            return "no images recompressed"
        return f"images ≤{self.dpi} DPI, JPEG q{self.quality} ({self.images_recompressed}/{self.images_total} recompressed)"


def _scan_images(doc: pymupdf.Document) -> list[ImageInfo]:
    """All raster images that are drawn somewhere, with their effective DPI."""
    infos: dict[int, ImageInfo] = {}
    for page in doc:
        for info in page.get_image_info(xrefs=True):
            xref = info.get("xref") or 0
            if xref <= 0:
                continue          # inline image: left as is
            bbox = pymupdf.Rect(info["bbox"])
            w_in = max(bbox.width, 1e-3) / 72.0
            h_in = max(bbox.height, 1e-3) / 72.0
            eff = max(info["width"] / w_in, info["height"] / h_in)
            if xref in infos:
                infos[xref].eff_dpi = min(infos[xref].eff_dpi, eff)   # keep sharpest use
                continue
            infos[xref] = ImageInfo(xref, info["width"], info["height"], eff,
                                    len(doc.xref_stream_raw(xref) or b""))
    for im in infos.values():
        d = doc.xref_get_key(im.xref, "BitsPerComponent")
        mask = doc.xref_get_key(im.xref, "ImageMask")
        smask = doc.xref_get_key(im.xref, "SMask")
        if mask[1] == "true" or d[1] == "1":
            im.skip_reason = "1-bit image (already compact)"
        elif im.orig_len < 4 * KB:
            im.skip_reason = "tiny"
        if smask[0] == "xref":
            im.smask = int(smask[1].split()[0])
    return list(infos.values())


def _pixels(doc: pymupdf.Document, xref: int) -> np.ndarray:
    pix = pymupdf.Pixmap(doc, xref)
    if pix.alpha:
        pix = pymupdf.Pixmap(pix, 0)
    if pix.colorspace is None or pix.n not in (1, 3):
        pix = pymupdf.Pixmap(pymupdf.csRGB, pix)
    arr = np.frombuffer(pix.samples, np.uint8).reshape(pix.height, pix.width, pix.n)
    return arr[..., 0].copy() if pix.n == 1 else arr.copy()


class _Recompressor:
    def __init__(self, doc: pymupdf.Document, images: list[ImageInfo]):
        self.doc = doc
        self.images = [i for i in images if not i.skip_reason]
        self._px: dict[int, np.ndarray] = {}
        self._cache: dict[tuple[int, int, int], tuple[bytes, int, int] | None] = {}

    def pixels(self, im: ImageInfo) -> np.ndarray:
        if im.xref not in self._px:
            self._px[im.xref] = _pixels(self.doc, im.xref)
        return self._px[im.xref]

    def encode(self, im: ImageInfo, dpi: int, q: int) -> tuple[bytes, int, int] | None:
        """JPEG of image at ≤dpi, or None if that is not smaller than the original."""
        key = (im.xref, dpi, q)
        if key in self._cache:
            return self._cache[key]
        px = self.pixels(im)
        h, w = px.shape[:2]
        s = min(1.0, dpi / max(im.eff_dpi, 1.0))       # never upscale
        if s < 1.0:
            px = cv2.resize(px, (max(1, round(w * s)), max(1, round(h * s))), interpolation=cv2.INTER_AREA)
        data = encode_jpeg(px, q)
        res = (data, px.shape[1], px.shape[0]) if len(data) < 0.9 * im.orig_len else None
        self._cache[key] = res
        return res

    def bytes_at(self, dpi: int, q: int) -> int:
        """Total image bytes at (dpi, q) (original size where not smaller)."""
        return sum(len(r[0]) if (r := self.encode(im, dpi, q)) else im.orig_len for im in self.images)


def _apply(src: bytes, rec: _Recompressor, dpi: int | None, q: int | None,
           subset: bool = True) -> tuple[bytes, int]:
    """Write a new PDF with recompressed images; returns (bytes, n_replaced)."""
    replaced = 0
    with pikepdf.open(io.BytesIO(src)) as pdf:
        if dpi is not None:
            for im in rec.images:
                r = rec.encode(im, dpi, q)
                if not r:
                    continue
                data, w, h = r
                obj = pdf.get_object((im.xref, 0))
                gray = rec.pixels(im).ndim == 2
                obj.write(data, filter=pikepdf.Name.DCTDecode)
                obj.Width, obj.Height = w, h
                obj.BitsPerComponent = 8
                obj.ColorSpace = pikepdf.Name.DeviceGray if gray else pikepdf.Name.DeviceRGB
                for k in ("/DecodeParms", "/Decode", "/Interpolate"):
                    if k in obj:
                        del obj[k]
                if im.smask:
                    sm = pdf.get_object((im.smask, 0))
                    mpx = _pixels(rec.doc, im.smask)
                    if mpx.ndim == 3:
                        mpx = mpx[..., 0]
                    mpx = cv2.resize(mpx, (w, h), interpolation=cv2.INTER_AREA)
                    sm.write(np.ascontiguousarray(mpx).tobytes())   # pikepdf flates it on save
                    sm.Width, sm.Height = w, h
                    sm.BitsPerComponent = 8
                    sm.ColorSpace = pikepdf.Name.DeviceGray
                    for k in ("/DecodeParms", "/Decode", "/Filter"):
                        if k in sm:
                            del sm[k]
                replaced += 1
        buf = io.BytesIO()
        pdf.save(buf)
        data = buf.getvalue()
    if subset:
        try:
            with pymupdf.open(stream=data, filetype="pdf") as d:
                d.subset_fonts()
                data = d.tobytes(garbage=4, deflate=True, clean=False)
        except Exception:
            pass
    with pikepdf.open(io.BytesIO(data)) as pdf:
        return finalize_pdf(pdf), replaced


def compress_pdf(source: str | bytes, target_kb: float | None = None, dpi: int | None = None,
                 quality: int | None = None, min_dpi: int = 150, min_quality: int = 40,
                 max_dpi: int = 300, progress: Progress | None = None,
                 cancel: Callable[[], bool] | None = None) -> PdfCompressResult:
    """Compress an existing PDF.

    target_kb: binary-search the highest image DPI/quality whose PDF fits.
    dpi/quality: fixed settings (Balanced / High quality presets).
    """
    def report(f, m):
        if progress:
            progress(min(1.0, f), m)

    def check():
        if cancel and cancel():
            raise Cancelled()

    src = source if isinstance(source, bytes) else open(source, "rb").read()
    notes: list[str] = []
    doc = pymupdf.open(stream=src, filetype="pdf")
    if doc.needs_pass:
        raise ValueError("This PDF is password protected")
    report(0.05, "Finding images")
    images = _scan_images(doc)
    rec = _Recompressor(doc, images)
    skipped = [i for i in images if i.skip_reason]
    if skipped:
        notes.append(f"{len(skipped)} image(s) left as they are (1-bit or tiny)")
    notes.append("text, vector graphics and fonts kept as they are (fonts subset)")

    target = int(target_kb * KB) if target_kb else None
    min_dpi = max(150, min_dpi)
    dpis = list(range(max_dpi, min_dpi - 1, -DPI_STEP))
    if dpis[-1] != min_dpi:
        dpis.append(min_dpi)

    # bytes of everything that is not a recompressible image (after cleanup)
    report(0.1, "Measuring text, fonts and structure")
    base, _ = _apply(src, rec, None, None)
    fixed = len(base) - sum(i.orig_len for i in rec.images)

    status, use_dpi, use_q = "ok", None, None
    if not rec.images:
        notes.append("no recompressible images - only fonts, metadata and structure were optimised")
        data = base
    elif target is None:
        use_dpi, use_q = dpi or 150, quality or 65
        report(0.4, f"Recompressing images at {use_dpi} DPI, q{use_q}")
        data, n = _apply(src, rec, use_dpi, use_q)
    else:
        evals = [0]

        def fits(d, q):
            check()
            evals[0] += 1
            report(0.15 + min(0.7, evals[0] * 0.05), f"Trying images {d} DPI q{q}")
            return fixed + rec.bytes_at(d, q) <= target * 0.98     # small safety margin
        found = search_dpi_quality(fits, dpis, min_quality, 95)
        if found is None:
            status, (use_dpi, use_q) = "too_large", (dpis[-1], min_quality)
        else:
            use_dpi, use_q = found
        report(0.9, "Writing the PDF")
        data, n = _apply(src, rec, use_dpi, use_q)
        # exact check; step quality down if the estimate was optimistic
        while status == "ok" and len(data) > target and use_q > min_quality:
            use_q = max(min_quality, use_q - 5)
            data, n = _apply(src, rec, use_dpi, use_q)
        if len(data) > target:
            status = "too_large"
    if len(data) >= len(src) and status == "ok" and target is None:
        notes.append("the original was already smaller - kept the original")
        data = src
    n_re = 0 if use_dpi is None else sum(1 for i in rec.images if rec.encode(i, use_dpi, use_q))
    if target is not None and status == "too_large":
        notes.append(f"smallest readable size is {len(data) / KB:.0f} KB "
                     f"(images at {dpis[-1]} DPI / JPEG q{min_quality})")
    doc.close()
    report(1.0, "Done")
    return PdfCompressResult(status, data, len(src), target, use_dpi, use_q, len(images), n_re, notes)


def save_result(result: PdfCompressResult, path: str) -> str:
    os.makedirs(os.path.dirname(os.path.abspath(path)) or ".", exist_ok=True)
    with open(path, "wb") as f:
        f.write(result.data)
    return path
