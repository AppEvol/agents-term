#!/usr/bin/env python3
"""Ed25519 signing and verification helper for AgentsTerm daemon release checksums.

Uses only the Python standard library and the system `openssl` CLI (OpenSSL 1.1.1+ / 3.x)
so it runs identically in CI, local dev, and Docker E2E test hosts without pip dependencies.
"""

from __future__ import annotations

import argparse
import base64
import os
import subprocess
import sys
import tempfile
from pathlib import Path

DOMAIN_PREFIX = b"agentsterm-release-sha256-v1\n"
ED25519_SPKI_PREFIX = bytes.fromhex("302a300506032b6570032100")


def _run_openssl(args: list[str], *, stdin_bytes: bytes | None = None) -> bytes:
    proc = subprocess.run(
        ["openssl", *args],
        input=stdin_bytes,
        capture_output=True,
        check=False,
    )
    if proc.returncode != 0:
        err = proc.stderr.decode("utf-8", errors="replace").strip()
        raise RuntimeError(f"openssl {' '.join(args[:2])} failed (rc={proc.returncode}): {err}")
    return proc.stdout


def normalize_spki_b64(raw: str) -> str:
    """Normalize an Ed25519 SPKI PEM or raw base64 SPKI string to a 60-char base64 body."""
    lines = [line.strip() for line in raw.splitlines() if line.strip() and not line.strip().startswith("-----")]
    body = "".join(lines)
    if not body:
        raise ValueError("Ed25519 public key is empty")
    decoded = base64.b64decode(body, validate=True)
    if len(decoded) == 32:
        decoded = ED25519_SPKI_PREFIX + decoded
    elif len(decoded) != 44 or decoded[:12] != ED25519_SPKI_PREFIX:
        raise ValueError(
            f"Invalid Ed25519 SPKI public key (expected 44-byte SPKI or 32-byte raw key, got {len(decoded)} bytes)"
        )
    return base64.b64encode(decoded).decode("ascii")


def spki_b64_to_pem(spki_b64: str) -> str:
    norm = normalize_spki_b64(spki_b64)
    return f"-----BEGIN PUBLIC KEY-----\n{norm}\n-----END PUBLIC KEY-----\n"


def load_private_key_pem(*, key_file: str | None, key_env: str | None) -> str:
    if bool(key_file) == bool(key_env):
        raise ValueError("Specify exactly one of --key-file or --key-env")
    if key_file:
        raw = Path(key_file).read_text(encoding="utf-8")
    else:
        assert key_env is not None
        raw = os.environ.get(key_env, "")
        if not raw.strip():
            raise ValueError(f"Environment variable {key_env} is unset or empty")
    normalized = raw.strip()
    if "\\n" in normalized and "\n" not in normalized:
        normalized = normalized.replace("\\n", "\n")
    if "BEGIN PRIVATE KEY" not in normalized:
        raise ValueError("Private key must be an Ed25519 PKCS#8 PEM ('-----BEGIN PRIVATE KEY-----')")
    return normalized + "\n"


def _write_secret_temp(tmp_dir: Path, name: str, data: bytes) -> Path:
    path = tmp_dir / name
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    try:
        os.write(fd, data)
    finally:
        os.close(fd)
    return path


def derive_public_spki_b64(private_pem: str) -> str:
    with tempfile.TemporaryDirectory(prefix="agentsterm-pub-") as td:
        priv_path = _write_secret_temp(Path(td), "priv.pem", private_pem.encode("utf-8"))
        pub_pem = _run_openssl(["pkey", "-in", str(priv_path), "-pubout"]).decode("utf-8")
        return normalize_spki_b64(pub_pem)


def sign_checksum_file(
    checksum_path: Path,
    private_pem: str,
    *,
    expect_pubkey_spki_b64: str | None = None,
    sig_output_path: Path | None = None,
) -> Path:
    if expect_pubkey_spki_b64 is not None:
        actual_pub = derive_public_spki_b64(private_pem)
        expected_pub = normalize_spki_b64(expect_pubkey_spki_b64)
        if actual_pub != expected_pub:
            raise ValueError(
                "Signing private key does NOT match expected release public key "
                f"(derived={actual_pub}, expected={expected_pub})"
            )

    checksum_bytes = checksum_path.read_bytes()
    if not checksum_bytes.strip():
        raise ValueError(f"Checksum file is empty: {checksum_path}")

    out_path = sig_output_path or checksum_path.with_name(checksum_path.name + ".sig")
    with tempfile.TemporaryDirectory(prefix="agentsterm-sign-") as td:
        td_path = Path(td)
        priv_path = _write_secret_temp(td_path, "priv.pem", private_pem.encode("utf-8"))
        payload_path = td_path / "payload.bin"
        sig_bin_path = td_path / "sig.bin"
        payload_path.write_bytes(DOMAIN_PREFIX + checksum_bytes)
        _run_openssl(
            [
                "pkeyutl",
                "-sign",
                "-inkey",
                str(priv_path),
                "-rawin",
                "-in",
                str(payload_path),
                "-out",
                str(sig_bin_path),
            ]
        )
        sig_bytes = sig_bin_path.read_bytes()
        if len(sig_bytes) != 64:
            raise RuntimeError(f"Expected 64-byte Ed25519 signature, got {len(sig_bytes)} bytes")
        sig_b64 = base64.b64encode(sig_bytes).decode("ascii") + "\n"
        out_path.write_text(sig_b64, encoding="utf-8")
    return out_path


