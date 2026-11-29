# ScanPress

Every PDF tool in one desktop app. The Home screen shows **five tools** and a search box
("What do you want to do?"), a **Resume session** button, and your **recent files**. Every
tool has a **← Home** button.

| Tool | What it does |
|---|---|
| 🗜️ **Compress PDF** | Shrink existing PDFs *without* scanning: text, vectors and fonts stay sharp. |
| 🧩 **PDF Tools** | **Merge** PDFs and images with page reorder, rotate and delete, or **Split** by page, range, every N pages or picked pages. |
| 📷 **Scan & Compress** | **Book mode**: unlimited pages from photos, PDFs, webcam or a watched folder, turned into one clean, tiny PDF. |
| 🔄 **Convert** | PDF, Word, Excel, PowerPoint, ODF, RTF, HTML, Markdown, TXT, CSV and images, in any direction. |
| 🌐 **Translate** | Translates documents and keeps their layout. Hindi, Tamil and 30+ languages, offline by default. |

## Tool guides

### Compress PDF
1. Drop PDFs in (batch: each file is compressed separately) and pick a preset:
   * **Max (≤100 KB)** and **Custom size (KB)** search for the highest image DPI and JPEG quality
     that fits, using the same search as the scanner. Quality is lowered before DPI, and it never
     goes below 150 DPI or JPEG 40. If the target can't be reached you get
     **"Smallest readable size is X KB"** with *Save at X KB*.
   * **Balanced** puts images at 150 DPI, JPEG 65. **High quality** uses 220 DPI, JPEG 85.
2. Only embedded images are recompressed. Each image is downsampled to the chosen DPI, measured
   from how large it is drawn on the page, and replaced only if the new version is smaller.
   Fonts are subset, metadata is stripped, and object streams are compressed.
3. You see original → final size, notes on what was done, a **Preview**, and the folder.
   Output: `<name>_compressed.pdf`.

### PDF Tools
* **Merge:** add PDFs and images (images become pages). Drag *files* in the left list to
  reorder whole files, and drag *pages* in the grid to reorder single pages. You can also rotate
  or delete pages, and tick **Compress after merge**. Text and links are copied, never rasterised.
* **Split:** choose a PDF, then:
  * **every page** → one PDF per page
  * **custom ranges**, e.g. `1-3, 5, 8-10` (mistakes are explained as you type)
  * **every N pages**
  * **pick pages** by clicking thumbnails → one new PDF

  Several output files are zipped.

### Scan & Compress (book mode)
* A *book* holds unlimited pages. **＋ Add pages** stays available the whole time, and every
  batch of photos or PDFs is **appended**, never replaced.
