#!/usr/bin/env python3
"""probe-packaged-tool-server.py — determine HOW the MCP tool server can be launched
from a packaged desktop build.

WHY THIS IS A REPOSITORY ARTIFACT

The question "can the tool server be started from the desktop app's own
classpath?" has more than one plausible answer, and they lead to completely
different implementations:

  A. The packaged launcher's classpath contains the shared application classes.
     Then no second artifact is needed: the app hands the agent a command that
     runs the tool server's main class from that same classpath, and the MCP
     code lives in shared/src/jvmMain with :mcp-server reduced to a thin main().

  B. The tool server is shipped as its own artifact and packaged into the
     distribution by a Gradle task, located relative to the installation root.

Guessing wrong is expensive: option A implemented against a build that turns
out to be B produces a launch command that only fails after packaging, on a
user's machine. So the probe runs first, and its output is the input to the
decision. The result belongs in the ADR.

WHAT IT REPORTS

  1. Where the packaged application image is, and what its launcher puts on
     the classpath.
  2. Which classes that classpath actually carries — read out of the jars
     themselves, which is a fact rather than an inference.
  3. Whether a given main class can be started from that classpath.
  4. Where the bundled JRE and the application jars live.
  5. Whether the tool server's own distributable (the :mcp-server fat jar)
     exists and starts — the route option B depends on.

USAGE

  scripts/probe-packaged-tool-server.py [--app-image DIR] [--build]

  --app-image DIR   Use an existing app image instead of searching for one.
  --build           Build the distribution first (slow: jpackage).

Without --app-image and without --build, the script searches the usual
Compose Desktop output directories and fails with a clear message if it
finds nothing.

The script used to be Bash. It is a decision recorded as output: the runtime
classpath, the classes the jars carry and the start probes are the evidence
behind ADR docs/decisions/2026-10-23-acp-client-and-agent-activity.md. A shell
script cannot be unit-tested, and the parts of it that can go wrong quietly —
which jar is the application jar, whether the class is on the classpath at all,
whether a start probe failed because the class is missing or because the class
started and then did something else — are exactly the parts the decision rests
on. The tests now drive the Python file, with a fake runner and a fake
filesystem.

Exit codes
  0 — the probe ran and reported.
  1 — the probe could not run: the build failed, no application image was
      found, the package carried no lib/app image, or there is no java at all.
  2 — the arguments are not understood.
"""

from __future__ import annotations

import argparse
import math
import os
import pathlib
import shutil
import subprocess
import sys
import tempfile
from collections.abc import Callable, Sequence
from dataclasses import dataclass

#: The checkout this script belongs to. The probe runs from the root, because
#: the build is what has the compiled classes and the runtime classpath.
ROOT = pathlib.Path(__file__).resolve().parent.parent

#: The main class the tool server ships.
MCP_MAIN_CLASS = "com.singularity.todo.mcp.MainKt"

#: The main class the desktop application ships.
DESKTOP_MAIN_CLASS = "com.singularity.todo.MainKt"

#: The tool server's own distributable — the artifact option B depends on.
MCP_JAR = "mcp-server/build/libs/mcp-server.jar"

#: Where the packaged images are looked for, in the order they are tried.
APP_IMAGE_ROOTS = (
    "desktopApp/build/compose/binaries/main/deb",
    "desktopApp/build/compose/binaries/main/rpm",
    "desktopApp/build/compose/binaries/main/msi",
    "desktopApp/build/compose/binaries/main/dmg",
    "desktopApp/build/compose/binaries/main/app",
)

#: How deep below a root the exploded image is looked for.
IMAGE_SEARCH_DEPTH = 4

#: How deep below an unpacked package the exploded image is looked for.
UNPACKED_SEARCH_DEPTH = 5

#: The classes the decision rests on: the tool server's main class, the
#: desktop application's main class, and two shared classes that say whether the
#: shared code is on the packaged classpath at all.
PROBE_CLASSES = (
    ("tool server main", "com/singularity/todo/mcp/MainKt.class"),
    ("desktop app main", "com/singularity/todo/MainKt.class"),
    ("shared activity events", "com/singularity/todo/core/llm/AgentEvent.class"),
    ("shared tool catalogue", "com/singularity/todo/feature/ai/McpToolCatalog.class"),
)

