"""Reading inputs (PDF / images) and writing the final PDF."""
from __future__ import annotations

import io
import os
from dataclasses import dataclass

import numpy as np
import pikepdf
import pymupdf
from PIL import Image, ImageOps

from .scanner import BASE_DPI, A4_LONG_IN

try:  # HEIC / HEIF support (iPhone photos)
    import pillow_heif

    pillow_heif.register_heif_opener()
    HEIF_OK = True
except Exception:  # pragma: no cover - optional
    HEIF_OK = False

PDF_EXTS = {".pdf"}
IMAGE_EXTS = {".jpg", ".jpeg", ".png", ".tif", ".tiff", ".bmp", ".webp", ".heic", ".heif"}
SUPPORTED_EXTS = PDF_EXTS | IMAGE_EXTS

# Refuse to render absurdly large pages at full 300 DPI (posters etc.).
MAX_RENDER_PIXELS = 45_000_000


def is_supported(path: str) -> bool:
    return os.path.splitext(path)[1].lower() in SUPPORTED_EXTS


def is_pdf(path: str) -> bool:
    return os.path.splitext(path)[1].lower() in PDF_EXTS


# --------------------------------------------------------------------------
# Reading
# --------------------------------------------------------------------------
def pdf_page_count(path: str) -> int:
    with pymupdf.open(path) as doc:
        return doc.page_count


def render_pdf_page(path: str, index: int, dpi: float = BASE_DPI) -> tuple[np.ndarray, float, tuple[float, float]]:
    """Render one PDF page to RGB.

    Returns (rgb array, dpi actually used, (page_w_pt, page_h_pt)).
    """
    with pymupdf.open(path) as doc:
        page = doc[index]
        rect = page.rect
        w_in, h_in = rect.width / 72.0, rect.height / 72.0
        if w_in * h_in * dpi * dpi > MAX_RENDER_PIXELS:
            dpi = (MAX_RENDER_PIXELS / (w_in * h_in)) ** 0.5
        zoom = dpi / 72.0
        pix = page.get_pixmap(matrix=pymupdf.Matrix(zoom, zoom), alpha=False,
                              colorspace=pymupdf.csRGB)
        arr = np.frombuffer(pix.samples, np.uint8).reshape(pix.height, pix.width, pix.n)
        return arr[..., :3].copy(), dpi, (rect.width, rect.height)


def pdf_page_text(path: str, index: int) -> str:
    try:
        with pymupdf.open(path) as doc:
            return doc[index].get_text("text") or ""
    except Exception:
        return ""


def load_image(path: str) -> np.ndarray:
    """Load an image file (incl. HEIC) as RGB, honouring EXIF orientation."""
    with Image.open(path) as im:
        im = ImageOps.exif_transpose(im)
        if im.mode in ("RGBA", "LA", "P"):
            im = im.convert("RGBA")
            bg = Image.new("RGBA", im.size, (255, 255, 255, 255))
            im = Image.alpha_composite(bg, im)
        return np.asarray(im.convert("RGB")).copy()


def thumbnail_pdf_page(path: str, index: int, max_side: int = 220) -> np.ndarray:
    with pymupdf.open(path) as doc:
        page = doc[index]
        z = max_side / max(page.rect.width, page.rect.height)
        pix = page.get_pixmap(matrix=pymupdf.Matrix(z, z), alpha=False, colorspace=pymupdf.csRGB)
        return np.frombuffer(pix.samples, np.uint8).reshape(pix.height, pix.width, 3).copy()


def photo_page_size_pt(px_w: int, px_h: int, dpi: float) -> tuple[float, float]:
    return px_w / dpi * 72.0, px_h / dpi * 72.0


# --------------------------------------------------------------------------
# Writing
# --------------------------------------------------------------------------
@dataclass
class EncodedPage:
    """One page's image, already encoded, ready to be placed in a PDF."""
    kind: str               # "ccitt" | "jbig2" | "jpeg" | "jpx"
    data: bytes
    width: int              # pixels
    height: int
    color: str              # "gray" | "rgb" (ignored for 1-bit kinds)
    page_w_pt: float
    page_h_pt: float
    dpi: float
    quality: int | None = None
    jbig2_globals: bytes | None = None

    @property
    def nbytes(self) -> int:
        return len(self.data) + (len(self.jbig2_globals) if self.jbig2_globals else 0)


