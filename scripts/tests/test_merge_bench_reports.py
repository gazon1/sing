"""Tests for `scripts/merge-bench-reports.py` — the merge must not flatter.

The script merges the reports of several runs of the generator benchmark. What
it picks for each key is the whole point of the merge: the **minimum** for a
time (the fastest run is what the code costs on this machine) and the
**maximum** for a peak (the hungriest run is what the generator occupies), and
one value for everything else (the runs must agree on it).

These tests hold that shape down with fake reports:
  - a time is the minimum of the runs;
  - a heap and an RSS peak are the maximum of the runs;
  - a value the runs disagree about fails the merge instead of being resolved;
  - the report keeps the order of the keys of the first run.
"""

import importlib.util
import pathlib
import tempfile
import unittest

REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
SCRIPT = REPO_ROOT / 'scripts' / 'merge-bench-reports.py'

_spec = importlib.util.spec_from_file_location('merge_bench_reports', SCRIPT)
assert _spec is not None and _spec.loader is not None
merge_bench_reports = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(merge_bench_reports)


def _report(**values: str) -> pathlib.Path:
    directory = tempfile.mkdtemp()
    path = pathlib.Path(directory) / 'report.txt'
    path.write_text(''.join(f'{key}={value}\n' for key, value in values.items()), encoding='utf-8')
    return path


class MergeBenchReportsTest(unittest.TestCase):
    def test_a_time_is_the_minimum_of_the_runs(self):
        slow = _report(**{'phase.generate.minMs': '900'})
        fast = _report(**{'phase.generate.minMs': '300'})

        merged, disagreements = merge_bench_reports.merge([slow, fast])

        self.assertEqual([('phase.generate.minMs', '300')], merged)
        self.assertEqual([], disagreements)

    def test_a_peak_is_the_maximum_of_the_runs(self):
        lean = _report(**{'heap.peakPoolSumMb': '1137', 'rss.peakMb': '1495'})
        heavy = _report(**{'heap.peakPoolSumMb': '2175', 'rss.peakMb': '2852'})

        merged, disagreements = merge_bench_reports.merge([lean, heavy])

        self.assertEqual(
            [('heap.peakPoolSumMb', '2175'), ('rss.peakMb', '2852')],
            merged,
        )
        self.assertEqual([], disagreements)

    def test_a_value_the_runs_disagree_about_fails_the_merge(self):
        first = _report(**{'payload.bytes': '100'})
        second = _report(**{'payload.bytes': '200'})

        merged, disagreements = merge_bench_reports.merge([first, second])

        self.assertEqual([('payload.bytes', '100')], merged)
        self.assertEqual(1, len(disagreements))
        self.assertIn('payload.bytes', disagreements[0])

    def test_the_report_keeps_the_order_of_the_keys(self):
        first = _report(**{'seed': '4242', 'phase.total.minMs': '10', 'heap.peakPoolSumMb': '5'})
        second = _report(**{'seed': '4242', 'phase.total.minMs': '20', 'heap.peakPoolSumMb': '7'})

        merged, _ = merge_bench_reports.merge([first, second])

        self.assertEqual(
            ['seed', 'phase.total.minMs', 'heap.peakPoolSumMb'],
            [key for key, _ in merged],
        )

    def test_the_command_fails_on_a_disagreement(self):
        first = _report(**{'payload.bytes': '100'})
        second = _report(**{'payload.bytes': '200'})

        code = merge_bench_reports.main(['merge-bench-reports.py', str(first), str(second)])

        self.assertEqual(1, code)


if __name__ == '__main__':
    unittest.main()
