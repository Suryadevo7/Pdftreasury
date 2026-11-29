"""Smoke tests for the CLI and the GUI (offscreen Qt)."""
import os
import time

import pytest

from app import cli


def test_cli_processes_files(sample_dir, out_dir, monkeypatch, tmp_path):
    monkeypatch.setenv("XDG_CONFIG_HOME", str(tmp_path / "cfg"))
    monkeypatch.setenv("APPDATA", str(tmp_path / "cfg"))
    rc = cli.run_cli(["--cli", sample_dir["text_1page"], "--out", out_dir, "--no-ocr"])
    assert rc == 0
    assert os.path.getsize(os.path.join(out_dir, "text_1page_scanned.pdf")) <= 100 * 1024
    rc = cli.run_cli(["--cli", sample_dir["photo_page"], "--mode", "color", "--out", out_dir, "--no-ocr"])
    assert rc == 1                                    # too large -> not saved
    assert not os.path.exists(os.path.join(out_dir, "photo_page_scanned.pdf"))


def test_gui_home_and_all_five_tools(sample_dir, out_dir, monkeypatch, tmp_path):
    """Open every tool from Home and run a real job in each (offscreen Qt)."""
    pytest.importorskip("PySide6")
    monkeypatch.setenv("QT_QPA_PLATFORM", os.environ.get("QT_QPA_PLATFORM", "offscreen"))
    monkeypatch.setenv("XDG_CONFIG_HOME", str(tmp_path / "cfg"))
    monkeypatch.setenv("APPDATA", str(tmp_path / "cfg"))
    monkeypatch.setenv("HOME", str(tmp_path))
    monkeypatch.setenv("USERPROFILE", str(tmp_path))
    try:
        from PySide6.QtWidgets import QApplication, QDialog, QFileDialog, QMessageBox
        from app.ui.main_window import MainWindow
    except ImportError as e:  # e.g. missing system GL libraries on a CI box
        pytest.skip(f"Qt not usable here: {e}")
    from app import samples
    app = QApplication.instance() or QApplication([])
    # no modal dialog may block an automated run
    monkeypatch.setattr(QMessageBox, "exec", lambda self: 0)
    monkeypatch.setattr(QDialog, "exec", lambda self: 0)
    monkeypatch.setattr(QMessageBox, "question", staticmethod(lambda *a, **k: QMessageBox.StandardButton.Yes))
    monkeypatch.setattr(QMessageBox, "information", staticmethod(lambda *a, **k: 0))
    errors = []
    monkeypatch.setattr(QMessageBox, "warning", staticmethod(lambda *a, **k: errors.append(a[2] if len(a) > 2 else a)))
    monkeypatch.setattr(QFileDialog, "getSaveFileName", staticmethod(lambda *a, **k: (os.path.join(out_dir, "merged.pdf"), "")))
    monkeypatch.setattr(QFileDialog, "getExistingDirectory", staticmethod(lambda *a, **k: out_dir))
    w = MainWindow()
    w.settings.output_folder = out_dir
    w.show()

    def wait(cond, timeout=600):
        end = time.time() + timeout
        while not cond() and time.time() < end:
            app.processEvents()
            time.sleep(0.02)       # lets worker threads hold the GIL
        assert cond()

    # Home: 5 tool cards, search filters them
    assert set(w.home.cards) == {"compress", "pdftools", "scan", "convert", "translate"}
    assert w.home.matches("merge") == ["pdftools"] and w.home.matches("hindi") == ["translate"]
    assert w.home.matches("word to pdf") == ["convert"]
    # 1. Compress
    c = w.show_tool("compress")
    c.files.add([sample_dir["mixed"]])
    c.preset.setCurrentIndex(c.preset.findData("balanced"))
    c.start()
    wait(lambda: not c.running)
    assert os.path.exists(os.path.join(out_dir, "mixed_compressed.pdf"))
    c.header.home.emit()
    assert w.stack.currentWidget() is w.home                       # "← Home"
    # 2. PDF tools: merge + split
    p = w.show_tool("pdftools")
    p.merge.files.add([sample_dir["text_1page"], sample_dir["text_5page"]])
    app.processEvents()
    assert p.merge.grid.count() == 6
    p.merge.start()
    wait(lambda: not p.running)
    assert os.path.exists(os.path.join(out_dir, "merged.pdf"))
    p.split.load(sample_dir["text_5page"])
    p.split.ranges.setText("1-3,5")
    p.split.start()
    wait(lambda: not p.running)
    assert os.path.exists(os.path.join(out_dir, "text_5page_split.zip"))
    # 3. Scan & Compress: two batches appended into one book
    s = w.show_tool("scan")
    s.add_files([sample_dir["text_1page"]])
    s.add_files([sample_dir["phone_photo"]])
    wait(lambda: not s.running and s.session and not s.session.pending())
    assert len(s.session.pages) == 2
    s.kb.setValue(200)
    s.finish()
    wait(lambda: not s.running and not s.finishing)
    assert os.path.exists(s.output_path())
    # 4. Convert
    cv_ = w.show_tool("convert")
    docx_path = samples.make_docx(os.path.join(out_dir, "report.docx"))
    cv_.files.add([docx_path])
    app.processEvents()
    cv_.target.setCurrentIndex(cv_.target.findData("xlsx"))
    cv_.start()
    wait(lambda: not cv_.running)
    assert os.path.exists(os.path.join(out_dir, "report.xlsx"))
    # 5. Translate (pasted text, with a fake offline engine so the test needs no download)
    from app.core import translate as T
    import tests.test_translate as tt
    monkeypatch.setattr(T, "make_engine", lambda key: tt.FakeEngine())
    tr = w.show_tool("translate")
    tr.input_tabs.setCurrentIndex(1)
    tr.paste.setPlainText("The budget was approved by the manager.")
    tr.start()
    wait(lambda: not tr.running)
    assert tr.result.text == "[hi]The budget was approved by the manager."
    # Home lists the recent files and can resume the book
    w.show_home()
    assert w.home.recent.count() >= 5 and w.home.resume_btn.isEnabled()
    assert not errors, errors
    w.close()