def _image_stream(pdf: pikepdf.Pdf, ep: EncodedPage) -> pikepdf.Stream:
    s = pikepdf.Stream(pdf, ep.data)
    s.Type = pikepdf.Name.XObject
    s.Subtype = pikepdf.Name.Image
    s.Width = ep.width
    s.Height = ep.height
    if ep.kind == "ccitt":
        s.ColorSpace = pikepdf.Name.DeviceGray
        s.BitsPerComponent = 1
        s.Filter = pikepdf.Name.CCITTFaxDecode
        s.DecodeParms = pikepdf.Dictionary(K=-1, Columns=ep.width, Rows=ep.height,
                                           BlackIs1=True)
    elif ep.kind == "jbig2":
        s.ColorSpace = pikepdf.Name.DeviceGray
        s.BitsPerComponent = 1
        s.Filter = pikepdf.Name.JBIG2Decode
        if ep.jbig2_globals:
            g = pikepdf.Stream(pdf, ep.jbig2_globals)
            s.DecodeParms = pikepdf.Dictionary(JBIG2Globals=pdf.make_indirect(g))
    elif ep.kind == "jpeg":
        s.ColorSpace = pikepdf.Name.DeviceRGB if ep.color == "rgb" else pikepdf.Name.DeviceGray
        s.BitsPerComponent = 8
        s.Filter = pikepdf.Name.DCTDecode
    elif ep.kind == "jpx":
        # colour space comes from the JPEG2000 codestream itself
        s.Filter = pikepdf.Name.JPXDecode
    else:
        raise ValueError(f"unknown image kind {ep.kind}")
    return s


def build_pdf(pages: list[EncodedPage]) -> bytes:
    """Assemble encoded page images into a compact, metadata-free PDF."""
    pdf = pikepdf.new()
    for ep in pages:
        w, h = round(ep.page_w_pt, 3), round(ep.page_h_pt, 3)
        page = pdf.add_blank_page(page_size=(w, h))
        img = pdf.make_indirect(_image_stream(pdf, ep))
        page.Resources = pikepdf.Dictionary(XObject=pikepdf.Dictionary(Im0=img))
        content = f"q {w} 0 0 {h} 0 0 cm /Im0 Do Q".encode()
        page.Contents = pdf.make_indirect(pikepdf.Stream(pdf, content))
    return finalize_pdf(pdf)


def finalize_pdf(pdf: pikepdf.Pdf) -> bytes:
    """Strip metadata and write with compressed object streams."""
    strip_metadata(pdf)
    buf = io.BytesIO()
    pdf.save(buf, compress_streams=True,
             object_stream_mode=pikepdf.ObjectStreamMode.generate,
             stream_decode_level=pikepdf.StreamDecodeLevel.none,
             recompress_flate=True, fix_metadata_version=False,
             deterministic_id=True)
    return buf.getvalue()


def strip_metadata(pdf: pikepdf.Pdf) -> None:
    if "/Info" in pdf.trailer:
        del pdf.trailer["/Info"]
    if "/Metadata" in pdf.Root:
        del pdf.Root["/Metadata"]
    for page in pdf.pages:
        if "/Metadata" in page.obj:
            del page.obj["/Metadata"]
        if "/PieceInfo" in page.obj:
            del page.obj["/PieceInfo"]


def subset_fonts_if_any(path: str) -> None:
    """Subset embedded fonts in place (PyMuPDF). ScanPress output is pure
    images, so this is normally a no-op, but it keeps any font-bearing PDF
    that passes through the writer small."""
    try:
        with pymupdf.open(path) as doc:
            has_fonts = any(doc.get_page_fonts(i) for i in range(doc.page_count))
            if not has_fonts:
                return
            doc.subset_fonts()
            data = doc.tobytes(garbage=4, deflate=True)
        with pikepdf.open(io.BytesIO(data)) as pdf:
            out = finalize_pdf(pdf)
        with open(path, "wb") as f:
            f.write(out)
    except Exception:
        pass


def render_pdf_bytes(data: bytes, dpi: float = 100) -> list[np.ndarray]:
    """Render every page of an in-memory PDF (for the final preview / OCR)."""
    out = []
    with pymupdf.open(stream=data, filetype="pdf") as doc:
        for page in doc:
            z = dpi / 72.0
            pix = page.get_pixmap(matrix=pymupdf.Matrix(z, z), alpha=False, colorspace=pymupdf.csRGB)
            out.append(np.frombuffer(pix.samples, np.uint8).reshape(pix.height, pix.width, 3).copy())
    return out


def render_pdf_bytes_page(data: bytes, index: int, dpi: float = 100) -> np.ndarray:
    with pymupdf.open(stream=data, filetype="pdf") as doc:
        page = doc[index]
        z = dpi / 72.0
        pix = page.get_pixmap(matrix=pymupdf.Matrix(z, z), alpha=False, colorspace=pymupdf.csRGB)
        return np.frombuffer(pix.samples, np.uint8).reshape(pix.height, pix.width, 3).copy()


def pdf_bytes_page_count(data: bytes) -> int:
    with pymupdf.open(stream=data, filetype="pdf") as doc:
        return doc.page_count


__all__ = [
    "A4_LONG_IN", "BASE_DPI", "EncodedPage", "build_pdf", "finalize_pdf", "is_pdf",
    "is_supported", "load_image", "pdf_page_count", "pdf_page_text", "render_pdf_page",
    "render_pdf_bytes", "render_pdf_bytes_page", "thumbnail_pdf_page", "SUPPORTED_EXTS",
]
