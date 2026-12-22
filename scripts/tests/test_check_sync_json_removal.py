#!/usr/bin/env python3
"""Tests for check-sync-json-removal.py — the JSON sync client removal gate.

The gate has one job: decide whether the JSON sync client is allowed to be
gone. It must pass while the client is in the tree, and it must fail when the
client is gone without measured numbers behind the removal.
"""

import importlib.util
import json
import pathlib
import tempfile
import unittest

SCRIPT = pathlib.Path(__file__).resolve().parent.parent / "check-sync-json-removal.py"

_spec = importlib.util.spec_from_file_location("check_sync_json_removal", SCRIPT)
gate = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(gate)


def _write_state(directory: pathlib.Path, state: dict) -> pathlib.Path:
    path = directory / "sync-rollout-state.json"
    path.write_text(json.dumps(state), encoding="utf-8")
    return path


class SyncJsonRemovalGateTest(unittest.TestCase):
    def setUp(self) -> None:
        self._tmp = tempfile.TemporaryDirectory()
        self.root = pathlib.Path(self._tmp.name)
        self.addCleanup(self._tmp.cleanup)

    def _state(self, **overrides) -> dict:
        state = {
            "jsonSyncClient": "sync/SupabaseSyncApiClient.kt",
            "protobufTrafficShare": None,
            "protobufFailureRate": None,
            "supportWindowEndsAt": None,
        }
        state.update(overrides)
        return state

    def _run(self, state: dict, client_present: bool) -> int:
        state_path = _write_state(self.root, state)
        if client_present:
            (self.root / "sync").mkdir(parents=True, exist_ok=True)
            (self.root / "sync" / "SupabaseSyncApiClient.kt").write_text("", encoding="utf-8")
        return gate.main(
            [
                "--state",
                str(state_path),
                "--repo-root",
                str(self.root),
            ]
        )

    def test_passes_while_the_json_client_is_in_the_tree(self) -> None:
        self.assertEqual(0, self._run(self._state(), client_present=True))

    def test_fails_when_the_client_is_gone_without_measurements(self) -> None:
        self.assertEqual(1, self._run(self._state(), client_present=False))

    def test_fails_when_the_traffic_share_is_below_the_threshold(self) -> None:
        state = self._state(
            protobufTrafficShare=0.9,
            protobufFailureRate=0.0,
            supportWindowEndsAt="2020-01-01T00:00:00Z",
        )
        self.assertEqual(1, self._run(state, client_present=False))

    def test_fails_when_the_failure_rate_is_above_the_threshold(self) -> None:
        state = self._state(
            protobufTrafficShare=0.999,
            protobufFailureRate=0.05,
            supportWindowEndsAt="2020-01-01T00:00:00Z",
        )
        self.assertEqual(1, self._run(state, client_present=False))

    def test_fails_when_the_support_window_has_not_ended(self) -> None:
        state = self._state(
            protobufTrafficShare=0.999,
            protobufFailureRate=0.001,
            supportWindowEndsAt="2999-01-01T00:00:00Z",
        )
        self.assertEqual(1, self._run(state, client_present=False))

    def test_passes_when_every_condition_holds(self) -> None:
        state = self._state(
            protobufTrafficShare=0.999,
            protobufFailureRate=0.001,
            supportWindowEndsAt="2020-01-01T00:00:00Z",
        )
        self.assertEqual(0, self._run(state, client_present=False))

    def test_fails_on_a_state_without_the_client_path(self) -> None:
        state = self._state()
        del state["jsonSyncClient"]
        with self.assertRaises(SystemExit):
            self._run(state, client_present=False)


if __name__ == "__main__":
    unittest.main()
