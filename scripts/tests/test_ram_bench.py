"""Tests for `scripts/ram-bench.py` — the numbers are read, not guessed.

The script reports the memory of a running app: the kernel's own figures from
/proc, the mapping table from pmap, and the JVM's own figures from jcmd. Each
of those three is a text format with a shape, and each shape is parsed here
with a fake process tree and a fake command runner — no real app, no real
jcmd, no real /proc.

What the tests hold:
  - the status file is read field by field, and the numbers reach the report;
  - the pmap table is sorted by RSS and capped at five mappings;
  - a missing jcmd and a JVM without native memory tracking are two
    different notes, not one;
  - an app that is not running is a refusal with an exit code, not a report
    full of zeroes.
"""

import contextlib
import importlib.util
import io
import pathlib
import subprocess
import tempfile
import unittest

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
SCRIPT = REPO_ROOT / 'scripts' / 'ram-bench.py'

_spec = importlib.util.spec_from_file_location('ram_bench', SCRIPT)
assert _spec is not None and _spec.loader is not None
ram_bench = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(ram_bench)


STATUS_TEXT = """Name:\tsingularity-todo
VmPeak:\t   8123456 kB
VmSize:\t   7812500 kB
VmRSS:\t    204800 kB
VmSwap:\t      1024 kB
Threads:\t        37
"""

PMAP_TEXT = """Address          Kbytes  RSS   Dirty Mode   Mapping
0000000000400000     4      4      0 r--p 00000000 00:00 0
0000000000600000    12     12      0 r--p 00000000 00:00 0
00007f9c8c000000  4096   2048     64 rw-p 00000000 00:00 0
00007f9c8d000000  8192   4096     32 rw-p 00000000 00:00 0
00007f9c8e000000 16384  8192    128 rw-p 00000000 00:00 0
00007f9c8f000000 32768 16384    256 rw-p 00000000 00:00 0
total kB         61456  30740    480
"""

HEAP_TEXT = """ garbage-first heap   total 524288K, used 131072K [0x00000000e0000000, 0x0000000100000000, 0x00000001c0000000)
 region size 1024K, 12 young (131072K), 1 survivors (0K)
 Metaspace       used 65201K, capacity 66287K, committed 66560K, reserved 1077248K
"""

NATIVE_TEXT = """Total: reserved=5526816KB, committed=526456KB
-                 Java Heap (reserved=525824KB, committed=524288KB)
                            (mmap: reserved=525824KB, committed=524288KB)
 Metaspace: reserved=1069057KB, committed=24833KB, used=24079KB
 Class loading: reserved=1052704KB, committed=30080KB, used=30080KB
 Internal: reserved=194741KB, committed=194741KB, used=194741KB
"""


class FakeRunner:
    """A command runner that answers from a script."""

    def __init__(self, answers=None):
        """Remember the answers.

        @param answers what to answer, keyed by the joined command; the
            default is an empty success.
        """
        self.answers = answers or {}
        self.calls = []

    def __call__(self, args, **kwargs):
        """Answer one command.

        @param args the command and its arguments.
        @param kwargs ignored; the script may pass a working directory.
        @return the finished process.
        """
        self.calls.append(list(args))
        key = ' '.join(args[:2])
        answer = self.answers.get(key, self.answers.get(args[0], (0, '')))
        return subprocess.CompletedProcess(list(args), answer[0], answer[1], '')


def make_proc_tree(root: pathlib.Path, pid: str, status: str, threads: int) -> pathlib.Path:
    """Make a fake /proc tree with one process in it.

    @param root the directory to build the tree in.
    @param pid the pid of the fake process.
    @param status the contents of its status file.
    @param threads how many tasks it has.
    @return the root of the tree.
    """
    process = root / pid
    (process / 'task').mkdir(parents=True)
    (process / 'status').write_text(status, encoding='utf-8')
    for index in range(threads):
        (process / 'task' / str(index)).mkdir()
    return root


