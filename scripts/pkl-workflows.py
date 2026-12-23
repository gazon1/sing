#!/usr/bin/env python3
"""pkl-workflows.py — generate the GitHub Actions workflows from their Pkl sources.

The workflows under `.github/workflows/` are generated. The editable source of
every one of them is a Pkl module under `.github/pkl/`, and this script is the
only thing that writes the YAML.

Two modes, and the difference between them is the whole point:

    python3 scripts/pkl-workflows.py generate
        Evaluate the Pkl sources into a temporary directory, validate what
        came out, and only then replace the committed workflows. A failed
        evaluation leaves the committed workflows untouched: nothing is
        published until every file has been produced and checked.

    python3 scripts/pkl-workflows.py check
        Evaluate the same sources into a temporary directory and compare the
        result with the committed workflows. Nothing is written. This is what
        CI runs: it fails when the committed YAML is stale, and it never fixes
        it, because a CI job that rewrites the tree teaches nobody to run the
        generator.

The evaluation itself is `pkl eval`, run with the pinned CLI: the version in
`mise.toml` is the one the workflows are generated with, and a different one
is a different generator, so the script refuses to run on a different
version rather than producing output nobody can reproduce.

There is a third mode, `test`, which runs the Pkl tests of the workflow
sources. The tests cover the shared policy helpers of `.github/pkl/lib/`, not
the workflows themselves: the behavior of a workflow belongs to the
generated-YAML contract tests.

Usage:
    python3 scripts/pkl-workflows.py generate
    python3 scripts/pkl-workflows.py check
    python3 scripts/pkl-workflows.py test
    python3 scripts/pkl-workflows.py --help
"""

from __future__ import annotations

import argparse
import difflib
import os
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
PKL_PROJECT_DIR = REPO_ROOT / ".github"
PKL_ENTRYPOINT = PKL_PROJECT_DIR / "pkl" / "index.pkl"
WORKFLOWS_DIR = REPO_ROOT / ".github" / "workflows"
MISE_TOML = REPO_ROOT / "mise.toml"
TESTS_DIR = PKL_PROJECT_DIR / "pkl" / "tests"

GENERATED_HEADER = "# Generated from Pkl. DO NOT EDIT."


class GeneratorError(RuntimeError):
    """A failure that must stop the run before anything is published."""


def pinned_pkl_version() -> str:
    """The Pkl version `mise.toml` pins.

    The pin is the contract: the same sources, the same dependency lock and
    the same CLI produce the same YAML. A generator that runs on a different
    version is a different generator.
    """
    text = MISE_TOML.read_text(encoding="utf-8")
    match = re.search(r'^pkl\s*=\s*"([^"]+)"', text, re.MULTILINE)
    if match is None:
        raise GeneratorError(f"{MISE_TOML} does not pin a Pkl version.")
    return match.group(1)


def pkl_binary() -> tuple[str, str]:
    """The Pkl CLI to run with, and the version it reports.

    `pkl` on PATH wins; a repository that installs its tools through mise
    exposes it there. `mise which pkl` is the fallback for a shell that has
    mise but not the activated tool.
    """
    binary = shutil.which("pkl")
    if binary is None:
        mise = shutil.which("mise")
        if mise is None:
            raise GeneratorError(
                "The Pkl CLI is not on PATH. Install it with 'mise install pkl' or 'just setup'."
            )
        found = subprocess.run([mise, "which", "pkl"], capture_output=True, text=True, check=False)
        if found.returncode != 0:
            raise GeneratorError("The Pkl CLI is not installed. Run 'mise install pkl'.")
        binary = found.stdout.strip()

    reported = subprocess.run(
        [binary, "--version"], capture_output=True, text=True, check=False
    ).stdout.strip()
    match = re.search(r"(\d+\.\d+\.\d+)", reported)
    if match is None:
        raise GeneratorError(f"The Pkl CLI reported an unreadable version: {reported}")
    return binary, match.group(1)


def evaluate(binary: str, output_dir: Path) -> Path:
    """Evaluate the Pkl sources into `output_dir` and return the workflow directory.

    The evaluation runs from the repository root: the action lock file is
    looked up relative to the working directory, and a lookup that depends on
    where the command was started is a lookup that fails in CI.
    """
    output_dir.mkdir(parents=True, exist_ok=True)
    result = subprocess.run(
        [
            binary,
            "eval",
            "--project-dir",
            str(PKL_PROJECT_DIR),
            "-m",
            str(output_dir),
            str(PKL_ENTRYPOINT),
        ],
        cwd=REPO_ROOT,
        capture_output=True,
        text=True,
        check=False,
    )
    if result.returncode != 0:
        raise GeneratorError(
            "The Pkl evaluation failed. Nothing was published.\n"
            + (result.stdout or "")
            + (result.stderr or "")
        )
    generated = output_dir / "workflows"
    if not generated.is_dir() or not any(generated.glob("*.yml")):
        raise GeneratorError("The Pkl evaluation produced no workflows.")
    return generated


