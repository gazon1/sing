"""Tests for `scripts/gradle-daemons.py` — a table, not a dump.

`ps -eo pid,etime,args | grep GradleDaemon` prints ~40 KB of JVM command
lines (every `--add-opens`, every jar, every path), and `pgrep -f` is worse:
it matches the very shell command that does the grepping. The script reads
the daemon's OWN /proc/<pid>/cmdline instead and prints one short line per
daemon.

So the properties worth pinning down here are:

  - the script exits 0 (it is a diagnostic; a failure to diagnose must not
    look like a failure of the thing being diagnosed);
  - it prints the table header — the line that says how many daemons there
    are, or that there are none;
  - it does NOT dump the JVM command lines it read: no classpath, no
    `--add-opens`, no jar paths;
  - the daemon class is matched as a WHOLE argument: a JVM that merely has
    the class name inside a jar path is not a daemon.

The reading of the process tree is injected, so the table is checked against a
tree of fake processes — the machine's own daemons are not part of the test.
"""

import importlib.util
import pathlib
import shutil
import subprocess
import sys
import tempfile
import unittest

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
SCRIPT = REPO_ROOT / "scripts" / "gradle-daemons.py"

_spec = importlib.util.spec_from_file_location("gradle_daemons", SCRIPT)
gradle_daemons = importlib.util.module_from_spec(_spec)
gradle_daemons.__name__ = "gradle_daemons"
gradle_daemons.__file__ = str(SCRIPT)
sys.modules["gradle_daemons"] = gradle_daemons  # must precede exec_module
_spec.loader.exec_module(gradle_daemons)

DAEMON_CLASS = "org.gradle.launcher.daemon.bootstrap.GradleDaemon"

#: Fragments of a JVM command line. Their presence means the script dumped
#: the raw cmdline instead of a one-line summary.
VERBOSE_FRAGMENTS = (
    "add-opens",
    "-cp ",
    "classpath",
    ".jar",
    "java.home",
    "Xmx",
)


def write_process(root: pathlib.Path, pid: str, args: list[str], start_ticks: int = 0) -> None:
    """Write a fake process into a fake /proc.

    @param root: the fake process root.
    @param pid: the process id.
    @param args: the command line of the process.
    @param start_ticks: the start time of the process, in ticks since boot.
    """
    directory = root / pid
    directory.mkdir(parents=True, exist_ok=True)
    (directory / "cmdline").write_bytes(b"\0".join(a.encode("utf-8") for a in args) + b"\0")
    # The comm field may contain spaces, so the reader has to cut the prefix by
    # the last ")". Field 22 of the stat line — the start time — is the 20th
    # field after that prefix.
    fields = [
        "S",
        "1",
        "1",
        "1",
        "0",
        "-1",
        "0",
        "0",
        "0",
        "0",
        "10",
        "5",
        "0",
        "0",
        "20",
        "0",
        "1",
        "0",
        "0",
        str(start_ticks),
    ]
    (directory / "stat").write_text(
        f"{pid} (java) " + " ".join(fields) + " 0 0\n", encoding="utf-8"
    )


def fake_proc_root(directory: pathlib.Path, uptime: int = 100_000) -> pathlib.Path:
    """A fake process root that reports an uptime.

    @param directory: where the fake root lives.
    @param uptime: the uptime of the fake machine, in seconds.
    @return: the fake process root.
    """
    root = directory / "proc"
    root.mkdir(parents=True, exist_ok=True)
    (root / "uptime").write_text(f"{uptime}.42 {uptime}.42\n", encoding="utf-8")
    return root


