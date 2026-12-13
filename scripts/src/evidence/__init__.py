"""Test evidence reporter package.

The importable home for the test-evidence reporter. The CLI entry point
remains `scripts/test-evidence.py` (thin wrapper) for compatibility.
"""

from evidence.reporter import (
    RUN_DID_NOT_FINISH,
    TASK_OUTCOMES,
    TESTCASE_OUTCOMES,
    Evidence,
    Failure,
    Report,
    collect,
    diagnostics_dirs,
    main,
    profile_expectations,
    read_report,
    render_index,
    render_manifest,
    report_identity,
    simple_class_names,
)

__all__ = [
    "Evidence",
    "Failure",
    "Report",
    "RUN_DID_NOT_FINISH",
    "TASK_OUTCOMES",
    "TESTCASE_OUTCOMES",
    "collect",
    "diagnostics_dirs",
    "main",
    "profile_expectations",
    "read_report",
    "render_index",
    "render_manifest",
    "report_identity",
    "simple_class_names",
]