#: What the JVM says when a class is not on the classpath. The wording is
#: fixed by the JVM, which is why it can be the discriminator between "the
#: class is not there" and "the class started and then did something else".
MISSING_CLASS_PATTERN = (
    "Could not find or load main class",
    "ClassNotFoundException",
)

#: How long a start probe may run before it is given up on.
PROBE_TIMEOUT_SECONDS = 60

#: How many lines of a probe's output the report quotes.
PROBE_OUTPUT_LINES = 3

#: Where the scratch files go when the caller names no TMPDIR. A shared /tmp
#: fills up, and `mktemp` in a full /tmp starts failing.
DEFAULT_TMPDIR = pathlib.Path.home() / ".cache" / "singularity-todo-tmp"

#: How a command is run: the command and its arguments in, the finished process
#: out. The seam the tests inject.
Runner = Callable[..., "subprocess.CompletedProcess[str]"]


@dataclass(frozen=True)
class ProbeOutcome:
    """What one start probe found.

    @param started whether the class started rather than being absent.
    @param code the exit code the JVM returned.
    @param output the output the probe quoted.
    """

    started: bool
    code: int
    output: str


def run(args: Sequence[str], cwd: pathlib.Path | None = None) -> "subprocess.CompletedProcess[str]":
    """Run a command and collect what it said.

    stdout and stderr are collected together: the probe's own report quotes
    them, and a reader greps for the class-not-found wording in either.

    stdin is closed rather than inherited: a server that starts correctly and
    waits for input would otherwise be reported as a failure, which is how a
    probe that decides a shipping mechanism can quietly decide it wrong.

    @param args the command and its arguments.
    @param cwd the directory to run it in.
    @return the finished process.
    """
    try:
        return subprocess.run(
            list(args),
            cwd=str(cwd) if cwd else None,
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            check=False,
            timeout=PROBE_TIMEOUT_SECONDS,
        )
    except subprocess.TimeoutExpired as expired:
        output = expired.output or ""
        if isinstance(output, bytes):
            output = output.decode("utf-8", errors="replace")
        return subprocess.CompletedProcess(list(args), 124, output, "")
    except OSError as error:
        # A command that cannot be executed is a failed command, not a
        # crashed probe: the shell version's `timeout` reported it as 126
        # and carried on, and the report says what happened.
        return subprocess.CompletedProcess(list(args), 126, f"{error}\n", "")


class ArgumentParser(argparse.ArgumentParser):
    """The parser, with the shell version's wording for an unknown argument."""

    def error(self, message: str) -> None:
        """Refuse the arguments, in the words the shell version used.

        @param message what argparse would have said.
        """
        if message.startswith("unrecognized arguments"):
            unknown = message.split("unrecognized arguments: ", 1)[-1]
            print(f"unknown argument: {unknown.split()[0]}", file=sys.stderr)
            raise SystemExit(2)
        super().error(message)


def parse_args(argv: Sequence[str]) -> argparse.Namespace:
    """Read the command line.

    @param argv the arguments, without the program name.
    @return the parsed arguments.
    """
    parser = ArgumentParser(
        prog="probe-packaged-tool-server.py",
        add_help=False,
        description="Determine HOW the MCP tool server can be launched from a "
        "packaged desktop build.",
    )
    parser.add_argument(
        "--app-image",
        metavar="DIR",
        default=None,
        help="Use an existing app image instead of searching for one.",
    )
    parser.add_argument(
        "--build",
        action="store_true",
        help="Build the distribution first (slow: jpackage).",
    )
    parser.add_argument(
        "-h",
        "--help",
        dest="help",
        action="store_true",
        help="Show this help and exit.",
    )
    return parser.parse_args(list(argv))


def help_text() -> str:
    """The text the --help flag prints.

    It is the module docstring: the header explains what the probe decides and
    what it reports, and a reader who asks for help is usually deciding whether
    to run it at all.

    @return the text the --help flag prints.
    """
    return __doc__ or ""


