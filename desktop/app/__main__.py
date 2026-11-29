"""Entry point: `python -m app` (GUI) or `python -m app --cli FILES...`."""
from __future__ import annotations

import multiprocessing
import sys


def main() -> int:
    argv = sys.argv[1:]
    if any(a in argv for a in ("--cli", "--selftest", "--check-tools", "-h", "--help")):
        from .cli import run_cli
        return run_cli(argv)
    from .ui.main_window import run_gui
    return run_gui(argv)


if __name__ == "__main__":
    multiprocessing.freeze_support()
    sys.exit(main())