def validate(generated: Path) -> None:
    """Reject a generated set that is not a set of workflows.

    The validation is deliberately cheap and local: every file has to be a
    YAML mapping with jobs. Anything richer (actionlint, yamllint) belongs to
    the gate suite, which runs on the committed files, not to the publisher.
    """
    try:
        import yaml
    except ImportError as error:  # pragma: no cover - the gate project has it
        raise GeneratorError(f"PyYAML is not importable: {error}") from error

    for path in sorted(generated.glob("*.yml")):
        try:
            document = yaml.safe_load(path.read_text(encoding="utf-8"))
        except yaml.YAMLError as error:
            raise GeneratorError(f"{path.name} is not valid YAML: {error}") from error
        if not isinstance(document, dict):
            raise GeneratorError(f"{path.name} is not a workflow mapping.")
        if "jobs" not in document:
            raise GeneratorError(f"{path.name} declares no jobs.")


def committed_workflows() -> dict[str, str]:
    """The committed workflows, keyed by file name."""
    if not WORKFLOWS_DIR.is_dir():
        return {}
    return {
        path.name: path.read_text(encoding="utf-8") for path in sorted(WORKFLOWS_DIR.glob("*.yml"))
    }


def is_generated(text: str) -> bool:
    """Whether a committed workflow was written by the generator.

    A workflow that carries the header is owned by the generator: it may be
    replaced and it may be removed. A workflow without the header is a
    handwritten one that has no Pkl source yet, and the generator leaves it
    alone. That is what lets a migration move one workflow at a time without
    a window where half of the repository has no workflows at all.
    """
    return text.startswith(GENERATED_HEADER)


def report_difference(name: str, expected: str, actual: str) -> str:
    """The unified diff between what was generated and what is committed."""
    diff = difflib.unified_diff(
        actual.splitlines(keepends=True),
        expected.splitlines(keepends=True),
        fromfile=f"committed/{name}",
        tofile=f"generated/{name}",
    )
    return "".join(diff)


