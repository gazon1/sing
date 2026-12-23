#!/usr/bin/env python3
"""Verify an HTTPS DNF repository with a real Fedora package manager.

The release job runs this inside a clean Fedora container after the gh-pages
repository has been pushed. DNF runs as root, but the data files and launcher
checks run as an isolated unprivileged user.
"""

from __future__ import annotations

import configparser
import hashlib
import os
import pwd
import re
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
from collections.abc import Callable, Mapping, Sequence
from pathlib import Path
from urllib.parse import urljoin, urlparse

REPO_NAME = "singularity-todo"
ARCH = "x86_64"
PUBLIC_KEY_NAME = "RPM-GPG-KEY-singularity"
REPO_FILE = Path(f"/etc/yum.repos.d/{REPO_NAME}.repo")
LAUNCHER = "/opt/singularity-todo/bin/singularity-todo"
SENTINEL_TEXT = "must survive an RPM upgrade"
BACKUP_TEXT = "nested user data survives too"
VERSION_RE = re.compile(r"^singularity-todo (\S+) \(([0-9]+)\)$")

Runner = Callable[..., "subprocess.CompletedProcess[str]"]
Environment = Mapping[str, str]


def run(
    args: Sequence[str],
    cwd: str | None = None,
    env: dict[str, str] | None = None,
) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        list(args),
        cwd=cwd,
        env=env,
        capture_output=True,
        text=True,
        check=False,
    )


def missing_variable(env: Environment) -> str | None:
    for name in (
        "REPO_ROOT",
        "EXPECT_VERSION",
        "EXPECT_VERSION_CODE",
        "TEST_USER",
        "TEST_HOME",
    ):
        if not env.get(name):
            return name
    return None


def _curl(url: str, output: str) -> list[str]:
    """A curl invocation that refuses redirects and downgrades to plain HTTP."""
    return [
        "curl",
        "--fail",
        "--silent",
        "--show-error",
        "--location",
        "--proto",
        "=https",
        "--proto-redir",
        "=https",
        "--max-redirs",
        "0",
        "--retry",
        "20",
        "--retry-all-errors",
        "--retry-delay",
        "10",
        "--output",
        output,
        url,
    ]


def fetch_repo_file(
    repo_root: str,
    runner: Runner = run,
    destination: Path = REPO_FILE,
) -> subprocess.CompletedProcess[str]:
    """Fetch the .repo file without following any redirect."""
    url = f"{repo_root.rstrip('/')}/{REPO_NAME}.repo"
    return runner(_curl(url, str(destination)))


def fetch_https(
    url: str,
    runner: Runner = run,
    *,
    capture: bool = False,
) -> subprocess.CompletedProcess[str]:
    """Fetch one URL, rejecting redirects and any non-HTTPS hop.

    Only `repomd.xml` is captured as text; everything else is discarded or
    written to a file by [fetch_https_to_file].
    """
    return runner(_curl(url, "-" if capture else "/dev/null"))


def fetch_https_to_file(
    url: str,
    destination: Path,
    runner: Runner = run,
) -> subprocess.CompletedProcess[str]:
    """Fetch a binary-safe payload without decoding it as text.

    Repository metadata is compressed (createrepo_c writes `.zst` by default),
    so it cannot go through the text-mode runner's stdout. curl writes the bytes
    to [destination], and the checksum is computed from that file.
    """
    return runner(_curl(url, str(destination)))


def check_repo_file(path: Path, repo_root: str) -> None:
    """Prove the fetched .repo points DNF at this exact repository."""
    try:
        text = path.read_text(encoding="utf-8")
    except OSError as exc:
        raise RuntimeError(f"could not read {path}: {exc}") from exc
    parser = configparser.ConfigParser()
    try:
        parser.read_string(text)
    except configparser.Error as exc:
        raise RuntimeError(f"{path} is not valid INI: {exc}") from exc
    if REPO_NAME not in parser:
        raise RuntimeError(f"{path} has no [{REPO_NAME}] section")
    section = parser[REPO_NAME]
    base = repo_root.rstrip("/")
    expected = {
        "enabled": "1",
        "gpgcheck": "1",
        "repo_gpgcheck": "1",
        "baseurl": f"{base}/{ARCH}/",
        "gpgkey": f"{base}/{PUBLIC_KEY_NAME}",
    }
    for key, value in expected.items():
        if section.get(key) != value:
            raise RuntimeError(
                f"{path} [{REPO_NAME}] {key}={section.get(key)!r}, expected {value!r}"
            )


