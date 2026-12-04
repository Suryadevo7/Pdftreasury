# PDF Treasury: ScanPress

Every PDF tool in one app. The desktop app has a Home screen with five tools:
**Compress PDF**, **PDF Tools** (merge / split), **Scan & Compress** (book mode, unlimited pages),
**Convert** (any format ↔ any format) and **Translate** (keeps the layout; Hindi, Tamil and 30+
languages). The Android app has the same Home screen and the same five tools. Full tool guides
are in [desktop/README.md](desktop/README.md).

| | Windows desktop | Android |
|---|---|---|
| Folder | [`desktop/`](desktop/) | [`android/`](android/) |
| Tech | Python, PySide6, PyMuPDF, OpenCV, pikepdf | Kotlin, OpenCV, PdfBox-Android, ML Kit (OCR, translation, language ID) |
| Download | `ScanPress-windows.exe` | `ScanPress-android-arm64-v8a.apk` |

**Downloads:** see [Releases](../../releases). Every push to `main` is built, tested
and published as the *latest* release. Pushing a tag like `v1.0.0` creates a versioned release.

## Android: what's different

All five tools are on Android, with a few differences:

* **Convert:** PDF, Word (DOCX), Excel (XLSX), CSV, PowerPoint (PPTX), text, Markdown, HTML,
  JPG/PNG/WebP/HEIC all work. Old DOC/XLS/PPT, OpenDocument (ODT/ODS/ODP) and RTF files need
  LibreOffice, so the Android app says so and points you to the Windows app.
  * Documents → PDF are laid out with the phone's fonts, so Hindi, Tamil and other scripts
    render correctly.
  * PDF → Word recovers text, paragraphs and headings. Scanned pages are read with on-device OCR.
* **Translate:** the default engine is Google ML Kit, on device and free. Each language model
  (~30 MB) is downloaded once. ML Kit has no Malayalam, Punjabi or Nepali; for those, choose
  Google Cloud or DeepL in Settings and add your API key. Keys are stored encrypted.
  * PDFs keep their layout: the page stays as a picture with the text removed, and the
    translation is drawn back in the same boxes. There's also a side-by-side bilingual PDF.
* **Scan & Compress:**
  * **📷 Scan with camera** opens Google's document scanner, the same "document mode" as phone
    cameras: live edge detection, auto-capture, crop and rotate, as many pages as you like. On
    phones without it, the normal camera app is used and ScanPress auto-crops each photo.
  * **Auto-crop (document mode)** finds the sheet of paper in every photo, and in PDF pages that
    are photos of paper, then flattens it. Each side is fitted to the paper's real edge, so
    corners land within a couple of pixels. Typed (digital) PDF pages are never cropped.
    Pages that were cropped show ✂ in the grid; ⌗ adjusts the corners of any page.
  * **Unlimited pages:** books live on disk, pages are processed one at a time, and the final PDF
    is streamed to a file, so 1000+ page books and very large PDFs don't run out of memory. Long
    jobs keep going with the screen off and show their progress in a notification.
  * **Strict size (on by default, Settings):** the target KB is always met. If the readable floor
    (150 DPI / JPEG q40) is still too big, quality and DPI keep dropping until the file fits, and
    the result warns that text may be hard to read. In Compress PDF, if text, fonts and drawings
    alone are over the target, the pages are turned into images to fit. Turn it off to stop at the
    smallest readable size instead.
  * There is no watch folder. Instead, use the camera or *Share → ScanPress*. Books are saved as
    you go, so you can resume them from Home.
* **Compress PDF** handles large PDFs (hundreds of images) one image at a time.

## What it does

1. **Input:** PDFs or photos (JPG, PNG, HEIC). On Android you can also take a photo with the
   camera or *Share → ScanPress* from any app.
2. **Scan:** PDF pages are rendered at 300 DPI. In photos the document edges are detected, and you
   can drag the 4 corners before the page is flattened. Then each page is deskewed, shadows are
   removed and contrast is boosted. Modes: **B&W Document** (Sauvola → 1-bit, the default),
   **Grayscale**, or **Color**, chosen per page with a before/after preview.
3. **Compress:** this runs automatically after scanning.
   * B&W pages use **lossless JBIG2**, from an encoder built into the app (≈45 % smaller than
     CCITT G4). It never uses symbol matching, so characters can't be swapped.
   * Gray and colour pages use JPEG. Quality is lowered first (95 → 40), and DPI only after that
     (300 → 150). The app picks the highest quality that fits.
   * It never goes below 150 DPI or JPEG quality 40. If the target can't be met it shows
     **"Smallest readable size is X KB"** with *Save at X KB / Switch pages to B&W /
     Let me pick pages to drop*.
4. **Output:** `<name>_scanned.pdf` with no metadata, original → final size, a page preview,
   and an **OCR readability check** that warns if any page drops below 90 % text similarity.

## Install

**Android:** download `ScanPress-android-arm64-v8a.apk` from Releases, open it, and allow
"install unknown apps" when asked. Android 8.0 or newer. Output goes to
`Downloads/ScanPress`.

* Use `armeabi-v7a` for old 32-bit phones and `universal` if unsure (bigger download).
* Every build is signed with the same key, so new versions install as updates.

**Windows:** download `ScanPress-windows.exe` and run it. There's no installer. For the OCR
readability check, also install [Tesseract](https://github.com/UB-Mannheim/tesseract/wiki).

## Build it yourself

* **Windows:** `desktop\build_exe.bat`. See [desktop/README.md](desktop/README.md).
* **Android:** install JDK 17+ and the Android SDK, then run:
  ```
  cd android
  ./gradlew :core:test :app:assembleRelease     # APKs in app/build/outputs/apk/release/
  ./gradlew :app:connectedDebugAndroidTest      # on a connected phone/emulator
  ```
  For a Play Store build, sign with your own key by setting `SCANPRESS_KEYSTORE`,
  `SCANPRESS_KEYSTORE_PASSWORD`, `SCANPRESS_KEY_ALIAS` and `SCANPRESS_KEY_PASSWORD`.
  The committed `android/keystore/scanpress-sideload.jks` (password `scanpress`) is only for
  sideloaded builds.

## How it's tested (CI)

| Job | What it checks |
|---|---|
| Android | Core unit tests: deskew, corner detection, shadow removal, 1-page & 5-page ≤ 100 KB, photo → smallest-readable-size, quality-before-DPI, and JBIG2 **byte-identical** to the desktop encoder. Generated PDFs are checked by qpdf, MuPDF, Poppler and Tesseract. Release APKs are built and linted. |
| Android emulator | The real app on Android 14 runs all five tools:<br>• **Scan:** book scanning, total and per-page budgets, phone photo and two-page spread, OCR readability check.<br>• **Compress:** compress PDF.<br>• **Merge/Split.**<br>• **Convert:** DOCX/XLSX/PDF/images/PPTX/TXT, plus OCR of scanned PDFs.<br>• **Translate:** layout-kept PDF, bilingual PDF, scanned page, and ML Kit language detection.<br>Every screen is opened and screenshotted, and Share is checked to open the right tool. |
| Windows | Desktop pytest suite (incl. GUI and OCR), PyInstaller `ScanPress.exe`, the exe's `--selftest`, and a GUI launch check. |

## Layout

```
desktop/   Python desktop app (Windows .exe via PyInstaller)
android/
  core/    platform-independent scan + compress engine (Kotlin + OpenCV), unit-tested on the JVM
  app/     Android UI, PDF rendering, ML Kit OCR, saving/sharing
  tools/   golden-file generator, PDF validator
.github/workflows/build.yml   CI + releases
```
