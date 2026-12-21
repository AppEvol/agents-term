"""Bounded retry helper for Gradle commands hit by transient HTTP 429 rate limits.

Gradle's built-in ``org.gradle.internal.repository.max.retries`` covers socket drops
and certain 5xx responses, but treats HTTP 429 (Too Many Requests) as fatal.
"""

from __future__ import annotations

import random
import re
import sys
import time
from pathlib import Path
from typing import Callable, Dict, Optional, Sequence, Tuple

from infra.process import stream_command

DEFAULT_MAX_ATTEMPTS = 5
DEFAULT_BASE_DELAY_SECONDS = 15.0
DEFAULT_MAX_DELAY_SECONDS = 120.0
DEFAULT_JITTER_RATIO = 0.25

_TRANSIENT_HTTP_429_RE = re.compile(
    r"(?:received\s+status\s+code\s+429|status\s+code\s+429|http(?:/\d(?:\.\d)?)?\s+429\b|"
    r"\b429\s+too\s+many\s+requests\b|"
    r"Plugin\s+Repositories\s+\(could\s+not\s+resolve\s+plugin\s+artifact\s+'[^']+'\))",
    re.IGNORECASE,
)


def is_transient_gradle_http_429(output: str) -> bool:
    """Return True when Gradle output indicates a Maven/plugin-portal HTTP 429 response."""
    return bool(_TRANSIENT_HTTP_429_RE.search(output))


def compute_backoff_seconds(
    attempt: int,
    *,
    base_delay: float = DEFAULT_BASE_DELAY_SECONDS,
    max_delay: float = DEFAULT_MAX_DELAY_SECONDS,
    jitter_ratio: float = DEFAULT_JITTER_RATIO,
    rng: Optional[Callable[[], float]] = None,
) -> float:
    """Compute bounded exponential backoff with additive jitter for 1-indexed ``attempt``."""
    rand_fn = random.random if rng is None else rng
    base = min(max_delay, base_delay * (2 ** max(0, attempt - 1)))
    jitter = base * max(0.0, jitter_ratio) * rand_fn()
    return min(max_delay, base + jitter)


def run_gradle_with_429_retry(
    cmd: Sequence[str],
    *,
    cwd: Optional[Path] = None,
    env: Optional[Dict[str, str]] = None,
    log_path: Optional[Path] = None,
    max_attempts: int = DEFAULT_MAX_ATTEMPTS,
    base_delay: float = DEFAULT_BASE_DELAY_SECONDS,
    max_delay: float = DEFAULT_MAX_DELAY_SECONDS,
    jitter_ratio: float = DEFAULT_JITTER_RATIO,
    runner: Optional[Callable[..., Tuple[int, str]]] = None,
    sleep_fn: Optional[Callable[[float], None]] = None,
    rng: Optional[Callable[[], float]] = None,
) -> Tuple[int, str]:
    """Run a Gradle command via ``runner`` and retry only on transient HTTP 429 output."""
    if max_attempts < 1:
        raise ValueError(f"max_attempts must be >= 1, got {max_attempts}")
    exec_fn: Callable[..., Tuple[int, str]] = stream_command if runner is None else runner
    sleeper = time.sleep if sleep_fn is None else sleep_fn

    exit_code = 1
    output = ""
    for attempt in range(1, max_attempts + 1):
        exit_code, output = exec_fn(cmd, cwd=cwd, env=env, log_path=log_path)
        if exit_code == 0 or attempt == max_attempts or not is_transient_gradle_http_429(output):
            return exit_code, output
        delay = compute_backoff_seconds(
            attempt,
            base_delay=base_delay,
            max_delay=max_delay,
            jitter_ratio=jitter_ratio,
            rng=rng,
        )
        print(
            f"Transient Gradle HTTP 429 detected (attempt {attempt}/{max_attempts}); retrying in {delay:.1f}s...",
            file=sys.stderr,
            flush=True,
        )
        sleeper(delay)
    return exit_code, output