def say(title: str) -> None:
    """The header of a report section.

    The shell version printed it with a single printf, and the blank line
    above a section is part of the report's shape.

    @param title the section's title.
    """
    sys.stdout.write(f"\n=== {title} ===\n")
    sys.stdout.flush()


def display(path: pathlib.Path, root: pathlib.Path) -> str:
    """How a path is printed in the report.

    A path inside the checkout is printed relative to it, the way the shell
    version printed it; a path outside it (an installed image) is printed as
    it is.

    @param path the path to print.
    @param root the checkout.
    @return the printed path.
    """
    try:
        return str(path.relative_to(root))
    except ValueError:
        return str(path)


def find_images(root: pathlib.Path, depth: int) -> list[pathlib.Path]:
    """The exploded application images below a directory.

    A Compose Desktop native distribution unpacks to
    <target>/<packageName>/{bin,lib/app,lib/runtime}, so the image is the
    directory that has lib/app inside it.

    @param root the directory to look below.
    @param depth how deep to look.
    @return the images, in a stable order.
    """
    images = []
    if not root.is_dir():
        return images
    for current, dirnames, _ in os.walk(root):
        here = pathlib.Path(current)
        if len(here.relative_to(root).parts) >= depth:
            dirnames[:] = []
            continue
        dirnames.sort()
        for name in list(dirnames):
            candidate = here / name
            if name == "app" and candidate.parent.name == "lib":
                images.append(candidate.parent.parent)
    return images


def find_app_image(root: pathlib.Path) -> pathlib.Path | None:
    """The packaged application image, if one is in the tree.

    @param root the checkout.
    @return the image, or None when there is none.
    """
    for relative in APP_IMAGE_ROOTS:
        for image in find_images(root / relative, IMAGE_SEARCH_DEPTH):
            return image
    return None


def find_deb(root: pathlib.Path) -> pathlib.Path | None:
    """The packaged Debian file, if one is in the tree.

    @param root the checkout.
    @return the package, or None when there is none.
    """
    deb_root = root / "desktopApp/build/compose/binaries/main/deb"
    if not deb_root.is_dir():
        return None
    packages = sorted(deb_root.glob("*.deb"))
    return packages[0] if packages else None


def launcher_path(app_image: pathlib.Path) -> pathlib.Path | None:
    """The launcher's own executable in the image.

    @param app_image the application image.
    @return the launcher, or None when there is none.
    """
    bin_dir = app_image / "bin"
    if not bin_dir.is_dir():
        return None
    candidates = sorted(
        entry
        for entry in bin_dir.iterdir()
        if entry.is_file() and entry.suffix not in (".exe", ".bat")
    )
    return candidates[0] if candidates else None


def launcher_classpath_lines(launcher: pathlib.Path) -> list[str]:
    """The classpath the launcher assembles, as the launcher writes it.

    The Compose launcher is a shell script that assembles CLASSPATH and execs
    the bundled JRE. Reading it is more truthful than guessing a layout.

    @param launcher the launcher's own executable.
    @return the lines that mention CLASSPATH, numbered as the launcher has
        them, at most five of them.
    """
    try:
        text = launcher.read_text(encoding="utf-8", errors="replace")
    except OSError:
        return []
    return [
        f"{number}:{line}"
        for number, line in enumerate(text.splitlines(), start=1)
        if "CLASSPATH=" in line
    ][:5]


def app_jars(app_image: pathlib.Path) -> list[pathlib.Path]:
    """The application jars in the image.

    @param app_image the application image.
    @return the jars, in a stable order.
    """
    jar_dir = app_image / "lib/app"
    if not jar_dir.is_dir():
        return []
    return sorted(jar_dir.glob("*.jar"))


def reconstructed_classpath(jars: Sequence[pathlib.Path], root: pathlib.Path) -> str:
    """The classpath as the jars in the image would assemble it.

    @param jars the application jars.
    @param root the checkout, for printing the paths.
    @return the classpath, colon-separated.
    """
    return "".join(f"{display(jar, root)}:" for jar in jars)


