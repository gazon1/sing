#!/usr/bin/env python3
"""setup-local-supabase.py — bootstrap a local Supabase stack for E2E testing.

Why this exists
---------------
This runs the steps of docs/architecture/local-stack.md, in the order they have to
run: clone the stack repository, generate the .env with the JWT keys the stack
needs, fetch the database init files, start docker compose, apply this
repository's migrations and print the anon key that goes into local.properties.

The shell version carried the .env generation as an inline Python heredoc inside a
Bash script — a Python program that could not be tested, and could not be
reused. Here it is the script itself.

Usage
-----
    python3 scripts/setup-local-supabase.py [STACK_DIR]

STACK_DIR defaults to /tmp/supabase-repo-sing.

Exit codes
----------
    0  — the stack is up, the migrations are applied and the anon key is printed.
    1  — a step failed (the clone, the compose start, a migration).
"""

from __future__ import annotations

import base64
import hashlib
import hmac
import json
import pathlib
import secrets
import subprocess
import sys
from collections.abc import Callable, Sequence

#: Where the stack lives when the caller names no directory.
DEFAULT_STACK_DIR = "/tmp/supabase-repo-sing"

#: The checkout this script belongs to. The migrations come from it.
REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent

#: The container the migrations are applied in.
DB_CONTAINER = "supabase-db"

#: The URL the stack serves the API on.
API_URL = "http://localhost:8000"

#: How a command is run: the command and its arguments in, the finished process
#: out. The seam the tests inject.
Runner = Callable[..., "subprocess.CompletedProcess[str]"]


def run(
    args: Sequence[str],
    cwd: pathlib.Path | None = None,
    stdin: str | None = None,
) -> "subprocess.CompletedProcess[str]":
    """Run a command and collect what it said.

    @param args the command and its arguments.
    @param cwd the directory to run it in.
    @param stdin the text to feed the command on stdin.
    @return the finished process.
    """
    return subprocess.run(
        list(args),
        cwd=str(cwd) if cwd else None,
        input=stdin,
        capture_output=True,
        text=True,
        check=False,
    )


def b64url(data: bytes) -> str:
    """Base64url without the padding.

    @param data the bytes to encode.
    @return the encoded string.
    """
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode()


def make_jwt(secret: str, role: str) -> str:
    """A JWT for one role, signed with the stack's secret.

    The payload is the one the stack expects: the role, the issuer and a fixed
    validity window. The window is fixed because the stack reads it as the
    lifetime of the key, and a key that expires while the stack runs is a
    stack that answers 401.

    @param secret the JWT secret, as the .env carries it.
    @param role the role: anon or service_role.
    @return the signed token.
    """
    header = b64url(json.dumps({"alg": "HS256", "typ": "JWT"}).encode())
    payload = b64url(
        json.dumps({"role": role, "iss": "supabase", "iat": 1700000000, "exp": 1900000000}).encode()
    )
    signature = b64url(
        hmac.new(secret.encode(), f"{header}.{payload}".encode(), hashlib.sha256).digest()
    )
    return f"{header}.{payload}.{signature}"


def env_lines() -> list[str]:
    """The .env the stack needs, with the secrets generated.

    The order is the order the shell version wrote: the stack's compose file
    reads the file by name, and a reader comparing two .env files should not
    have to sort them first.

    @return the lines of the file, without a trailing newline.
    """
    secret = secrets.token_hex(32)
    return [
        f"POSTGRES_PASSWORD={secrets.token_hex(16)}",
        "POSTGRES_DB=postgres",
        "POSTGRES_HOST=db",
        "POSTGRES_PORT=5432",
        "POSTGRES_EXTERNAL_PORT=5432",
        f"JWT_SECRET={secret}",
        "JWT_EXPIRY=3600",
        f"ANON_KEY={make_jwt(secret, 'anon')}",
        f"SERVICE_ROLE_KEY={make_jwt(secret, 'service_role')}",
        f"SUPABASE_PUBLIC_URL={API_URL}",
        f"API_EXTERNAL_URL={API_URL}",
        "DASHBOARD_USERNAME=admin",
        f"DASHBOARD_PASSWORD={secrets.token_hex(8)}",
        "MINIO_ROOT_USER=minioadmin",
        f"MINIO_ROOT_PASSWORD={secrets.token_hex(8)}",
        "MINIO_BUCKET=supabase",
        f"LOGFLARE_PUBLIC_ACCESS_TOKEN={secrets.token_hex(16)}",
        f"SECRET_KEY_BASE={secrets.token_hex(32)}",
        f"VAULT_ENC_KEY={secrets.token_hex(16)}",
        f"PG_META_CRYPTO_KEY={secrets.token_hex(16)}",
        "KONG_HTTP_PORT=8000",
        "KONG_HTTPS_PORT=9443",
        "POOLER_PROXY_PORT_TRANSACTION=6543",
        "POOLER_DB_POOL_SIZE=5",
        "POOLER_DEFAULT_POOL_SIZE=10",
        "POOLER_MAX_CLIENT_CONN=100",
        "POOLER_TENANT_ID=tenant",
        "DOCKER_SOCKET_LOCATION=/var/run/docker.sock",
        "SMTP_HOST=",
        "SMTP_PORT=587",
        "SMTP_USER=",
        "SMTP_PASS=",
        "SMTP_ADMIN_EMAIL=admin@example.com",
        "SMTP_SENDER_NAME=Supabase",
        "ENABLE_EMAIL_SIGNUP=true",
        "ENABLE_EMAIL_AUTOCONFIRM=true",
        "DISABLE_SIGNUP=false",
        "ADDITIONAL_REDIRECT_URLS=",
        "PGRST_DB_SCHEMAS=public,storage,graphql_public",
    ]


