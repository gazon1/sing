#!/usr/bin/env python3
"""rpm_repository.py - turn the release RPM into a signed DNF repository.

The desktop package is built by jpackage, not by this script. This script owns the
distribution step: it signs the exact RPM the GitHub release will attach, writes
createrepo_c metadata, signs that metadata, exports the public key, and writes the
.repo file users install.

Signing is deliberately fail-closed. An unsigned package must never reach a DNF
repository, because DNF would either refuse it or, worse, a repository configured
without gpgcheck would install it while calling the update supported.

The public repository root is HTTPS-only; an HTTP URL is refused before any file is
written.
"""

from __future__ import annotations

import argparse
import configparser
import os
import shutil
import subprocess
import sys
import tempfile
from collections.abc import Callable, Sequence
from dataclasses import dataclass
from pathlib import Path
from urllib.parse import urlparse

REPO_NAME = "singularity-todo"
ARCH = "x86_64"
PUBLIC_KEY_NAME = "RPM-GPG-KEY-singularity"
REPO_FILE_NAME = "singularity-todo.repo"

Runner = Callable[..., subprocess.CompletedProcess[str]]


class RepositoryError(ValueError):
    """A repository step that cannot be completed safely."""


@dataclass(frozen=True)
class RepositoryPaths:
    root: Path
    packages: Path
    public_key: Path
    repo_file: Path


def run(
    args: Sequence[str],
    cwd: Path | None = None,
    env: dict[str, str] | None = None,
) -> subprocess.CompletedProcess[str]:
    """Run one external tool and capture what it said."""
    return subprocess.run(
        list(args),
        cwd=cwd,
        env=env,
        capture_output=True,
        text=True,
        check=False,
    )


def checked(
    args: Sequence[str],
    *,
    runner: Runner = run,
    cwd: Path | None = None,
    env: dict[str, str] | None = None,
) -> subprocess.CompletedProcess[str]:
    """Run a command that has no acceptable failure mode."""
    result = runner(args, cwd=cwd, env=env)
    if result.returncode != 0:
        detail = (result.stderr or result.stdout).strip()
        suffix = f": {detail}" if detail else ""
        raise RepositoryError(f"{' '.join(args)} exited {result.returncode}{suffix}")
    return result


def gpg_env(gnupg_home: Path) -> dict[str, str]:
    """An environment that pins every gpg call to the release keyring."""
    env = dict(os.environ)
    env["GNUPGHOME"] = str(gnupg_home)
    return env


def rpmdb_path(gnupg_home: Path) -> Path:
    """The temporary RPM database that knows the release public key."""
    return gnupg_home.parent / "rpmdb"


def prepare_rpm_database(key_id: str, gnupg_home: Path, runner: Runner = run) -> Path:
    """Initialize a temporary RPM database and import the release public key."""
    db = rpmdb_path(gnupg_home)
    db.mkdir(parents=True, exist_ok=True)
    checked(["rpm", "--dbpath", str(db), "--initdb"], runner=runner)
    key = gnupg_home.parent / "rpm-public-key.asc"
    result = checked(
        ["gpg", "--batch", "--armor", "--export", key_id],
        runner=runner,
        env=gpg_env(gnupg_home),
    )
    if "BEGIN PGP PUBLIC KEY BLOCK" not in result.stdout:
        raise RepositoryError(f"gpg exported no public key for {key_id!r}")
    key.write_text(result.stdout, encoding="utf-8")
    checked(["rpm", "--dbpath", str(db), "--import", str(key)], runner=runner)
    return db


def normalize_base_url(raw: str) -> str:
    """The public repository root, without a trailing slash."""
    base = raw.strip().rstrip("/")
    parsed = urlparse(base)
    if parsed.scheme != "https" or not parsed.netloc:
        raise RepositoryError(f"{raw!r} is not an absolute https repository URL")
    return base


def render_repo_file(base_url: str) -> str:
    """The file users put in /etc/yum.repos.d."""
    base = normalize_base_url(base_url)
    return (
        f"[{REPO_NAME}]\n"
        "name=Singularity Todo\n"
        f"baseurl={base}/{ARCH}/\n"
        "enabled=1\n"
        "gpgcheck=1\n"
        "repo_gpgcheck=1\n"
        f"gpgkey={base}/{PUBLIC_KEY_NAME}\n"
    )


def repository_paths(site: Path) -> RepositoryPaths:
    root = site / "rpm"
    return RepositoryPaths(
        root=root,
        packages=root / ARCH,
        public_key=root / PUBLIC_KEY_NAME,
        repo_file=root / REPO_FILE_NAME,
    )