def publish(generated: Path) -> list[str]:
    """Replace the committed workflows with the generated ones.

    The publication has two phases. The first one prepares every new file
    next to its destination and touches nothing of the committed tree. The
    second one moves the prepared files into place.

    A failure in the second phase puts the files that were already moved
    back the way they were, and removes the temporaries either way. The
    original content of a file stays on the disk while the file is
    replaced, so a rollback does not depend on there being room to write
    the old content again: a filesystem that is full can still undo.

    Every way out of the second phase restores what it touched, not only
    the ways that end in an `OSError`: an interruption of the process
    (`Ctrl-C`, a signal) is the interruption that leaves a repository with
    half of one workflow set and half of another if nobody undoes it. The
    exception that interrupted the publication is raised again after the
    rollback, so the caller sees the interruption and not a success.

    The filesystem offers no operation that moves a set of files at once, so
    this is not an atomic publication: it is a publication that restores
    what it can when it fails. A reader that looks at the directory in the
    middle of a publication may see a mixture of the old and the new
    workflows.

    The rollback can be interrupted too, and then it does not restore what
    it did not reach. The backups of the files it did not restore are the
    only copy of the originals that is left, so they stay where they are
    and the report names them: the backups are deleted only when the
    rollback is known to have put everything back.
    """
    WORKFLOWS_DIR.mkdir(parents=True, exist_ok=True)

    staged: list[tuple[Path, Path]] = []
    modes: list[tuple[Path, int]] = []
    removals: list[Path] = []
    temporaries: list[Path] = []
    backups: list[Path] = []
    kept: set[Path] = set()
    # The backup directory is deleted only when the rollback is known to
    # have put everything back. A rollback that was stopped leaves the
    # backups of the files it did not restore, and they are the only copy
    # of the originals that is left.
    rollback_complete = True
    undo: list[tuple] = []
    leftovers: list[Path] = []
    backup_dir: Path | None = None

    declared = {path.name for path in generated.glob("*.yml")}
    for path in sorted(WORKFLOWS_DIR.glob("*.yml")):
        if path.name not in declared and is_generated(path.read_text(encoding="utf-8")):
            removals.append(path)

    try:
        # --- the preparation: the committed workflows are not touched yet
        for path in sorted(generated.glob("*.yml")):
            destination = WORKFLOWS_DIR / path.name
            payload = path.read_text(encoding="utf-8")
            if destination.exists() and destination.read_text(encoding="utf-8") == payload:
                # The content is right, but the file may still be unreadable by
                # everybody else: a workflow that only its writer can read is a
                # workflow the tools that check it cannot read.
                if destination.stat().st_mode & 0o044 != 0o044:
                    modes.append((destination, destination.stat().st_mode & 0o777))
                continue
            handle, temporary = tempfile.mkstemp(dir=WORKFLOWS_DIR, suffix=".yml.tmp")
            temporaries.append(Path(temporary))
            with os.fdopen(handle, "w", encoding="utf-8") as stream:
                stream.write(payload)
            # `mkstemp` creates the file for the owner alone. A committed
            # workflow has to be readable by everybody who reads the repository:
            # a file that only its writer can read is a file that the tools
            # running in another container cannot check.
            os.chmod(temporary, 0o644)
            staged.append((Path(temporary), destination))

        # --- the publication
        for path in removals:
            backup_dir = backup_directory(backup_dir)
            backup = backup_dir / f"{len(backups)}.yml.bak"
            backups.append(backup)
            # The intent is recorded before the move, not after it: an
            # interruption between the two would leave a file that was
            # moved away without a single note about where it went.
            undo.append(("restore", path, backup))
            os.replace(path, backup)
        for temporary, destination in staged:
            if destination.exists():
                backup_dir = backup_directory(backup_dir)
                backup = backup_of(destination, backup_dir, len(backups))
                backups.append(backup)
                undo.append(("restore", destination, backup))
            else:
                undo.append(("remove", destination, None))
            os.replace(temporary, destination)
        for destination, mode in modes:
            undo.append(("chmod", destination, mode))
            os.chmod(destination, 0o644)
    except OSError as error:
        failures, interruption = restore(undo)
        # A backup whose restore failed is the only copy of the original
        # content left, so it stays where it is and the message says so.
        kept = kept_backups(undo, failures)
        if failures or interruption is not None:
            rollback_complete = False
            raise GeneratorError(
                f"The publication failed and could not be restored completely: {error}. "
                f"{interruption_report(interruption)}"
                f"Still published: "
                f"{', '.join(str(path) for path in still_published(undo, failures))}. "
                f"The original content is kept at: "
                f"{', '.join(str(backup) for backup in sorted(kept))}"
            ) from error
        raise GeneratorError(f"The publication failed and was rolled back: {error}") from error
    except BaseException as error:
        # An interruption is not an `OSError`, and it must not leave a
        # half-published repository behind either. The rollback runs, and
        # the interruption is raised again afterwards: a publication that
        # was undone is not a publication that happened.
        failures, interruption = restore(undo)
        kept = kept_backups(undo, failures)
        if failures or interruption is not None:
            # The rollback was stopped before it put everything back. The
            # backups that are left are the only copy of the originals
            # that were not restored, so they stay where they are and the
            # message says where they are.
            rollback_complete = False
            raise GeneratorError(
                f"The publication was interrupted and could not be restored completely: {error}. "
                f"{interruption_report(interruption)}"
                f"Still published: "
                f"{', '.join(str(path) for path in still_published(undo, failures))}. "
                f"The original content is kept at: "
                f"{', '.join(str(backup) for backup in sorted(kept))}"
            ) from error
        raise
    finally:
        # --- the temporaries of this run never outlive it. Only the files
        # this run created are removed: a file that belongs to another run
        # is not this run's to delete.
        for temporary in temporaries:
            if not remove_quietly(temporary):
                leftovers.append(temporary)
        if backup_dir is not None and rollback_complete and not kept:
            # The backups that were restored are gone with the directory.
            # The ones that could not be restored are the only copy of the
            # original content, so their directory stays.
            if not remove_quietly_directory(backup_dir):
                leftovers.append(backup_dir)
        for leftover in leftovers:
            print(f"warning: {leftover} could not be deleted.", file=sys.stderr)

    written = [destination.name for _, destination in staged]
    written += [destination.name for destination, _ in modes]
    written += [f"-{path.name}" for path in removals]
    return written


def backup_directory(current: Path | None) -> Path:
    """The private directory the backups of this run live in.

    A directory of its own is what makes a backup name safe: the name is
    ours, so nothing else can be sitting on it, and a file that is moved
    into it does not need room to be copied.
    """
    if current is None:
        return Path(tempfile.mkdtemp(dir=WORKFLOWS_DIR, prefix=".pkl-backup-"))
    return current