class TableTest(unittest.TestCase):
    """What the table says about a daemon."""

    def setUp(self) -> None:
        self.tmp = pathlib.Path(tempfile.mkdtemp(prefix="gradle-daemons-"))
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.root = fake_proc_root(self.tmp)

    def test_a_daemon_becomes_one_short_line(self):
        """One daemon, one line: the table is meant to be read at a glance."""
        write_process(
            self.root,
            "4242",
            [
                "/usr/lib/jvm/java-21/bin/java",
                "-Xmx4g",
                "-Dorg.gradle.projectcachedir=/worktree/.gradle-user-home/cache",
                DAEMON_CLASS,
                "9.9.1",
            ],
            start_ticks=0,
        )
        lines, skipped = gradle_daemons.scan(self.root, 100_000, 100)
        self.assertEqual(skipped, 0)
        self.assertEqual(len(lines), 1)
        self.assertIn("pid:4242", lines[0])
        self.assertIn("9.9.1", lines[0])
        self.assertIn("/worktree/.gradle-user-home", lines[0])
        self.assertNotIn("java", lines[0].split("gradle", 1)[1])

    def test_the_age_is_read_from_the_start_time(self):
        """The start time is in ticks; the age is in seconds."""
        write_process(
            self.root,
            "7",
            ["/usr/bin/java", DAEMON_CLASS, "9.9.1"],
            start_ticks=(100_000 - 3_600) * 100,
        )
        lines, _ = gradle_daemons.scan(self.root, 100_000, 100)
        self.assertIn("1h0m", lines[0])

    def test_a_worktree_is_found_in_the_classpath(self):
        """The private Gradle home names the worktree that owns the daemon."""
        write_process(
            self.root,
            "11",
            [
                "/usr/bin/java",
                "-cp",
                "/worktree/.gradle-user-home/cp/gradle.jar",
                DAEMON_CLASS,
                "9.9.1",
            ],
        )
        lines, _ = gradle_daemons.scan(self.root, 100_000, 100)
        self.assertIn("/worktree", lines[0])

    def test_a_daemon_without_a_worktree_is_a_question_mark(self):
        """A daemon on the GLOBAL Gradle home carries no worktree at all."""
        write_process(self.root, "12", ["/usr/bin/java", DAEMON_CLASS, "9.9.1"])
        lines, _ = gradle_daemons.scan(self.root, 100_000, 100)
        self.assertTrue(lines[0].rstrip().endswith("?"))

    def test_a_jvm_that_mentions_the_class_is_not_a_daemon(self):
        """The class name also appears inside jar paths of other JVMs."""
        write_process(self.root, "13", ["/usr/bin/java", "-cp", f"/x/{DAEMON_CLASS}.jar"])
        lines, skipped = gradle_daemons.scan(self.root, 100_000, 100)
        self.assertEqual(lines, [])
        self.assertEqual(skipped, 1)

    def test_a_jvm_that_is_not_a_java_process_is_not_counted(self):
        write_process(self.root, "14", ["/usr/bin/something-else", "x"])
        lines, skipped = gradle_daemons.scan(self.root, 100_000, 100)
        self.assertEqual(lines, [])
        self.assertEqual(skipped, 0)

    def test_the_report_names_the_number_of_daemons(self):
        write_process(self.root, "21", ["/usr/bin/java", DAEMON_CLASS, "9.9.1"])
        report = gradle_daemons.render(self.root)
        self.assertIn("total Gradle daemons: 1", report)
        self.assertIn("skipped non-daemon JVMs: 0", report)

    def test_the_report_says_when_there_are_none(self):
        report = gradle_daemons.render(self.root)
        self.assertIn("no Gradle daemons", report)


class CommandLineTest(unittest.TestCase):
    """The script on this machine."""

    def _run(self) -> subprocess.CompletedProcess:
        return subprocess.run(
            [sys.executable, str(SCRIPT)],
            cwd=self.tmp,
            capture_output=True,
            text=True,
        )

    def setUp(self) -> None:
        self.tmp = pathlib.Path(tempfile.mkdtemp(prefix="gradle-daemons-cmd-"))
        self.addCleanup(shutil.rmtree, self.tmp, True)

    def test_it_exits_zero(self):
        result = self._run()
        self.assertEqual(
            0,
            result.returncode,
            f"a diagnostic that fails is a failure of the thing it diagnoses: "
            f"{result.stdout!r} {result.stderr!r}",
        )

    def test_it_prints_the_table_header(self):
        result = self._run()
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertTrue(
            "total Gradle daemons:" in result.stdout or "no Gradle daemons" in result.stdout,
            f"the table header is missing: {result.stdout!r}",
        )

    def test_it_does_not_dump_the_jvm_command_lines(self):
        result = self._run()
        self.assertEqual(0, result.returncode, result.stderr)
        for fragment in VERBOSE_FRAGMENTS:
            self.assertNotIn(
                fragment,
                result.stdout,
                f"the script dumped the raw command line ({fragment!r}): {result.stdout!r}",
            )

    def test_every_daemon_line_is_one_short_line(self):
        result = self._run()
        self.assertEqual(0, result.returncode, result.stderr)
        for line in result.stdout.splitlines():
            self.assertLess(
                len(line),
                200,
                f"a daemon line is too long to be a summary: {line!r}",
            )


if __name__ == "__main__":
    unittest.main()
