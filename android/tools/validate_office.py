"""Open every Office file the Kotlin core wrote with independent readers
(python-docx, openpyxl) - proof that Word/Excel-compatible files come out."""
import glob
import os
import sys
import zipfile

import docx
import openpyxl

folder = sys.argv[1] if len(sys.argv) > 1 else os.path.join(os.path.dirname(__file__), "..", "core", "build", "test-pdfs", "office")
fails = 0
for path in sorted(glob.glob(os.path.join(folder, "*"))):
    name = os.path.basename(path)
    try:
        if path.endswith(".docx"):
            d = docx.Document(path)
            info = f"{len(d.paragraphs)} paragraphs, {len(d.tables)} tables"
        elif path.endswith(".xlsx"):
            wb = openpyxl.load_workbook(path)
            info = f"sheets {wb.sheetnames}"
        elif path.endswith(".zip"):
            with zipfile.ZipFile(path) as z:
                assert z.testzip() is None
                info = f"zip {z.namelist()}"
        else:
            info = f"{len(open(path, encoding='utf-8').read())} chars"
        print(f"ok   {name}: {info}")
    except Exception as e:
        fails += 1
        print(f"FAIL {name}: {type(e).__name__}: {e}")
print("OFFICE VALIDATION", "PASSED" if not fails else f"FAILED ({fails})")
sys.exit(1 if fails else 0)