def write_env(path: pathlib.Path, lines: Sequence[str]) -> None:
    """Write the .env.

    @param path where to write it.
    @param lines the lines of the file.
    """
    path.write_text("\n".join(lines) + "\n", encoding="utf-8")


def read_value(path: pathlib.Path, name: str) -> str:
    """One value out of the .env.

    @param path the .env.
    @param name the name of the value.
    @return the value, or an empty string when the .env does not carry it.
    """
    for line in path.read_text(encoding="utf-8").splitlines():
        key, _, value = line.partition("=")
        if key == name:
            return value
    return ""


def tail(text: str, count: int) -> list[str]:
    """The last lines of a text.

    @param text the text to take the tail of.
    @param count how many lines to keep.
    @return the lines, in order.
    """
    lines = text.splitlines()
    return lines[-count:]


def main(
    argv: Sequence[str],
    runner: Runner = run,
    root: pathlib.Path = REPO_ROOT,
    stack_dir: pathlib.Path | None = None,
) -> int:
    """Bring the local stack up.

    @param argv the arguments, without the program name.
    @param runner the command runner.
    @param root the checkout the migrations come from.
    @param stack_dir where the stack lives; the argument names it.
    @return the exit code: 0 when the stack is ready, 1 when a step failed.
    """
    if stack_dir is None:
        stack_dir = pathlib.Path(argv[0]) if argv else pathlib.Path(DEFAULT_STACK_DIR)

    if not stack_dir.is_dir():
        print("Cloning supabase-repo-sing...")
        cloned = runner(
            ["git", "clone", "https://github.com/gazon1/supabase-repo-sing.git", str(stack_dir)]
        )
        if cloned.returncode != 0:
            print(
                f"setup-local-supabase: the clone failed: {cloned.stderr.strip()}",
                file=sys.stderr,
            )
            return 1

    env_file = stack_dir / ".env"
    if not env_file.is_file():
        print("Generating .env...")
        write_env(env_file, env_lines())
        print("done")

    if not (stack_dir / "volumes" / "db" / "roles.sql").is_file():
        print("Downloading DB init files...")
        downloaded = runner(["bash", "scripts/download-db-init.sh"], cwd=stack_dir)
        if downloaded.returncode != 0:
            print(
                "setup-local-supabase: the DB init files could not be downloaded",
                file=sys.stderr,
            )
            return 1

    entrypoint = stack_dir / "entrypoint.sh"
    if entrypoint.is_file():
        entrypoint.chmod(entrypoint.stat().st_mode | 0o111)

    print("Starting docker compose...")
    composed = runner(["docker", "compose", "up", "-d"], cwd=stack_dir)
    for line in tail(composed.stdout + composed.stderr, 5):
        print(line)
    if composed.returncode != 0:
        print("setup-local-supabase: docker compose did not come up", file=sys.stderr)
        return 1

    print("Applying migrations...")
    migrations = sorted((root / "infra" / "supabase" / "migrations").glob("*.sql"))
    for migration in migrations:
        print(f"  {migration}")
        applied = runner(
            [
                "docker",
                "exec",
                "-i",
                DB_CONTAINER,
                "psql",
                "-U",
                "postgres",
                "-d",
                "postgres",
                "-q",
            ],
            stdin=migration.read_text(encoding="utf-8"),
        )
        for line in tail(applied.stdout + applied.stderr, 2):
            print(line)
        if applied.returncode != 0:
            print(
                f"setup-local-supabase: the migration failed: {migration}",
                file=sys.stderr,
            )
            return 1

    anon = read_value(env_file, "ANON_KEY")
    if not anon:
        print("setup-local-supabase: the .env carries no ANON_KEY", file=sys.stderr)
        return 1

    print("")
    print("=== Ready ===")
    print(f"Supabase URL: {API_URL}")
    print(f"Anon key: {anon}")
    print("")
    print("Add to local.properties:")
    print(f"  supabase.url={API_URL}")
    print(f"  supabase.anonKey={anon}")
    print("")
    print("Set up adb reverse: adb reverse tcp:8000 tcp:8000")
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
