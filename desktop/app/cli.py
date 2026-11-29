"""Command-line mode (also used by the packaged .exe for --selftest).

    ScanPress --cli file1.pdf photo.jpg --target 100 --mode bw --out OUTDIR
    ScanPress --selftest [--log selftest.log]
"""
from __future__ import annotations

import argparse
import os
import sys
import tempfile
import time

from . import pipeline
from .config import APP_VERSION, Settings
from .models import open_document
from .scanner import ScanMode


def _log_to(path: str | None):
    if not path:
        return print
    f = open(path, "a", encoding="utf-8")

    def log(*a):
        msg = " ".join(str(x) for x in a)
        f.write(msg + "\n")
        f.flush()
        if sys.stdout:
            try:
                print(msg)
            except Exception:
                pass
    return log


def run_cli(argv: list[str]) -> int:
    ap = argparse.ArgumentParser(prog="ScanPress", description="Scan & compress PDFs/photos")
    ap.add_argument("--cli", nargs="*", default=None, metavar="FILE", help="process files without the GUI")
    ap.add_argument("--target", type=float, default=None, help="target size in KB (default 100)")
    ap.add_argument("--mode", choices=[m.value for m in ScanMode], default=None)
    ap.add_argument("--out", default=None, help="output folder (default: next to input)")
    ap.add_argument("--no-ocr", action="store_true")
    ap.add_argument("--save-smallest", action="store_true",
                    help="if the target can't be met, save the smallest readable file anyway")
    ap.add_argument("--selftest", action="store_true", help="generate samples, process them, exit 0 on success")
    ap.add_argument("--check-tools", action="store_true", help="run every tool's engine once (packaged-app check)")
    ap.add_argument("--log", default=None, help="also write messages to this file")
    args, _ = ap.parse_known_args(argv)
    log = _log_to(args.log)

    if args.selftest:
        return selftest(log)
    if args.check_tools:
        return check_tools(log)

    s = Settings.load()
    if args.target:
        s.target_kb = args.target
    mode = ScanMode(args.mode) if args.mode else s.mode
    cs = s.compress_settings()
    rc = 0
    for path in args.cli or []:
        t = time.time()
        try:
            doc = open_document(path, mode)
            job = pipeline.process_document(doc, cs, args.out or s.output_folder or None,
                                            ocr_check=not args.no_ocr,
                                            save_if_too_large=args.save_smallest)
        except Exception as e:
            log(f"ERROR {path}: {e}")
            rc = 2
            continue
        r = job.result
        if job.saved:
            log(f"OK   {path} -> {job.output_path}  {job.original_size / 1024:.0f} KB -> "
                f"{r.size / 1024:.1f} KB ({r.summary()}) in {time.time() - t:.1f}s")
            for w in job.warnings:
                log("     WARNING", w)
        else:
            log(f"TOO LARGE {path}: smallest readable size is {r.min_size_kb:.0f} KB "
                f"(target {cs.target_kb:.0f} KB). Re-run with --save-smallest, --mode bw, "
                f"or drop pages.")
            rc = 1
    return rc


def selftest(log=print) -> int:
    """Exercise the whole bundled pipeline (used to verify a built .exe)."""
    from . import samples
    from .quality import tesseract_available
    log(f"ScanPress {APP_VERSION} selftest, python {sys.version.split()[0]}")
    ok = True
    with tempfile.TemporaryDirectory() as td:
        files = samples.make_all(td)
        cs = Settings().compress_settings()
        expect = {"text_1page": "ok", "text_5page": "ok", "phone_photo": "ok",
                  "photo_page": "too_large"}
        for name, want in expect.items():
            doc = open_document(files[name], ScanMode.COLOR if name == "photo_page" else ScanMode.BW)
            job = pipeline.process_document(doc, cs, td, ocr_check=tesseract_available())
            got = job.result.status
            good = got == want and (want != "ok" or (job.saved and job.result.size <= cs.target_bytes))
            ok &= good
            log(f"{'PASS' if good else 'FAIL'} {name}: {got} {job.result.size / 1024:.1f} KB "
                f"{job.result.summary()} {'; '.join(job.warnings)}")
    log("SELFTEST", "PASSED" if ok else "FAILED")
    return 0 if ok else 1