def find_rpm(dist: Path) -> Path:
    """The one RPM this release built."""
    matches = sorted(dist.glob("*.rpm"))
    if len(matches) != 1:
        names = ", ".join(path.name for path in matches) or "none"
        raise RepositoryError(f"expected exactly one RPM in {dist}, found: {names}")
    return matches[0]


def verify_rpm(rpm: Path, key_id: str, gnupg_home: Path, runner: Runner = run) -> str:
    """Require an RPM signature that rpmkeys accepts."""
    result = runner(
        ["rpmkeys", "--dbpath", str(rpmdb_path(gnupg_home)), "--checksig", str(rpm)],
        env=gpg_env(gnupg_home),
    )
    output = (result.stdout + result.stderr).strip()
    if result.returncode != 0 or "signatures ok" not in output.lower():
        raise RepositoryError(f"{rpm.name} is not validly signed: {output or 'no output'}")
    return output


def sign_rpm(rpm: Path, key_id: str, gnupg_home: Path, runner: Runner = run) -> None:
    prepare_rpm_database(key_id, gnupg_home, runner)
    checked(
        [
            "rpmsign",
            "--addsign",
            "--define",
            "__gpg /usr/bin/gpg",
            "--define",
            f"_gpg_name {key_id}",
            "--define",
            f"_gpg_path {gnupg_home}",
            str(rpm),
        ],
        runner=runner,
        env=gpg_env(gnupg_home),
    )
    verify_rpm(rpm, key_id, gnupg_home, runner)


def create_metadata(
    packages: Path,
    *,
    package_base_url: str | None = None,
    content_dir: Path | None = None,
    runner: Runner = run,
) -> None:
    source = packages if content_dir is None else content_dir
    args = ["createrepo_c", "--database"]
    if package_base_url is not None:
        # Keep the giant RPM on GitHub Release assets, where files over 100 MB
        # are allowed. The Pages tree holds signed metadata whose `xml:base`
        # points at that asset; putting the RPM itself on Pages fails the push.
        args.extend(["--baseurl", normalize_base_url(package_base_url).rstrip("/") + "/"])
    args.extend(["--outputdir", str(packages), str(source)])
    checked(args, runner=runner)
    if package_base_url is not None:
        repomd = packages / "repodata" / "repomd.xml"
        text = repomd.read_text(encoding="utf-8")
        if "<location href=\"repodata/" not in text:
            raise RepositoryError("createrepo_c did not write repository metadata locations")


def sign_metadata(packages: Path, key_id: str, gnupg_home: Path, runner: Runner = run) -> Path:
    repomd = packages / "repodata" / "repomd.xml"
    if not repomd.is_file():
        raise RepositoryError(f"createrepo_c did not write {repomd}")
    signature = repomd.with_name("repomd.xml.asc")
    checked(
        [
            "gpg",
            "--batch",
            "--yes",
            "--armor",
            "--local-user",
            key_id,
            "--output",
            str(signature),
            "--detach-sign",
            str(repomd),
        ],
        runner=runner,
        env=gpg_env(gnupg_home),
    )
    checked(
        ["gpg", "--batch", "--verify", str(signature), str(repomd)],
        runner=runner,
        env=gpg_env(gnupg_home),
    )
    return signature


def export_public_key(
    paths: RepositoryPaths, key_id: str, gnupg_home: Path, runner: Runner = run
) -> None:
    result = checked(
        ["gpg", "--batch", "--armor", "--export", key_id],
        runner=runner,
        env=gpg_env(gnupg_home),
    )
    armor = result.stdout
    if "BEGIN PGP PUBLIC KEY BLOCK" not in armor:
        raise RepositoryError(f"gpg exported no public key for {key_id!r}")
    paths.public_key.write_text(armor, encoding="utf-8")


def sign_release(dist: Path, key_id: str, gnupg_home: Path, runner: Runner = run) -> Path:
    """Sign the RPM that will be attached to the GitHub release."""
    rpm = find_rpm(dist)
    sign_rpm(rpm, key_id, gnupg_home, runner)
    return rpm


