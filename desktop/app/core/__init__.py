"""Shared engine used by every ScanPress tool.

scanner      - scan step (edges, warp, deskew, shadows, contrast, modes)
compressor   - encoders + size search for scanned pages
pdf_io       - reading inputs / writing image PDFs
jbig2        - lossless JBIG2 encoder
quality      - OCR readability check
models       - Document / PageItem
pipeline     - scan -> compress -> save -> check
pdfcompress  - compress existing PDFs without scanning
pdfops       - merge / split
book         - unlimited, disk-backed scan sessions (book mode)
convert/     - format conversion registry
translate/   - document-aware translation
"""