def verify_checksum_file(
    checksum_path: Path,
    pubkey_raw: str,
    *,
    sig_path: Path | None = None,
) -> None:
    actual_sig_path = sig_path or checksum_path.with_name(checksum_path.name + ".sig")
    sig_text = "".join(actual_sig_path.read_text(encoding="utf-8").split())
    sig_bytes = base64.b64decode(sig_text, validate=True)
    if len(sig_bytes) != 64:
        raise ValueError(f"Invalid Ed25519 signature length: {len(sig_bytes)} bytes")

    pub_pem = spki_b64_to_pem(pubkey_raw)
    checksum_bytes = checksum_path.read_bytes()
    with tempfile.TemporaryDirectory(prefix="agentsterm-verify-") as td:
        td_path = Path(td)
        pub_path = td_path / "pub.pem"
        payload_path = td_path / "payload.bin"
        sig_bin_path = td_path / "sig.bin"
        pub_path.write_text(pub_pem, encoding="utf-8")
        payload_path.write_bytes(DOMAIN_PREFIX + checksum_bytes)
        sig_bin_path.write_bytes(sig_bytes)
        _run_openssl(
            [
                "pkeyutl",
                "-verify",
                "-pubin",
                "-inkey",
                str(pub_path),
                "-rawin",
                "-in",
                str(payload_path),
                "-sigfile",
                str(sig_bin_path),
            ]
        )


def _cmd_keygen(args: argparse.Namespace) -> int:
    priv_pem = _run_openssl(["genpkey", "-algorithm", "ED25519"]).decode("utf-8")
    spki_b64 = derive_public_spki_b64(priv_pem)
    pub_pem = spki_b64_to_pem(spki_b64)

    if args.out:
        out_path = Path(args.out)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        fd = os.open(out_path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        try:
            os.write(fd, priv_pem.encode("utf-8"))
        finally:
            os.close(fd)
    else:
        sys.stdout.write(priv_pem)

    if args.pub_out:
        pub_path = Path(args.pub_out)
        pub_path.parent.mkdir(parents=True, exist_ok=True)
        pub_path.write_text(pub_pem, encoding="utf-8")

    if args.format == "spki-b64":
        print(spki_b64)
    elif args.out:
        sys.stdout.write(pub_pem)
    return 0


def _cmd_pubkey(args: argparse.Namespace) -> int:
    priv_pem = load_private_key_pem(key_file=args.key_file, key_env=args.key_env)
    spki_b64 = derive_public_spki_b64(priv_pem)
    if args.format == "spki-b64":
        print(spki_b64)
    else:
        sys.stdout.write(spki_b64_to_pem(spki_b64))
    return 0


def _cmd_sign(args: argparse.Namespace) -> int:
    priv_pem = load_private_key_pem(key_file=args.key_file, key_env=args.key_env)
    expect_pub = Path(args.expect_pubkey_file).read_text(encoding="utf-8") if args.expect_pubkey_file else None
    for file_arg in args.files:
        out = sign_checksum_file(
            Path(file_arg),
            priv_pem,
            expect_pubkey_spki_b64=expect_pub,
        )
        print(f"Signed {file_arg} -> {out}")
    return 0


def _cmd_verify(args: argparse.Namespace) -> int:
    if bool(args.pubkey_file) == bool(args.pubkey):
        raise ValueError("Specify exactly one of --pubkey-file or --pubkey")
    pubkey_raw = Path(args.pubkey_file).read_text(encoding="utf-8") if args.pubkey_file else str(args.pubkey)
    sig_path = Path(args.sig) if args.sig else None
    verify_checksum_file(Path(args.file), pubkey_raw, sig_path=sig_path)
    print(f"Verified Ed25519 signature for {args.file}")
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="AgentsTerm Ed25519 release signing helper")
    sub = parser.add_subparsers(dest="command", required=True)

    p_keygen = sub.add_parser("keygen", help="Generate a new Ed25519 release signing keypair")
    p_keygen.add_argument("--out", help="Write PKCS#8 PEM private key (0600) to this path")
    p_keygen.add_argument("--pub-out", help="Write SPKI PEM public key to this path")
    p_keygen.add_argument(
        "--format",
        choices=("pem", "spki-b64"),
        default="pem",
        help="Public key format printed to stdout when --out is given",
    )
    p_keygen.set_defaults(func=_cmd_keygen)

    p_pub = sub.add_parser("pubkey", help="Derive public key from a private key")
    p_pub.add_argument("--key-file", help="Path to Ed25519 PKCS#8 PEM private key")
    p_pub.add_argument("--key-env", help="Environment variable holding Ed25519 PKCS#8 PEM private key")
    p_pub.add_argument("--format", choices=("pem", "spki-b64"), default="pem")
    p_pub.set_defaults(func=_cmd_pubkey)

    p_sign = sub.add_parser("sign", help="Sign one or more .sha256 files into .sha256.sig")
    p_sign.add_argument("--key-file", help="Path to Ed25519 PKCS#8 PEM private key")
    p_sign.add_argument("--key-env", help="Environment variable holding Ed25519 PKCS#8 PEM private key")
    p_sign.add_argument(
        "--expect-pubkey-file",
        help="Verify derived public key matches this PEM/SPKI file before signing",
    )
    p_sign.add_argument("files", nargs="+", help="Checksum files to sign")
    p_sign.set_defaults(func=_cmd_sign)

    p_verify = sub.add_parser("verify", help="Verify a .sha256 file against its .sha256.sig")
    p_verify.add_argument("--pubkey-file", help="Path to Ed25519 SPKI PEM public key")
    p_verify.add_argument("--pubkey", help="Ed25519 SPKI PEM or base64 public key string")
    p_verify.add_argument("--sig", help="Signature file path (defaults to <file>.sig)")
    p_verify.add_argument("file", help="Checksum file to verify")
    p_verify.set_defaults(func=_cmd_verify)

    args = parser.parse_args(argv)
    try:
        return int(args.func(args))
    except (ValueError, RuntimeError, OSError) as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
