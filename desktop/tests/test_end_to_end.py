"""The acceptance tests from the spec, run through the real pipeline."""
import os

import pikepdf
import pymupdf
import pytest

from app import pipeline, quality
from app.compressor import CompressSettings, KB
from app.models import open_document
from app.scanner import ScanMode

HAS_OCR = quality.tesseract_available()
TARGET = CompressSettings().target_bytes  # 100 KB default


needs_ocr = pytest.mark.skipif(not HAS_OCR, reason="Tesseract not installed - readability not measurable")


def _assert_readable(job):
    """Every text page must OCR to >= 90% of the source text."""
    assert job.ocr_ran
    checked = [c for c in job.checks if c.similarity is not None]
    assert len(checked) == len(job.pages), job.checks
    for c in checked:
        assert c.similarity >= quality.SIMILARITY_WARN, f"page {c.index + 1}: {c.similarity:.2%}"
    assert job.warnings == []


@pytest.mark.parametrize("name,pages", [("text_1page", 1), ("text_5page", 5)])
def test_text_pdf_fits_100kb(sample_dir, out_dir, name, pages):
    doc = open_document(sample_dir[name])
    assert len(doc.pages) == pages
    job = pipeline.process_document(doc, CompressSettings(), out_dir, ocr_check=False)

    assert job.result.status == "ok"
    assert job.saved
    assert job.output_path == os.path.join(out_dir, f"{name}_scanned.pdf")
    size = os.path.getsize(job.output_path)
    assert size <= 100 * KB, f"{size / KB:.1f} KB"
    with pymupdf.open(job.output_path) as d:
        assert d.page_count == pages
        # page geometry preserved (US Letter)
        assert d[0].rect.width == pytest.approx(612, abs=0.5)
        assert d[0].rect.height == pytest.approx(792, abs=0.5)
    for pr in job.result.pages:
        assert pr.kind in ("jbig2", "ccitt")
        assert pr.dpi >= 150


@needs_ocr
@pytest.mark.parametrize("name", ["text_1page", "text_5page"])
def test_text_pdf_stays_readable(sample_dir, out_dir, name):
    doc = open_document(sample_dir[name])
    job = pipeline.process_document(doc, CompressSettings(), out_dir, ocr_check=True)
    assert job.result.ok and job.result.size <= TARGET
    _assert_readable(job)


def test_text_pdf_without_jbig2_uses_ccitt_g4(sample_dir, out_dir):
    """JBIG2 is optional: with it disabled we get CCITT G4 and still fit."""
    doc = open_document(sample_dir["text_1page"])
    cs = CompressSettings(try_jbig2=False)
    job = pipeline.process_document(doc, cs, out_dir, ocr_check=True)
    assert job.result.ok and job.result.size <= TARGET
    assert {p.kind for p in job.result.pages} == {"ccitt"}
    if HAS_OCR:
        _assert_readable(job)


def test_photo_page_triggers_smallest_readable_size(sample_dir, out_dir):
    doc = open_document(sample_dir["photo_page"], ScanMode.COLOR)
    job = pipeline.process_document(doc, CompressSettings(), out_dir, ocr_check=False)
    r = job.result

    # stops, does not save, and reports the smallest readable size
    assert r.status == "too_large"
    assert not job.saved
    assert not os.path.exists(job.output_path)
    assert r.min_size_kb > 100
    # ... which was produced at exactly the quality floor, never below it
    assert r.lossy_dpi == 150 and r.quality == 40
    for pr in r.pages:
        assert pr.dpi >= 150
        assert pr.quality is None or pr.quality >= 40
    with pymupdf.open(stream=r.data, filetype="pdf") as d:
        assert d.page_count == 1

    # [Save at X KB] writes exactly that file
    pipeline.save_job(job, ocr_check=False)
    assert job.saved and os.path.getsize(job.output_path) == r.size


