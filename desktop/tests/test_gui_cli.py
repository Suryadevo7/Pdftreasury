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


def test_gui_scan_and_compress(sample_dir, out_dir, monkeypatch, tmp_path):
    pytest.importorskip("PySide6")
    monkeypatch.setenv("QT_QPA_PLATFORM", os.environ.get("QT_QPA_PLATFORM", "offscreen"))
    monkeypatch.setenv("XDG_CONFIG_HOME", str(tmp_path / "cfg"))
    monkeypatch.setenv("APPDATA", str(tmp_path / "cfg"))
    try:
        from PySide6.QtWidgets import QApplication
        from app.ui.main_window import MainWindow
    except ImportError as e:  # e.g. missing system GL libraries on a CI box
        pytest.skip(f"Qt not usable here: {e}")
    app = QApplication.instance() or QApplication([])
    w = MainWindow()
    w.settings.output_folder = out_dir
    w.settings.ocr_check = False
    w.settings.confirm_corners = False

    def wait(cond, timeout=300):
        end = time.time() + timeout
        while not cond() and time.time() < end:
            app.processEvents()
            time.sleep(0.02)       # lets worker threads hold the GIL
        assert cond()

    w.add_files([sample_dir["text_1page"], sample_dir["photo_page"]])
    wait(lambda: len(w.docs) == 2)
    assert w.grid.count() >= 1
    # photo document -> Color mode, like a user would pick
    w.doc_list.setCurrentRow(1)
    w.grid.selectAll()
    w.mode_combo.setCurrentIndex(2)
    w.set_mode_selected()
    w.run_all()
    wait(lambda: not w.running)
    jobs = {c.job.doc.name: c.job for c in w.cards.values()}
    assert jobs["text_1page.pdf"].saved and jobs["text_1page.pdf"].result.ok
    assert jobs["photo_page.pdf"].result.status == "too_large"
    assert not jobs["photo_page.pdf"].saved
    # [Save at X KB]
    w.save_smallest(jobs["photo_page.pdf"])
    wait(lambda: not w.running)
    assert w.cards[jobs["photo_page.pdf"].doc.id].job.saved
    w.close()