def bundled_java(app_image: pathlib.Path) -> pathlib.Path | None:
    """The bundled JRE's java, if the image carries one.

    @param app_image the application image.
    @return the java binary, or None when the image carries no runtime.
    """
    candidates = (
        app_image / "lib/runtime/bin/java",
        app_image / "runtime/bin/java",
        app_image.parent / "runtime/bin/java",
    )
    for candidate in candidates:
        if candidate.is_file() and os.access(candidate, os.X_OK):
            return candidate
    return None


def jar_has_class(
    jar: pathlib.Path,
    class_path: str,
    runner: Runner = run,
    root: pathlib.Path = ROOT,
) -> bool:
    """Whether a jar carries a class.

    Reading the jars is a fact; starting a class and watching it fail is an
    inference.

    @param jar the jar to read.
    @param class_path the class entry, in the jar's own path form.
    @param runner the command runner.
    @param root the checkout, for running the command in.
    @return True when the jar carries the class.
    """
    result = runner(["unzip", "-l", str(jar), class_path], cwd=root)
    output = result.stdout or ""
    return class_path in output


def report_class(
    label: str,
    class_path: str,
    jars: Sequence[pathlib.Path],
    runner: Runner = run,
    root: pathlib.Path = ROOT,
) -> str:
    """The line that says whether the packaged classpath carries a class.

    @param label what the class is called in the report.
    @param class_path the class entry, in the jar's own path form.
    @param jars the application jars.
    @param runner the command runner.
    @param root the checkout, for running the command in.
    @return the report line.
    """
    for jar in jars:
        if jar_has_class(jar, class_path, runner=runner, root=root):
            return f"  {label:<28} PRESENT in {jar.name}"
    return f"  {label:<28} ABSENT"


def probe_class(
    main_class: str,
    java_bin: pathlib.Path | str,
    classpath: str,
    runner: Runner = run,
    root: pathlib.Path = ROOT,
) -> ProbeOutcome:
    """Whether a main class can be started from the packaged classpath.

    The distinction that matters is "the class is not there" versus "the class
    started and then did something else". The JVM says the first thing itself,
    in a fixed wording, on stderr — so that wording is the discriminator.

    @param main_class the main class to start.
    @param java_bin the java binary to start it with.
    @param classpath the classpath to start it from.
    @param runner the command runner.
    @param root the checkout, for running the command in.
    @return what the probe found.
    """
    result = runner(
        [str(java_bin), "-cp", classpath, main_class, "--probe"],
        cwd=root,
    )
    output = result.stdout or ""
    missing = any(pattern in output for pattern in MISSING_CLASS_PATTERN)
    return ProbeOutcome(
        started=not missing,
        code=result.returncode,
        output=output,
    )


def quote_output(output: str, lines: int = PROBE_OUTPUT_LINES) -> list[str]:
    """The lines of a probe's output the report quotes.

    @param output the probe's output.
    @param lines how many lines to quote.
    @return the quoted lines, indented.
    """
    return [f"    {line}" for line in output.splitlines()[:lines]]


def allocated_size(path: pathlib.Path) -> int:
    """The space a file takes on disk, the way `du` counts it.

    `du -h` reports the blocks a file occupies, not its length: a file of
    100 bytes occupies a whole block and is reported as 4.0K. The probe prints
    the size of the tool server's fat jar the way the shell version did, so
    the number in the report is the same number.

    @param path the file to measure.
    @return the occupied size in bytes.
    """
    try:
        stat = path.stat()
    except OSError:
        return 0
    blocks = getattr(stat, "st_blocks", None)
    if blocks is None:
        return stat.st_size
    return blocks * 512


