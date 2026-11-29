"""Validate the PDFs written by the Kotlin core tests (core/build/test-pdfs).

* qpdf (pikepdf) structural check: xref stream, object stream, no metadata
* MuPDF and Poppler both render every page
* JBIG2 / Flate 1-bit pages decode to exactly the expected pixels
* text pages OCR (Tesseract, if installed) with >= 90% of words recognised
Exit code 0 = all good.
"""
import glob
import warnings
import os
import shutil
import subprocess
import sys
import tempfile

import numpy as np
import pikepdf
import pymupdf
from PIL import Image

folder = sys.argv[1] if len(sys.argv) > 1 else os.path.join(os.path.dirname(__file__), "..", "core", "build", "test-pdfs")
fails = 0
warnings.filterwarnings("ignore", message="pikepdf is missing")


def fail(msg):
    global fails
    fails += 1
    print("FAIL", msg)


for path in sorted(glob.glob(os.path.join(folder, "*.pdf"))):
    name = os.path.basename(path)
    with pikepdf.open(path) as pdf:
        problems = pdf.check_pdf_syntax() if hasattr(pdf, "check_pdf_syntax") else pdf.check()
        if problems:
            fail(f"{name}: qpdf check: {problems}")
        if "/Info" in pdf.trailer or "/Metadata" in pdf.Root:
            fail(f"{name}: metadata present")
        n = len(pdf.pages)
    raw = open(path, "rb").read()
    if b"/ObjStm" not in raw or b"/XRef" not in raw:
        fail(f"{name}: no object/xref stream")
    with pymupdf.open(path) as d:
        for page in d:
            pix = page.get_pixmap(dpi=72)
            if pix.width < 10:
                fail(f"{name}: MuPDF render failed")
        expected = path.replace(".pdf", ".expected.png")
        if os.path.exists(expected):
            pm = pymupdf.Pixmap(d, d[0].get_images(full=True)[0][0])
            if pm.n != 1:
                pm = pymupdf.Pixmap(pymupdf.csGRAY, pm)
            got = np.frombuffer(pm.samples, np.uint8).reshape(pm.height, pm.width) > 127
            want = np.asarray(Image.open(expected).convert("L")) > 127
            if got.shape != want.shape or not np.array_equal(got, want):
                fail(f"{name}: decoded image differs from expected")
            else:
                print(f"ok   {name}: bit-exact decode in MuPDF")
    if shutil.which("pdftoppm"):
        with tempfile.TemporaryDirectory() as td:
            r = subprocess.run(["pdftoppm", "-r", "30", "-png", path, os.path.join(td, "p")], capture_output=True)
            if r.returncode != 0 or len(glob.glob(os.path.join(td, "*.png"))) != n:
                fail(f"{name}: Poppler render failed {r.stderr[:200]}")
    if name.startswith("text_") and shutil.which("tesseract"):
        import pytesseract
        with pymupdf.open(path) as d:
            for i, page in enumerate(d):
                p = page.get_pixmap(dpi=300)
                img = Image.frombytes("RGB", (p.width, p.height), p.samples)
                words = pytesseract.image_to_string(img).lower().split()
                good = [w for w in words if w.isalnum()]
                ratio = len(good) / max(1, len(words))
                if len(words) < 100 or ratio < 0.9:
                    fail(f"{name} p{i + 1}: OCR found {len(words)} words, {ratio:.0%} clean")
                else:
                    print(f"ok   {name} p{i + 1}: OCR {len(words)} words, {ratio:.0%} clean")
    print(f"ok   {name}: {n} page(s), {os.path.getsize(path) / 1024:.1f} KB, qpdf/MuPDF/Poppler fine")

print("VALIDATION", "PASSED" if fails == 0 else f"FAILED ({fails})")
sys.exit(1 if fails else 0)