* **👁 Watch folder:** choose a folder (e.g. your phone's photo-sync folder). Every new image
  that appears is scanned and appended as the next page.
* **📷 Webcam:** a live view with a **Capture next page** button. **Space** also captures.
* **Two pages per photo (open book):** finds the spine, splits each photo into left + right
  pages in the right order, flattens the page curl, and removes the dark gutter shadow.
* **Page grid:** pages are numbered. Drag to reorder, rotate, delete, **rescan**, adjust a
  photo's corners, open a before/after view, and set the mode per page (B&W / Grayscale / Color).
* **Auto-save:** the book is saved as you go to `Documents/ScanPress Projects/<name>.scanpress`
  (JSON), with a `<name>.scanpress.d/` folder for the page images. Close the app any time, then
  use **Resume session** or **Open book…** to continue.
* **Finish & Compress** builds ONE PDF from all pages. The target is either the **whole file**
  (e.g. ≤ 100 KB total) or **each page** (e.g. ≤ 100 KB per page). If that's impossible above the
  quality floor, you can **Save anyway**, **Switch to B&W**, or **Switch to per-page budget**.
* Pages are processed by a thread pool and encoded in worker processes, with a per-page progress
  bar. Processed pages live on disk, never all in RAM: 200+ page books are fine.

### Convert
1. Add files (batch supported). The type is detected, and **Convert to** lists *only* valid
   targets, each labelled **Exact**, **Good** or **Approximate**. Pairs with no direct converter
   are chained, e.g. "PowerPoint (PPTX) — Approximate via PDF".
2. Convert, then read the short **report** of what was kept and what was lost, e.g.
   "2 table(s) → 2 sheet(s), merged cells kept" or "formulas saved as values".
   **Preview** shows the result.

Engines:
* **LibreOffice** (headless) handles Office, ODF, RTF and HTML ↔ PDF and conversions between
  Office formats.
* **pdf2docx** handles PDF→DOCX. Scanned PDFs go through OCR first.
* **pdfplumber** handles PDF→XLSX tables, with **camelot** as a fallback.
* **PyMuPDF** handles PDF↔images and PDF→PPTX.
* **python-docx, openpyxl, python-pptx, markdown and mammoth** handle DOCX↔XLSX (tables
  become sheets, merged cells and bold headers kept), XLSX→DOCX (real Word tables with column
  widths and displayed number formats, landscape for sheets wider than 20 columns),
  CSV↔XLSX, TXT/MD/HTML↔DOCX and PPTX→DOCX.

Without LibreOffice, the screen shows an install link, and text/Markdown/HTML still convert to
PDF.

### Translate
1. Choose a document (PDF, text or scanned; DOCX; XLSX; PPTX; TXT) or paste text.
2. The source language is detected per paragraph (lingua) and shown, e.g.
   "Detected: Hindi (98%)". You can override it. Mixed documents translate each paragraph
   from its own language.
3. Pick the target in the searchable dropdown. Hindi, Tamil, Malayalam, Telugu, Kannada,
   Bengali, Marathi, Gujarati, Punjabi, Urdu and English are pinned at the top.
4. The output is the **same format, same layout**:
   * **DOCX:** translated run by run, so bold and italic stay on the right words. Styles,
     tables, headers and footers are kept.
   * **XLSX:** text cells only. Numbers, dates and formulas are untouched.
   * **PPTX:** every text frame and table is translated, and the font shrinks if the text grows.
   * **PDF:** each text block is redacted and the translation is written into the same box
     (shrunk to fit). Scanned PDFs are OCR'd with the matching Tesseract language first.
   * Bundled **Noto fonts** cover Devanagari, Tamil, Malayalam, Telugu, Kannada, Bengali,
     Gujarati, Gurmukhi, Arabic/Urdu (right-to-left) and CJK.
5. Options: a **side-by-side bilingual PDF**, and **translated text only** (.txt or .docx).
   Use **Preview translated pages** to check before sharing.

Engines (Settings → Translation):
* **Offline: Argos Translate** is free and the default. Language packs download on first use,
  with a progress bar, and translation pivots through English when there's no direct pair.
  Argos currently has models for Hindi, Bengali and Urdu among the Indian languages. Tamil,
  Malayalam, Telugu, Kannada, Marathi, Gujarati and Punjabi need an online engine, and the app
  says so.
* **Online: Google Cloud Translation or DeepL** need an API key. It's stored in the operating
  system's credential store (Windows Credential Manager, macOS Keychain or Secret Service),
  never in a plain-text file.

Results are cached, texts are sent in batches, and every job has a progress bar and **Cancel**.

### Settings
Default target size, minimum DPI, default scan mode, output folder, translation engine and
API keys, and the LibreOffice and Tesseract paths (both are auto-detected when left empty).

## Run from source

Requires Python 3.11 or newer.

```bat
python -m venv .venv
.venv\Scripts\activate            (Linux/macOS: source .venv/bin/activate)
pip install -r requirements.txt
pip install --no-deps -r requirements-argos.txt     (offline translation, without PyTorch)
python scanpress.py               (or: python -m app)
```

Command-line mode (no window):

```bat
python scanpress.py --cli scan1.pdf photo.heic --target 100 --mode bw --out C:\Scans
python scanpress.py --cli big.pdf --save-smallest     (save even if the target can't be met)
python scanpress.py --selftest                       (generate samples and run the whole pipeline)
python scanpress.py --check-tools                    (run the engine of all 5 tools once)
```

Exit codes: `0` = all saved, `1` = some file couldn't reach the target (not saved), `2` = error.

### Optional programs
* **LibreOffice** (free, <https://www.libreoffice.org/download/>) is used for the best Office
  conversions.
* **Tesseract** is used for OCR in scanned PDFs, Translate, and the readability check.
Install [Tesseract](https://github.com/UB-Mannheim/tesseract/wiki) (Windows installer). ScanPress
finds it on `PATH` or in `C:\Program Files\Tesseract-OCR`. Without it everything works
except the readability check, and the result panel says the check was skipped.

## Build the Windows .exe

On Windows, run:

```bat
build_exe.bat
```

The script:
1. creates `.venv` and installs `requirements-dev.txt`
2. runs the test suite
3. runs PyInstaller with `ScanPress.spec` (one file, windowed, `assets\scanpress.ico` icon)
4. runs `dist\ScanPress.exe --selftest` and fails the build if the packaged app doesn't work
5. launches the app

The result is a single file, `dist\ScanPress.exe`, at roughly 150–190 MB (mostly OpenCV, Qt and MuPDF).
PyInstaller can't cross-compile, so build the .exe on Windows. `build.sh` does the same
build on Linux or macOS.

## How scanned pages are compressed

* **Always from the 300-DPI scan.** Every candidate is resampled and encoded from the
  full-quality scan, never from an already-compressed image. Pages are never upscaled.
  Low-resolution photos keep their native resolution.
* **B&W pages:** The grayscale scan is resampled to the target DPI first and then thresholded
  with Sauvola, so strokes stay crisp at lower DPI. They're encoded with
  `app/jbig2.py`, a built-in **lossless** JBIG2 generic-region encoder (MQ arithmetic coder,
  typical prediction). It produces files about 45 % smaller than CCITT G4 and needs no external
  tool. It never uses JBIG2 symbol matching, so characters can't be swapped (the "6 becomes 8"
  problem). Every JBIG2 page is decoded back and checked bit for bit, with CCITT G4 as the
  fallback.
* **Gray/color pages:** JPEG. JPEG quality is lowered first (binary search from 95 down to 40). DPI
  is lowered (300 → 150 in steps of 25) only if quality 40 isn't enough, and then quality is searched
  again at that DPI so the result is the highest quality that fits. Afterwards each page also
  tries JPEG2000 at the same measured PSNR and keeps whichever is smaller.
* **Text first.** In mixed documents, B&W text pages keep their resolution, and photo pages give up
  quality first.
* **Output:** Each page holds one image. There's no `/Info` or XMP metadata, and object streams
  are compressed by pikepdf. Fonts are never embedded because every page is an image.

### What to expect
| Document | Typical result |
|---|---|
| 1 typed page (11 pt) | ~42 KB at 300 DPI |
| 5 typed pages | ~99 KB at 150 DPI (≈20 KB/page) |
| Phone photo of a letter | ~45 KB |
| Full-page colour photo | 100–450 KB. Often hits *smallest readable size* at 100 KB |

A born-digital PDF (one with real text) usually gets **bigger** when it becomes a scanned copy,
because vector text becomes an image. The result panel says so when this happens.

### OCR readability check
After saving, each page of the final PDF is rendered at 300 DPI and OCR'd. The result is compared
with the source PDF's text layer, or for photos and scans without one, with OCR of the
full-quality 300-DPI scan. Pages below **90 %** word similarity are flagged.

## Project layout

```
scanpress.py              launcher / PyInstaller entry point
app/
  core/                   shared engine used by every tool
    scanner.py            scan step: edges, warp, deskew, shadows, contrast, B&W/gray/color
    compressor.py         encoders + the DPI/quality search, quality floor, smallest-readable rule
    jbig2.py              lossless JBIG2 encoder
    pdf_io.py             reading inputs, writing image PDFs, metadata stripping
    pdfcompress.py        Compress PDF (image recompression, fonts subset, object streams)
    pdfops.py             Merge / Split (PyMuPDF, links kept)
    book.py, bookspread.py, watch.py   book mode: disk-backed sessions, spreads, watch folder
    convert/              registry (quality labels, chaining) + LibreOffice, PDF, Office converters
    translate/            detection, engines (Argos/Google/DeepL), document translators
    fonts.py              bundled Noto fonts
    quality.py, models.py, pipeline.py
  ui/                     home.py, style.py, one screen per tool, dialogs.py (settings, previews)
  cli.py                  --cli / --selftest / --check-tools
assets/fonts/             Noto fonts (OFL) bundled into the .exe
tests/                    pytest suite for every tool
```

## Tests

```bat
pip install -r requirements-dev.txt
pip install --no-deps -r requirements-argos.txt
pytest -q
```

The suite generates all its own sample files. It checks:

* **Scan pipeline:** 1-page and 5-page text PDFs come out ≤ 100 KB and stay readable by OCR; a
  photo page triggers *smallest readable size*; quality is lowered before DPI; nothing is upscaled;
  the JBIG2 and G4 encoders are bit-exact.
* **Compress PDF:** text PDFs keep their text and fonts. On an image-heavy PDF, the presets and the
  target search work and images are downsampled to the chosen DPI, and an impossible target
  reports the smallest readable size.
* **PDF Tools:** a merge of 3 PDFs with file *and* page reordering, a rotation and a link kept;
  images become pages; split by `1-3,5` (plus every page, every N and picked pages); clear
  messages for invalid ranges.
* **Book mode:**
  * 20 pages added in 3 batches → one 20-page PDF in the right order;
  * save → reload → continue → finish;
  * per-page budget;
  * spread split of a generated two-page photo (spine found, correct order, curl flattened);
  * open-book sessions, the watch folder and webcam frames are appended.

  `SCANPRESS_BIG_BOOK=1` adds a 200-page memory test.
* **Convert:**
  * DOCX↔XLSX round trip with 2 tables (merged cells, bold headers, numbers);
  * XLSX→DOCX with 3 sheets (displayed number formats, landscape for wide sheets);
  * PDF→DOCX, including scanned PDFs through OCR; PDF→XLSX tables; PDF→images and PPTX;
  * CSV, Markdown and HTML conversions; PPTX→DOCX;
  * DOCX→PDF through LibreOffice (skipped if LibreOffice is missing);
  * **every target the dropdown offers, for every input format, produces a valid file**
    (≈380 conversions).
* **Translate:**
  * language detection on English, Hindi and Tamil, and on mixed documents;
  * caching, batching and cancelling;
  * the Google and DeepL request formats, and refusing to store API keys without a secure
    keyring;
  * DOCX, XLSX, PPTX, PDF and pasted-text layout handling;
  * real offline EN→HI translation of a DOCX that keeps its table and bold text;
  * a translated PDF that renders Devanagari with no missing-glyph boxes;
  * every bundled font covers its script.
* **GUI:** every tool is opened from Home and runs a real job; Home search, Enter and Alt+Home are
  checked; the CLI is tested too.
