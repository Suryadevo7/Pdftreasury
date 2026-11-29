#!/usr/bin/env bash
# Build a single-file ScanPress binary on Linux/macOS (same spec as build_exe.bat).
# PyInstaller cannot cross-compile: run build_exe.bat on Windows to get ScanPress.exe.
set -euo pipefail
cd "$(dirname "$0")"
PY=${PYTHON:-python3}
[ -x .venv/bin/python ] || "$PY" -m venv .venv
.venv/bin/python -m pip install --upgrade pip
.venv/bin/python -m pip install -r requirements-dev.txt
.venv/bin/python -m pip install --no-deps -r requirements-argos.txt
QT_QPA_PLATFORM=${QT_QPA_PLATFORM:-offscreen} .venv/bin/python -m pytest -q
.venv/bin/python tools/make_icon.py
.venv/bin/python -m PyInstaller --noconfirm --clean ScanPress.spec
rm -f dist/selftest.log
dist/ScanPress --selftest --log dist/selftest.log
echo "Build OK: $(pwd)/dist/ScanPress"