def metadata_entries(repomd_xml: str, repo_base: str) -> list[tuple[str, str, str]]:
    """Every metadata file named by repomd.xml, with its checksum and URL.

    `location href` is relative to the repository root (the directory holding
    `repodata/`), not to `repomd.xml` itself. So a href of
    `repodata/primary.xml.gz` resolves against `.../x86_64/`.
    """
    try:
        root = ET.fromstring(repomd_xml)
    except ET.ParseError as exc:
        raise RuntimeError(f"repomd.xml is not valid XML: {exc}") from exc
    entries = []
    for element in root.iter():
        if element.tag.rsplit("}", 1)[-1] != "location":
            continue
        href = element.get("href")
        if not href:
            continue
        resolved = urljoin(repo_base, href)
        parsed = urlparse(resolved)
        if parsed.scheme != "https" or not parsed.netloc:
            raise RuntimeError(f"repomd.xml points at a non-HTTPS metadata URL: {resolved}")
        checksum = None
        # repomd.xml structure: <data><checksum .../><location href=.../></data>.
        for data in root:
            if data.tag.rsplit("}", 1)[-1] != "data":
                continue
            locations = [
                child for child in data if child.tag.rsplit("}", 1)[-1] == "location"
            ]
            if element not in locations:
                continue
            checksum = next(
                (child for child in data if child.tag.rsplit("}", 1)[-1] == "checksum"),
                None,
            )
            break
        if checksum is None or checksum.get("type") not in {"sha256", "sha512"}:
            raise RuntimeError(f"repomd.xml has no supported checksum for {resolved}")
        entries.append((checksum.get("type"), (checksum.text or "").strip(), resolved))
    if not entries:
        raise RuntimeError("repomd.xml names no metadata files")
    return entries


def metadata_urls(repomd_xml: str, repo_base: str) -> list[str]:
    return [url for _, _, url in metadata_entries(repomd_xml, repo_base)]


def test_user(env: Environment) -> pwd.struct_passwd:
    try:
        return pwd.getpwnam(env["TEST_USER"])
    except KeyError as exc:
        raise RuntimeError(f"test user {env['TEST_USER']!r} does not exist") from exc


def _own(path: Path, user: pwd.struct_passwd, mode: int) -> None:
    path.chmod(mode)
    os.chown(path, user.pw_uid, user.pw_gid)


def seed_user_data(test_home: Path, user: pwd.struct_passwd) -> tuple[Path, Path]:
    data_dir = test_home / ".singularity-todo"
    backups = data_dir / "backups"
    backups.mkdir(parents=True, exist_ok=True)
    sentinel = data_dir / "upgrade-sentinel.txt"
    backup = backups / "keep.txt"
    sentinel.write_text(SENTINEL_TEXT, encoding="utf-8")
    backup.write_text(BACKUP_TEXT, encoding="utf-8")
    _own(data_dir, user, 0o700)
    _own(backups, user, 0o700)
    _own(sentinel, user, 0o600)
    _own(backup, user, 0o600)
    return sentinel, backup


def check_user_data(
    sentinel: Path,
    backup: Path,
    user: pwd.struct_passwd,
    runner: Runner = run,
) -> None:
    for directory in (sentinel.parent, backup.parent):
        info = directory.stat()
        if info.st_uid != user.pw_uid or info.st_gid != user.pw_gid:
            raise RuntimeError(f"{directory} is not owned by {user.pw_name!r}")
        if info.st_mode & 0o777 != 0o700:
            raise RuntimeError(f"{directory} does not have mode 0700")
    for path, content in ((sentinel, SENTINEL_TEXT), (backup, BACKUP_TEXT)):
        info = path.stat()
        if info.st_uid != user.pw_uid or info.st_gid != user.pw_gid:
            raise RuntimeError(f"{path} is not owned by {user.pw_name!r}")
        if info.st_mode & 0o777 != 0o600:
            raise RuntimeError(f"{path} does not have mode 0600")
        result = runner(["runuser", "-u", user.pw_name, "--", "cat", str(path)])
        if result.returncode != 0 or result.stdout != content:
            raise RuntimeError(f"{path} could not be read as {user.pw_name!r}")