def test_home_search_and_keyboard_back(monkeypatch, tmp_path):
    """Type a task into Home's search, Enter opens the tool, Alt+Home returns."""
    pytest.importorskip("PySide6")
    monkeypatch.setenv("QT_QPA_PLATFORM", os.environ.get("QT_QPA_PLATFORM", "offscreen"))
    monkeypatch.setenv("XDG_CONFIG_HOME", str(tmp_path / "cfg"))
    monkeypatch.setenv("APPDATA", str(tmp_path / "cfg"))
    try:
        from PySide6.QtCore import Qt
        from PySide6.QtTest import QTest
        from PySide6.QtWidgets import QApplication
        from app.ui.main_window import MainWindow
    except ImportError as e:
        pytest.skip(f"Qt not usable here: {e}")
    app = QApplication.instance() or QApplication([])
    w = MainWindow()
    w.show()
    for query, key in [("merge", "pdftools"), ("shrink", "compress"), ("webcam", "scan"),
                       ("word to pdf", "convert"), ("tamil", "translate")]:
        QTest.keyClicks(w.home.search, query)
        QTest.keyClick(w.home.search, Qt.Key.Key_Return)
        app.processEvents()
        assert w.stack.currentWidget() is w.screens[key], query
        QTest.keyClick(w.stack.currentWidget(), Qt.Key.Key_Home, Qt.KeyboardModifier.AltModifier)
        app.processEvents()
        assert w.stack.currentWidget() is w.home and w.home.search.text() == ""
    w.home.search.setText("zzzz")
    assert w.home.no_match.isVisibleTo(w.home)
    w.close()