class StatusParsingTest(unittest.TestCase):
    """The kernel's own figures are read field by field."""

    def test_the_memory_fields_are_read(self):
        values = ram_bench.parse_status(STATUS_TEXT)
        self.assertEqual('204800', values['VmRSS'])
        self.assertEqual('8123456', values['VmPeak'])
        self.assertEqual('1024', values['VmSwap'])

    def test_a_field_that_is_not_there_is_not_invented(self):
        values = ram_bench.parse_status('Name:\tsomething\n')
        self.assertNotIn('VmRSS', values)

    def test_the_threads_come_from_the_task_directory(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = make_proc_tree(pathlib.Path(tmp), '4242', STATUS_TEXT, 3)
            self.assertEqual(3, ram_bench.thread_count('4242', root))

    def test_a_process_that_is_gone_has_no_threads(self):
        with tempfile.TemporaryDirectory() as tmp:
            self.assertEqual(0, ram_bench.thread_count('4242', pathlib.Path(tmp)))


class PmapParsingTest(unittest.TestCase):
    """The mapping table is sorted by RSS and capped."""

    def test_the_totals_line_is_not_a_mapping(self):
        rows = ram_bench.parse_pmap(PMAP_TEXT)
        # The header row is not a mapping, but it is not a totals line either:
        # the shell version let it through and let the sort push it down.
        self.assertEqual(7, len(rows))

    def test_the_mappings_come_back_largest_first(self):
        rows = ram_bench.top_mappings(PMAP_TEXT)
        self.assertEqual(['16384', '8192', '4096', '2048', '12'], [row[1] for row in rows])

    def test_only_five_mappings_are_reported(self):
        rows = ram_bench.top_mappings(PMAP_TEXT)
        self.assertEqual(5, len(rows))

    def test_a_mapping_keeps_its_text(self):
        rows = ram_bench.parse_pmap(PMAP_TEXT)
        self.assertEqual('256 rw-p 00000000 00:00 0', rows[-1][2])


class NativeMemoryParsingTest(unittest.TestCase):
    """Only the lines that say something are kept."""

    def test_the_totals_and_the_two_categories_are_kept(self):
        lines = ram_bench.native_memory_lines(NATIVE_TEXT)
        self.assertEqual(4, len(lines))
        self.assertTrue(lines[0].startswith('Total:'))
        self.assertTrue(any(line.lstrip().startswith('Class loading') for line in lines))

    def test_a_line_that_says_nothing_is_dropped(self):
        self.assertEqual([], ram_bench.native_memory_lines('-                 Java Heap (reserved=1KB)'))


class ReportTest(unittest.TestCase):
    """The report the reader sees."""

    def run_main(self, argv, runner, which=None, proc_root=None):
        """Run the script and capture what it printed.

        @param argv the arguments for the script.
        @param runner the fake command runner.
        @param which how a program is looked up on PATH.
        @param proc_root the fake /proc tree.
        @return the exit code and what was printed.
        """
        out = io.StringIO()
        err = io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            code = ram_bench.main(
                argv,
                runner=runner,
                which=which if which is not None else (lambda name: None),
                proc_root=proc_root if proc_root is not None else pathlib.Path('/proc'),
            )
        return code, out.getvalue(), err.getvalue()

    def test_an_app_that_is_not_running_is_a_refusal(self):
        runner = FakeRunner({'pgrep': (1, '')})
        code, out, _ = self.run_main([], runner)
        self.assertEqual(1, code)
        self.assertIn("ERROR: Process 'singularity-todo' not found.", out)

    def test_a_given_pid_is_used_as_it_is(self):
        runner = FakeRunner()
        with tempfile.TemporaryDirectory() as tmp:
            root = make_proc_tree(pathlib.Path(tmp), '4242', STATUS_TEXT, 2)
            code, out, _ = self.run_main(['4242'], runner, proc_root=root)
        self.assertEqual(0, code)
        self.assertIn(' PID: 4242', out)
        self.assertNotIn('pgrep', [call[0] for call in runner.calls])

    def test_the_process_is_found_when_no_pid_is_given(self):
        runner = FakeRunner({'pgrep': (0, '4242\n4343\n')})
        with tempfile.TemporaryDirectory() as tmp:
            root = make_proc_tree(pathlib.Path(tmp), '4242', STATUS_TEXT, 2)
            code, out, _ = self.run_main([], runner, proc_root=root)
        self.assertEqual(0, code)
        self.assertIn(' PID: 4242', out)
        self.assertIn(['pgrep', '-f', 'singularity-todo'], runner.calls)

    def test_the_memory_figures_reach_the_report(self):
        runner = FakeRunner()
        with tempfile.TemporaryDirectory() as tmp:
            root = make_proc_tree(pathlib.Path(tmp), '4242', STATUS_TEXT, 37)
            _, out, _ = self.run_main(['4242'], runner, proc_root=root)
        self.assertIn('  VmRSS:   204800 kB', out)
        self.assertIn('  VmPeak:  8123456 kB', out)
        self.assertIn('  VmSwap:  1024 kB', out)
        self.assertIn('  Threads: 37', out)

    def test_the_report_is_framed_the_same_way(self):
        runner = FakeRunner()
        with tempfile.TemporaryDirectory() as tmp:
            root = make_proc_tree(pathlib.Path(tmp), '4242', STATUS_TEXT, 1)
            _, out, _ = self.run_main(['4242'], runner, proc_root=root)
        self.assertIn('--- /proc/4242/status ---', out)
        self.assertIn('--- pmap RSS (top 5 by RSS) ---', out)
        self.assertIn('--- jcmd GC.heap_info ---', out)
        self.assertIn('--- jcmd VM.native_memory summary ---', out)
        self.assertIn(' Done.', out)

    def test_the_mappings_reach_the_report(self):
        runner = FakeRunner({'pmap': (0, PMAP_TEXT)})
        with tempfile.TemporaryDirectory() as tmp:
            root = make_proc_tree(pathlib.Path(tmp), '4242', STATUS_TEXT, 1)
            _, out, _ = self.run_main(['4242'], runner, proc_root=root)
        self.assertIn('  32768  16384 kB  256 rw-p 00000000 00:00 0', out)

    def test_a_missing_jcmd_is_said_once_per_section(self):
        runner = FakeRunner()
        with tempfile.TemporaryDirectory() as tmp:
            root = make_proc_tree(pathlib.Path(tmp), '4242', STATUS_TEXT, 1)
            _, out, _ = self.run_main(
                ['4242'], runner, which=lambda name: None, proc_root=root
            )
        self.assertIn('  (jcmd not found — install JDK to enable)', out)
        self.assertIn('  (jcmd not found)', out)

    def test_the_heap_figure_is_indented(self):
        runner = FakeRunner({'jcmd': (0, HEAP_TEXT)})
        with tempfile.TemporaryDirectory() as tmp:
            root = make_proc_tree(pathlib.Path(tmp), '4242', STATUS_TEXT, 1)
            _, out, _ = self.run_main(
                ['4242'], runner, which=lambda name: '/usr/bin/jcmd', proc_root=root
            )
        self.assertIn('  Metaspace       used 65201K', out)

    def test_a_jvm_without_native_memory_tracking_is_said_so(self):
        runner = FakeRunner({'jcmd': (0, HEAP_TEXT)})
        with tempfile.TemporaryDirectory() as tmp:
            root = make_proc_tree(pathlib.Path(tmp), '4242', STATUS_TEXT, 1)
            _, out, _ = self.run_main(
                ['4242'], runner, which=lambda name: '/usr/bin/jcmd', proc_root=root
            )
        self.assertIn(
            '  (Native memory tracking not enabled — '
            'run with -XX:NativeMemoryTracking=summary)',
            out,
        )

    def test_the_native_memory_lines_are_indented(self):
        runner = FakeRunner({'jcmd': (0, NATIVE_TEXT)})
        with tempfile.TemporaryDirectory() as tmp:
            root = make_proc_tree(pathlib.Path(tmp), '4242', STATUS_TEXT, 1)
            _, out, _ = self.run_main(
                ['4242'], runner, which=lambda name: '/usr/bin/jcmd', proc_root=root
            )
        self.assertIn('  Total: reserved=5526816KB', out)
        self.assertIn('  Class loading: reserved=1052704KB', out)


if __name__ == '__main__':
    unittest.main()
