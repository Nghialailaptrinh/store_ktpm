"""Generate disposable local credentials in .env from .env.example without overwriting existing .env (T02.6)."""

from __future__ import annotations

import argparse
import base64
import os
from pathlib import Path
import secrets
import sys


REPO_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_EXAMPLE = REPO_ROOT / ".env.example"
DEFAULT_TARGET = REPO_ROOT / ".env"


def generate_secret_values(admin_email: str = "admin@store.local") -> dict[str, str]:
    replica_pw = "Rep@9" + secrets.token_hex(12)  # 29 ASCII bytes (within 16..32 MySQL replication limit)
    admin_pw = "Adm@9" + secrets.token_hex(12)    # 29 chars (upper, lower, digit, special; 12..72 bytes)
    jwt_secret = base64.b64encode(secrets.token_bytes(48)).decode("ascii")
    return {
        "MYSQL_PASSWORD": secrets.token_hex(20),
        "MYSQL_ROOT_PASSWORD": secrets.token_hex(20),
        "MYSQL_REPLICA_PASSWORD": replica_pw,
        "JWT_SECRET": jwt_secret,
        "BOOTSTRAP_ADMIN_EMAIL": admin_email,
        "BOOTSTRAP_ADMIN_PASSWORD": admin_pw,
        "OBJECT_STORAGE_ACCESS_KEY": "store_s3_" + secrets.token_hex(4),
        "OBJECT_STORAGE_SECRET_KEY": secrets.token_hex(20),
        "RABBITMQ_PASSWORD": secrets.token_hex(20),
        "PROVIDER_EXPECTED_API_KEY": "amb_" + secrets.token_hex(16),
        "SIMULATOR_CONTROL_TOKEN": "sim_" + secrets.token_hex(16),
    }


def render_env_content(template_text: str, generated: dict[str, str]) -> str:
    out_lines: list[str] = []
    seen: set[str] = set()
    for raw_line in template_text.splitlines():
        stripped = raw_line.strip()
        if not stripped or stripped.startswith("#") or "=" not in raw_line:
            out_lines.append(raw_line)
            continue
        key, _, current_val = raw_line.partition("=")
        key_clean = key.strip()
        if key_clean in generated and current_val.strip() == "":
            out_lines.append(f"{key_clean}={generated[key_clean]}")
            seen.add(key_clean)
        else:
            out_lines.append(raw_line)
    for key_clean, val in generated.items():
        if key_clean not in seen and not any(line.startswith(f"{key_clean}=") for line in out_lines):
            out_lines.append(f"{key_clean}={val}")
    return "\n".join(out_lines) + "\n"


def init_env_file(
    example_path: Path = DEFAULT_EXAMPLE,
    target_path: Path = DEFAULT_TARGET,
    *,
    force: bool = False,
    admin_email: str = "admin@store.local",
) -> Path:
    if not example_path.is_file():
        raise FileNotFoundError(f"Missing template file: {example_path}")
    if target_path.exists() and not force:
        raise FileExistsError(
            f"{target_path} already exists; refusing to overwrite existing credentials (pass --force only for a disposable reset)."
        )
    content = render_env_content(example_path.read_text(encoding="utf-8"), generate_secret_values(admin_email))
    target_path.write_text(content, encoding="utf-8")
    if os.name != "nt":
        try:
            target_path.chmod(0o600)
        except OSError:
            pass
    return target_path


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Initialize a local disposable .env file from .env.example with safe random credentials."
    )
    parser.add_argument("--example", type=Path, default=DEFAULT_EXAMPLE, help="Path to .env.example template")
    parser.add_argument("--output", type=Path, default=DEFAULT_TARGET, help="Path to target .env file")
    parser.add_argument("--admin-email", default="admin@store.local", help="Bootstrap admin email for fresh DB")
    parser.add_argument("--force", action="store_true", help="Overwrite target .env if it already exists")
    return parser


def main(argv: list[str] | None = None) -> int:
    args = build_arg_parser().parse_args(argv)
    try:
        written = init_env_file(args.example, args.output, force=args.force, admin_email=args.admin_email)
    except FileExistsError as exc:
        print(f"[skip] {exc}", file=sys.stderr)
        return 1
    print(f"[ok] Initialized disposable local environment file: {written}")
    print(f"[ok] Bootstrap Admin Email: {args.admin_email} (inspect BOOTSTRAP_ADMIN_PASSWORD inside {written.name})")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
