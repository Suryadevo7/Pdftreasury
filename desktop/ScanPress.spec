# PyInstaller spec: one-file, windowed (no console) ScanPress executable.
# Build with:  pyinstaller --noconfirm --clean ScanPress.spec
# (equivalent to: pyinstaller --onefile --windowed --icon assets/scanpress.ico ...)
import sys

block_cipher = None

from PyInstaller.utils.hooks import collect_data_files, collect_submodules

EXCLUDES = [
    # big things we never use (argostranslate's optional stanza/spacy pull in PyTorch)
    "tkinter", "matplotlib", "scipy", "skimage", "IPython", "pytest",
    "torch", "stanza", "spacy", "thinc", "minisbd", "onnxruntime", "tensorflow",
    "pymupdf4llm", "pymupdf_layout",
    "PySide6.QtWebEngineCore", "PySide6.QtWebEngineWidgets", "PySide6.QtWebEngineQuick",
    "PySide6.QtQml", "PySide6.QtQuick", "PySide6.QtQuickWidgets", "PySide6.Qt3DCore",
    "PySide6.QtCharts", "PySide6.QtDataVisualization", "PySide6.QtMultimedia",
    "PySide6.QtNetwork", "PySide6.QtPdf", "PySide6.QtPdfWidgets", "PySide6.QtSql",
    "PySide6.QtTest", "PySide6.QtOpenGL", "PySide6.QtOpenGLWidgets", "PySide6.QtSvg",
    "PySide6.QtDesigner", "PySide6.QtBluetooth", "PySide6.QtPositioning",
]

a = Analysis(
    ["scanpress.py"],
    pathex=["."],
    binaries=[],
    datas=[("assets/scanpress.png", "assets"), ("assets/scanpress.ico", "assets"),
           ("assets/fonts", "assets/fonts")]           # bundled Noto fonts (OFL) for translation
          + collect_data_files("lingua")               # language models
          + collect_data_files("docx") + collect_data_files("pptx")     # default templates
          + collect_data_files("pdf2docx") + collect_data_files("argostranslate"),
    hiddenimports=["pillow_heif", "pytesseract", "watchdog.observers", "watchdog.observers.polling",
                   "lingua", "argostranslate", "ctranslate2", "sentencepiece", "sacremoses",
                   "pdf2docx", "pdfplumber", "camelot", "docx", "openpyxl", "pptx", "markdown", "mammoth",
                   "fontTools"]
                  + collect_submodules("keyring.backends") + collect_submodules("app"),
    hookspath=[],
    runtime_hooks=[],
    excludes=EXCLUDES,
    noarchive=False,
)
# Drop payload we never load: PyMuPDF's AI layout models and Qt Quick/QML/PDF
# libraries (plus the plugins that would pull them in).
# lingua 1.x: keep only the language models ScanPress offers
sys.path.insert(0, ".")
from app.core.translate.languages import LANGS
KEEP_LANG = {l.code for l in LANGS}


def _lang_model_ok(name):
    parts = name.replace("\\", "/").split("/")
    if len(parts) > 2 and parts[0] == "lingua" and parts[1] == "language-models":
        return parts[2] in KEEP_LANG
    return True


DROP = ("pymupdf/layout/", "Qt6Quick", "Qt6Qml", "Qt6Pdf", "VirtualKeyboard",
        "virtualkeyboard", "qtquick", "Qt6WebEngine", "Qt6Network", "libqtvirtualkeyboard")


def _keep(entry):
    name = entry[0].replace("\\", "/")
    return not any(x in name for x in DROP)


a.binaries = [b for b in a.binaries if _keep(b)]
a.datas = [d for d in a.datas if _keep(d) and _lang_model_ok(d[0])]

pyz = PYZ(a.pure, a.zipped_data, cipher=block_cipher)

exe = EXE(
    pyz,
    a.scripts,
    a.binaries,
    a.datas,
    [],
    name="ScanPress",
    debug=False,
    strip=False,
    upx=False,
    runtime_tmpdir=None,
    console=False,                     # --windowed
    disable_windowed_traceback=False,
    icon="assets/scanpress.ico",
)
