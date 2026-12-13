"""Initialize or backfill local credentials in .env from .env.example without overwriting existing values (T02.6)."""

from __future__ import annotations

import argparse
import base64
import os
from pathlib import Path
import secrets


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


def parse_env_map(text: str) -> dict[str, str]:
    values: dict[str, str] = {}
    for raw_line in text.splitlines():
        stripped = raw_line.strip()
        if not stripped or stripped.startswith("#") or "=" not in raw_line:
            continue
        key, _, val = raw_line.partition("=")
        values[key.strip()] = val.strip()
    return values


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
            seen.add(key_clean)
    for key_clean, val in generated.items():
        if key_clean not in seen and not any(line.startswith(f"{key_clean}=") for line in out_lines):
            out_lines.append(f"{key_clean}={val}")
    return "\n".join(out_lines) + "\n"


def backfill_existing_env_content(
    existing_text: str,
    template_text: str,
    generated: dict[str, str],
) -> tuple[str, list[str]]:
    """Preserve all existing non-empty keys while filling empty or missing keys from template/generated."""
    existing_map = parse_env_map(existing_text)
    template_defaults = parse_env_map(template_text)
    backfilled: list[str] = []
    out_lines: list[str] = []
    seen: set[str] = set()

    for raw_line in existing_text.splitlines():
        stripped = raw_line.strip()
        if not stripped or stripped.startswith("#") or "=" not in raw_line:
            out_lines.append(raw_line)
            continue
        key, _, current_val = raw_line.partition("=")
        key_clean = key.strip()
        seen.add(key_clean)
        if current_val.strip() == "":
            fill_val = generated.get(key_clean) or template_defaults.get(key_clean, "")
            if fill_val != "":
                out_lines.append(f"{key_clean}={fill_val}")
                backfilled.append(key_clean)
                continue
        out_lines.append(raw_line)

    # Append any keys present in .env.example or generated secrets that were absent from older Phase 1/2 .env files
    ordered_candidates: list[tuple[str, str]] = []
    for key_clean, tmpl_val in template_defaults.items():
        val = generated.get(key_clean) if tmpl_val == "" and key_clean in generated else tmpl_val
        if val:
            ordered_candidates.append((key_clean, val))
    for key_clean, gen_val in generated.items():
        if key_clean not in template_defaults:
            ordered_candidates.append((key_clean, gen_val))

    appended_lines: list[str] = []
    for key_clean, val in ordered_candidates:
        if key_clean not in seen and not existing_map.get(key_clean):
            appended_lines.append(f"{key_clean}={val}")
            seen.add(key_clean)
            backfilled.append(key_clean)

    if appended_lines:
        if out_lines and out_lines[-1].strip() != "":
            out_lines.append("")
        out_lines.append("# --- Backfilled Phase 3 profile credentials (existing Phase 1/2 values preserved) ---")
        out_lines.extend(appended_lines)

    if not backfilled:
        return existing_text, []
    return "\n".join(out_lines) + "\n", backfilled


def init_env_file(
    example_path: Path = DEFAULT_EXAMPLE,
    target_path: Path = DEFAULT_TARGET,
    *,
    force: bool = False,
    admin_email: str = "admin@store.local",
) -> tuple[Path, str, list[str]]:
    if not example_path.is_file():
        raise FileNotFoundError(f"Missing template file: {example_path}")
    template_text = example_path.read_text(encoding="utf-8")
    generated = generate_secret_values(admin_email)

    if target_path.exists() and not force:
        existing_text = target_path.read_text(encoding="utf-8")
        updated_text, backfilled = backfill_existing_env_content(existing_text, template_text, generated)
        if not backfilled:
            return target_path, "unchanged", []
        target_path.write_text(updated_text, encoding="utf-8")
        return target_path, "backfilled", backfilled

    content = render_env_content(template_text, generated)
    target_path.write_text(content, encoding="utf-8")
    if os.name != "nt":
        try:
            target_path.chmod(0o600)
        except OSError:
            pass
    return target_path, "created", list(generated.keys())


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Initialize or backfill a local .env file from .env.example without overwriting existing secrets."
    )
    parser.add_argument("--example", type=Path, default=DEFAULT_EXAMPLE, help="Path to .env.example template")
    parser.add_argument("--output", type=Path, default=DEFAULT_TARGET, help="Path to target .env file")
    parser.add_argument("--admin-email", default="admin@store.local", help="Bootstrap admin email for fresh DB")
    parser.add_argument("--force", action="store_true", help="Regenerate all credentials in target .env from scratch")
    return parser


def main(argv: list[str] | None = None) -> int:
    args = build_arg_parser().parse_args(argv)
    written, status, keys = init_env_file(args.example, args.output, force=args.force, admin_email=args.admin_email)
    if status == "created":
        print(f"[ok] Created local environment file: {written}")
        print(f"[ok] Bootstrap Admin Email: {args.admin_email} (inspect BOOTSTRAP_ADMIN_PASSWORD inside {written.name})")
    elif status == "backfilled":
        print(f"[ok] Preserved existing credentials in {written} and backfilled {len(keys)} missing Phase 3 keys: {', '.join(keys)}")
    else:
        print(f"[ok] {written} already contains all required profile credentials (0 existing keys modified).")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
