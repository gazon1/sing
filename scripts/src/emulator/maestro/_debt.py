"""The causes the repository accepts, and how a Maestro failure is judged.

Two judges read the same debt, and they must not drift apart:

* the CI gate (``scripts/ci/check-maestro-results.py``) measures a whole run
  against the floor and the registry;
* the E2E shard runner (``scripts/ci/check-maestro-shard.py``) judges one
  shard's own failures.

So the shape of a failure message, the key the registry is written in, and
the registry itself live here — one owner — and both judges read them from
this module.

The rule the two share is the one the registry states: a cause the registry
lists as accepted is debt the repository has agreed to carry, and a cause the
registry lists as *fixed* is a regression when it comes back. A cause the
registry has never heard of is the debt changing kind, and neither judge can
tolerate it.
"""
from __future__ import annotations

import re
from dataclasses import dataclass
from pathlib import Path

import yaml

#: The registry status that means "this cause was fixed; coming back is a
#: regression". Every other status is debt the repository has accepted.
STATUS_FIXED = "fixed"

#: `id: <value>` — the element the flow expected to find.
_ID_VALUE = re.compile(r"(?<=id: )[A-Za-z0-9_.\-]+")
#: `"<text>"` — the text the flow expected to read.
_QUOTED = re.compile(r"\"[^\"]*\"")
#: `Text matching regex: <pattern>` — a regex the flow expected to match.
_REGEX_TAIL = re.compile(r"(Text matching regex: ).*")
#: A run of three or more digits — a timestamp, a duration, an id with a
#: number in it. Two digits are left alone: "01" in a title is content.
_NUMBER = re.compile(r"\d{3,}")


def normalise_failure(message: str) -> str:
    """The cause behind a failure message, with the run-specific parts removed.

    A failure message carries three kinds of noise: the id of the element
    that was expected, the text it was expected to have, and the numbers a
    run stamps into both. Left in, every flow that fails on a different
    element is a group of its own, and the table says how much debt there is
    without saying what it is made of.

    The normalisation is deliberately coarse — the id becomes `<id>` — so the
    groups are causes rather than instances. The concrete messages are printed
    under each group, so the ids that make it up are still visible.
    """
    text = " ".join(message.split())
    text = _ID_VALUE.sub("<id>", text)
    text = _QUOTED.sub("<text>", text)
    text = _REGEX_TAIL.sub(r"\1<text>", text)
    text = _NUMBER.sub("<n>", text)
    return text


def cause_key(message: str) -> str:
    """The registry key of a failure message.

    The registry is keyed by the message with only the run-specific numbers
    replaced by `<n>`. The element id and the expected text stay: the id is
    what says *which* cause it is, and the coarse group key
    (`normalise_failure`) cannot tell two causes apart when they share a
    shape. Two runs that fail on the same element produce the same key, and
    the key is the same string the registry holds.

    Only the first line of the message goes into the key. A failure that
    carries a stack trace would otherwise put the trace in the key, and the
    trace moves with the code: the same cause would be a *new* cause in every
    run, and the registry could never learn it.
    """
    stripped = message.strip()
    first = stripped.splitlines()[0] if stripped else ""
    text = " ".join(first.split())
    return _NUMBER.sub("<n>", text)


@dataclass(frozen=True)
class Cause:
    """One cause the repository has accepted, as the registry records it."""

    key: str
    issue: int | None
    owner: str
    status: str
    flows: int
    note: str = ""

    @property
    def fixed(self) -> bool:
        """A cause that was fixed; seeing it again is a regression."""
        return self.status == STATUS_FIXED


@dataclass(frozen=True)
class Registry:
    """The debt the repository has accepted, one cause at a time."""

    path: Path
    environment: dict[str, object]
    environments: list[dict[str, object]]
    causes: dict[str, Cause]


def read_registry(path: Path) -> Registry:
    """The causes the repository has accepted, and where the floor was calibrated.

    The file is data, like the floor: it is read, never written. A cause that
    is not in it fails the gate, so the registry can only grow by somebody
    deciding that a new kind of debt is acceptable — and it can lose a cause
    by that same decision, which is how a fixed cause is recorded.
    """
    data = yaml.safe_load(path.read_text(encoding="utf-8")) or {}
    if not isinstance(data, dict):
        raise ValueError(f"{path}: the registry is not a mapping")
    environment = data.get("environment") or {}
    if not isinstance(environment, dict):
        raise ValueError(f"{path}: the environment block is not a mapping")
    environments = data.get("environments")
    if environments is None:
        environments = [environment] if environment else []
    if not isinstance(environments, list):
        raise ValueError(f"{path}: the environments block is not a list")
    environments = [dict(e) for e in environments if isinstance(e, dict)]

    causes: dict[str, Cause] = {}
    for entry in data.get("causes") or []:
        if not isinstance(entry, dict):
            raise ValueError(f"{path}: a cause is not a mapping")
        key = str(entry.get("key") or "").strip()
        if not key:
            raise ValueError(f"{path}: a cause has no key")
        issue = entry.get("issue")
        flows = entry.get("flows")
        causes[key] = Cause(
            key=key,
            issue=int(issue) if isinstance(issue, int) else None,
            owner=str(entry.get("owner") or "unclassified"),
            status=str(entry.get("status") or "accepted"),
            flows=int(flows) if isinstance(flows, int) else 0,
            note=str(entry.get("note") or ""),
        )
    primary = environments[0] if environments else environment
    return Registry(
        path=path,
        environment=dict(primary),
        environments=environments,
        causes=causes,
    )


@dataclass(frozen=True)
class Verdict:
    """What a set of failures means to the repository.

    * `tolerated` — the causes the registry accepts as debt;
    * `unknown` — the causes the registry has never heard of;
    * `regressed` — the causes the registry marks as fixed, seen again.
    """

    tolerated: tuple[str, ...]
    unknown: tuple[str, ...]
    regressed: tuple[str, ...]

    @property
    def clean(self) -> bool:
        """Whether every failure is debt the repository has agreed to carry."""
        return not self.unknown and not self.regressed


def judge_causes(causes: dict[str, list[str]], registry: Registry) -> Verdict:
    """Judge the causes a run produced against the registry.

    Two of the three verdicts are findings and neither of them is a count:

    * a cause the registry has never heard of — the debt changed kind, and
      the number of failing flows cannot see a change of kind;
    * a cause the registry marks as fixed — a regression, which a floor that
      only ratchets down would hide, because the run can be no worse than the
      floor while undoing a fix.

    Everything else is debt the repository has accepted, and the floor is what
    says how much of it there may be.
    """
    tolerated: list[str] = []
    unknown: list[str] = []
    regressed: list[str] = []
    for key, flows in sorted(causes.items()):
        cause = registry.causes.get(key)
        if cause is None:
            unknown.append(key)
        elif cause.fixed:
            regressed.append(key)
        else:
            tolerated.append(key)
    return Verdict(tolerated=tuple(tolerated), unknown=tuple(unknown), regressed=tuple(regressed))