def backup_of(path: Path, directory: Path, index: int) -> Path:
    """A copy of `path` that outlives the replacement of `path` itself.

    A hard link is the cheapest backup there is: it costs no data blocks, so
    it also works on a filesystem that is full, and the original content
    stays readable while the file is replaced. A filesystem that refuses
    links gets a copy of the bytes instead.
    """
    backup = directory / f"{index}.yml.bak"
    try:
        os.link(path, backup)
    except OSError:
        try:
            backup.write_bytes(path.read_bytes())
            os.chmod(backup, path.stat().st_mode & 0o777)
        except OSError:
            # The backup could not be made at all: the caller has to know,
            # and the half-made backup is not left behind.
            remove_quietly(backup)
            raise
    return backup


def remove_quietly(path: Path) -> bool:
    """Delete a file this run created. Say whether it is gone."""
    try:
        path.unlink(missing_ok=True)
    except OSError:
        # A cleanup that cannot delete must not hide the failure that
        # brought us here: the caller reports the leftover instead.
        return False
    return not path.exists()


def remove_quietly_directory(path: Path) -> bool:
    """Delete a directory this run created. Say whether it is gone."""
    shutil.rmtree(path, ignore_errors=True)
    return not path.exists()


def restore(undo: list[tuple]) -> tuple[list[tuple[Path, Path | None, OSError]], BaseException | None]:
    """Put the files a failed publication touched back the way they were.

    Every entry of `undo` is one of:

        ("restore", path, backup) — the original content is in `backup`
        ("remove", path, None)     — the file did not exist before
        ("chmod", path, mode)      — only the permissions changed

    The files that cannot be restored are returned: a rollback that failed
    is a fact the caller has to report, not one to swallow. The second
    value is the interruption that stopped the rollback, if there was one.

    A rollback can be interrupted too, and an interruption is not a
    failure of the filesystem: it is the process being stopped in the
    middle of putting the files back. The rollback stops there, the files
    that were not restored keep their backups, and the caller is told that
    the rollback did not finish — a rollback that was interrupted has not
    restored anything it did not reach, and saying otherwise would be a
    lie about the state of the repository.
    """
    failures: list[tuple[Path, Path | None, OSError]] = []
    interruption: BaseException | None = None
    for entry in reversed(undo):
        kind, path, argument = entry
        try:
            if kind == "restore":
                restore_file(path, argument)
            elif kind == "remove":
                path.unlink(missing_ok=True)
            else:
                os.chmod(path, argument)
        except OSError as error:
            failures.append((path, argument if kind == "restore" else None, error))
        except BaseException as error:
            # The rollback was interrupted. Whether the interrupted
            # operation happened before the process was stopped is not
            # known here: the filesystem may have done it already. The
            # state of the disk is the only truth there is, so the disk is
            # what is asked.
            if not is_restored(kind, path, argument):
                failures.append((path, argument if kind == "restore" else None, error))
            interruption = error
            break
    return failures, interruption


def is_restored(kind: str, path: Path, argument) -> bool:
    """Whether the undo journal entry is undone, as the disk reports it.

    An operation that was interrupted may have happened anyway: a process
    that is stopped while the system call is running may find the call
    finished. The file and the backup are the evidence — the original
    content is back when the backup is gone and the file is there, and a
    file that was never there is gone when it is not there any more.
    """
    if kind == "restore":
        if argument is None:
            return True
        return not argument.exists() and path.exists()
    if kind == "remove":
        return not path.exists()
    return path.exists() and path.stat().st_mode & 0o777 == argument


def kept_backups(undo: list[tuple], failures: list[tuple]) -> set[Path]:
    """The backups that still hold an original content after a rollback.

    A backup that is gone was used: the original content is back at its
    place. A backup that is still there holds content that may be nowhere
    else, so it is not to be deleted.
    """
    kept = {argument for kind, _, argument in undo if kind == "restore" and argument is not None}
    kept = {backup for backup in kept if backup.exists()}
    kept |= {backup for _, backup, _ in failures if backup is not None}
    return kept


def still_published(undo: list[tuple], failures: list[tuple]) -> list[Path]:
    """The workflows that still hold the published content.

    A file whose original content was not put back holds the new content,
    unless the publication never reached it: a file that still holds the
    content of its backup was not published at all. A file that did not
    exist before the publication and is still there was published and not
    taken back.
    """
    paths = {path for path, _, _ in failures}
    for kind, path, argument in undo:
        if kind == "remove":
            if path.exists():
                paths.add(path)
        elif kind == "restore" and argument is not None and argument.exists():
            if not (path.exists() and path.read_bytes() == argument.read_bytes()):
                paths.add(path)
    return sorted(paths)