def test_switch_to_bw_option(sample_dir, out_dir):
    """[Switch pages to B&W] re-runs from the 300-DPI render in B&W mode."""
    doc = open_document(sample_dir["mixed"], ScanMode.COLOR)
    job = pipeline.process_document(doc, CompressSettings(), out_dir, ocr_check=False)
    assert job.result.status == "too_large"
    for p in doc.pages:
        p.mode = ScanMode.BW
    job2 = pipeline.process_document(doc, CompressSettings(), out_dir, ocr_check=False)
    assert {p.kind for p in job2.result.pages} <= {"jbig2", "ccitt"}
    # the text page alone is ~40 KB in B&W; result is reported either way
    assert job2.result.status in ("ok", "too_large")


def test_drop_pages_option(sample_dir, out_dir):
    """[Let me pick pages to drop]: dropping the photo page makes it fit."""
    doc = open_document(sample_dir["mixed"], ScanMode.BW)
    doc.pages[1].mode = ScanMode.COLOR
    job = pipeline.process_document(doc, CompressSettings(), out_dir, ocr_check=False)
    assert job.result.status == "too_large"
    # per-page sizes are available so the user can see which page is heavy
    sizes = [p.nbytes for p in job.result.pages]
    assert sizes[1] > sizes[0]
    doc.pages = [doc.pages[0]]
    job2 = pipeline.process_document(doc, CompressSettings(), out_dir, ocr_check=False)
    assert job2.result.ok and job2.saved
    with pymupdf.open(job2.output_path) as d:
        assert d.page_count == 1


def test_phone_photo_end_to_end(sample_dir, out_dir):
    doc = open_document(sample_dir["phone_photo"])
    assert doc.pages[0].corners_found
    job = pipeline.process_document(doc, CompressSettings(), out_dir, ocr_check=True)
    assert job.result.ok and job.result.size <= TARGET
    if HAS_OCR:
        # no text layer: the reference is OCR of the full-quality scan
        assert all(c.similarity is None or c.similarity >= 0.9 for c in job.checks), job.checks


def test_output_metadata_stripped(sample_dir, out_dir):
    doc = open_document(sample_dir["text_1page"])
    job = pipeline.process_document(doc, CompressSettings(), out_dir, ocr_check=False)
    with pikepdf.open(job.output_path) as pdf:
        assert "/Info" not in pdf.trailer
        assert "/Metadata" not in pdf.Root
        # one image per page, nothing else (no fonts to carry around)
        page = pdf.pages[0]
        assert list(page.Resources.keys()) == ["/XObject"]
    with open(job.output_path, "rb") as f:
        raw = f.read()
    assert b"ScanPress test" not in raw and b"sample-gen" not in raw
    assert b"/ObjStm" in raw   # compressed object streams


def test_target_size_is_editable(sample_dir, out_dir):
    doc = open_document(sample_dir["text_1page"])
    job = pipeline.process_document(doc, CompressSettings(target_kb=25), out_dir, ocr_check=False)
    assert job.result.ok and job.result.size <= 25 * KB
    assert job.result.bw_dpi < 300          # had to drop resolution to fit
    job = pipeline.process_document(doc, CompressSettings(target_kb=5), out_dir, ocr_check=False)
    assert job.result.status == "too_large" and job.result.bw_dpi == 150


def test_lowers_quality_before_dpi(sample_dir, out_dir):
    """At the chosen DPI the quality is the highest that fits, and the next
    higher DPI does not fit even at the quality floor."""
    doc = open_document(sample_dir["photo_page"], ScanMode.COLOR)
    cs = CompressSettings(target_kb=450, try_jpeg2000=False)
    r = pipeline.process_document(doc, cs, out_dir, ocr_check=False).result
    assert r.ok
    if r.lossy_dpi < cs.max_dpi:
        higher = CompressSettings(target_kb=450, try_jpeg2000=False, min_dpi=r.lossy_dpi + 25)
        r2 = pipeline.process_document(doc, higher, out_dir, ocr_check=False).result
        assert r2.status == "too_large"
    if r.quality < cs.max_quality:
        from app.compressor import _PageCache
        from app.pdf_io import build_pdf
        c = _PageCache(doc.pages[0], cs)
        assert len(build_pdf([c.encode(r.lossy_dpi, r.quality + 1)])) > cs.target_bytes