def verify_repository(
    paths: RepositoryPaths,
    key_id: str,
    gnupg_home: Path,
    base_url: str,
    runner: Runner = run,
    expected_rpms: list[Path] | None = None,
    allow_external_packages: bool = False,
) -> list[Path]:
    """Read the written repository back as a user's package manager would."""
    prepare_rpm_database(key_id, gnupg_home, runner)
    required = [paths.public_key, paths.repo_file]
    missing = [str(path) for path in required if not path.is_file()]
    if missing:
        raise RepositoryError(f"repository is missing: {', '.join(missing)}")

    repo_text = paths.repo_file.read_text(encoding="utf-8")
    parser = configparser.ConfigParser()
    try:
        parser.read_string(repo_text)
    except configparser.Error as exc:
        raise RepositoryError(f"{paths.repo_file.name} is not valid INI: {exc}") from exc
    if REPO_NAME not in parser:
        raise RepositoryError(f"{paths.repo_file.name} has no [{REPO_NAME}] section")
    section = parser[REPO_NAME]
    base = normalize_base_url(base_url)
    expected = {
        "enabled": "1",
        "gpgcheck": "1",
        "repo_gpgcheck": "1",
        "baseurl": f"{base}/{ARCH}/",
        "gpgkey": f"{base}/{PUBLIC_KEY_NAME}",
    }
    for key, value in expected.items():
        if section.get(key) != value:
            raise RepositoryError(
                f"{paths.repo_file.name} [{REPO_NAME}] {key}={section.get(key)!r}, expected {value!r}"
            )

    repomd = paths.packages / "repodata" / "repomd.xml"
    signature = repomd.with_name("repomd.xml.asc")
    if not repomd.is_file() or not signature.is_file():
        raise RepositoryError("repository metadata or its signature is missing")
    checked(
        ["gpg", "--batch", "--verify", str(signature), str(repomd)],
        runner=runner,
        env=gpg_env(gnupg_home),
    )

    rpms = sorted(paths.packages.glob("*.rpm")) if expected_rpms is None else sorted(expected_rpms)
    if not rpms and not allow_external_packages:
        raise RepositoryError(f"repository has no RPM in {paths.packages}")
    for rpm in rpms:
        verify_rpm(rpm, key_id, gnupg_home, runner)
    return rpms


def publish(
    *,
    dist: Path,
    site: Path,
    base_url: str,
    package_base_url: str | None = None,
    key_id: str,
    gnupg_home: Path,
    runner: Runner = run,
) -> list[Path]:
    """Add the signed release RPM to the repository tree.

    `package_base_url` keeps the RPM out of the published tree and points
    `createrepo_c` at a GitHub Release asset instead. This is required for
    packages over GitHub Pages' 100 MB file limit.
    """
    base = normalize_base_url(base_url)
    paths = repository_paths(site)
    paths.packages.mkdir(parents=True, exist_ok=True)
    rpm = find_rpm(dist)
    verify_rpm(rpm, key_id, gnupg_home, runner)
    if package_base_url is None:
        shutil.copy2(rpm, paths.packages / rpm.name)
        create_metadata(paths.packages, runner=runner)
    else:
        # createrepo_c must scan the release RPM to write its metadata, but the
        # RPM itself stays on the GitHub Release asset rather than in the Pages
        # tree. Scan a throwaway copy and write only metadata to the site.
        with tempfile.TemporaryDirectory() as content:
            content_dir = Path(content)
            shutil.copy2(rpm, content_dir / rpm.name)
            create_metadata(
                paths.packages,
                package_base_url=package_base_url,
                content_dir=content_dir,
                runner=runner,
            )
    sign_metadata(paths.packages, key_id, gnupg_home, runner)
    export_public_key(paths, key_id, gnupg_home, runner)
    paths.repo_file.write_text(render_repo_file(base), encoding="utf-8")
    if package_base_url is not None:
        expected_rpms = []
    else:
        expected_rpms = [paths.packages / rpm.name]
    verified = verify_repository(
        paths,
        key_id,
        gnupg_home,
        base,
        runner=runner,
        expected_rpms=expected_rpms,
        allow_external_packages=package_base_url is not None,
    )
    return verified if package_base_url is None else [rpm]


def rewrite_repo_file(site: Path, base_url: str) -> None:
    """Point the published `.repo` file at the production base URL.

    The staged tree is smoke-tested under a temporary path, so its `.repo`
    points at that path. Promotion copies the tested RPMs and metadata
    unchanged, then this rewrites the one unsigned file to the production URL.
    Signed metadata is deliberately not regenerated.
    """
    paths = repository_paths(site)
    paths.repo_file.write_text(render_repo_file(base_url), encoding="utf-8")


def promote_repository(*, staging: Path, production: Path) -> None:
    """Replace the production tree with the tree that was tested.

    The production tree is REPLACED, not merged into. The staged tree is the
    repository that was smoke-tested over HTTPS, and it is the only thing that
    may go live: a file the staged tree does not contain (the metadata of the
    previous release, for example) has no business in production, and leaving
    it there makes the published tree differ from the tested one.

    Copying into the tree instead of replacing it is what broke the first
    promotion: `createrepo_c` names its metadata files after the content it
    writes, so a new release produces NEW file names, and the old ones stayed
    in production next to them. The tree that went live was then neither the
    tested tree nor a tree the metadata described.
    """
    if not staging.is_dir():
        raise RepositoryError(f"the staged repository is missing: {staging}")
    if production.exists():
        shutil.rmtree(production)
    shutil.copytree(staging, production, symlinks=True)


