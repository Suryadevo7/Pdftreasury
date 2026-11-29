# ScanPress

A desktop PDF scanner and compressor. Drop in PDFs or phone photos, and ScanPress
turns every page into a clean scanned copy, then compresses it to a target
size (100 KB by default) while keeping the text readable.

```
input (PDF / JPG / PNG / HEIC)
  → SCAN:     300-DPI render  /  photo edge detection + perspective warp (drag the 4 corners)
              → deskew → shadow removal (background division) → contrast boost
              → mode: B&W (Sauvola → 1-bit) | Grayscale (light denoise) | Color
  → COMPRESS: B&W → lossless JBIG2 (built in) or CCITT G4 fallback
              gray/color → JPEG, or JPEG2000 when it's smaller at the same quality
              search for the highest quality that fits; floor = 150 DPI / JPEG q40
  → OUTPUT:   <name>_scanned.pdf, metadata stripped, compressed object streams
              + OCR readability check (if Tesseract is installed)
```

## Run from source

Requires Python 3.11 or newer.

```bat
python -m venv .venv
.venv\Scripts\activate            (Linux/macOS: source .venv/bin/activate)
pip install -r requirements.txt
python scanpress.py               (or: python -m app)
```

Command-line mode (no window):

```bat
python scanpress.py --cli scan1.pdf photo.heic --target 100 --mode bw --out C:\Scans
python scanpress.py --cli big.pdf --save-smallest     (save even if the target can't be met)
python scanpress.py --selftest                       (generate samples and run the whole pipeline)
```

Exit codes: `0` = all saved, `1` = some file couldn't reach the target (not saved), `2` = error.

### Optional: OCR readability check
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

## Using it

1. **Add files.** Drag PDFs or photos onto the window, or click the drop zone. Each file is
   a separate job (batch mode) and is saved as `<name>_scanned.pdf`.
2. **Photos.** The document edges are detected automatically, and you can drag the four corners
   before continuing. Use *Adjust corners…* to edit them again later.
3. **Pages.** Drag thumbnails to reorder them, rotate or delete pages, and set the scan mode per page
   (B&W Document is the default). *Before / after…* (or a double-click) opens a side-by-side preview.
4. **Scan & Compress.** All work runs in background threads, so the window stays responsive.
   Cancel is available.
5. **Results.** For each file you see the original size → final size, the DPI and quality chosen,
   OCR warnings, *Preview final file* (page by page at 50–200 % zoom) and *Open folder*.
   If the target can't be met without going below 150 DPI or JPEG quality 40, nothing is
   saved, and you get: **Smallest readable size is X KB** with
   **[Save at X KB] [Switch pages to B&W] [Let me pick pages to drop]**.

**Settings:** target size (KB), default scan mode, minimum DPI (150–300), output folder,
OCR check on/off, corner confirmation for photos, and JBIG2 / JPEG2000 on/off.
Settings are stored in `%APPDATA%\ScanPress\settings.json`.

## How the compression works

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
scanpress.py            launcher / PyInstaller entry point
app/
  scanner.py            edge detection, warp, deskew, shadow removal, contrast, Sauvola, modes
  compressor.py         encoders + size search (DPI / quality), JPEG2000 pass
  jbig2.py              lossless JBIG2 generic-region encoder (pure Python + NumPy)
  pdf_io.py             PDF/image input, PDF writer (pikepdf), metadata stripping
  models.py             Document / PageItem (cached scans, rotation, corners)
  pipeline.py           scan → compress → save → OCR check (shared by GUI and CLI)
  quality.py            Tesseract OCR + text similarity
  config.py             settings (JSON)
  cli.py                --cli / --selftest
  samples.py            generates sample PDFs and a fake phone photo (tests, self-test)
  ui/main_window.py     main window: drop zone, thumbnail grid, run bar, result panel
  ui/dialogs.py         settings, corner editor, before/after, final preview, drop pages
  ui/qt_utils.py        worker threads → GUI-thread signals, image conversion
tests/                  pytest suite (samples are generated on the fly)
assets/                 icon (regenerate with tools/make_icon.py)
ScanPress.spec          PyInstaller spec (one file, windowed, icon)
build_exe.bat           Windows build script
build.sh                Linux/macOS build script
```

## Tests

```bat
pip install -r requirements-dev.txt
pytest -q
```

The suite generates its own sample files: 1-page and 5-page typed PDFs, a full-page photo PDF,
a mixed PDF and a fake perspective-distorted phone photo with a shadow. It checks:
* the 1-page and 5-page text PDFs come out ≤ 100 KB, at ≥ 150 DPI, and OCR ≥ 90 % similar
  to the source (the OCR test is skipped when Tesseract is missing)
* the photo page triggers *smallest readable size*: nothing is saved, the result was made at exactly
  150 DPI / q40, and *Save at X KB*, *Switch to B&W* and *Drop pages* all work
* quality is lowered before DPI, the target size can be edited, pages are never upscaled, and
  metadata is stripped
* the JBIG2 and G4 encoders are bit-exact, corner detection, deskew and shadow removal work
* the CLI works, and a full GUI run (offscreen Qt) completes
