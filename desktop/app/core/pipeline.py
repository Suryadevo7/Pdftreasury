"""End-to-end processing of one document: scan -> compress -> save -> check.

Used by both the GUI worker threads and the command line, so it has no Qt
dependency.
"""
from __future__ import annotations

import os
from dataclasses import dataclass, field
from typing import Callable

import numpy as np

from . import pdf_io, quality
from .compressor import Cancelled, CompressResult, CompressSettings, compress_pages, write_output
from .models import Document, PageItem
from .scanner import ScanMode, rotate90

Progress = Callable[[float, str], None]


@dataclass
class DocJob:
    doc: Document
    pages: list[PageItem]
    result: CompressResult
    output_path: str
    saved: bool = False
    checks: list[quality.PageCheck] = field(default_factory=list)
    ocr_ran: bool = False
    error: str = ""

    @property
    def original_size(self) -> int:
        return self.doc.original_size()

    @property
    def warnings(self) -> list[str]:
        out = []
        for c in self.checks:
            if c.warn:
                out.append(f"Page {c.index + 1}: text similarity {c.similarity:.0%} "
                           f"(below {quality.SIMILARITY_WARN:.0%}) - check readability")
        return out


def _sub(progress: Progress | None, lo: float, hi: float) -> Progress:
    def f(frac: float, msg: str):
        if progress:
            progress(lo + (hi - lo) * frac, msg)
    return f


def scan_pages(pages: list[PageItem], progress: Progress | None = None,
               cancel: Callable[[], bool] | None = None) -> None:
    for i, p in enumerate(pages):
        if cancel and cancel():
            raise Cancelled()
        if progress:
            progress(i / max(1, len(pages)), f"Scanning page {i + 1}/{len(pages)}")
        p.scan()
    if progress:
        progress(1.0, "Scanned")


def process_document(doc: Document, settings: CompressSettings, output_folder: str | None = None,
                     ocr_check: bool = True, pages: list[PageItem] | None = None,
                     progress: Progress | None = None,
                     cancel: Callable[[], bool] | None = None,
                     save_if_too_large: bool = False) -> DocJob:
    """Scan every page, then compress automatically.

    If the target is met the file is saved (and OCR-checked). If not, the job
    is returned unsaved with result.status == "too_large" so the caller can
    offer the user a choice (save smallest / switch to B&W / drop pages).
    """
    pages = list(doc.pages if pages is None else pages)
    if not pages:
        raise ValueError(f"{doc.name}: no pages left to process")
    scan_pages(pages, _sub(progress, 0.0, 0.45), cancel)
    result = compress_pages(pages, settings, _sub(progress, 0.45, 0.85), cancel)
    job = DocJob(doc, pages, result, doc.output_path(output_folder))
    if result.ok or save_if_too_large:
        save_job(job, ocr_check, _sub(progress, 0.85, 1.0), cancel)
    elif progress:
        progress(1.0, f"{doc.name}: smallest readable size is {result.min_size_kb:.0f} KB")
    return job


def save_job(job: DocJob, ocr_check: bool = True, progress: Progress | None = None,
             cancel: Callable[[], bool] | None = None) -> DocJob:
    write_output(job.result, job.output_path)
    job.saved = True
    if ocr_check and quality.tesseract_available():
        job.checks = check_job(job, progress, cancel)
        job.ocr_ran = True
    if progress:
        progress(1.0, f"Saved {os.path.basename(job.output_path)}")
    return job


def check_job(job: DocJob, progress: Progress | None = None,
              cancel: Callable[[], bool] | None = None) -> list[quality.PageCheck]:
    """OCR each final page and compare it with the source text.

    Reference text = the source PDF's text layer when it has one, otherwise
    OCR of the full-quality 300-DPI scan (so we measure what compression lost).
    """
    checks = []
    n = len(job.pages)
    for i, p in enumerate(job.pages):
        if cancel and cancel():
            break
        if progress:
            progress(i / n, f"Checking readability {i + 1}/{n}")
        ref = p.source_text()
        try:
            if len("".join(ref.split())) < quality.MIN_SOURCE_CHARS:
                img = p.scan().render()
                if p.mode == ScanMode.COLOR or img.ndim == 3:
                    img = img if img.ndim == 2 else img.mean(axis=2).astype(np.uint8)
                ref = quality.ocr(img)
            if len("".join(ref.split())) < quality.MIN_SOURCE_CHARS:
                checks.append(quality.PageCheck(i, None, "no text"))
                continue
            final = pdf_io.render_pdf_bytes_page(job.result.data, i, 300)
            final = rotate90(final, -p.rotation)      # OCR upright text
            got = quality.ocr(final)
            checks.append(quality.PageCheck(i, quality.similarity(ref, got)))
        except Exception as e:  # OCR problems must never break saving
            checks.append(quality.PageCheck(i, None, f"OCR failed: {e}"))
    return checks