def interruption_report(interruption: BaseException | None) -> str:
    """What to say about a rollback that was interrupted itself."""
    if interruption is None:
        return ""
    return f"The rollback was interrupted as well: {interruption}. "


def restore_file(path: Path, backup: Path | None) -> None:
    """Put the original content of `path` back from `backup`.

    The undo journal records the intent before the destructive move, so a
    backup that is not there means the move never happened: the original
    content is still at `path`, and there is nothing to put back. A backup
    that is there holds the original content, and it becomes the file
    again — the backup and the file were often the same inode, in which
    case the move is a no-op and the backup is a duplicate of it.
    """
    if backup is None:
        return
    if not backup.exists():
        if path.exists():
            return
        raise FileNotFoundError(f"{path} is gone and its backup was never made")
    os.replace(backup, path)
    if backup.exists():
        # The backup and the file were the same inode, so the move was a
        # no-op: the file already holds the original content, and the
        # backup is a duplicate of it.
        backup.unlink(missing_ok=True)


def check(generated: Path) -> int:
    """Compare the generated workflows with the committed ones. Writes nothing."""
    expected = {
        path.name: path.read_text(encoding="utf-8") for path in sorted(generated.glob("*.yml"))
    }
    actual = committed_workflows()
    problems: list[str] = []

    for name in sorted(set(expected) - set(actual)):
        problems.append(f"{name} is declared but not committed.")
    for name in sorted(set(actual) - set(expected)):
        if is_generated(actual[name]):
            problems.append(f"{name} is committed but no longer declared. Run 'just workflows'.")
    for name in sorted(set(expected) & set(actual)):
        if expected[name] != actual[name]:
            problems.append(f"{name} is stale.")
            print(report_difference(name, expected[name], actual[name]))

    for name in sorted(actual):
        path = WORKFLOWS_DIR / name
        if path.stat().st_mode & 0o044 != 0o044:
            problems.append(
                f"{name} is not readable by everybody. The tools that read the "
                "workflows run as another user."
            )

    if problems:
        print(
            "error: the committed workflows are not what the sources produce:",
            file=sys.stderr,
        )
        for problem in problems:
            print(f"  - {problem}", file=sys.stderr)
        print("Run 'just workflows' and commit the result.", file=sys.stderr)
        return 1

    print(f"{len(expected)} workflows are up to date.")
    return 0


def run_tests(binary: str) -> int:
    """Run the Pkl tests of the workflow sources.

    The tests live in `.github/pkl/tests/` and cover the shared helpers of
    `.github/pkl/lib/`. They are part of the verification of the sources, so
    they run with the same pinned CLI as the generator and from the same
    working directory.
    """
    tests = sorted(TESTS_DIR.glob("*.test.pkl")) if TESTS_DIR.is_dir() else []
    if not tests:
        raise GeneratorError(f"{TESTS_DIR} holds no Pkl test.")
    result = subprocess.run(
        [
            binary,
            "test",
            "--project-dir",
            str(PKL_PROJECT_DIR),
            *[str(path) for path in tests],
        ],
        cwd=REPO_ROOT,
        capture_output=True,
        text=True,
        check=False,
    )
    sys.stdout.write(result.stdout or "")
    sys.stderr.write(result.stderr or "")
    if result.returncode != 0:
        print("error: the Pkl tests of the workflow sources failed.", file=sys.stderr)
        return 1
    return 0


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument(
        "mode",
        choices=["generate", "check", "test"],
        help=(
            "generate the workflows, check that the committed ones are current, "
            "or run the Pkl tests of the sources"
        ),
    )
    args = parser.parse_args(argv)

    try:
        expected_version = pinned_pkl_version()
        binary, version = pkl_binary()
        if version != expected_version:
            raise GeneratorError(
                f"The Pkl CLI is {version}, but mise.toml pins {expected_version}. "
                "Install the pinned version with 'mise install pkl'."
            )

        if args.mode == "test":
            return run_tests(binary)

        with tempfile.TemporaryDirectory(prefix="pkl-workflows-") as temporary:
            generated = evaluate(binary, Path(temporary))
            validate(generated)

            if args.mode == "check":
                return check(generated)
            written = publish(generated)
    except GeneratorError as error:
        print(f"error: {error}", file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        # The publication undoes itself before it lets the interruption
        # through, so the committed workflows are the ones the run found.
        print(
            "error: interrupted. The committed workflows were left as they were.",
            file=sys.stderr,
        )
        return 130

    if written:
        for name in written:
            print(f"{'removed' if name.startswith('-') else 'wrote'} {name}")
    else:
        print("The workflows are already up to date.")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
