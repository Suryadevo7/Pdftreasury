@echo off
REM ---------------------------------------------------------------------------
REM  Build ScanPress.exe (single file, windowed, with icon) on Windows.
REM  Usage: double-click, or run "build_exe.bat" from a command prompt.
REM  Needs Python 3.11+ (64-bit) on PATH (the "py" launcher is used if present).
REM ---------------------------------------------------------------------------
setlocal
cd /d "%~dp0"

set "PY=python"
where py >nul 2>nul && set "PY=py -3"

echo [1/5] Creating virtual environment...
if not exist ".venv\Scripts\python.exe" (
    %PY% -m venv .venv || goto :fail
)
set "VPY=.venv\Scripts\python.exe"

echo [2/5] Installing dependencies...
"%VPY%" -m pip install --upgrade pip || goto :fail
"%VPY%" -m pip install -r requirements-dev.txt || goto :fail
"%VPY%" -m pip install --no-deps -r requirements-argos.txt || goto :fail

echo [3/5] Running tests...
"%VPY%" -m pytest -q || goto :fail

echo [4/5] Building dist\ScanPress.exe  (--onefile --windowed --icon assets\scanpress.ico)...
"%VPY%" tools\make_icon.py || goto :fail
"%VPY%" -m PyInstaller --noconfirm --clean ScanPress.spec || goto :fail

echo [5/5] Verifying the .exe (headless self-test)...
if exist dist\selftest.log del dist\selftest.log
start "" /wait dist\ScanPress.exe --selftest --log dist\selftest.log
set "RC=%ERRORLEVEL%"
type dist\selftest.log
if not "%RC%"=="0" (
    echo Self-test FAILED with exit code %RC%
    goto :fail
)

echo.
echo Build OK: %CD%\dist\ScanPress.exe
echo Launching it once so you can see the window...
start "" dist\ScanPress.exe
exit /b 0

:fail
echo.
echo *** BUILD FAILED ***
exit /b 1