def human_size(size: int) -> str:
    """A file size the way `du -h` prints it.

    The unit is 1024-based and the value is rounded up, so `du -h` never
    understates a file.

    @param size the size in bytes.
    @return the printed size.
    """
    kibibytes = -(-size // 1024)
    value = float(kibibytes)
    for unit in ("K", "M", "G", "T"):
        if value < 1024.0:
            return f"{math.ceil(value * 10) / 10:.1f}{unit}"
        value /= 1024.0
    return f"{math.ceil(value * 10) / 10:.1f}P"


def main(
    argv: Sequence[str],
    runner: Runner = run,
    which: Callable[[str], str | None] = shutil.which,
    root: pathlib.Path = ROOT,
    tmp_dir: pathlib.Path | None = None,
) -> int:
    """Probe a packaged desktop build and report what it can start.

    @param argv the arguments, without the program name.
    @param runner the command runner.
    @param which how a program is looked up on PATH.
    @param root the checkout.
    @param tmp_dir where the scratch files go; the TMPDIR environment variable
        is used when this is not given.
    @return the exit code: 0 for a report, 1 when the probe could not run, 2 for
        arguments that are not understood.
    """
    args = parse_args(argv)
    if args.help:
        print(help_text())
        return 0

    app_image: pathlib.Path | None = None
    if args.app_image:
        app_image = pathlib.Path(args.app_image)
        if not app_image.is_absolute():
            app_image = root / app_image

    # ── 1. Locate the packaged application image ─────────────────────────────
    if args.build:
        say("Building the packaged distribution")
        build = runner(["./gw", ":desktopApp:packageDeb"], cwd=root)
        if build.returncode != 0:
            print(
                "packaging failed — cannot probe a build that does not exist",
                file=sys.stderr,
            )
            return 1

    # The Debian package is the shipped artefact, and jpackage leaves only the
    # package behind — the exploded image it was built from is not kept. So the
    # package is unpacked rather than searched for: what is probed is exactly
    # what a user would install.
    if app_image is None:
        say("Locating the packaged application image")
        app_image = find_app_image(root)
        if app_image is None:
            package = find_deb(root)
            if package is not None:
                print(f"package: {display(package, root)} — unpacking it")
                base_dir = (
                    tmp_dir
                    if tmp_dir is not None
                    else pathlib.Path(os.environ.get("TMPDIR") or DEFAULT_TMPDIR)
                )
                base_dir.mkdir(parents=True, exist_ok=True)
                unpack_dir = pathlib.Path(
                    tempfile.mkdtemp(prefix="probe-packaged-tool-server.", dir=str(base_dir))
                )
                runner(["dpkg-deb", "-x", str(package), str(unpack_dir)], cwd=root)
                for image in find_images(unpack_dir, UNPACKED_SEARCH_DEPTH):
                    app_image = image
                    break
                if app_image is None:
                    print("the package does not contain a lib/app image", file=sys.stderr)
                    return 1
                print(f"unpacked to: {app_image}")
        if app_image is None:
            print(
                "No packaged application image found.\n"
                "\n"
                "Build one first, then re-run:\n"
                "\n"
                "    scripts/probe-packaged-tool-server.py --build\n"
                "\n"
                "or point the probe at an existing image:\n"
                "\n"
                "    scripts/probe-packaged-tool-server.py --app-image /opt/singularity-todo",
                file=sys.stderr,
            )
            return 1

    say("Application image")
    print(f"path: {display(app_image, root)}")

    launcher = launcher_path(app_image)
    if launcher is None:
        print("launcher: (none found)")
    else:
        print(f"launcher: {display(launcher, root)}")

    # ── 2. What does the launcher put on the classpath? ──────────────────────
    say("Classpath as the packaged launcher assembles it")
    if launcher is not None:
        for line in launcher_classpath_lines(launcher):
            print(line)
    jars = app_jars(app_image)
    classpath = reconstructed_classpath(jars, root)
    print(f"reconstructed: {classpath}")

    # ── 3. The bundled JRE ───────────────────────────────────────────────────
    say("Bundled JRE")
    java_bin = bundled_java(app_image)
    if java_bin is None:
        found = which("java")
        java_bin = pathlib.Path(found) if found else None
        print(f"no bundled JRE found; falling back to: {found or ''}")
    else:
        print(f"java: {display(java_bin, root)}")
    if java_bin is None:
        print("no java at all — cannot probe", file=sys.stderr)
        return 1

    say("Application jars in the image")
    if jars:
        for jar in jars:
            print(jar.name)
    else:
        print("(none)")
    app_jar = jars[0] if jars else None
    print(f"app jar: {display(app_jar, root) if app_jar else '<none>'}")

    # ── 4. Which classes does that classpath actually carry? ─────────────────
    say("Classes carried by the packaged classpath")
    for label, class_path in PROBE_CLASSES:
        print(report_class(label, class_path, jars, runner=runner, root=root))

    # ── 5. Can a given main class be started from this classpath? ────────────
    say("Can the tool server's main class start from the packaged classpath?")
    outcome = probe_class(
        MCP_MAIN_CLASS,
        java_bin,
        classpath,
        runner=runner,
        root=root,
    )
    state = "STARTED" if outcome.started else "NOT ON THE CLASSPATH"
    print(f"tool server main ({MCP_MAIN_CLASS}): {state} (exit {outcome.code})")
    for line in quote_output(outcome.output):
        print(line)

    say("Can the desktop app's own main class start from the packaged classpath?")
    outcome = probe_class(
        DESKTOP_MAIN_CLASS,
        java_bin,
        classpath,
        runner=runner,
        root=root,
    )
    state = "STARTED" if outcome.started else "NOT ON THE CLASSPATH"
    print(f"desktop main ({DESKTOP_MAIN_CLASS}): {state} (exit {outcome.code})")
    for line in quote_output(outcome.output):
        print(line)

    # ── 6. The tool server's own distributable ───────────────────────────────
    # The other route: the tool server ships as its own artifact and is copied
    # into the packaged distribution. Whether that artifact exists and starts
    # is the fact that decides whether the route is open at all.
    say("The tool server's own artifact")
    mcp_jar = root / MCP_JAR
    if mcp_jar.is_file():
        size = human_size(allocated_size(mcp_jar))
        print(f"fat jar: {MCP_JAR} ({size})")
        result = runner(
            [str(java_bin), "-jar", str(mcp_jar), "--probe"],
            cwd=root,
        )
        output = result.stdout or ""
        missing = any(pattern in output for pattern in MISSING_CLASS_PATTERN)
        state = "NOT STARTABLE" if missing else "STARTED"
        print(f"fat jar main: {state} (exit {result.returncode})")
        for line in quote_output(output):
            print(line)
    else:
        print(f"fat jar: {MCP_JAR} — NOT BUILT (run ./gw :mcp-server:jar)")

    # ── 7. Verdict ───────────────────────────────────────────────────────────
    say("Verdict")
    print(
        "Read the class listing and the start probes together:\n"
        "\n"
        "  tool server main PRESENT + STARTED\n"
        "      -> the packaged classpath carries everything. Option A: the MCP code lives\n"
        "         in shared/src/jvmMain, :mcp-server is a thin main(), and the agent gets\n"
        "         a command that runs from the app's own classpath. One runtime, one\n"
        "         copy of the classes.\n"
        "\n"
        "  tool server main ABSENT + desktop main STARTED\n"
        "      -> the classpath is complete for what the app ships, and the only missing\n"
        "         piece is the module boundary. Two ways to close it, and the probe\n"
        "         below says which one is open:\n"
        "           * move the MCP code into shared/src/jvmMain (option A) — no extra\n"
        "             bytes in the distribution;\n"
        "           * package the tool server's own fat jar into the distribution\n"
        "             (option B) — a second copy of the runtime in the download.\n"
        "\n"
        "  desktop main NOT ON THE CLASSPATH\n"
        "      -> the packaged classpath cannot start a second main class at all.\n"
        "         Option B, and the artifact must be launched with its own classpath.\n"
        "\n"
        "The fat-jar probe above decides between the two routes in the middle case.\n"
        "Record the outcome in\n"
        "docs/decisions/2026-10-23-acp-client-and-agent-activity.md before implementing\n"
        "the delivery mechanism. Exactly ONE mechanism is implemented on the strength of\n"
        "this probe."
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
