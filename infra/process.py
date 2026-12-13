"""Subprocess execution, output streaming, and cross-process file locking helpers."""

from __future__ import annotations

import errno
import fcntl
import hashlib
import os
import stat
import subprocess
import sys
import tempfile
from contextlib import contextmanager
from pathlib import Path
from typing import Dict, Generator, List, Optional, Sequence, Tuple


def stream_command(
    cmd: Sequence[str],
    *,
    cwd: Optional[Path] = None,
    env: Optional[Dict[str, str]] = None,
    log_path: Optional[Path] = None,
) -> Tuple[int, str]:
    """Run a command, mirroring merged stdout/stderr live while capturing full output."""
    captured_lines: List[str] = []
    log_file = log_path.open("w", encoding="utf-8") if log_path is not None else None
    try:
        with subprocess.Popen(
            list(cmd),
            cwd=str(cwd) if cwd is not None else None,
            env=env,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            encoding="utf-8",
            errors="replace",
            bufsize=1,
        ) as proc:
            assert proc.stdout is not None
            with proc.stdout:
                for line in proc.stdout:
                    sys.stdout.write(line)
                    sys.stdout.flush()
                    if log_file is not None:
                        log_file.write(line)
                    captured_lines.append(line)
            exit_code = proc.wait()
    finally:
        if log_file is not None:
            log_file.close()
    return exit_code, "".join(captured_lines)


def _validate_lock_name(name: str) -> None:
    if not name or name in (".", "..") or "/" in name or "\\" in name or "\x00" in name:
        raise ValueError(f"Invalid lock name: {name!r}")


def _ensure_safe_lock_dir(lock_dir: Path) -> Path:
    """Create (if needed) and verify that `lock_dir` is a user-owned, non-symlink, non-world-writable dir."""
    existed = False
    try:
        existing_st = os.lstat(lock_dir)
    except FileNotFoundError:
        lock_dir.mkdir(mode=0o700, parents=True, exist_ok=True)
    else:
        existed = True
        if stat.S_ISLNK(existing_st.st_mode):
            raise PermissionError(f"Refusing symlink lock directory: {lock_dir}")
        if not stat.S_ISDIR(existing_st.st_mode):
            raise PermissionError(f"Lock directory path is not a directory: {lock_dir}")

    dir_flags = os.O_RDONLY | getattr(os, "O_DIRECTORY", 0) | getattr(os, "O_NOFOLLOW", 0)
    try:
        dir_fd = os.open(lock_dir, dir_flags)
    except OSError as exc:
        if exc.errno in (errno.ELOOP, errno.ENOTDIR):
            raise PermissionError(f"Refusing unsafe lock directory: {lock_dir}") from exc
        raise

    try:
        st = os.fstat(dir_fd)
        if not stat.S_ISDIR(st.st_mode):
            raise PermissionError(f"Lock directory path is not a directory: {lock_dir}")
        uid = os.getuid()
        if st.st_uid != uid:
            raise PermissionError(f"Lock directory {lock_dir} is owned by uid {st.st_uid}, expected {uid}")
        if not existed and (st.st_mode & 0o077) != 0:
            os.fchmod(dir_fd, 0o700)
            st = os.fstat(dir_fd)
        if (st.st_mode & 0o002) != 0:
            raise PermissionError(f"Refusing world-writable lock directory: {lock_dir}")
    finally:
        os.close(dir_fd)

    return lock_dir


def _is_usable_user_dir(path: Path) -> bool:
    try:
        st = os.lstat(path)
    except OSError:
        return False
    return stat.S_ISDIR(st.st_mode) and st.st_uid == os.getuid() and (st.st_mode & 0o002) == 0


def _resolve_lock_dir() -> Path:
    base_env = os.environ.get("AGENTSTERM_LOCK_DIR", "").strip()
    if base_env:
        return _ensure_safe_lock_dir(Path(base_env))

    xdg_runtime = os.environ.get("XDG_RUNTIME_DIR", "").strip()
    if xdg_runtime:
        runtime_dir = Path(xdg_runtime)
        if _is_usable_user_dir(runtime_dir):
            return _ensure_safe_lock_dir(runtime_dir / "agentsterm-locks")

    xdg_cache = os.environ.get("XDG_CACHE_HOME", "").strip()
    if xdg_cache:
        return _ensure_safe_lock_dir(Path(xdg_cache) / "agentsterm-locks")

    home_env = os.environ.get("HOME", "").strip()
    if home_env:
        return _ensure_safe_lock_dir(Path(home_env) / ".cache" / "agentsterm-locks")

    return _ensure_safe_lock_dir(Path(tempfile.gettempdir()) / f"agentsterm-locks-{os.getuid()}")


def lock_path_for(name: str, *, vm_wide: bool = False, cwd: Optional[Path] = None) -> Path:
    """Resolve a lock file outside build directories so clean builds cannot unlink active locks."""
    _validate_lock_name(name)
    lock_dir = _resolve_lock_dir()
    if vm_wide:
        return lock_dir / f"{name}.lock"
    checkout = str((cwd or Path.cwd()).resolve())
    digest = hashlib.sha256(checkout.encode("utf-8")).hexdigest()[:16]
    return lock_dir / f"{name}-{digest}.lock"


def _open_lock_file_nofollow(path: Path) -> int:
    flags = os.O_RDWR | os.O_CREAT | getattr(os, "O_NOFOLLOW", 0)
    try:
        fd = os.open(path, flags, 0o600)
    except OSError as exc:
        if exc.errno == errno.ELOOP:
            raise PermissionError(f"Refusing symlink lock file: {path}") from exc
        raise
    try:
        st = os.fstat(fd)
        if not stat.S_ISREG(st.st_mode):
            raise PermissionError(f"Lock file path is not a regular file: {path}")
        uid = os.getuid()
        if st.st_uid != uid:
            raise PermissionError(f"Lock file {path} is owned by uid {st.st_uid}, expected {uid}")
    except BaseException:
        os.close(fd)
        raise
    return fd


@contextmanager
def acquire_file_lock(name: str, *, vm_wide: bool = False, cwd: Optional[Path] = None) -> Generator[Path, None, None]:
    """Acquire an exclusive flock, printing a status notice when waiting on another process."""
    path = lock_path_for(name, vm_wide=vm_wide, cwd=cwd)
    scope = "on this machine" if vm_wide else "in this checkout"
    fd = _open_lock_file_nofollow(path)
    with os.fdopen(fd, "r+", encoding="utf-8") as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            print(
                f"Another {name} run is active {scope}; waiting for lock ({path})...",
                file=sys.stderr,
                flush=True,
            )
            fcntl.flock(lock, fcntl.LOCK_EX)
        try:
            lock.seek(0)
            lock.truncate()
            lock.write(f"pid={os.getpid()} cwd={Path.cwd().resolve()}\n")
            lock.flush()
            yield path
        finally:
            fcntl.flock(lock, fcntl.LOCK_UN)
