"""Allow invoking the unified test utilities CLI via `python3 -m infra`."""

from __future__ import annotations

from infra.cli import main

if __name__ == "__main__":
    raise SystemExit(main())