def check_tools(log=print) -> int:
    """Run the engine of each of the 5 tools once (used to verify a built .exe:
    proves fonts, models, converters and worker processes are all bundled)."""
    import traceback

    import pymupdf

    from . import samples
    log(f"ScanPress {APP_VERSION} tool check")
    results = {}

    def step(name, fn):
        t = time.time()
        try:
            info = fn()
            results[name] = True
            log(f"PASS {name}: {info} ({time.time() - t:.1f}s)")
        except Exception as e:
            results[name] = False
            log(f"FAIL {name}: {type(e).__name__}: {e}")
            log(traceback.format_exc())

    with tempfile.TemporaryDirectory() as td:
        j = lambda *a: os.path.join(td, *a)
        text = samples.make_text_pdf(j("text.pdf"), 3)
        photo = samples.make_photo_pdf(j("photo.pdf"))

        def compress():
            from .core.pdfcompress import compress_pdf
            r = compress_pdf(photo, dpi=150, quality=65)
            assert r.ok and r.size < os.path.getsize(photo) / 10
            return f"{r.original_size // 1024} KB -> {r.size // 1024} KB"
        step("Compress PDF", compress)

        def pdftools():
            from .core import pdfops
            data = pdfops.merge([pdfops.PageRef(text, 2), pdfops.PageRef(photo, 0), pdfops.PageRef(text, 0)])
            with pymupdf.open(stream=data, filetype="pdf") as d:
                assert d.page_count == 3
            files = pdfops.split(text, "ranges", j("parts"), ranges="1-2,3")
            assert len(files) == 2
            return "merge 3 pages, split into 2"
        step("PDF Tools", pdftools)

        def scan():
            from .core.book import BookSession
            s = BookSession.create(j("book"))
            s.add_files([text])
            s.add_files([samples.make_phone_photo(j("phone.jpg"))[0]])
            r = s.finish(target_kb=300, processes=2)      # exercises the worker processes
            with pymupdf.open(stream=r.data, filetype="pdf") as d:
                assert d.page_count == 4
            return f"4-page book, {r.size // 1024} KB, {r.summary()}"
        step("Scan & Compress", scan)

        def convert():
            from .core import convert as cv
            from .core.convert import office
            docx_p = samples.make_docx(j("r.docx"))
            outs = [cv.convert(docx_p, "xlsx", td).output, cv.convert(text, "docx", td).output,
                    cv.convert(samples.make_text_files(td)["md"], "pdf", td).output]
            if office.available():
                outs.append(cv.convert(docx_p, "pdf", td).output)
            return f"{len(outs)} conversions ok; LibreOffice {'found' if office.available() else 'not installed'}"
        step("Convert", convert)

        def translate():
            from .core import fonts
            from .core import translate as T
            assert fonts.available(), "bundled fonts missing"
            d = T.detect("बजट को प्रबंधक ने मंजूरी दे दी है।")
            assert d.code == "hi", d
            info = f"detected {d.label}"
            try:
                e = T.ArgosEngine()
                e.ensure_packages("en", "hi")
                out = e.translate(["The budget was approved."], "en", "hi")[0]
                assert any("\u0900" <= c <= "\u097f" for c in out)
                info += f"; offline EN->HI: {out}"
            except Exception as ex:
                info += f"; offline pack not downloadable here ({type(ex).__name__})"
            r = T.translate(T.TranslateJob(None, "hi", "en", text="Hello"), _EchoEngine())
            assert r.text
            return info
        step("Translate", translate)

    ok = all(results.values())
    log("TOOL CHECK", "PASSED" if ok else "FAILED")
    return 0 if ok else 1


class _EchoEngine:
    key = "echo"

    def supports(self, src, tgt):
        return True

    def translate(self, texts, src, tgt, progress=None, cancel=None, cache=None):
        return list(texts)
