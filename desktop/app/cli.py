"""Command-line mode (also used by the packaged .exe for --selftest).

    ScanPress --cli file1.pdf photo.jpg --target 100 --mode bw --out OUTDIR
    ScanPress --selftest [--log selftest.log]
"""
from __future__ import annotations

import argparse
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
    ap.add_argument("--log", default=None, help="also write messages to this file")
    args, _ = ap.parse_known_args(argv)
    log = _log_to(args.log)

    if args.selftest:
        return selftest(log)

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
