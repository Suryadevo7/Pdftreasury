"""Generate sample inputs: text PDFs, a photo-heavy PDF and a fake phone photo.

Used by the test-suite, the --selftest CLI flag and tools/make_samples.py.
"""
from __future__ import annotations

import os
import random

import cv2
import numpy as np
import pymupdf
from PIL import Image

WORDS = ("the quick brown fox jumps over lazy dog invoice payment total amount "
         "contract agreement section clause party date signature account number "
         "address customer service delivery order quantity price tax receipt "
         "report summary analysis result period annual quarterly budget review "
         "approval manager department office meeting schedule project status").split()


def _paragraphs(rng: random.Random, n_lines: int, width: int = 88) -> list[str]:
    lines, cur = [], ""
    while len(lines) < n_lines:
        w = rng.choice(WORDS)
        if rng.random() < 0.08:
            w = str(rng.randint(10, 99999))
        if len(cur) + len(w) + 1 > width:
            lines.append(cur)
            cur = w.capitalize() if rng.random() < 0.2 else w
        else:
            cur = (cur + " " + w).strip()
    return lines


def make_text_pdf(path: str, pages: int = 1, seed: int = 1, font_size: float = 11,
                  fontname: str = "tiro", chars_per_line: int = 92,
                  lines_per_paragraph: int = 6) -> str:
    """A Letter-size typed document (11pt serif, 1in margins, paragraphs)
    with a real text layer. Use lines_per_paragraph=0 for a solid wall of text."""
    rng = random.Random(seed)
    doc = pymupdf.open()
    lh = font_size * 1.4
    for p in range(pages):
        page = doc.new_page(width=612, height=792)
        page.insert_text((72, 80), f"Sample Document - Page {p + 1}", fontsize=16, fontname="hebo")
        y, n = 115.0, 0
        lines = _paragraphs(rng, 200, chars_per_line)
        while y < 792 - 72:
            page.insert_text((72, y), lines[n], fontsize=font_size, fontname=fontname)
            y += lh
            n += 1
            if lines_per_paragraph and n % lines_per_paragraph == 0:
                y += lh
    doc.set_metadata({"title": "Sample", "author": "ScanPress test", "producer": "sample-gen"})
    doc.save(path)
    doc.close()
    return path


def synthetic_photo(w: int, h: int, seed: int = 7) -> np.ndarray:
    """A detailed 'photograph': multi-scale texture, gradients and edges, so it
    compresses like a real photo (badly)."""
    rng = np.random.default_rng(seed)
    img = np.zeros((h, w, 3), np.float32)
    for scale, amp in ((64, 90), (16, 50), (4, 40), (2, 35), (1, 40)):
        sw, sh = max(2, w // scale), max(2, h // scale)
        noise = rng.random((sh, sw, 3)).astype(np.float32)
        img += cv2.resize(noise, (w, h), interpolation=cv2.INTER_CUBIC) * amp
    yy, xx = np.mgrid[0:h, 0:w].astype(np.float32)
    img[..., 0] += 60 * np.sin(xx / 37.0) * np.cos(yy / 53.0)
    img[..., 2] += 50 * (yy / h)
    for _ in range(40):
        c = tuple(int(v) for v in rng.integers(0, 255, 3))
        cv2.circle(img, (int(rng.integers(0, w)), int(rng.integers(0, h))),
                   int(rng.integers(10, max(11, w // 8))), c, int(rng.integers(2, 8)))
    return np.clip(img, 0, 255).astype(np.uint8)


def make_photo_pdf(path: str, seed: int = 7) -> str:
    """A page that is one big, detailed photograph (~300 DPI)."""
    photo = synthetic_photo(2400, 3000, seed)
    tmp = path + ".src.png"
    Image.fromarray(photo).save(tmp)
    doc = pymupdf.open()
    page = doc.new_page(width=612, height=792)
    page.insert_image(pymupdf.Rect(18, 18, 594, 774), filename=tmp)
    doc.save(path, deflate=True)
    doc.close()
    os.remove(tmp)
    return path


def render_text_page(path_pdf: str, dpi: int = 200) -> np.ndarray:
    with pymupdf.open(path_pdf) as d:
        z = dpi / 72
        pix = d[0].get_pixmap(matrix=pymupdf.Matrix(z, z), alpha=False)
        return np.frombuffer(pix.samples, np.uint8).reshape(pix.height, pix.width, 3).copy()


def make_phone_photo(path: str, seed: int = 3, size=(3024, 4032)) -> tuple[str, np.ndarray]:
    """Fake phone photo: a document page, perspective-warped onto a dark
    textured table with a soft shadow. Returns (path, true corners TL,TR,BR,BL)."""
    rng = np.random.default_rng(seed)
    W, H = size
    tmp_pdf = path + ".src.pdf"
    make_text_pdf(tmp_pdf, 1, seed=seed)
    page = render_text_page(tmp_pdf, 220)
    os.remove(tmp_pdf)
    ph, pw = page.shape[:2]
    # table background
    bg = synthetic_photo(W, H, seed + 10).astype(np.float32) * 0.35 + 30
    corners = np.array([[W * 0.16, H * 0.12], [W * 0.86, H * 0.15],
                        [W * 0.92, H * 0.88], [W * 0.10, H * 0.85]], np.float32)
    corners += rng.normal(0, 15, corners.shape).astype(np.float32)
    src = np.array([[0, 0], [pw - 1, 0], [pw - 1, ph - 1], [0, ph - 1]], np.float32)
    m = cv2.getPerspectiveTransform(src, corners)
    warped = cv2.warpPerspective(page, m, (W, H), flags=cv2.INTER_LINEAR)
    mask = cv2.warpPerspective(np.full((ph, pw), 255, np.uint8), m, (W, H)) > 128
    out = bg.copy()
    out[mask] = warped[mask].astype(np.float32)
    # uneven lighting: a shadow falling across the page
    yy, xx = np.mgrid[0:H, 0:W].astype(np.float32)
    shade = 0.55 + 0.45 * np.clip((xx + 0.6 * yy) / (W + 0.6 * H) * 1.6, 0, 1)
    out *= shade[..., None]
    out = np.clip(out + rng.normal(0, 3, out.shape), 0, 255).astype(np.uint8)
    Image.fromarray(out).save(path, quality=92)
    return path, corners


def make_all(folder: str) -> dict[str, str]:
    os.makedirs(folder, exist_ok=True)
    out = {
        "text_1page": make_text_pdf(os.path.join(folder, "text_1page.pdf"), 1, seed=1),
        "text_5page": make_text_pdf(os.path.join(folder, "text_5page.pdf"), 5, seed=2),
        "text_dense": make_text_pdf(os.path.join(folder, "text_dense.pdf"), 1, seed=4,
                                    font_size=10, fontname="helv", chars_per_line=95,
                                    lines_per_paragraph=0),
        "photo_page": make_photo_pdf(os.path.join(folder, "photo_page.pdf")),
    }
    out["phone_photo"] = make_phone_photo(os.path.join(folder, "phone_photo.jpg"))[0]
    return out