def check_version(
    expected_version: str,
    expected_code: str,
    user: pwd.struct_passwd,
    runner: Runner = run,
) -> None:
    result = runner(
        ["runuser", "-u", user.pw_name, "--", LAUNCHER, "--version"],
    )
    match = VERSION_RE.match(result.stdout.strip())
    if result.returncode != 0 or match is None:
        raise RuntimeError(
            f"{LAUNCHER} --version failed or did not report name, version and code: "
            f"{result.returncode}: {result.stdout}{result.stderr}"
        )
    actual_version, actual_code = match.groups()
    if actual_version != expected_version or actual_code != expected_code:
        raise RuntimeError(
            f"installed launcher reports {actual_version} ({actual_code}), "
            f"expected {expected_version} ({expected_code})"
        )


def main(
    env: Environment | None = None,
    runner: Runner = run,
    file_exists: Callable[[Path], bool] = Path.is_file,
) -> int:
    env = os.environ if env is None else env
    missing = missing_variable(env)
    if missing is not None:
        print(f"::error::{missing} is required", file=sys.stderr)
        return 1

    repo_root = env["REPO_ROOT"].strip().rstrip("/")
    parsed = urlparse(repo_root)
    if parsed.scheme != "https" or not parsed.netloc:
        print("::error::REPO_ROOT must be an HTTPS URL", file=sys.stderr)
        return 1

    repo_file = Path(env.get("REPO_FILE", str(REPO_FILE)))
    repomd_url = f"{repo_root}/{ARCH}/repodata/repomd.xml"

    try:
        fetched = fetch_repo_file(repo_root, runner, repo_file)
        if fetched.returncode != 0:
            raise RuntimeError(
                f"could not fetch the HTTPS repository file: {fetched.stderr.strip()}"
            )
        check_repo_file(repo_file, repo_root)

        repomd_xml = None
        for url, capture in (
            (f"{repo_root}/{PUBLIC_KEY_NAME}", False),
            (repomd_url, True),
            (f"{repomd_url}.asc", False),
        ):
            checked = fetch_https(url, runner, capture=capture)
            if checked.returncode != 0:
                raise RuntimeError(
                    f"HTTPS fetch failed or redirected for {url}: {checked.stderr.strip()}"
                )
            if url == repomd_url:
                repomd_xml = checked.stdout

        assert repomd_xml is not None
        for checksum_type, checksum, url in metadata_entries(
            repomd_xml, f"{repo_root}/{ARCH}/"
        ):
            with tempfile.NamedTemporaryFile() as observed:
                checked = fetch_https_to_file(url, Path(observed.name), runner)
                if checked.returncode != 0:
                    raise RuntimeError(
                        f"HTTPS fetch failed or redirected for metadata {url}: "
                        f"{checked.stderr.strip()}"
                    )
                actual = hashlib.new(checksum_type)
                with open(observed.name, "rb") as stream:
                    for chunk in iter(lambda: stream.read(65536), b""):
                        actual.update(chunk)
            if actual.hexdigest() != checksum:
                raise RuntimeError(f"metadata checksum mismatch for {url}")


        user = test_user(env)
        test_home = Path(env["TEST_HOME"])
        previous = env.get("PREVIOUS_RPM", "").strip()
        if previous:
            if not file_exists(Path(previous)):
                raise RuntimeError(f"previous RPM is missing: {previous}")
            installed = runner(["dnf", "install", "-y", previous])
            if installed.returncode != 0:
                raise RuntimeError(
                    f"dnf could not install the previous RPM: {installed.stderr.strip()}"
                )
            sentinel, backup = seed_user_data(test_home, user)
            upgraded = runner(["dnf", "upgrade", "-y", "singularity-todo"])
            if upgraded.returncode != 0:
                raise RuntimeError(f"dnf upgrade failed: {upgraded.stderr.strip()}")
        else:
            sentinel, backup = seed_user_data(test_home, user)
            installed = runner(["dnf", "install", "-y", "singularity-todo"])
            if installed.returncode != 0:
                raise RuntimeError(f"dnf install failed: {installed.stderr.strip()}")

        check_user_data(sentinel, backup, user, runner)
        check_version(
            env["EXPECT_VERSION"],
            env["EXPECT_VERSION_CODE"],
            user,
            runner,
        )
    except (OSError, RuntimeError) as exc:
        print(f"::error::{exc}", file=sys.stderr)
        return 1

    mode = "upgrade" if env.get("PREVIOUS_RPM") else "clean install"
    print(f"RPM repository {mode} OK ({env['EXPECT_VERSION']})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
