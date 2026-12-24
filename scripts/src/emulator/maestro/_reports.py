"""The JUnit reports a Maestro run produced, and the failures in them.

One reader, two callers: the CI gate (`scripts/ci/check-maestro-results.py`)
measures a whole run against the floor, and the E2E shard runner
(`scripts/ci/check-maestro-shard.py`) judges one shard. A reader that exists
twice is a reader that reports two different things.
"""
from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path

from traceability.junit_xml import JUNIT_READ_ERRORS, parse_junit_file_strict


@dataclass(frozen=True)
class Report:
    """One JUnit XML file the runner wrote for one flow."""

    name: str
    flow: str | None
    messages: tuple[str, ...]

    @property
    def failed(self) -> bool:
        return bool(self.messages)


def read_reports(results_dir: Path) -> tuple[list[Report], list[tuple[str, str]]]:
    """Every JUnit XML in the results directory, and the ones that do not read.

    The unreadable ones come back as `(file name, why)` pairs: the caller
    decides what an unreadable report means for its own verdict, and a reader
    that decided that for it would be a reader that owns two verdicts.
    """
    reports: list[Report] = []
    unreadable: list[tuple[str, str]] = []
    for xml in sorted(results_dir.glob("*.xml")):
        try:
            results = parse_junit_file_strict(xml)
        except JUNIT_READ_ERRORS as exc:
            why = (
                f"the report could not be read ({exc})"
                if isinstance(exc, OSError)
                else f"the report is not valid XML ({exc})"
            )
            unreadable.append((xml.name, why))
            continue
        flow: str | None = None
        messages: list[str] = []
        for result in results:
            if flow is None:
                # `file` is the flow's identity; classname is reporter-derived.
                flow = result.file or None
            # Both <failure> and <error> are failing outcomes. The message may
            # live in the attribute only (no element text), so every carrier of
            # it is tried before falling back to the status.
            if result.failed_like:
                text = (result.message or result.stacktrace).strip()
                if text:
                    messages.append(text)
                    continue
            status = result.raw_status.upper() or result.status.upper()
            if status in {"ERROR", "FAILURE", "FAILED"}:
                messages.append(
                    f"the flow ended with status {status} and carried no failure message"
                )
        reports.append(Report(name=xml.name, flow=flow, messages=tuple(messages)))
    return reports, unreadable