def _cmd_sign(args: argparse.Namespace) -> int:
    try:
        rpm = sign_release(Path(args.dist), args.key_id, Path(args.gnupg_home))
    except (OSError, RepositoryError) as exc:
        print(f"::error::{exc}", file=sys.stderr)
        return 1
    print(f"signed release RPM: {rpm}")
    return 0


def _cmd_publish(args: argparse.Namespace) -> int:
    try:
        rpms = publish(
            dist=Path(args.dist),
            site=Path(args.site),
            base_url=args.base_url,
            package_base_url=args.package_base_url,
            key_id=args.key_id,
            gnupg_home=Path(args.gnupg_home),
        )
    except (OSError, RepositoryError) as exc:
        print(f"::error::{exc}", file=sys.stderr)
        return 1
    print(f"published {len(rpms)} RPM(s); metadata and package signatures verified")
    return 0


def _cmd_verify(args: argparse.Namespace) -> int:
    try:
        rpms = verify_repository(
            repository_paths(Path(args.site)),
            args.key_id,
            Path(args.gnupg_home),
            args.base_url,
            allow_external_packages=args.allow_external_packages,
        )
    except (OSError, RepositoryError) as exc:
        print(f"::error::{exc}", file=sys.stderr)
        return 1
    print(f"verified {len(rpms)} RPM(s) and signed repository metadata")
    return 0


def _cmd_render_repo(args: argparse.Namespace) -> int:
    try:
        rewrite_repo_file(Path(args.site), args.base_url)
    except (OSError, RepositoryError) as exc:
        print(f"::error::{exc}", file=sys.stderr)
        return 1
    print(f"rendered {REPO_FILE_NAME} for {args.base_url}")
    return 0


def _cmd_promote_repository(args: argparse.Namespace) -> int:
    try:
        promote_repository(staging=Path(args.staging), production=Path(args.production))
    except (OSError, RepositoryError) as exc:
        print(f"::error::{exc}", file=sys.stderr)
        return 1
    print(f"promoted the tested repository to {args.production}")
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="rpm_repository", description=__doc__.splitlines()[0])
    sub = parser.add_subparsers(dest="command", required=True)

    sign = sub.add_parser("sign", help="sign the release RPM in dist/")
    sign.add_argument("--dist", required=True)
    sign.add_argument("--key-id", required=True)
    sign.add_argument("--gnupg-home", required=True)
    sign.set_defaults(func=_cmd_sign)

    publish_parser = sub.add_parser("publish", help="publish the signed RPM and repodata")
    publish_parser.add_argument("--dist", required=True)
    publish_parser.add_argument("--site", required=True, help="root of the gh-pages checkout")
    publish_parser.add_argument("--base-url", required=True, help="public root, without /x86_64")
    publish_parser.add_argument(
        "--package-base-url",
        help="URL of the directory holding the RPM when it is not copied into the Pages tree",
    )
    publish_parser.add_argument("--key-id", required=True)
    publish_parser.add_argument("--gnupg-home", required=True)
    publish_parser.set_defaults(func=_cmd_publish)

    verify = sub.add_parser("verify", help="verify an existing repository tree")
    verify.add_argument("--site", required=True)
    verify.add_argument("--key-id", required=True)
    verify.add_argument("--base-url", required=True)
    verify.add_argument("--gnupg-home", required=True)
    verify.add_argument(
        "--allow-external-packages",
        action="store_true",
        help="metadata references RPMs outside the Pages tree",
    )
    verify.set_defaults(func=_cmd_verify)

    promote = sub.add_parser(
        "promote-repository",
        help="replace the production tree with the tested one",
    )
    promote.add_argument("--staging", required=True, help="the tested tree")
    promote.add_argument("--production", required=True, help="the tree that goes live")
    promote.set_defaults(func=_cmd_promote_repository)

    render = sub.add_parser("render-repo", help="rewrite the .repo file for a base URL")
    render.add_argument("--site", required=True, help="root of the gh-pages checkout")
    render.add_argument("--base-url", required=True, help="public root, without /x86_64")
    render.set_defaults(func=_cmd_render_repo)

    args = parser.parse_args(argv)
    return args.func(args)


if __name__ == "__main__":
    sys.exit(main())
