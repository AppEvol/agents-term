"""Bounded HTTP(S) fetch helper shared by reporting modules."""

from __future__ import annotations

import sys
import urllib.error
import urllib.parse
import urllib.request
from typing import List, Optional

_READ_CHUNK_BYTES = 64 * 1024
DEFAULT_MAX_REMOTE_BYTES = 32 * 1024 * 1024


def fetch_bytes(
    url: str,
    *,
    max_bytes: int = DEFAULT_MAX_REMOTE_BYTES,
    timeout: int = 15,
    label: str = "remote resource",
) -> Optional[bytes]:
    """Fetch an HTTP(S) URL in bounded chunks, returning ``None`` on error, bad scheme, or oversize body."""
    if max_bytes <= 0:
        return None
    parsed = urllib.parse.urlsplit(url)
    if parsed.scheme not in ("http", "https"):
        print(f"Refusing non-HTTP(S) {label} URL: {url}", file=sys.stderr)
        return None

    try:
        with urllib.request.urlopen(url, timeout=timeout) as resp:
            content_length = resp.headers.get("Content-Length") if resp.headers is not None else None
            if content_length is not None:
                try:
                    declared = int(content_length.strip())
                except ValueError:
                    declared = -1
                if declared > max_bytes:
                    print(
                        f"Remote {label} at {url} exceeds {max_bytes} byte cap (Content-Length={declared}); skipping.",
                        file=sys.stderr,
                    )
                    return None

            chunks: List[bytes] = []
            total_read = 0
            while True:
                remaining = max_bytes - total_read + 1
                chunk = resp.read(min(_READ_CHUNK_BYTES, remaining))
                if not chunk:
                    break
                total_read += len(chunk)
                if total_read > max_bytes:
                    print(
                        f"Remote {label} at {url} exceeded {max_bytes} byte cap; skipping.",
                        file=sys.stderr,
                    )
                    return None
                chunks.append(chunk)
            return b"".join(chunks)
    except (urllib.error.URLError, OSError, ValueError):
        return None


def fetch_text(
    url: str,
    *,
    max_bytes: int = DEFAULT_MAX_REMOTE_BYTES,
    timeout: int = 15,
    label: str = "remote resource",
) -> Optional[str]:
    """Fetch an HTTP(S) URL as UTF-8 text (with replacement) using :func:`fetch_bytes`."""
    raw = fetch_bytes(url, max_bytes=max_bytes, timeout=timeout, label=label)
    if raw is None:
        return None
    return raw.decode("utf-8", errors="replace")
