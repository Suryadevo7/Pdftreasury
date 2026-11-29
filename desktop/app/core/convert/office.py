"""LibreOffice (headless) conversions: Office / ODF / RTF / HTML <-> each
other and -> PDF."""
from __future__ import annotations

import glob
import os
import shutil
import subprocess
import tempfile

from .registry import register

INSTALL_URL = "https://www.libreoffice.org/download/download/"
_custom_path: str | None = None
_cache: dict[str, str | None] = {}

_CANDIDATES = [
    r"C:\Program Files\LibreOffice\program\soffice.exe",
    r"C:\Program Files (x86)\LibreOffice\program\soffice.exe",
    "/Applications/LibreOffice.app/Contents/MacOS/soffice",
    "/usr/bin/soffice", "/usr/lib/libreoffice/program/soffice", "/opt/libreoffice/program/soffice",
]


def set_path(path: str | None) -> None:
    """Use a user-configured soffice path (Settings)."""
    global _custom_path
    _custom_path = path or None
    _cache.clear()


def find_soffice() -> str | None:
    if "exe" in _cache:
        return _cache["exe"]
    exe = None
    if _custom_path and os.path.exists(_custom_path):
        exe = _custom_path
    else:
        exe = shutil.which("soffice") or shutil.which("libreoffice") or shutil.which("soffice.exe")
        if not exe:
            exe = next((p for p in _CANDIDATES if os.path.exists(p)), None)
    _cache["exe"] = exe
    return exe


def available() -> bool:
    return find_soffice() is not None


# target format -> LibreOffice filter (by source family where it matters)
_FILTERS = {
    "pdf": {"writer": "pdf:writer_pdf_Export", "calc": "pdf:calc_pdf_Export",
            "impress": "pdf:impress_pdf_Export", "web": "pdf:writer_web_pdf_Export"},
    "docx": "docx:MS Word 2007 XML", "doc": "doc:MS Word 97", "odt": "odt:writer8",
    "rtf": "rtf:Rich Text Format",
    "xlsx": "xlsx:Calc MS Excel 2007 XML", "xls": "xls:MS Excel 97", "ods": "ods:calc8",
    "csv": "csv:Text - txt - csv (StarCalc):44,34,76,1",
    "pptx": "pptx:Impress MS PowerPoint 2007 XML", "ppt": "ppt:MS PowerPoint 97",
    "odp": "odp:impress8",
}
_FAMILY = {"docx": "writer", "doc": "writer", "odt": "writer", "rtf": "writer", "html": "web",
           "xlsx": "calc", "xls": "calc", "ods": "calc", "csv": "calc",
           "pptx": "impress", "ppt": "impress", "odp": "impress"}


def run(src: str, dst_fmt: str, out: str, timeout: int = 240) -> None:
    exe = find_soffice()
    if not exe:
        raise RuntimeError(f"LibreOffice is not installed. Get it free at {INSTALL_URL}")
    from .registry import detect
    fam = _FAMILY.get(detect(src) or "", "writer")
    filt = _FILTERS[dst_fmt]
    if isinstance(filt, dict):
        filt = filt[fam]
    with tempfile.TemporaryDirectory(prefix="scanpress_lo_") as td:
        profile = "file:///" + os.path.join(td, "profile").replace("\\", "/").lstrip("/")
        outdir = os.path.join(td, "out")
        os.makedirs(outdir)
        cmd = [exe, f"-env:UserInstallation={profile}", "--headless", "--norestore", "--nologo",
               "--nodefault", "--nolockcheck", "--convert-to", filt, "--outdir", outdir, src]
        if fam == "calc" and src.lower().endswith(".csv"):
            cmd[-1:-1] = ["--infilter=CSV:44,34,76,1"]
        kw = {"creationflags": 0x08000000} if os.name == "nt" else {}
        r = subprocess.run(cmd, capture_output=True, timeout=timeout, **kw)
        produced = glob.glob(os.path.join(outdir, "*"))
        if r.returncode != 0 or not produced:
            msg = (r.stderr or r.stdout or b"").decode(errors="replace").strip()[-400:]
            raise RuntimeError(f"LibreOffice could not convert the file. {msg}")
        shutil.move(produced[0], out)


def _lo(dst):
    def fn(src, out, ctx):
        run(src, dst, out)
        ctx.note("converted with LibreOffice")
    return fn


WRITER = ("docx", "doc", "odt", "rtf")
CALC = ("xlsx", "xls", "ods", "csv")
IMPRESS = ("pptx", "ppt", "odp")

for _d in WRITER:
    register(WRITER + ("html",), _d, "Good", "libreoffice", available)(_lo(_d))
for _d in CALC:
    register(CALC, _d, "Good" if _d != "csv" else "Approximate", "libreoffice", available)(_lo(_d))
for _d in IMPRESS:
    register(IMPRESS, _d, "Good", "libreoffice", available)(_lo(_d))
register(WRITER + CALC + IMPRESS + ("html",), "pdf", "Good", "libreoffice", available)(_lo("pdf"))
